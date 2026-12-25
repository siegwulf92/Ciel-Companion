package com.cielcompanion.service;

import com.cielcompanion.util.ProjectPaths;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/** Offline, owner-controlled store for verified fixed-line cache entries. */
final class FixedLineSpeechCacheStore {
    private static final long MAX_MANIFEST_BYTES = 128 * 1024L;
    private static final int MAX_VERSION_MANIFESTS = 1024;
    private static final long MAX_WAV_BYTES = 16 * 1024 * 1024L;
    private static final String EXPECTED_VOICE = "shuna-qwen-phonokana";
    private static final String EXPECTED_PROVIDER = "qwen-local";
    private static final String EXPECTED_MODE = "phonokana";
    private static final String EXPECTED_FORMAT = "PCM16 mono 24000 Hz";

    private record Staged(JsonObject entry, Path staging, Path target) { }
    @FunctionalInterface private interface IOAction<T> { T run() throws IOException; }

    private FixedLineSpeechCacheStore() { }

    static Path currentManifest(Path storeRoot) { return storeRoot.resolve("current.json"); }

    /** Reads the complete validated store, including entries whose bounded hot index is full. */
    static List<JsonObject> readAllValidatedEntries(Path storeRoot) throws IOException {
        Path root = ProjectPaths.root().toRealPath();
        Path store = checkedStore(root, storeRoot);
        return loadValidatedEntries(root, store);
    }

    /** Maintenance view: invalid versioned audio is treated as missing so the
     * prewarmer can perform its bounded, same-key repair path. Invalid legacy
     * or identity metadata still fails closed. */
    static List<JsonObject> readEntriesForMaintenance(Path storeRoot) throws IOException {
        Path root = ProjectPaths.root().toRealPath();
        Path store = checkedStore(root, storeRoot);
        return loadMaintenanceEntries(root, store);
    }

    /** Ingests either one manifest or a schema-2 current.json atomically. */
    static String ingest(Path sourceManifest, Path storeRoot) throws IOException {
        Path root = ProjectPaths.root().toRealPath();
        Path store = checkedStore(root, storeRoot);
        Path source = sourceManifest.toRealPath();
        if (!source.startsWith(root) || !Files.isRegularFile(source)
                || Files.size(source) > MAX_MANIFEST_BYTES) throw new IOException("source manifest outside project");
        List<JsonObject> members = members(parse(source));
        if (members.isEmpty()) throw new IOException("manifest has no entries");
        List<Staged> staged = new ArrayList<>();
        try {
            for (JsonObject member : members) staged.add(stageFromSource(root, store, member));
            return commitStaged(store, staged);
        } finally {
            for (Staged value : staged) deleteTree(value.staging());
        }
    }

    /** Used by the prewarmer after synthesis has completed outside the fence. */
    static void commitGeneratedEntry(Path storeRoot, JsonObject entry, byte[] audio) throws IOException {
        validateMetadata(entry);
        if (audio == null || audio.length <= 0 || audio.length > MAX_WAV_BYTES
                || !sha256(audio).equalsIgnoreCase(string(entry, "wav_sha256"))
                || !validFormat(audio, string(entry, "format"))) {
            throw new IOException("generated WAV identity or format mismatch");
        }
        Path root = ProjectPaths.root().toRealPath();
        Path store = checkedStore(root, storeRoot);
        String version = safeVersion(entry, string(entry, "wav_sha256"));
        Path versions = checkedVersions(root, store);
        Path staging = Files.createTempDirectory(versions, ".prewarm-");
        Path target = versions.resolve(version).normalize();
        try {
            Files.write(staging.resolve("audio.wav"), audio);
            JsonObject stored = entry.deepCopy();
            stored.addProperty("wav", root.relativize(target.resolve("audio.wav")).toString().replace('\\', '/'));
            stored.addProperty("cache_version", version);
            Files.writeString(staging.resolve("manifest.json"), stored.toString(), StandardCharsets.UTF_8);
            commitStaged(store, List.of(new Staged(stored, staging, target)), true);
        } finally { deleteTree(staging); }
    }

