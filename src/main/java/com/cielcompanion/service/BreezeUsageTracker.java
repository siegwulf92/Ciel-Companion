package com.cielcompanion.service;

import com.cielcompanion.memory.DatabaseManager;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.time.ZoneId;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Properties;
import java.util.UUID;

/**
 * Conservative local reservation ledger for Breeze's 400-credit daily grant.
 * Breeze charges one credit per ten characters, with CJK characters weighted
 * as two.  A reservation is kept when a request times out because the server
 * may have accepted it; this avoids accidentally doubling usage on retries.
 * The file is intentionally replaceable by the paired memory-sync service so
 * the two devices can merge reservations later without putting the API key in
 * shared memory.
 */
public final class BreezeUsageTracker {
    private static final Object LOCK = new Object();
    private static final ThreadLocal<ReservationReceipt> LAST_RESERVATION = new ThreadLocal<>();
    private static final Path FILE = Path.of(".local", "breeze_usage.properties");
    private static final String PREFIX = "breeze_tts_usage:";

    private record ReservationReceipt(String requestId, String day, long credits, boolean localOnly) {}

    /**
     * Release a reservation only when the provider returned a definitive
     * client-side rejection. A timeout, connection reset, 5xx, or 2xx with
     * unusable audio remains reserved because the provider may have accepted
     * the request and the account cannot be queried safely from here.
     */
    public static void releaseDefinitiveRejection(String text) {
        long credits = creditsFor(text);
        ReservationReceipt receipt = LAST_RESERVATION.get();
        LAST_RESERVATION.remove();
        if (receipt != null && receipt.requestId() != null && !receipt.requestId().isBlank()) {
            if (!releaseShared(receipt)) {
                if (receipt.localOnly()) releaseLocalCredits(credits);
            }
            return;
        }
        releaseLocalCredits(credits);
    }

    private static void releaseLocalCredits(long credits) {
        synchronized (LOCK) {
            String day = LocalDate.now(ZoneId.of("America/New_York")).toString();
            Properties current = read();
            if (!day.equals(current.getProperty("day"))) return;
            long used = parseLong(current.getProperty("credits"), 0L);
            long remaining = Math.max(0L, used - credits);
            current.setProperty("credits", Long.toString(remaining));
            if (write(current)) {
                System.out.println("[Breeze TTS] Released unbilled local reservation credits=" + credits
                        + " (definitive provider rejection).");
            }
        }
    }

