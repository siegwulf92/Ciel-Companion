package com.cielcompanion.service;

import com.cielcompanion.util.ProjectPaths;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Optional, manifest-bound cache for known startup lines. */
final class FixedLineSpeechCache {
    enum Result { MISS, HIT, DUPLICATE }

    private static final long MAX_MANIFEST_BYTES = 128 * 1024L;
    private static final long MAX_WAV_BYTES = 16 * 1024 * 1024L;
    private static final Set<String> IN_FLIGHT = ConcurrentHashMap.newKeySet();
    private static final Set<String> FINISHED = ConcurrentHashMap.newKeySet();

    private FixedLineSpeechCache() {}

    static Result tryPlay(String text, String key, String languageCode) {
        String manifestValue = System.getProperty("ciel.fixedLineCacheManifest", "").trim();
        if (manifestValue.isBlank()) {
            String storeValue = System.getProperty("ciel.fixedLineCacheStore", "").trim();
            if (!storeValue.isBlank()) manifestValue = Path.of(storeValue).resolve("current.json").toString();
        }
        if (manifestValue.isBlank() || key == null || text == null) return Result.MISS;
        try {
            Path root = ProjectPaths.root().toRealPath();
            Path manifest = containedPath(root, Path.of(manifestValue));
            if (manifest == null || Files.size(manifest) > MAX_MANIFEST_BYTES) return Result.MISS;
            JsonObject line = JsonParser.parseString(Files.readString(manifest)).getAsJsonObject();
            if (!matchesIdentity(line, text, key, languageCode)) return Result.MISS;
            Path wav = containedPath(root, Path.of(line.get("wav").getAsString()));
            if (wav == null || Files.size(wav) <= 0 || Files.size(wav) > MAX_WAV_BYTES) return Result.MISS;
            byte[] bytes = Files.readAllBytes(wav);
            if (!sha256(bytes).equalsIgnoreCase(line.get("wav_sha256").getAsString())) return Result.MISS;
            if (!validFormat(bytes, line.get("format").getAsString())) return Result.MISS;

            String identity = key + "\n" + line.get("wav_sha256").getAsString().toLowerCase();
            if (FINISHED.contains(identity) || !IN_FLIGHT.add(identity)) return Result.DUPLICATE;
            Path verified = Files.createTempFile("ciel-fixed-line-", ".wav");
            try {
                Files.write(verified, bytes);
                if (!AzureSpeechService.playProviderWavFile(verified.toFile(), key, false, text)) return Result.MISS;
                FINISHED.add(identity);
                return Result.HIT;
            } finally {
                IN_FLIGHT.remove(identity);
                Files.deleteIfExists(verified);
            }
        } catch (Exception ignored) {
            return Result.MISS;
        }
    }

    static void resetForTests() {
        IN_FLIGHT.clear();
        FINISHED.clear();
    }

    private static boolean matchesIdentity(JsonObject line, String text, String key, String languageCode) {
        String expectedVoice = System.getProperty("ciel.fixedLineCache.voiceId", "").trim();
        String expectedModel = System.getProperty("ciel.fixedLineCache.modelSha256", "").trim();
        String expectedReference = System.getProperty("ciel.fixedLineCache.referenceSha256", "").trim();
        return !expectedVoice.isBlank() && !expectedModel.isBlank() && !expectedReference.isBlank()
                && line.has("voice_id") && expectedVoice.equals(line.get("voice_id").getAsString())
                && line.has("line_id") && key.equals(line.get("line_id").getAsString())
                && line.has("text") && text.equals(line.get("text").getAsString())
                && line.has("text_mode") && "phonokana".equals(line.get("text_mode").getAsString())
                && line.has("reuse_before_inference") && line.get("reuse_before_inference").getAsBoolean()
                && line.has("model_sha256") && expectedModel.equalsIgnoreCase(line.get("model_sha256").getAsString())
                && line.has("reference_sha256") && expectedReference.equalsIgnoreCase(line.get("reference_sha256").getAsString())
                && (!line.has("language") || languageCode == null || languageCode.equalsIgnoreCase(line.get("language").getAsString()));
    }

    private static Path containedPath(Path root, Path requested) throws IOException {
        Path candidate = requested.isAbsolute() ? requested.normalize() : root.resolve(requested).normalize();
        if (!candidate.startsWith(root)) return null;
        Path real = candidate.toRealPath();
        return real.startsWith(root) ? real : null;
    }

    private static boolean validFormat(byte[] bytes, String expected) throws Exception {
        Path temp = Files.createTempFile("ciel-fixed-format-", ".wav");
        try {
            Files.write(temp, bytes);
            AudioFileFormat metadata = AudioSystem.getAudioFileFormat(temp.toFile());
            AudioFormat format = metadata.getFormat();
            return "PCM16 mono 24000 Hz".equals(expected)
                    && format.getChannels() == 1
                    && format.getSampleSizeInBits() == 16
                    && Math.round(format.getSampleRate()) == 24000
                    && format.getEncoding().toString().contains("PCM_SIGNED");
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
