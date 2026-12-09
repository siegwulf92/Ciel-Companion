package com.cielcompanion.service;

import com.cielcompanion.util.ProjectPaths;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Silent, idempotent end-of-day device closeout.
 *
 * The closeout is deliberately not a voice event and does not call a model.
 * Ciel prepares one small report for the previous local workday at 05:55 ET;
 * the existing memory-sync report loop carries it before the 06:00 deadline
 * when the peer is reachable.
 * Generation, queueing, transfer, and receiver acknowledgement remain separate
 * durable stages so a restart or lost acknowledgement cannot duplicate it.
 */
public final class DeviceCloseoutService {
    public static final ZoneId ZONE = ZoneId.of("America/New_York");
    public static final LocalTime CUTOFF = LocalTime.of(6, 0);
    /** Prepare early enough for the bridge's normal 60-second sync cycle. */
    public static final LocalTime PREPARE_TIME = LocalTime.of(5, 55);
    private static final DateTimeFormatter DATE = DateTimeFormatter.ISO_LOCAL_DATE;
    private static final Path STATE = ProjectPaths.root().resolve(".local/device-closeout/state.json");
    private static final Path RECEIPTS = ProjectPaths.root().resolve(".local/device-closeout/receipts.json");
    private static final Path REPORT_DIR = ProjectPaths.root().resolve("Ciel/finance");
    private static final GsonBuilder JSON = new GsonBuilder().setPrettyPrinting();
    private static final ReentrantLock LOCK = new ReentrantLock();
    private static volatile boolean initialized;

    private DeviceCloseoutService() {}

    public static void initialize() {
        LOCK.lock();
        try {
            if (initialized) return;
            Files.createDirectories(STATE.getParent());
            Files.createDirectories(REPORT_DIR);
            // Make a malformed local state visible, but do not block Ciel's
            // startup or overwrite it. A later check can still create a new
            // workday record safely.
            readState();
            initialized = true;
            System.out.println("[Ciel Closeout] Ready; prepare=" + PREPARE_TIME + ", cutoff=" + CUTOFF + " " + ZONE);
        } catch (Exception e) {
            System.err.println("[Ciel Closeout] Initialization deferred: " + e.getClass().getSimpleName());
        } finally {
            LOCK.unlock();
        }
    }

    /** Called from Ciel's existing main loop; it never speaks or calls a model. */
    public static void check() {
        try {
            ensureInitialized();
            LOCK.lock();
            try {
                refreshReceiverAcknowledgements();
                ZonedDateTime now = ZonedDateTime.now(ZONE);
                if (now.toLocalTime().isBefore(PREPARE_TIME)) return;
                LocalDate workday = now.toLocalDate().minusDays(1);
                JsonObject state = readState();
                JsonArray records = records(state);
                String device = deviceId();
                String name = reportName(device, workday);
                JsonObject existing = findRecord(records, device, workday);
                if (existing != null && "completed".equals(text(existing, "generation", ""))) {
                    // The report is the queue durable boundary. If a local
                    // cleanup removed it while state survived, recreate the
                    // same bytes/key rather than silently treating delivery
                    // as complete.
                    if (!Files.isRegularFile(REPORT_DIR.resolve(name))) {
                        existing.addProperty("generation", "recovered");
                        existing.addProperty("queue", "queued");
                        existing.addProperty("send", "pending");
                        existing.addProperty("receiver_ack", "pending");
                        writeReport(existing);
                        persistState(state);
                        System.out.println("[Ciel Closeout] Recreated missing queued report " + name + ".");
                    }
                    return;
                }
                if (existing == null && Files.isRegularFile(REPORT_DIR.resolve(name))) {
                    // A report can survive a state-file replacement. Rebuild a
                    // queued record from its bytes instead of duplicating it.
                    existing = record(device, workday, name,
                            sha256(REPORT_DIR.resolve(name)),
                            false, now, "recovered");
                    records.add(existing);
                }
                if (existing != null && "completed".equals(text(existing, "generation", ""))) {
                    persistState(state);
                    return;
                }
                boolean late = now.toLocalTime().isAfter(CUTOFF);
                JsonObject created = createRecord(device, workday, name, now, late);
                replaceRecord(records, existing, created);
                writeReport(created);
                persistState(state);
                System.out.println("[Ciel Closeout] Generated " + name + " (" + (late ? "late" : "on-time") + "); queued for approved report sync.");
            } finally {
                LOCK.unlock();
            }
        } catch (Exception e) {
            // A background bookkeeping feature must never interrupt speech,
            // media control, or the main Ciel loop.
            System.err.println("[Ciel Closeout] Check failed: " + e.getClass().getSimpleName());
        }
    }