    private static boolean releaseShared(ReservationReceipt receipt) {
        Path output = null;
        Process process = null;
        try {
            Path root = com.cielcompanion.util.ProjectPaths.root();
            Path directory = root.resolve(".local/breeze-reservations");
            Files.createDirectories(directory);
            output = Files.createTempFile(directory, "release-", ".json");
            process = new ProcessBuilder(com.cielcompanion.util.ProjectPaths.pythonBackgroundExecutable(),
                    root.resolve("tools/memory-sync/breeze_quorum.py").toString(),
                    "--request-id", receipt.requestId(), "--release-request-id", receipt.requestId(),
                    "--release-day", receipt.day(), "--output", output.toString())
                    .directory(root.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return false;
            }
            if (!Files.isRegularFile(output) || Files.size(output) > 4096) return false;
            JsonObject result = JsonParser.parseString(Files.readString(output, java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
            boolean released = result.has("released") && result.get("released").isJsonPrimitive()
                    && result.get("released").getAsBoolean();
            if (released) System.out.println("[Breeze TTS] Released unbilled paired reservation request=" + receipt.requestId() + ".");
            return released;
        } catch (Exception failure) {
            System.err.println("[Breeze TTS] Could not release definitive rejection reservation (" + failure.getClass().getSimpleName() + ").");
            return false;
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            if (output != null) try { Files.deleteIfExists(output); } catch (IOException ignored) { }
        }
    }

    private BreezeUsageTracker() {}

    public static boolean reserve(String text) {
        long credits = creditsFor(text);
        synchronized (LOCK) {
            Process process = null;
            Path resultFile = null;
            try {
                if (credits > Math.min(400L, Settings.getBreezeDailyCreditLimit())) return false;
                String source = text == null ? "" : text;
                String fingerprint = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                        .digest(source.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                java.nio.file.Path root = com.cielcompanion.util.ProjectPaths.root();
                Path directory = root.resolve(".local/breeze-reservations");
                Files.createDirectories(directory);
                resultFile = Files.createTempFile(directory, "quorum-", ".json");
                String requestId = UUID.randomUUID().toString().replace("-", "");
                String requestDay = LocalDate.now(ZoneId.of("America/New_York")).toString();
                process = new ProcessBuilder(com.cielcompanion.util.ProjectPaths.pythonBackgroundExecutable(),
                        root.resolve("tools/memory-sync/breeze_quorum.py").toString(),
                        "--request-id", requestId,
                        "--credits", Long.toString(credits), "--characters", Integer.toString(source.codePointCount(0, source.length())),
                        "--fingerprint", fingerprint, "--output", resultFile.toString()).directory(root.toFile())
                        .redirectError(ProcessBuilder.Redirect.DISCARD).start();
                if (!process.waitFor(40, java.util.concurrent.TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    throw new IOException("quorum timeout; reservation retained");
                }
                if (Files.size(resultFile) > 4096) throw new IOException("oversized quorum response");
                String output = Files.readString(resultFile, java.nio.charset.StandardCharsets.UTF_8);
                JsonObject result = JsonParser.parseString(output).getAsJsonObject();
                boolean confirmed = process.exitValue() == 0 && result.has("reserved")
                        && result.get("reserved").isJsonPrimitive() && result.get("reserved").getAsBoolean()
                        && requestId.equals(result.has("request_id") ? result.get("request_id").getAsString() : "")
                        && requestDay.equals(result.has("day") ? result.get("day").getAsString() : "");
                boolean localOnly = result.has("mode") && result.get("mode").isJsonPrimitive()
                        && "local-only".equals(result.get("mode").getAsString());
                boolean localReserved = result.has("local_reserved") && result.get("local_reserved").isJsonPrimitive()
                        && result.get("local_reserved").getAsBoolean();
                String receiptId = result.has("request_id") && result.get("request_id").isJsonPrimitive()
                        ? result.get("request_id").getAsString() : requestId;
                String reason = result.has("reason") && result.get("reason").isJsonPrimitive()
                        ? result.get("reason").getAsString() : (confirmed ? "both-confirmed" : "unknown");
                if (!confirmed && Settings.isBreezeLocalFallbackWhenPeerOffline()
                        && (localReserved || localOnly || "no-peer-config".equals(reason))) {
                    // A local-only response either already retained the
                    // reservation in the shared bridge database (peer
                    // unreachable) or explicitly says no peer is configured.
                    // Only the latter needs a local ledger write here.
                    boolean accepted = localReserved || reserveLocal(credits, source);
                    if (accepted) LAST_RESERVATION.set(new ReservationReceipt(receiptId, requestDay, credits, true));
                    System.out.println("[Breeze TTS] " + (accepted
                            ? "Peer unavailable; using Breeze with bounded local reservation"
                            : "Local Breeze allowance exhausted; Azure fallback")
                            + " (reason=" + reason + ").");
                    return accepted;
                }
                System.out.println("[Breeze TTS] Two-device reservation "
                        + (confirmed ? "confirmed" : "declined; Azure fallback") + " (reason=" + reason + ")");
                if (confirmed) LAST_RESERVATION.set(new ReservationReceipt(receiptId, requestDay, credits, false));
                return confirmed;
            } catch (Exception unavailable) {
                System.err.println("[Breeze TTS] Two-device reservation unavailable; Azure fallback (" + unavailable.getClass().getSimpleName() + ").");
                return false;
            } finally {
                if (process != null && process.isAlive()) process.destroyForcibly();
                if (resultFile != null) try { Files.deleteIfExists(resultFile); } catch (IOException ignored) { }
            }
        }
    }

    private static boolean reserveLocal(long credits, String text) {
        synchronized (LOCK) {
            String day = LocalDate.now(ZoneId.of("America/New_York")).toString();
            Properties current = read();
            long used = day.equals(current.getProperty("day"))
                    ? parseLong(current.getProperty("credits"), 0L) : 0L;
            long limit = Math.min(400L, Math.max(1L, Settings.getBreezeDailyCreditLimit()));
            if (credits > limit || used > limit - credits) return false;
            current.setProperty("day", day);
            current.setProperty("credits", Long.toString(used + credits));
            current.setProperty("lastCharacters", Integer.toString(text == null ? 0 : text.codePointCount(0, text.length())));
            return write(current);
        }
    }

    /** Reserve in the facts database replicated by the authenticated memory bridge. */
    private static Boolean reserveShared(long credits, String text) {
        // The grant resets on the user's Eastern day, not the host JVM's
        // default/UTC day. Keep shared and local reservations on one boundary.
        String day = LocalDate.now(ZoneId.of("America/New_York")).toString();
        try (Connection db = DatabaseManager.getConnection()) {
            String device = deviceId(db);
            seedLegacy(db, device, day);
            long used = usageCredits(db, day);
            long limit = Math.max(1L, Settings.getBreezeDailyCreditLimit());
            if (credits > limit || used > limit - credits) {
                System.err.println("[Breeze TTS] Shared daily credit guard declined request (used=" + used
                        + ", requested=" + credits + ", limit=" + limit + ").");
                return false;
            }
            JsonObject value = new JsonObject();
            value.addProperty("status", "reserved");
            value.addProperty("credits", credits);
            value.addProperty("characters", text == null ? 0 : text.length());
            value.addProperty("day", day);
            insert(db, PREFIX + day + ":" + device + ":" + UUID.randomUUID(), value);
            System.out.println("[Breeze TTS] Reserved shared daily credits " + (used + credits) + "/" + limit + ".");
            return true;
        } catch (Exception unavailable) { return null; }
    }

    private static String deviceId(Connection db) throws Exception {
        try (PreparedStatement query = db.prepareStatement("SELECT value FROM ciel_sync_meta WHERE key='device'");
             ResultSet rows = query.executeQuery()) {
            if (rows.next() && rows.getString(1).matches("[0-9a-f]{32}")) return rows.getString(1);
        }
        throw new IOException("memory bridge device identity is unavailable");
    }

    private static void seedLegacy(Connection db, String device, String day) throws Exception {
        String key = PREFIX + day + ":" + device + ":legacy";
        try (PreparedStatement query = db.prepareStatement("SELECT 1 FROM facts WHERE key=?")) {
            query.setString(1, key);
            try (ResultSet rows = query.executeQuery()) { if (rows.next()) return; }
        }
        Properties old = read();
        long credits = day.equals(old.getProperty("day")) ? parseLong(old.getProperty("credits"), 0L) : 0L;
        JsonObject value = new JsonObject();
        value.addProperty("status", "legacy_baseline");
        value.addProperty("credits", Math.max(0L, credits));
        value.addProperty("day", day);
        insert(db, key, value);
    }

    private static void insert(Connection db, String key, JsonObject value) throws Exception {
        try (PreparedStatement statement = db.prepareStatement(
                "INSERT OR IGNORE INTO facts(key,value,created_at_ms,tags,source,version) VALUES(?,?,?,?,?,1)")) {
            statement.setString(1, key); statement.setString(2, value.toString());
            statement.setLong(3, System.currentTimeMillis());
            statement.setString(4, "[\"breeze_tts_usage\"]"); statement.setString(5, "breeze_speech_tracker");
            statement.executeUpdate();
        }
    }

    private static long usageCredits(Connection db, String day) throws Exception {
        long total = 0L;
        try (PreparedStatement query = db.prepareStatement("SELECT value FROM facts WHERE key LIKE ?")) {
            query.setString(1, PREFIX + day + ":%");
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    JsonObject value = JsonParser.parseString(rows.getString(1)).getAsJsonObject();
                    if (value.has("credits")) total += Math.max(0L, value.get("credits").getAsLong());
                }
            }
        }
        return total;
    }

    private static long creditsFor(String text) {
        if (text == null || text.isEmpty()) return 1L;
        long weightedCharacters = text.codePoints().mapToLong(cp -> isCjk(cp) ? 2L : 1L).sum();
        return Math.max(1L, (weightedCharacters + 9L) / 10L);
    }

    private static boolean isCjk(int cp) {
        return (cp >= 0x3000 && cp <= 0x30ff) || (cp >= 0x3400 && cp <= 0x9fff)
                || (cp >= 0xf900 && cp <= 0xfaff);
    }

    private static Properties read() {
        Properties p = new Properties();
        try {
            if (Files.isRegularFile(FILE)) {
                try (InputStream in = Files.newInputStream(FILE)) { p.load(in); }
            }
        } catch (IOException e) {
            System.err.println("[Breeze TTS] Usage ledger read failed; refusing unsafe retry: " + e.getMessage());
        }
        return p;
    }

    private static boolean write(Properties p) {
        try {
            Files.createDirectories(FILE.getParent());
            Path temp = FILE.resolveSibling(FILE.getFileName() + ".tmp");
            try (OutputStream out = Files.newOutputStream(temp)) { p.store(out, "Breeze daily credit reservations"); }
            Files.move(temp, FILE, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return true;
        } catch (IOException atomicFailure) {
            try {
                Files.createDirectories(FILE.getParent());
                try (OutputStream out = Files.newOutputStream(FILE)) { p.store(out, "Breeze daily credit reservations"); }
                return true;
            } catch (IOException e) {
                System.err.println("[Breeze TTS] Usage ledger write failed; request declined: " + e.getMessage());
                return false;
            }
        }
    }

    private static long parseLong(String value, long fallback) {
        try { return Long.parseLong(value); } catch (Exception ignored) { return fallback; }
    }
}
