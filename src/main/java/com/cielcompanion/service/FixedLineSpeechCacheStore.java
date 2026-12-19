package com.cielcompanion.service;

import com.cielcompanion.util.ProjectPaths;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * Offline, owner-controlled store for verified fixed-line cache entries.
 * It is intentionally separate from the live profile: callers opt in by
 * choosing a store directory and a current manifest path.
 */
final class FixedLineSpeechCacheStore {
    private static final long MAX_MANIFEST_BYTES = 128 * 1024L;
    private static final long MAX_WAV_BYTES = 16 * 1024 * 1024L;
    private static final String EXPECTED_VOICE = "shuna-qwen-phonokana";
    private static final String EXPECTED_MODE = "phonokana";

    private FixedLineSpeechCacheStore() {}

    static Path currentManifest(Path storeRoot) {
        return storeRoot.resolve("current.json");
    }

    /** Returns the stable version directory name after an atomic ingest. */
    static String ingest(Path sourceManifest, Path storeRoot) throws IOException {
        Path root = ProjectPaths.root().toRealPath();
        Path source = sourceManifest.toRealPath();
        if (!source.startsWith(root) || !Files.isRegularFile(source)
                || Files.size(source) > MAX_MANIFEST_BYTES) throw new IOException("source manifest outside project");
        Path store = storeRoot.toAbsolutePath().normalize();
        if (!store.startsWith(root) || store.equals(root)) throw new IOException("store outside project");
        Files.createDirectories(store);

        JsonObject line = parse(source);
        validateMetadata(line);
        // Manifest paths follow the runtime contract: relative to the project
        // root, never relative to whichever handoff folder supplied it.
        Path wav = contained(root, root, line.get("wav").getAsString());
        if (wav == null || Files.size(wav) <= 0 || Files.size(wav) > MAX_WAV_BYTES) {
            throw new IOException("wav outside manifest root");
        }
        byte[] bytes = Files.readAllBytes(wav);
        String digest = sha256(bytes);
        if (!digest.equalsIgnoreCase(line.get("wav_sha256").getAsString())
                || !validFormat(bytes, line.get("format").getAsString())) {
            throw new IOException("wav identity or format mismatch");
        }
        String version = safeVersion(line, digest);
        Path versions = store.resolve("versions");
        Files.createDirectories(versions);
        Path target = versions.resolve(version).normalize();
        if (!target.startsWith(versions)) throw new IOException("invalid cache version");

        Path current = currentManifest(store);
        if (Files.isRegularFile(current)) {
            JsonObject old = parse(current);
            if (version.equals(safeVersion(old, old.get("wav_sha256").getAsString()))) return version;
        }

        Path staging = Files.createTempDirectory(versions, ".staging-");
        try {
            Path stagedWav = staging.resolve("audio.wav");
            Files.copy(wav, stagedWav, StandardCopyOption.COPY_ATTRIBUTES);
            JsonObject stored = line.deepCopy();
            stored.addProperty("wav", root.relativize(target.resolve("audio.wav")).toString().replace('\\', '/'));
            stored.addProperty("cache_version", version);
            Files.writeString(staging.resolve("manifest.json"), stored.toString(), StandardCharsets.UTF_8);
            if (Files.exists(target)) throw new IOException("cache version already exists with different bytes");
            moveAtomic(staging, target);
            Path pointer = current.resolveSibling(".current-" + System.nanoTime() + ".tmp");
            Files.copy(target.resolve("manifest.json"), pointer, StandardCopyOption.REPLACE_EXISTING);
            moveAtomic(pointer, current);
            return version;
        } catch (Exception failure) {
            deleteTree(staging);
            throw failure instanceof IOException ? (IOException) failure : new IOException(failure);
        }
    }

    static void rollback(Path storeRoot, String version) throws IOException {
        Path root = ProjectPaths.root().toRealPath();
        Path store = storeRoot.toAbsolutePath().normalize();
        Path versions = store.resolve("versions").normalize();
        Path selected = versions.resolve(version).normalize();
        if (!selected.startsWith(versions) || !Files.isRegularFile(selected.resolve("manifest.json"))) {
            throw new IOException("unknown cache version");
        }
        JsonObject manifest = parse(selected.resolve("manifest.json"));
        validateMetadata(manifest);
        Path wav = contained(root, root, manifest.get("wav").getAsString());
        if (wav == null || !Files.isRegularFile(wav)) throw new IOException("rollback wav missing");
        Path pointer = currentManifest(store).resolveSibling(".current-" + System.nanoTime() + ".tmp");
        Files.copy(selected.resolve("manifest.json"), pointer, StandardCopyOption.REPLACE_EXISTING);
        moveAtomic(pointer, currentManifest(store));
    }

    private static JsonObject parse(Path file) throws IOException {
        try { return JsonParser.parseString(Files.readString(file)).getAsJsonObject(); }
        catch (RuntimeException e) { throw new IOException("invalid manifest", e); }
    }

    private static void validateMetadata(JsonObject line) throws IOException {
        String voice = string(line, "voice_id");
        String mode = string(line, "text_mode");
        if (!EXPECTED_VOICE.equals(voice) || !EXPECTED_MODE.equals(mode)
                || !line.has("reuse_before_inference") || !line.get("reuse_before_inference").getAsBoolean()
                || voice.toLowerCase().contains("breeze") || voice.toLowerCase().contains("azure")) {
            throw new IOException("unsupported or mixed provider identity");
        }
        for (String key : new String[]{"line_id", "text", "wav_sha256", "format", "model_sha256", "reference_sha256"}) {
            if (string(line, key).isBlank()) throw new IOException("missing manifest identity: " + key);
        }
        if (!string(line, "wav_sha256").matches("(?i)[0-9a-f]{64}")) throw new IOException("invalid wav digest");
    }

    private static String safeVersion(JsonObject line, String digest) throws IOException {
        String explicit = line.has("cache_version") ? line.get("cache_version").getAsString().trim() : "";
        String value = explicit.isBlank() ? digest.toLowerCase() : explicit;
        if (!value.matches("[A-Za-z0-9._-]{1,96}")) throw new IOException("invalid cache version");
        return value;
    }

    private static String string(JsonObject object, String key) {
        return object.has(key) && !object.get(key).isJsonNull() ? object.get(key).getAsString() : "";
    }

    private static Path contained(Path root, Path base, String requested) throws IOException {
        Path value = Path.of(requested);
        Path candidate = value.isAbsolute() ? value.normalize() : base.resolve(value).normalize();
        if (!candidate.startsWith(root)) return null;
        Path real = candidate.toRealPath();
        return real.startsWith(root) ? real : null;
    }

    private static boolean validFormat(byte[] bytes, String expected) throws IOException {
        if (!"PCM16 mono 24000 Hz".equals(expected)) return false;
        Path temp = Files.createTempFile("ciel-cache-format-", ".wav");
        try {
            Files.write(temp, bytes);
            AudioFormat f = AudioSystem.getAudioFileFormat(temp.toFile()).getFormat();
            return f.getChannels() == 1 && f.getSampleSizeInBits() == 16
                    && Math.round(f.getSampleRate()) == 24000
                    && f.getEncoding().toString().contains("PCM_SIGNED");
        } catch (Exception e) { return false; }
        finally { Files.deleteIfExists(temp); }
    }

    private static String sha256(byte[] bytes) throws IOException {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (Exception e) { throw new IOException(e); }
    }

    private static void moveAtomic(Path from, Path to) throws IOException {
        try { Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
        catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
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