    /** Merges prewarmer migration entries under the same store-scoped fence. */
    static void mergeEntries(Path storeRoot, List<JsonObject> proposed) throws IOException {
        Path store = checkedStore(ProjectPaths.root().toRealPath(), storeRoot);
        withFence(store, () -> {
            Path root = ProjectPaths.root().toRealPath();
            List<JsonObject> current = loadValidatedEntries(root, store);
            List<JsonObject> merged = new ArrayList<>(current);
            for (JsonObject entry : proposed) mergeOne(root, store, merged, entry);
            writeIndexLocked(store, merged);
            return null;
        });
    }

    /** Rewrites the already-merged entry set under the same fence (used for legacy-key migration). */
    static void replaceEntries(Path storeRoot, List<JsonObject> proposed) throws IOException {
        Path store = checkedStore(ProjectPaths.root().toRealPath(), storeRoot);
        withFence(store, () -> {
            Path root = ProjectPaths.root().toRealPath();
            List<JsonObject> replacement = loadValidatedEntries(root, store);
            for (JsonObject entry : proposed) {
                validateStored(root, store, entry);
                JsonObject sameKey = find(replacement, string(entry, "line_id"));
                if (sameKey != null) {
                    if (!sameIdentity(sameKey, entry)) throw new IOException("stale migration collision");
                    replacement.set(replacement.indexOf(sameKey), entry.deepCopy());
                } else {
                    replacement.removeIf(existing -> sameMigrationSource(existing, entry));
                    replacement.add(entry.deepCopy());
                }
            }
            // A legacy current.json entry can coexist with its already-versioned
            // modern key during migration. Keep the migrated/versioned identity
            // and discard only the exact unversioned duplicate.
            replacement.removeIf(legacy -> string(legacy, "cache_version").isBlank()
                    && !string(legacy, "line_id").contains(".speechtext3.")
                    && replacement.stream().anyMatch(other -> other != legacy
                    && sameContent(legacy, other)
                    && string(legacy, "wav_sha256").equalsIgnoreCase(string(other, "wav_sha256"))));
            writeIndexLocked(store, replacement);
            return null;
        });
    }

    static void rollback(Path storeRoot, String version) throws IOException {
        Path store = checkedStore(ProjectPaths.root().toRealPath(), storeRoot);
        withFence(store, () -> {
            Path root = ProjectPaths.root().toRealPath();
            Path base = store;
            if (version == null || version.equals(".") || version.equals("..")
                    || !version.matches("[A-Za-z0-9._-]{1,96}")) throw new IOException("unknown cache version");
            Path versions = base.resolve("versions").toRealPath();
            Path target = versions.resolve(version).normalize();
            Path manifest = target.resolve("manifest.json");
            if (!target.getParent().equals(versions) || !target.toRealPath().getParent().equals(versions)
                    || !Files.isRegularFile(manifest) || Files.size(manifest) > MAX_MANIFEST_BYTES) {
                throw new IOException("unknown cache version");
            }
            JsonObject selected = parse(manifest);
            validateStored(root, store, selected);
            List<JsonObject> entries = loadValidatedEntries(root, store);
            String key = string(selected, "line_id");
            entries.removeIf(value -> key.equals(string(value, "line_id")));
            entries.add(selected);
            writeIndexLocked(store, entries);
            return null;
        });
    }

    private static Staged stageFromSource(Path root, Path storeRoot, JsonObject line) throws IOException {
        validateMetadata(line);
        Path wav = contained(root, root, string(line, "wav"));
        if (wav == null || Files.size(wav) <= 0 || Files.size(wav) > MAX_WAV_BYTES) throw new IOException("wav outside manifest root");
        byte[] bytes = readBounded(wav, MAX_WAV_BYTES);
        String digest = sha256(bytes);
        if (!digest.equalsIgnoreCase(string(line, "wav_sha256")) || !validFormat(bytes, string(line, "format"))) {
            throw new IOException("wav identity or format mismatch");
        }
        String version = safeVersion(line, digest);
        Path versions = checkedVersions(root, storeRoot.toAbsolutePath().normalize());
        Path staging = Files.createTempDirectory(versions, ".ingest-");
        Path target = versions.resolve(version).normalize();
        if (!target.startsWith(versions)) { deleteTree(staging); throw new IOException("invalid cache version"); }
        Files.write(staging.resolve("audio.wav"), bytes);
        JsonObject stored = line.deepCopy();
        stored.addProperty("wav", root.relativize(target.resolve("audio.wav")).toString().replace('\\', '/'));
        stored.addProperty("cache_version", version);
        Files.writeString(staging.resolve("manifest.json"), stored.toString(), StandardCharsets.UTF_8);
        return new Staged(stored, staging, target);
    }

