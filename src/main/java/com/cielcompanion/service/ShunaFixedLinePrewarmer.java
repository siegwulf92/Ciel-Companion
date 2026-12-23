package com.cielcompanion.service;

import com.cielcompanion.service.LineManager.DialogueLine;
import com.cielcompanion.memory.stwm.ShortTermMemoryService;
import com.cielcompanion.util.SpeechText;
import com.cielcompanion.util.ProjectPaths;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Disabled-by-default, low-priority cache prewarmer for fixed startup lines.
 * It generates at most one missing line per tick and never plays audio.
 */
public final class ShunaFixedLinePrewarmer {
    static final String ENABLE_PROPERTY = "ciel.shunaFixedLinePrewarm";
    private static final String STORE_PROPERTY = "ciel.fixedLineCacheStore";
    private static final String VOICE_ID = "shuna-qwen-phonokana";
    private static final String PROVIDER = "qwen-local";
    private static final String TEXT_MODE = "phonokana";
    private static final String FORMAT = "PCM16 mono 24000 Hz";
    private static final long MAX_WAV_BYTES = 16 * 1024 * 1024L;
    private static final long MAX_MANIFEST_BYTES = 128 * 1024L;
    private static final Object LOCK = new Object();
    private static final AtomicLong NEXT_ATTEMPT_NANOS = new AtomicLong();
    private static final AtomicInteger FAILURE_STREAK = new AtomicInteger();
    private static ScheduledExecutorService executor;

    interface Generator { byte[] generate(String text); }

    record RunResult(String state, String lineId, int generated, int retained) { }
    record MaintenanceBatchResult(int generated, int initiallyMissing, int remainingMissing, String state) { }

    private ShunaFixedLinePrewarmer() { }