    /** Exposed for deterministic no-network regression tests. */
    public static LocalDate workdayFor(ZonedDateTime now) {
        Objects.requireNonNull(now, "now");
        return now.withZoneSameInstant(ZONE).toLocalDate().minusDays(1);
    }

    /** Exposed for deterministic boundary tests. */
    public static boolean isDue(ZonedDateTime now) {
        return !now.withZoneSameInstant(ZONE).toLocalTime().isBefore(PREPARE_TIME);
    }

    /** Generate one isolated closeout in a supplied root without live state. */
    public static Path generateForTest(Path root, String device, ZonedDateTime now) throws IOException {
        Objects.requireNonNull(root, "root");
        ZonedDateTime local = now.withZoneSameInstant(ZONE);
        if (!isDue(local)) return null;
        LocalDate workday = workdayFor(local);
        String safeDevice = safeDevice(device);
        Path reportDir = root.resolve("Ciel/finance");
        Files.createDirectories(reportDir);
        Path report = reportDir.resolve(reportName(safeDevice, workday));
        if (Files.isRegularFile(report)) return report;
        JsonObject row = createRecord(safeDevice, workday, report.getFileName().toString(), local,
                local.toLocalTime().isAfter(CUTOFF));
        row.addProperty("status", "queued");
        row.addProperty("delivery_policy", "approved-memory-sync-only");
        row.addProperty("sender_ready_by_deadline", !row.get("late").getAsBoolean());
        writeAtomically(report, JSON.create().toJson(row));
        return report;
    }

    private static JsonObject createRecord(String device, LocalDate workday, String name,
                                           ZonedDateTime now, boolean late) {
        String generated = now.toInstant().toString();
        JsonObject row = record(device, workday, name, "", late, now, "generated");
        row.addProperty("generation", "completed");
        row.addProperty("queue", "queued");
        row.addProperty("send", "pending");
        row.addProperty("receiver_ack", "pending");
        row.addProperty("deadline_at", workday.plusDays(1).atTime(CUTOFF).atZone(ZONE).toInstant().toString());
        row.addProperty("generated_at", generated);
        row.addProperty("queued_at", generated);
        row.addProperty("silent", true);
        return row;
    }

    private static JsonObject record(String device, LocalDate workday, String name,
                                     String hash, boolean late, ZonedDateTime now, String source) {
        JsonObject row = new JsonObject();
        row.addProperty("schema_version", 1);
        row.addProperty("device_id", device);
        row.addProperty("workday", workday.format(DATE));
        row.addProperty("report_name", name);
        row.addProperty("late", late);
        row.addProperty("source", source);
        row.addProperty("created_at", now.toInstant().toString());
        row.addProperty("sha256", hash == null ? "" : hash);
        return row;
    }

    private static void writeReport(JsonObject row) throws IOException {
        Path target = REPORT_DIR.resolve(text(row, "report_name", ""));
        JsonObject report = row.deepCopy();
        report.remove("source");
        report.addProperty("status", "queued");
        report.addProperty("delivery_policy", "approved-memory-sync-only");
        report.addProperty("sender_ready_by_deadline", !row.get("late").getAsBoolean());
        report.addProperty("generated_at", text(row, "generated_at", InstantFallback.now()));
        String json = JSON.create().toJson(report);
        writeAtomically(target, json);
        row.addProperty("sha256", sha256(target));
    }

    private static final class InstantFallback {
        static String now() { return java.time.Instant.now().toString(); }
    }