    private static String commitStaged(Path storeRoot, List<Staged> staged) throws IOException {
        return commitStaged(storeRoot, staged, false);
    }

    private static String commitStaged(Path storeRoot, List<Staged> staged, boolean repairMatchingCorrupt) throws IOException {
        return withFence(storeRoot, () -> {
            Path root = ProjectPaths.root().toRealPath();
            List<JsonObject> merged = repairMatchingCorrupt
                    ? loadEntriesForRepair(root, storeRoot, staged)
                    : loadValidatedEntries(root, storeRoot);
            List<Path> promoted = new ArrayList<>();
            String first = "";
            try {
                for (Staged value : staged) {
                    JsonObject existing = find(merged, string(value.entry(), "line_id"));
                    if (existing != null) {
                        if (!sameIdentity(existing, value.entry())) throw new IOException("conflicting cache key or digest");
                        if (first.isBlank()) first = safeVersion(existing, string(existing, "wav_sha256"));
                        continue;
                    }
                    if (Files.exists(value.target())) {
                        if (!validVersion(storeRoot, value.target(), value.entry())) {
                            if (!repairMatchingCorrupt) throw new IOException("cache version conflict");
                            Path quarantine = value.target().resolveSibling(".corrupt-" + value.target().getFileName() + "-" + System.nanoTime());
                            moveAtomic(value.target(), quarantine);
                            moveAtomic(value.staging(), value.target());
                            promoted.add(value.target());
                        }
                    } else {
                        moveAtomic(value.staging(), value.target());
                        promoted.add(value.target());
                    }
                    merged.add(value.entry().deepCopy());
                    if (first.isBlank()) first = safeVersion(value.entry(), string(value.entry(), "wav_sha256"));
                }
                writeIndexLocked(storeRoot, merged);
                return first;
            } catch (Exception failure) {
                for (Path target : promoted) deleteTree(target);
                throw failure instanceof IOException ? (IOException) failure : new IOException(failure);
            }
        });
    }

    private static List<JsonObject> loadEntriesForRepair(Path root, Path storeRoot, List<Staged> staged) throws IOException {
        try { return loadValidatedEntries(root, storeRoot); }
        catch (IOException original) {
            Path current = currentManifest(storeRoot);
            if (!Files.isRegularFile(current)) throw original;
            List<JsonObject> raw = members(parse(current));
            List<JsonObject> kept = new ArrayList<>();
            for (JsonObject entry : raw) {
                boolean candidate = staged.stream().anyMatch(value -> string(value.entry(), "line_id").equals(string(entry, "line_id")));
                if (candidate) {
                    JsonObject replacement = staged.stream()
                            .filter(value -> string(value.entry(), "line_id").equals(string(entry, "line_id")))
                            .findFirst().orElseThrow().entry();
                    if (!sameMetadataExceptAudio(entry, replacement)) throw original;
                    try { validateStored(root, storeRoot, entry); kept.add(entry); }
                    catch (IOException invalid) { continue; }
                } else {
                    validateStored(root, storeRoot, entry);
                    kept.add(entry);
                }
            }
            return kept;
        }
    }

    private static boolean sameMetadataExceptAudio(JsonObject left, JsonObject right) {
        for (String key : List.of("line_id", "text", "text_mode", "voice_id", "provider", "model_sha256",
                "reference_sha256", "format", "language", "reuse_before_inference")) {
            if (!string(left, key).equalsIgnoreCase(string(right, key))) return false;
        }
        return true;
    }

