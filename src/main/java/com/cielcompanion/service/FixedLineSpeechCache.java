package com.cielcompanion.service;

import com.cielcompanion.util.ProjectPaths;
import com.google.gson.JsonObject;
import com.google.gson.JsonArray;
import com.google.gson.JsonParser;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BooleanSupplier;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Optional, manifest-bound cache for known startup lines. */
public final class FixedLineSpeechCache {
    public enum Result { MISS, HIT, DUPLICATE, BLOCKED }

    private static final long MAX_MANIFEST_BYTES = 128 * 1024L;
    private static final long MAX_WAV_BYTES = 16 * 1024 * 1024L;
    private static final Set<String> IN_FLIGHT = ConcurrentHashMap.newKeySet();
    private static final Set<String> FINISHED = ConcurrentHashMap.newKeySet();
    private record VerifiedAudio(Path path, byte[] bytes, String text) { }
    private static final Pattern FIXED_VARIANT_KEY = Pattern.compile(
            "^(boot_greeting|login_greeting|warm_login_greeting|personal_birthday|personal_anniversary|personal_occasion)\\.(\\d+)\\.speechtext3\\.[0-9a-f]{16}$");

    private FixedLineSpeechCache() {}

    /** Owner-controlled import seam: only an already-staged manifest inside this project is accepted. */
    public static boolean importOwnerApprovedManifest(Path stagedManifest) {
        try {
            Path root = ProjectPaths.root().toRealPath();
            Path manifest = stagedManifest == null ? null : stagedManifest.toRealPath();
            if (manifest == null || !manifest.startsWith(root) || !Files.isRegularFile(manifest)) return false;
            Path store = root.resolve("voice_cache").resolve("Shuna");
            FixedLineSpeechCacheStore.ingest(manifest, store);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * Plays only an already verified fixed-line WAV.  A miss never invokes a
     * speech provider, starts a model, or falls back to synthesis.
     */
    static Result tryPlay(String text, String key, String languageCode) {
        return tryPlay(text, key, languageCode, () -> true);
    }

    private static Result tryPlay(String text, String key, String languageCode,
                                  BooleanSupplier playbackAllowed) {
        try {
            if (playbackAllowed == null || !playbackAllowed.getAsBoolean()) return Result.BLOCKED;
            VerifiedAudio verifiedAudio = resolveVerifiedAudio(text, key, languageCode);
            if (verifiedAudio == null) return Result.MISS;
            byte[] bytes = verifiedAudio.bytes();
            String wavHash = sha256(bytes);
            String identity = key + "\n" + wavHash.toLowerCase();
            if (FINISHED.contains(identity) || !IN_FLIGHT.add(identity)) return Result.DUPLICATE;
            Path verified = Files.createTempFile("ciel-fixed-line-", ".wav");
            try {
                Files.write(verified, bytes);
                if (!playbackAllowed.getAsBoolean()) return Result.BLOCKED;
                boolean played = AzureSpeechService.playProviderWavFile(
                        verified.toFile(), key, false, verifiedAudio.text());
                if (!played || Thread.currentThread().isInterrupted()) return Result.MISS;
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

    /**
     * Public cache-only seam for guarded system notices. A miss never invokes
     * a speech provider, starts a model, or falls back to synthesis.
     */
    public static Result tryPlayCachedOnly(String text, String key, String languageCode) {
        return tryPlay(text, key, languageCode);
    }

    /** Cache-only playback with a last-moment owner/safety gate. */
    public static Result tryPlayCachedOnly(String text, String key, String languageCode,
                                           BooleanSupplier playbackAllowed) {
        return tryPlay(text, key, languageCode, playbackAllowed);
    }

    /** Test-only readback of the exact production manifest/path selector. */
    static Path resolveVerifiedWavForTests(String text, String key, String languageCode) {
        try {
            VerifiedAudio verifiedAudio = resolveVerifiedAudio(text, key, languageCode);
            return verifiedAudio == null ? null : verifiedAudio.path();
        }
        catch (Exception ignored) { return null; }
    }

    private static VerifiedAudio resolveVerifiedAudio(String text, String key, String languageCode) throws Exception {
        // An explicit manifest is authoritative. If it is stale, the store index
        // is intentionally not consulted implicitly; clear the property to use
        // the prewarmer's current.json index.
        String manifestValue = System.getProperty("ciel.fixedLineCacheManifest", "").trim();
        boolean derivedStoreManifest = false;
        if (manifestValue.isBlank()) {
            String storeValue = System.getProperty("ciel.fixedLineCacheStore", "").trim();
            if (storeValue.isBlank()) {
                String configuredDirectory = Settings.getFixedLineCacheDirectory();
                if (configuredDirectory != null) storeValue = configuredDirectory.trim();
            }
            if (!storeValue.isBlank()) {
                manifestValue = Path.of(storeValue).resolve("current.json").toString();
                derivedStoreManifest = true;
            }
        }
        if (manifestValue.isBlank() || key == null || text == null) return null;
        Path root = ProjectPaths.root().toRealPath();
        Path manifest = containedPath(root, Path.of(manifestValue));
        if (manifest == null || Files.size(manifest) > MAX_MANIFEST_BYTES) return null;
        JsonObject document = JsonParser.parseString(Files.readString(manifest)).getAsJsonObject();
        JsonObject line = null;
        List<JsonObject> entries = List.of();
        if (document.has("entries") && document.get("entries").isJsonArray()) {
            JsonArray array = document.getAsJsonArray("entries");
            List<JsonObject> parsed = new ArrayList<>();
            for (int i = 0; i < array.size(); i++) {
                if (array.get(i).isJsonObject()) parsed.add(array.get(i).getAsJsonObject());
            }
            entries = List.copyOf(parsed);
            for (JsonObject entry : entries) {
                if (matchesIdentity(entry, text, key, languageCode)) {
                    line = entry;
                    break;
                }
            }
        } else if (matchesIdentity(document, text, key, languageCode)) {
            // Backward-compatible single-entry manifest.
            line = document;
        }
        if (line == null && derivedStoreManifest) {
            List<JsonObject> allEntries;
            try {
                allEntries = FixedLineSpeechCacheStore.readAllValidatedEntries(manifest.getParent());
            } catch (IOException segmentedReadFailure) {
                // Keep the bounded current index usable; each candidate still
                // receives independent digest/format/identity validation below.
                allEntries = entries;
            }
            entries = List.copyOf(allEntries);
            for (JsonObject candidate : entries) {
                if (matchesIdentity(candidate, text, key, languageCode)) {
                    line = candidate;
                    break;
                }
            }
        }
        VerifiedAudio exact = line == null
                || (!fixedEventFamily(key).isBlank() && !matchesStaticCatalogVariant(key, line, languageCode))
                ? null : verifyLine(root, line, text);
        if (exact != null) return exact;

        String family = fixedEventFamily(key);
        if (family.isBlank()) return null;
        if (!matchesStaticCatalogRequest(key, text, languageCode)) return null;
        List<JsonObject> variants = new ArrayList<>();
        for (JsonObject entry : entries) {
            String candidateKey = entry.has("line_id") ? entry.get("line_id").getAsString() : "";
            if (!family.equals(fixedEventFamily(candidateKey)) || !matchesProviderIdentity(entry, languageCode)
                    || !matchesStaticCatalogVariant(candidateKey, entry, languageCode)) continue;
            variants.add(entry);
        }
        while (!variants.isEmpty()) {
            JsonObject candidate = variants.remove(ThreadLocalRandom.current().nextInt(variants.size()));
            String candidateText = candidate.get("text").getAsString();
            VerifiedAudio verified = verifyLine(root, candidate, candidateText);
            if (verified != null) return verified;
        }
        return null;
    }

    private static boolean matchesStaticCatalogVariant(String candidateKey, JsonObject entry, String languageCode) {
        Matcher matcher = FIXED_VARIANT_KEY.matcher(candidateKey);
        if (!matcher.matches() || !entry.has("text")) return false;
        String family = matcher.group(1);
        String baseKey = family + "." + matcher.group(2);
        for (LineManager.DialogueLine line : staticFamilyLines(family)) {
            if (line == null || !baseKey.equals(line.key()) || !line.text().equals(entry.get("text").getAsString())) continue;
            return com.cielcompanion.util.SpeechText.cacheKey(line.key(), line.text(), languageCode).equals(candidateKey);
        }
        return false;
    }

    private static boolean matchesStaticCatalogRequest(String key, String text, String languageCode) {
        Matcher matcher = FIXED_VARIANT_KEY.matcher(key == null ? "" : key);
        if (!matcher.matches() || text == null) return false;
        String baseKey = matcher.group(1) + "." + matcher.group(2);
        for (LineManager.DialogueLine line : staticFamilyLines(matcher.group(1))) {
            if (line != null && baseKey.equals(line.key()) && text.equals(line.text())) {
                return com.cielcompanion.util.SpeechText.cacheKey(line.key(), line.text(), languageCode).equals(key);
            }
        }
        return false;
    }

    private static List<LineManager.DialogueLine> staticFamilyLines(String family) {
        return switch (family) {
            case "boot_greeting" -> nonNullLines(LineManager.getBootGreetingLines());
            case "login_greeting" -> nonNullLines(LineManager.getLoginGreetingLines());
            case "warm_login_greeting" -> nonNullLines(LineManager.getWarmLoginGreetingLines());
            case "personal_birthday", "personal_anniversary", "personal_occasion" -> ShunaFixedLineCatalog.personalLines();
            default -> List.of();
        };
    }

    private static List<LineManager.DialogueLine> nonNullLines(List<LineManager.DialogueLine> lines) {
        return lines == null ? List.of() : lines;
    }

    private static String fixedEventFamily(String key) {
        if (key == null) return "";
        Matcher matcher = FIXED_VARIANT_KEY.matcher(key);
        if (!matcher.matches()) return "";
        return matcher.group(1);
    }

    private static VerifiedAudio verifyLine(Path root, JsonObject line, String playbackText) throws Exception {
        if (!line.has("wav") || !line.has("wav_sha256") || !line.has("format")) return null;
        Path wav = containedPath(root, Path.of(line.get("wav").getAsString()));
        if (wav == null || Files.size(wav) <= 0 || Files.size(wav) > MAX_WAV_BYTES) return null;
        byte[] bytes = Files.readAllBytes(wav);
        if (!sha256(bytes).equalsIgnoreCase(line.get("wav_sha256").getAsString())) return null;
        if (!validFormat(bytes, line.get("format").getAsString())) return null;
        return new VerifiedAudio(wav, bytes, playbackText);
    }

    static void resetForTests() {
        IN_FLIGHT.clear();
        FINISHED.clear();
    }

    private static boolean matchesIdentity(JsonObject line, String text, String key, String languageCode) {
        return matchesProviderIdentity(line, languageCode)
                && line.has("line_id") && key.equals(line.get("line_id").getAsString())
                && line.has("text") && text.equals(line.get("text").getAsString());
    }

    private static boolean matchesProviderIdentity(JsonObject line, String languageCode) {
        String expectedVoice = configuredIdentity(System.getProperty("ciel.fixedLineCache.voiceId", ""),
                Settings.getFixedLineCacheVoiceId());
        String expectedModel = configuredIdentity(System.getProperty("ciel.fixedLineCache.modelSha256", ""),
                Settings.getLocalTtsKoboldModelSha256());
        String expectedReference = configuredIdentity(System.getProperty("ciel.fixedLineCache.referenceSha256", ""),
                Settings.getLocalTtsReferenceSha256());
        return !expectedVoice.isBlank() && !expectedModel.isBlank() && !expectedReference.isBlank()
                && line.has("voice_id") && expectedVoice.equals(line.get("voice_id").getAsString())
                && line.has("text_mode") && "phonokana".equals(line.get("text_mode").getAsString())
                && line.has("provider") && "qwen-local".equals(line.get("provider").getAsString())
                && line.has("reuse_before_inference") && line.get("reuse_before_inference").getAsBoolean()
                && line.has("model_sha256") && expectedModel.equalsIgnoreCase(line.get("model_sha256").getAsString())
                && line.has("reference_sha256") && expectedReference.equalsIgnoreCase(line.get("reference_sha256").getAsString())
                && line.has("language") && languageCode != null
                && languageCode.equalsIgnoreCase(line.get("language").getAsString())
                && line.has("format") && "PCM16 mono 24000 Hz".equals(line.get("format").getAsString());
    }

    private static String configuredIdentity(String override, String profileValue) {
        String value = override == null ? "" : override.trim();
        return value.isBlank() ? (profileValue == null ? "" : profileValue.trim()) : value;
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