    private static void refreshReceiverAcknowledgements() {
        if (!Files.isRegularFile(RECEIPTS)) return;
        try {
            JsonElement root = JsonParser.parseString(Files.readString(RECEIPTS, StandardCharsets.UTF_8));
            if (!root.isJsonObject()) return;
            JsonArray receipts = root.getAsJsonObject().getAsJsonArray("receipts");
            if (receipts == null) return;
            JsonObject state = readState();
            boolean changed = false;
            for (JsonObject row : objects(records(state))) {
                String name = text(row, "report_name", "");
                String hash = text(row, "sha256", "");
                for (JsonElement element : receipts) {
                    if (!element.isJsonObject()) continue;
                    JsonObject receipt = element.getAsJsonObject();
                    if (!name.equals(text(receipt, "name", "")) || !hash.equals(text(receipt, "sha256", ""))) continue;
                    if ("receiver_ack".equals(text(receipt, "stage", ""))) {
                        row.addProperty("send", "sent");
                        row.addProperty("receiver_ack", "acknowledged");
                        row.addProperty("acknowledged_at", text(receipt, "at", InstantFallback.now()));
                        if (receipt.has("on_time") && receipt.get("on_time").isJsonPrimitive()) {
                            row.addProperty("receiver_on_time", receipt.get("on_time").getAsBoolean());
                        }
                        changed = true;
                    }
                }
            }
            if (changed) persistState(state);
        } catch (Exception ignored) {
            // Receipt files are advisory; the queued report remains durable.
        }
    }

    private static JsonObject readState() {
        try {
            if (!Files.isRegularFile(STATE)) return newState();
            JsonElement parsed = JsonParser.parseString(Files.readString(STATE, StandardCharsets.UTF_8));
            return parsed.isJsonObject() ? parsed.getAsJsonObject() : newState();
        } catch (Exception e) {
            return newState();
        }
    }

    private static JsonObject newState() {
        JsonObject state = new JsonObject();
        state.addProperty("schema_version", 1);
        state.addProperty("device_id", deviceId());
        state.add("records", new JsonArray());
        return state;
    }

    private static JsonArray records(JsonObject state) {
        if (!state.has("records") || !state.get("records").isJsonArray()) state.add("records", new JsonArray());
        return state.getAsJsonArray("records");
    }

    private static List<JsonObject> objects(JsonArray values) {
        List<JsonObject> result = new ArrayList<>();
        for (JsonElement value : values) if (value.isJsonObject()) result.add(value.getAsJsonObject());
        return result;
    }

    private static JsonObject findRecord(JsonArray values, String device, LocalDate workday) {
        String date = workday.format(DATE);
        for (JsonObject row : objects(values)) {
            if (device.equals(text(row, "device_id", "")) && date.equals(text(row, "workday", ""))) return row;
        }
        return null;
    }

    private static void replaceRecord(JsonArray values, JsonObject old, JsonObject replacement) {
        if (old == null) { values.add(replacement); return; }
        for (int i = 0; i < values.size(); i++) if (values.get(i) == old) { values.set(i, replacement); return; }
        values.add(replacement);
    }

    private static void persistState(JsonObject state) throws IOException {
        state.addProperty("updated_at", java.time.Instant.now().toString());
        JsonArray rows = records(state);
        while (rows.size() > 32) rows.remove(0);
        writeAtomically(STATE, JSON.create().toJson(state));
    }

    private static void writeAtomically(Path target, String content) throws IOException {
        Files.createDirectories(target.getParent());
        Path temporary = target.resolveSibling(target.getFileName() + ".tmp");
        Files.writeString(temporary, content, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        try { Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
        catch (AtomicMoveNotSupportedException e) { Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING); }
    }

    private static String reportName(String device, LocalDate workday) {
        return "Ciel_Device_Closeout_" + safeDevice(device) + "_" + workday.format(DATE) + ".json";
    }

    private static String deviceId() { return safeDevice(System.getenv().getOrDefault("COMPUTERNAME", "unknown")); }

    private static String safeDevice(String value) {
        String safe = value == null ? "unknown" : value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]", "-");
        return safe.isBlank() ? "unknown" : safe.substring(0, Math.min(64, safe.length()));
    }

    private static String text(JsonObject row, String key, String fallback) {
        try { return row.has(key) ? row.get(key).getAsString() : fallback; }
        catch (Exception e) { return fallback; }
    }

    private static String sha256(Path path) throws IOException {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path));
            return HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException e) { throw new IOException(e); }
    }

    private static void ensureInitialized() { if (!initialized) initialize(); }
}