    private static void mergeOne(Path root, Path storeRoot, List<JsonObject> merged, JsonObject entry) throws IOException {
        validateStored(root, storeRoot, entry);
        JsonObject existing = find(merged, string(entry, "line_id"));
        if (existing == null) merged.add(entry.deepCopy());
        else if (!sameIdentity(existing, entry)) throw new IOException("conflicting cache key or digest");
    }

    private static List<JsonObject> loadValidatedEntries(Path root, Path storeRoot) throws IOException {
        Path current = currentManifest(storeRoot);
        List<JsonObject> entries = new ArrayList<>();
        if (Files.isRegularFile(current)) {
            if (Files.size(current) > MAX_MANIFEST_BYTES) throw new IOException("current manifest too large");
            for (JsonObject entry : members(parse(current))) mergeValidated(root, storeRoot, entries, entry);
        }
        Path versions = storeRoot.resolve("versions").normalize();
        if (Files.isDirectory(versions)) {
            List<Path> manifests;
            try (var stream = Files.list(versions)) {
                manifests = stream.filter(Files::isDirectory)
                        .filter(path -> !path.getFileName().toString().startsWith("."))
                        .sorted()
                        .limit(MAX_VERSION_MANIFESTS)
                        .map(path -> path.resolve("manifest.json"))
                        .filter(Files::isRegularFile)
                        .toList();
            }
            if (manifests.size() >= MAX_VERSION_MANIFESTS) throw new IOException("too many cache versions");
            for (Path manifest : manifests) {
                if (Files.size(manifest) > MAX_MANIFEST_BYTES) throw new IOException("version manifest too large");
                for (JsonObject entry : members(parse(manifest))) mergeValidated(root, storeRoot, entries, entry);
            }
        }
        return entries;
    }

    private static List<JsonObject> loadMaintenanceEntries(Path root, Path storeRoot) throws IOException {
        List<JsonObject> entries = new ArrayList<>();
        Path current = currentManifest(storeRoot);
        if (Files.isRegularFile(current)) {
            if (Files.size(current) > MAX_MANIFEST_BYTES) throw new IOException("current manifest too large");
            for (JsonObject entry : members(parse(current))) {
                try { mergeValidated(root, storeRoot, entries, entry); }
                catch (IOException invalid) {
                    if (!repairableVersionAudio(entry)) throw invalid;
                }
            }
        }
        Path versions = storeRoot.resolve("versions").normalize();
        if (!Files.isDirectory(versions)) return entries;
        List<Path> manifests;
        try (var stream = Files.list(versions)) {
            manifests = stream.filter(Files::isDirectory)
                    .filter(path -> !path.getFileName().toString().startsWith("."))
                    .sorted().limit(MAX_VERSION_MANIFESTS)
                    .map(path -> path.resolve("manifest.json"))
                    .filter(Files::isRegularFile).toList();
        }
        if (manifests.size() >= MAX_VERSION_MANIFESTS) throw new IOException("too many cache versions");
        for (Path manifest : manifests) {
            if (Files.size(manifest) > MAX_MANIFEST_BYTES) continue;
            List<JsonObject> versionEntries;
            try { versionEntries = members(parse(manifest)); }
            catch (IOException malformed) { continue; }
            for (JsonObject entry : versionEntries) {
                try { mergeValidated(root, storeRoot, entries, entry); }
                catch (IOException invalid) {
                    if (!repairableVersionAudio(entry)) throw invalid;
                }
            }
        }
        return entries;
    }

    private static boolean repairableVersionAudio(JsonObject entry) {
        try { validateMetadata(entry); }
        catch (IOException badMetadata) { return false; }
        return string(entry, "wav").replace('\\', '/').contains("/versions/");
    }

    private static void mergeValidated(Path root, Path storeRoot, List<JsonObject> entries, JsonObject entry)
            throws IOException {
        validateStored(root, storeRoot, entry);
        JsonObject existing = find(entries, string(entry, "line_id"));
        if (existing == null) entries.add(entry);
        else if (!sameIdentity(existing, entry)) throw new IOException("conflicting duplicate cache key");
    }