    public static void start() {
        if (!Boolean.parseBoolean(System.getProperty(ENABLE_PROPERTY, "false"))) return;
        // The daily ledger owner is the sole production orchestrator when enabled.
        if (Settings.isFixedLineMaintenanceEnabled()) return;
        synchronized (LOCK) {
            if (executor != null && !executor.isShutdown()) return;
            executor = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "Ciel-Shuna-Fixed-Line-Prewarm");
                t.setDaemon(true);
                t.setPriority(Thread.MIN_PRIORITY);
                return t;
            });
            executor.scheduleWithFixedDelay(ShunaFixedLinePrewarmer::runSafely, 20, 30, TimeUnit.SECONDS);
        }
    }

    public static void stop() {
        synchronized (LOCK) {
            if (executor != null) executor.shutdownNow();
            executor = null;
        }
    }

    static RunResult runOnceForTests(Path storeRoot, List<DialogueLine> lines,
                                     Generator generator, BooleanSupplier safeToRun) {
        return runOnce(storeRoot, lines, generator, safeToRun);
    }

    static MaintenanceBatchResult runBatchForMaintenance(Path storeRoot, List<DialogueLine> lines,
                                                         Generator generator, BooleanSupplier safeToRun,
                                                         int limit) {
        if (limit < 1) return new MaintenanceBatchResult(0, 0, 0, "invalid-limit");
        try {
            List<JsonObject> before = loadEntries(storeRoot);
            List<DialogueLine> prepared = prepareLines(lines);
            int initiallyMissing = countMissing(before, prepared, storeRoot);
            int generated = 0;
            String state = initiallyMissing == 0 ? "noop" : "pending";
            for (int i = 0; i < limit && generated < initiallyMissing; i++) {
                RunResult result = runOnce(storeRoot, lines, generator, safeToRun);
                if (!"generated".equals(result.state())) {
                    state = result.state();
                    break;
                }
                generated++;
            }
            int remaining = countMissing(loadEntries(storeRoot), prepareLines(lines), storeRoot);
            return new MaintenanceBatchResult(generated, initiallyMissing, remaining, state);
        } catch (Exception failure) {
            return new MaintenanceBatchResult(0, 0, 0, "failed-" + failure.getClass().getSimpleName());
        }
    }

    private static int countMissing(List<JsonObject> entries, List<DialogueLine> lines, Path storeRoot) {
        int missing = 0;
        for (DialogueLine line : lines) {
            JsonObject existing = find(entries, line.key(), line.text());
            if (existing == null || !validEntry(existing, line, storeRoot)) missing++;
        }
        return missing;
    }

    private static void runSafely() {
        try {
            long now = System.nanoTime();
            if (now < NEXT_ATTEMPT_NANOS.get()) return;
            Path store = configuredStore();
            if (store == null) return;
            RunResult result = runOnce(store, fixedLines(), KoboldLocalTtsService::generateWavForPrewarm, () -> {
                if (SpeechService.isActivelySpeaking()) return false;
                ApcUpsService.Snapshot power = ApcUpsService.readSnapshot();
                // Unknown power is not permission to spend a background render.
                if (!power.utilityKnown() || power.onBattery()) return false;
                SystemMonitor.SystemMetrics metrics = SystemMonitor.getSystemMetrics();
                return !metrics.isPlayingMedia() && !metrics.isStreaming() && !metrics.isInFullScreen()
                        && !ShortTermMemoryService.getMemory().isInGamingSession()
                        && !"Media".equalsIgnoreCase(HabitTrackerService.getCurrentCategory())
                        && !"Gaming".equalsIgnoreCase(HabitTrackerService.getCurrentCategory());
            });
            if ("failed".equals(result.state()) || "generation-failed".equals(result.state())
                    || "deferred-identity".equals(result.state())) {
                int streak = FAILURE_STREAK.incrementAndGet();
                long delaySeconds = backoffSeconds(streak);
                NEXT_ATTEMPT_NANOS.set(System.nanoTime() + TimeUnit.SECONDS.toNanos(delaySeconds));
            } else if ("generated".equals(result.state()) || "noop".equals(result.state())) {
                FAILURE_STREAK.set(0);
                NEXT_ATTEMPT_NANOS.set(0);
            }
        } catch (Exception failure) {
            int streak = FAILURE_STREAK.incrementAndGet();
            NEXT_ATTEMPT_NANOS.set(System.nanoTime() + TimeUnit.SECONDS.toNanos(backoffSeconds(streak)));
            System.err.println("[Shuna Prewarm] deferred reason=" + failure.getClass().getSimpleName());
        }
    }

    static long backoffSeconds(int failureStreak) {
        int bounded = Math.max(0, Math.min(failureStreak - 1, 5));
        return Math.min(600L, 30L << bounded);
    }

    private static Path configuredStore() {
        String value = System.getProperty(STORE_PROPERTY, "").trim();
        if (value.isBlank()) return null;
        try {
            Path root = ProjectPaths.root().toRealPath();
            Path store = Path.of(value).toAbsolutePath().normalize();
            return store.startsWith(root) && !store.equals(root) ? store : null;
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private static List<DialogueLine> fixedLines() {
        List<DialogueLine> lines = new ArrayList<>();
        add(lines, "boot_greeting", LineManager.getBootGreetingLines());
        add(lines, "login_greeting", LineManager.getLoginGreetingLines());
        add(lines, "warm_login_greeting", LineManager.getWarmLoginGreetingLines());
        lines.add(new DialogueLine("warm_login_fallback", "Welcome back, Master."));
        return lines;
    }

    private static void add(List<DialogueLine> target, String prefix, List<DialogueLine> source) {
        if (source == null) return;
        source.stream().filter(line -> line != null && line.key() != null && line.key().startsWith(prefix + "."))
                .forEach(target::add);
    }

    private static RunResult runOnce(Path storeRoot, List<DialogueLine> lines,
                                     Generator generator, BooleanSupplier safeToRun) {
        if (storeRoot == null || lines == null || generator == null || safeToRun == null) {
            return new RunResult("invalid", "", 0, 0);
        }
        if (!safeToRun.getAsBoolean()) return new RunResult("deferred", "", 0, 0);
        try {
            if (configuredIdentity(Settings.getLocalTtsKoboldModelSha256(), "ciel.fixedLineCache.modelSha256").isBlank()
                    || configuredIdentity(Settings.getLocalTtsReferenceSha256(), "ciel.fixedLineCache.referenceSha256").isBlank()) {
                return new RunResult("deferred-identity", "", 0, 0);
            }
            Files.createDirectories(storeRoot);
            List<JsonObject> entries = loadEntries(storeRoot);
            List<DialogueLine> preparedLines = prepareLines(lines);
            if (migrateLegacy(entries, lines, storeRoot)) writeIndex(storeRoot, entries);
            for (DialogueLine line : preparedLines) {
                if (line == null || line.key() == null || line.text() == null || line.text().isBlank()) continue;
                JsonObject existing = find(entries, line.key(), line.text());
                if (existing != null && validEntry(existing, line, storeRoot)) continue;
                String localText = SpeechService.prepareQwenLocalText(line.text(), line.key(), configuredLanguage());
                byte[] audio = localText.isBlank() ? null : generator.generate(localText);
                if (audio == null || !validWav(audio)) return new RunResult("generation-failed", line.key(), 0, entries.size());
                JsonObject generated = metadata(line, audio);
                writeVersion(storeRoot, generated, audio);
                entries.removeIf(entry -> line.key().equals(string(entry, "line_id")));
                entries.add(generated);
                writeIndex(storeRoot, entries);
                return new RunResult("generated", line.key(), 1, entries.size());
            }
            return new RunResult("noop", "", 0, entries.size());
        } catch (Exception failure) {
            return new RunResult("failed", "", 0, 0);
        }
    }

    private static List<DialogueLine> prepareLines(List<DialogueLine> lines) {
        String language = configuredLanguage();
        List<DialogueLine> prepared = new ArrayList<>();
        for (DialogueLine line : lines) {
            if (line == null || line.key() == null || line.text() == null || line.text().isBlank()) continue;
            String text = productionSpeechText(line.text());
            prepared.add(new DialogueLine(SpeechText.cacheKey(line.key(), text, language), text));
        }
        return prepared;
    }

    static DialogueLine prepareForCacheForTests(DialogueLine line) {
        return prepareLines(List.of(line)).get(0);
    }

    private static String productionSpeechText(String text) {
        return text.replaceAll("\\[([a-zA-Z]+)\\]", "").replaceAll("\\*.*?\\*", "").trim();
    }

    private static String configuredLanguage() {
        String language = Settings.getLocalTtsLanguageCode();
        return language == null || language.isBlank() ? "ja-JP" : language.trim();
    }

    private static boolean migrateLegacy(List<JsonObject> entries, List<DialogueLine> rawLines, Path storeRoot) {
        boolean changed = false;
        for (DialogueLine raw : rawLines) {
            if (raw == null || raw.key() == null || raw.text() == null || raw.text().isBlank()) continue;
            DialogueLine prepared = prepareLines(List.of(raw)).get(0);
            JsonObject old = find(entries, raw.key(), raw.text());
            if (old == null || prepared.key().equals(string(old, "line_id"))
                    || !legacyAudioIsValid(old, raw, storeRoot)) continue;
            JsonObject migrated = old.deepCopy();
            migrated.addProperty("line_id", prepared.key());
            migrated.addProperty("text", prepared.text());
            migrated.addProperty("language", configuredLanguage());
            migrated.addProperty("provider", PROVIDER);
            entries.remove(old);
            entries.add(migrated);
            changed = true;
        }
        return changed;
    }

    private static boolean legacyAudioIsValid(JsonObject entry, DialogueLine raw, Path storeRoot) {
        String expectedModel = configuredIdentity(Settings.getLocalTtsKoboldModelSha256(), "ciel.fixedLineCache.modelSha256");
        String expectedReference = configuredIdentity(Settings.getLocalTtsReferenceSha256(), "ciel.fixedLineCache.referenceSha256");
        if (!(raw.key().equals(string(entry, "line_id")) && raw.text().equals(string(entry, "text"))
                && VOICE_ID.equals(string(entry, "voice_id")) && TEXT_MODE.equals(string(entry, "text_mode"))
                && (string(entry, "provider").isBlank() || PROVIDER.equals(string(entry, "provider")))
                && expectedModel.equalsIgnoreCase(string(entry, "model_sha256"))
                && expectedReference.equalsIgnoreCase(string(entry, "reference_sha256")))) return false;
        try {
            Path wav = containedPath(ProjectPaths.root(), Path.of(string(entry, "wav")));
            byte[] bytes = wav == null ? null : readBounded(wav, MAX_WAV_BYTES);
            return bytes != null && validWav(bytes)
                    && sha256(bytes).equalsIgnoreCase(string(entry, "wav_sha256"));
        } catch (Exception ignored) { return false; }
    }

    private static List<JsonObject> loadEntries(Path storeRoot) throws IOException {
        Path current = storeRoot.resolve("current.json");
        if (!Files.isRegularFile(current)) return new ArrayList<>();
        JsonObject document = JsonParser.parseString(Files.readString(current)).getAsJsonObject();
        List<JsonObject> result = new ArrayList<>();
        if (document.has("entries") && document.get("entries").isJsonArray()) {
            for (var item : document.getAsJsonArray("entries")) if (item.isJsonObject()) result.add(item.getAsJsonObject());
        } else if (document.has("line_id")) {
            result.add(document);
        }
        return result;
    }

    private static JsonObject find(List<JsonObject> entries, String key, String text) {
        return entries.stream().filter(entry -> key.equals(string(entry, "line_id"))
                && text.equals(string(entry, "text"))).findFirst().orElse(null);
    }

    private static boolean validEntry(JsonObject entry, DialogueLine line, Path storeRoot) {
        String expectedModel = configuredIdentity(Settings.getLocalTtsKoboldModelSha256(), "ciel.fixedLineCache.modelSha256");
        String expectedReference = configuredIdentity(Settings.getLocalTtsReferenceSha256(), "ciel.fixedLineCache.referenceSha256");
        if (!(VOICE_ID.equals(string(entry, "voice_id")) && TEXT_MODE.equals(string(entry, "text_mode"))
                && PROVIDER.equals(string(entry, "provider"))
                && line.key().equals(string(entry, "line_id")) && line.text().equals(string(entry, "text"))
                && entry.has("wav_sha256") && string(entry, "wav_sha256").matches("(?i)[0-9a-f]{64}")
                && expectedModel.equalsIgnoreCase(string(entry, "model_sha256"))
                && expectedReference.equalsIgnoreCase(string(entry, "reference_sha256")))) return false;
        try {
            Path wav = containedPath(ProjectPaths.root(), Path.of(string(entry, "wav")));
            if (wav == null) return false;
            byte[] bytes = readBounded(wav, MAX_WAV_BYTES);
            if (bytes == null) return false;
            return validWav(bytes) && sha256(bytes).equalsIgnoreCase(string(entry, "wav_sha256"));
        } catch (Exception ignored) { return false; }
    }

    private static Path containedPath(Path root, Path requested) throws IOException {
        Path realRoot = root.toRealPath();
        Path candidate = requested.isAbsolute() ? requested.normalize() : realRoot.resolve(requested).normalize();
        if (!candidate.startsWith(realRoot) || !Files.isRegularFile(candidate)) return null;
        Path real = candidate.toRealPath();
        return real.startsWith(realRoot) ? real : null;
    }

    private static JsonObject metadata(DialogueLine line, byte[] audio) throws Exception {
        JsonObject entry = new JsonObject();
        String digest = sha256(audio);
        entry.addProperty("line_id", line.key());
        entry.addProperty("text", line.text());
        entry.addProperty("text_mode", TEXT_MODE);
        entry.addProperty("voice_id", VOICE_ID);
        entry.addProperty("provider", PROVIDER);
        entry.addProperty("model_sha256", configuredIdentity(Settings.getLocalTtsKoboldModelSha256(), "ciel.fixedLineCache.modelSha256"));
        entry.addProperty("reference_sha256", configuredIdentity(Settings.getLocalTtsReferenceSha256(), "ciel.fixedLineCache.referenceSha256"));
        entry.addProperty("wav_sha256", digest);
        entry.addProperty("format", FORMAT);
        entry.addProperty("language", configuredLanguage());
        entry.addProperty("reuse_before_inference", true);
        entry.addProperty("cache_version", line.key().replaceAll("[^A-Za-z0-9._-]", "_") + "-" + digest.substring(0, 16));
        return entry;
    }

    private static String configuredIdentity(String settingsValue, String property) {
        return settingsValue == null || settingsValue.isBlank()
                ? System.getProperty(property, "").trim() : settingsValue.trim();
    }

    private static void writeVersion(Path storeRoot, JsonObject entry, byte[] audio) throws IOException {
        Path versions = storeRoot.resolve("versions");
        Files.createDirectories(versions);
        Path version = versions.resolve(string(entry, "cache_version"));
        Path staging = Files.createTempDirectory(versions, ".prewarm-");
        try {
            Files.write(staging.resolve("audio.wav"), audio);
            JsonObject stored = entry.deepCopy();
            stored.addProperty("wav", ProjectPaths.root().toAbsolutePath().normalize()
                    .relativize(version.resolve("audio.wav").toAbsolutePath().normalize()).toString().replace('\\', '/'));
            Files.writeString(staging.resolve("manifest.json"), stored.toString(), StandardCharsets.UTF_8);
            if (!Files.exists(version)) {
                moveAtomic(staging, version);
            } else if (validVersion(version, stored)) {
                deleteTree(staging);
            } else {
                // Never silently keep a corrupt same-version directory. Move
                // it aside for audit/rollback, then atomically promote the
                // freshly validated bytes.
                Path quarantine = Files.createTempDirectory(versions, ".corrupt-" + version.getFileName() + "-");
                deleteTree(quarantine);
                moveAtomic(version, quarantine);
                try {
                    moveAtomic(staging, version);
                } catch (Exception promotionFailure) {
                    // Restore the prior directory if promotion itself fails;
                    // current.json must never point at a missing version.
                    try { moveAtomic(quarantine, version); }
                    catch (Exception restoreFailure) { promotionFailure.addSuppressed(restoreFailure); }
                    throw promotionFailure;
                }
            }
        } catch (Exception failure) {
            deleteTree(staging);
            throw failure instanceof IOException ? (IOException) failure : new IOException(failure);
        }
    }

    private static boolean validVersion(Path version, JsonObject expected) {
        try {
            Path versions = version.getParent().toRealPath();
            Path realVersion = version.toRealPath();
            if (!realVersion.startsWith(versions) || !Files.isDirectory(realVersion)) return false;
            Path audio = realVersion.resolve("audio.wav");
            Path manifest = realVersion.resolve("manifest.json");
            if (!Files.isRegularFile(audio) || !Files.isRegularFile(manifest)) return false;
            Path realAudio = audio.toRealPath();
            Path realManifest = manifest.toRealPath();
            if (!realAudio.startsWith(realVersion) || !realManifest.startsWith(realVersion)) return false;
            byte[] bytes = readBounded(realAudio, MAX_WAV_BYTES);
            byte[] manifestBytes = readBounded(realManifest, MAX_MANIFEST_BYTES);
            if (bytes == null || manifestBytes == null) return false;
            if (!validWav(bytes) || !sha256(bytes).equalsIgnoreCase(string(expected, "wav_sha256"))) return false;
            JsonObject actual = JsonParser.parseString(new String(manifestBytes, StandardCharsets.UTF_8)).getAsJsonObject();
            for (String key : List.of("cache_version", "line_id", "text", "voice_id", "provider",
                    "text_mode", "model_sha256", "reference_sha256", "wav_sha256", "format", "language")) {
                if (!string(expected, key).equals(string(actual, key))) return false;
            }
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static byte[] readBounded(Path path, long maxBytes) throws IOException {
        if (path == null || !Files.isRegularFile(path) || Files.size(path) > maxBytes) return null;
        try (InputStream input = Files.newInputStream(path)) {
            byte[] buffer = new byte[8192];
            java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read == 0) continue;
                if ((long) output.size() + read > maxBytes) return null;
                output.write(buffer, 0, read);
            }
            return output.toByteArray();
        }
    }

    private static void writeIndex(Path storeRoot, List<JsonObject> entries) throws IOException {
        JsonObject document = new JsonObject();
        document.addProperty("schema", 2);
        JsonArray array = new JsonArray();
        for (JsonObject entry : entries) {
            JsonObject stored = entry.deepCopy();
            String cacheVersion = string(entry, "cache_version");
            String existingWav = string(entry, "wav");
            if (!cacheVersion.isBlank()) {
                Path version = storeRoot.resolve("versions").resolve(cacheVersion);
                stored.addProperty("wav", ProjectPaths.root().toAbsolutePath().normalize()
                        .relativize(version.resolve("audio.wav").toAbsolutePath().normalize()).toString().replace('\\', '/'));
            } else if (!existingWav.isBlank()) {
                // Preserve a valid legacy single-entry path during the first multi-entry rewrite.
                stored.addProperty("wav", existingWav);
            }
            array.add(stored);
        }
        document.add("entries", array);
        Path temp = storeRoot.resolve(".current-" + System.nanoTime() + ".tmp");
        Files.writeString(temp, document.toString(), StandardCharsets.UTF_8);
        moveAtomic(temp, storeRoot.resolve("current.json"));
    }

    private static boolean validWav(byte[] bytes) {
        if (bytes == null || bytes.length < 64 || bytes.length > MAX_WAV_BYTES) return false;
        try {
            Path temp = Files.createTempFile("ciel-prewarm-format-", ".wav");
            try {
                Files.write(temp, bytes);
                AudioFileFormat metadata = AudioSystem.getAudioFileFormat(temp.toFile());
                AudioFormat format = metadata.getFormat();
                return format.getChannels() == 1 && format.getSampleSizeInBits() == 16
                        && Math.round(format.getSampleRate()) == 24000
                        && format.getEncoding().toString().contains("PCM_SIGNED");
            } finally { Files.deleteIfExists(temp); }
        } catch (Exception ignored) { return false; }
    }

    private static String string(JsonObject object, String key) {
        return object.has(key) && !object.get(key).isJsonNull() ? object.get(key).getAsString() : "";
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void moveAtomic(Path from, Path to) throws IOException {
        try { Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
        catch (java.nio.file.AtomicMoveNotSupportedException e) { Files.move(from, to, StandardCopyOption.REPLACE_EXISTING); }
    }

    private static void deleteTree(Path path) throws IOException {
        if (!Files.exists(path)) return;
        try (var walk = Files.walk(path)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException e) { throw new RuntimeException(e); }
            });
        }
    }
}