    private static List<JsonObject> members(JsonObject document) throws IOException {
        List<JsonObject> result = new ArrayList<>();
        if (document.has("entries") && document.get("entries").isJsonArray()) {
            for (var value : document.getAsJsonArray("entries")) {
                if (!value.isJsonObject()) throw new IOException("schema2 entry is not an object");
                result.add(value.getAsJsonObject());
            }
        } else if (document.has("line_id")) result.add(document);
        else throw new IOException("manifest has no entries");
        for (JsonObject entry : result) {
            String key = string(entry, "line_id");
            if (key.isBlank() || result.stream().filter(other -> key.equals(string(other, "line_id"))).count() != 1) {
                throw new IOException("duplicate or missing cache key");
            }
        }
        return result;
    }

    private static void validateStored(Path root, Path storeRoot, JsonObject entry) throws IOException {
        validateMetadata(entry);
        Path wav = contained(root, root, string(entry, "wav"));
        if (wav == null || !Files.isRegularFile(wav) || Files.size(wav) > MAX_WAV_BYTES) throw new IOException("stored WAV outside root");
        byte[] bytes = readBounded(wav, MAX_WAV_BYTES);
        if (!sha256(bytes).equalsIgnoreCase(string(entry, "wav_sha256")) || !validFormat(bytes, string(entry, "format"))) {
            throw new IOException("stored WAV identity or format mismatch");
        }
        if (entry.has("cache_version") && !safeVersion(entry, string(entry, "wav_sha256")).equals(string(entry, "cache_version"))) {
            throw new IOException("stored cache version mismatch");
        }
    }

    private static boolean sameIdentity(JsonObject left, JsonObject right) {
        for (String key : List.of("line_id", "text", "text_mode", "voice_id", "provider", "model_sha256",
                "reference_sha256", "wav_sha256", "format", "language", "reuse_before_inference")) {
            if (!string(left, key).equalsIgnoreCase(string(right, key))) return false;
        }
        return true;
    }

    private static boolean sameContent(JsonObject left, JsonObject right) {
        for (String key : List.of("text", "text_mode", "voice_id", "provider", "model_sha256",
                "reference_sha256", "format", "language", "reuse_before_inference")) {
            if (!string(left, key).equalsIgnoreCase(string(right, key))) return false;
        }
        return true;
    }

    private static boolean sameMigrationSource(JsonObject left, JsonObject right) {
        return sameContent(left, right)
                && string(left, "wav_sha256").equalsIgnoreCase(string(right, "wav_sha256"))
                && string(left, "cache_version").equals(string(right, "cache_version"));
    }

    private static JsonObject find(List<JsonObject> entries, String key) {
        return entries.stream().filter(value -> key.equals(string(value, "line_id"))).findFirst().orElse(null);
    }

    private static void writeIndexLocked(Path storeRoot, List<JsonObject> entries) throws IOException {
        JsonObject document = new JsonObject();
        document.addProperty("schema", 2);
        JsonArray array = new JsonArray();
        Path root = ProjectPaths.root().toAbsolutePath().normalize();
        for (JsonObject entry : entries) {
            JsonObject stored = entry.deepCopy();
            String version = string(entry, "cache_version");
            if (!version.isBlank()) {
                Path versionPath = storeRoot.resolve("versions").resolve(version).normalize();
                stored.addProperty("wav", root.relativize(versionPath.resolve("audio.wav")).toString().replace('\\', '/'));
            }
            JsonArray candidate = array.deepCopy();
            candidate.add(stored);
            JsonObject bounded = new JsonObject();
            bounded.addProperty("schema", 2);
            bounded.add("entries", candidate);
            if (bounded.toString().getBytes(StandardCharsets.UTF_8).length > MAX_MANIFEST_BYTES) {
                // Versioned entries remain recoverable from their per-entry manifests.
                // Legacy entries without a version cannot be omitted safely.
                if (string(entry, "cache_version").isBlank()) {
                    throw new IOException("legacy cache index exceeds limit");
                }
                continue;
            }
            array.add(stored);
        }
        document.add("entries", array);
        if (document.toString().getBytes(StandardCharsets.UTF_8).length > MAX_MANIFEST_BYTES) {
            throw new IOException("cache index exceeds limit");
        }
        Path temp = storeRoot.resolve(".current-" + System.nanoTime() + ".tmp");
        Files.writeString(temp, document.toString(), StandardCharsets.UTF_8);
        moveAtomic(temp, currentManifest(storeRoot));
    }

    private static <T> T withFence(Path storeRoot, IOAction<T> action) throws IOException {
        Path store = storeRoot.toAbsolutePath().normalize();
        Files.createDirectories(store);
        Path lockPath = store.resolve(".index.lock");
        try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock ignored = acquireFence(channel)) { return action.run(); }
    }

    private static FileLock acquireFence(FileChannel channel) throws IOException {
        for (;;) {
            try { return channel.lock(); }
            catch (java.nio.channels.OverlappingFileLockException overlap) {
                try { Thread.sleep(10L); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("cache fence interrupted", interrupted);
                }
            }
        }
    }

    private static Path checkedStore(Path root, Path requested) throws IOException {
        if (requested == null) throw new IOException("cache store missing");
        Path store = requested.toAbsolutePath().normalize();
        Path real;
        if (Files.exists(store)) {
            real = store.toRealPath();
        } else {
            Path parent = store.getParent();
            while (parent != null && !Files.exists(parent)) parent = parent.getParent();
            if (parent == null) throw new IOException("cache store parent missing");
            real = parent.toRealPath();
            if (!real.startsWith(root)) throw new IOException("cache store outside project");
            Path suffix = root.relativize(store);
            real = root.resolve(suffix).normalize();
        }
        if (!real.startsWith(root) || real.equals(root)) throw new IOException("cache store outside project");
        Path versions = store.resolve("versions").normalize();
        if (Files.exists(versions)) {
            Path realVersions = versions.toRealPath();
            if (!realVersions.startsWith(real) || !realVersions.startsWith(root)) throw new IOException("cache versions outside store");
        } else {
            Path parent = versions.getParent();
            if (parent != null && Files.exists(parent) && !parent.toRealPath().startsWith(real)) {
                throw new IOException("cache versions parent outside store");
            }
        }
        return store;
    }

    private static Path checkedVersions(Path root, Path store) throws IOException {
        Files.createDirectories(store);
        Path versions = store.resolve("versions").normalize();
        Files.createDirectories(versions);
        Path realStore = store.toRealPath();
        Path realVersions = versions.toRealPath();
        if (!realStore.startsWith(root) || !realVersions.startsWith(realStore)) {
            throw new IOException("cache versions outside store");
        }
        return versions;
    }

    private static JsonObject parse(Path file) throws IOException {
        try { return JsonParser.parseString(Files.readString(file)).getAsJsonObject(); }
        catch (RuntimeException e) { throw new IOException("invalid manifest", e); }
    }

    private static void validateMetadata(JsonObject line) throws IOException {
        String expectedLanguage = configured("ciel.fixedLineCache.language", Settings.getLocalTtsLanguageCode(), "ja-JP");
        String expectedModel = configured("ciel.fixedLineCache.modelSha256", Settings.getLocalTtsKoboldModelSha256(), "");
        String expectedReference = configured("ciel.fixedLineCache.referenceSha256", Settings.getLocalTtsReferenceSha256(), "");
        if (!EXPECTED_VOICE.equals(string(line, "voice_id")) || !EXPECTED_PROVIDER.equals(string(line, "provider"))
                || !EXPECTED_MODE.equals(string(line, "text_mode")) || !EXPECTED_FORMAT.equals(string(line, "format"))
                || !expectedLanguage.equalsIgnoreCase(string(line, "language"))
                || expectedModel.isBlank() || expectedReference.isBlank()
                || !expectedModel.equalsIgnoreCase(string(line, "model_sha256"))
                || !expectedReference.equalsIgnoreCase(string(line, "reference_sha256"))
                || !line.has("reuse_before_inference")
                || !line.get("reuse_before_inference").getAsBoolean()) throw new IOException("unsupported provider identity");
        for (String key : new String[]{"line_id", "text", "wav_sha256", "model_sha256", "reference_sha256"}) {
            if (string(line, key).isBlank()) throw new IOException("missing manifest identity: " + key);
        }
        if (!string(line, "wav_sha256").matches("(?i)[0-9a-f]{64}")) throw new IOException("invalid wav digest");
    }

    private static String configured(String property, String profile, String fallback) {
        String override = System.getProperty(property, "").trim();
        return override.isBlank() ? (profile == null || profile.isBlank() ? fallback : profile.trim()) : override;
    }

    private static String safeVersion(JsonObject line, String digest) throws IOException {
        String explicit = line.has("cache_version") ? string(line, "cache_version").trim() : "";
        String value = explicit.isBlank() ? digest.toLowerCase() : explicit;
        if (!value.matches("[A-Za-z0-9._-]{1,96}") || value.equals(".") || value.equals("..")) {
            throw new IOException("invalid cache version");
        }
        return value;
    }

    private static String string(JsonObject object, String key) {
        return object.has(key) && !object.get(key).isJsonNull() ? object.get(key).getAsString() : "";
    }

    private static Path contained(Path root, Path base, String requested) throws IOException {
        if (requested == null || requested.isBlank()) return null;
        Path value = Path.of(requested);
        Path candidate = value.isAbsolute() ? value.normalize() : base.resolve(value).normalize();
        if (!candidate.startsWith(root) || !Files.exists(candidate)) return null;
        Path real = candidate.toRealPath();
        return real.startsWith(root) ? real : null;
    }

    private static boolean validVersion(Path storeRoot, Path version, JsonObject expected) throws IOException {
        Path expectedVersions = storeRoot.resolve("versions").toRealPath();
        Path real = version.toRealPath();
        if (!real.getParent().equals(expectedVersions)) return false;
        Path audio = real.resolve("audio.wav");
        Path manifest = real.resolve("manifest.json");
        if (!Files.isRegularFile(audio) || !Files.isRegularFile(manifest)
                || !audio.toRealPath().startsWith(real) || !manifest.toRealPath().startsWith(real)
                || Files.size(audio) > MAX_WAV_BYTES || Files.size(manifest) > MAX_MANIFEST_BYTES) return false;
        byte[] bytes = readBounded(audio, MAX_WAV_BYTES);
        return sha256(bytes).equalsIgnoreCase(string(expected, "wav_sha256"))
                && validFormat(bytes, string(expected, "format"))
                && sameIdentity(parse(manifest), expected);
    }

    private static boolean validFormat(byte[] bytes, String expected) throws IOException {
        if (!EXPECTED_FORMAT.equals(expected)) return false;
        Path temp = Files.createTempFile("ciel-cache-format-", ".wav");
        try {
            Files.write(temp, bytes);
            AudioFormat format = AudioSystem.getAudioFileFormat(temp.toFile()).getFormat();
            return format.getChannels() == 1 && format.getSampleSizeInBits() == 16
                    && Math.round(format.getSampleRate()) == 24000
                    && format.getEncoding().toString().contains("PCM_SIGNED");
        } catch (Exception e) { return false; }
        finally { Files.deleteIfExists(temp); }
    }

    private static String sha256(byte[] bytes) throws IOException {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (Exception e) { throw new IOException(e); }
    }

    private static byte[] readBounded(Path path, long maxBytes) throws IOException {
        if (path == null || !Files.isRegularFile(path) || Files.size(path) > maxBytes) throw new IOException("bounded read rejected");
        try (var input = Files.newInputStream(path); var output = new java.io.ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read == 0) continue;
                if ((long) output.size() + read > maxBytes) throw new IOException("bounded read exceeded");
                output.write(buffer, 0, read);
            }
            return output.toByteArray();
        }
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
