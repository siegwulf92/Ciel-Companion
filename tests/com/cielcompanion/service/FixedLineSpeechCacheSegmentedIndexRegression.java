package com.cielcompanion.service;

import com.google.gson.JsonObject;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

/** Proves a realistic full catalog remains readable after the bounded hot index fills. */
public final class FixedLineSpeechCacheSegmentedIndexRegression {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("ciel-shuna-segmented-").toAbsolutePath();
        System.setProperty("ciel.root", root.toString());
        System.setProperty("ciel.fixedLineCache.voiceId", "shuna-qwen-phonokana");
        System.setProperty("ciel.fixedLineCache.modelSha256", "a".repeat(64));
        System.setProperty("ciel.fixedLineCache.referenceSha256", "b".repeat(64));
        System.setProperty("ciel.localTts.languageCode", "ja-JP");
        Path store = root.resolve("voice_cache/Shuna");
        byte[] audio = silentWav();
        String digest = sha256(audio);
        Path versions = store.resolve("versions");
        Files.createDirectories(versions);
        var entries = new java.util.ArrayList<JsonObject>();
        for (int i = 0; i < 340; i++) {
            String key = "catalog.segment." + i;
            String version = "catalog-segment-" + i;
            Path dir = versions.resolve(version);
            Files.createDirectories(dir);
            Files.write(dir.resolve("audio.wav"), audio);
            JsonObject entry = metadata(key, "テスト ライン " + i, digest, version,
                    root.relativize(dir.resolve("audio.wav")).toString().replace('\\', '/'));
            Files.writeString(dir.resolve("manifest.json"), entry.toString());
            entries.add(entry);
        }
        FixedLineSpeechCacheStore.mergeEntries(store, entries);
        Path current = store.resolve("current.json");
        require(Files.size(current) <= 128 * 1024L, "bounded current index exceeded limit");
        require(FixedLineSpeechCacheStore.readAllValidatedEntries(store).size() == 340,
                "full version scan did not recover all entries");
        System.setProperty("ciel.fixedLineCacheStore", store.toString());
        require(FixedLineSpeechCache.resolveVerifiedWavForTests("テスト ライン 0", "catalog.segment.0", "ja-JP") != null,
                "first segmented entry not selectable");
        require(FixedLineSpeechCache.resolveVerifiedWavForTests("テスト ライン 339", "catalog.segment.339", "ja-JP") != null,
                "last segmented entry not selectable");
        System.out.println("FixedLineSpeechCacheSegmentedIndexRegression: PASS entries=340 current_bytes=" + Files.size(current));
    }

    private static JsonObject metadata(String key, String text, String digest, String version, String wav) {
        JsonObject entry = new JsonObject();
        entry.addProperty("line_id", key); entry.addProperty("text", text);
        entry.addProperty("text_mode", "phonokana"); entry.addProperty("voice_id", "shuna-qwen-phonokana");
        entry.addProperty("provider", "qwen-local"); entry.addProperty("model_sha256", "a".repeat(64));
        entry.addProperty("reference_sha256", "b".repeat(64)); entry.addProperty("wav_sha256", digest);
        entry.addProperty("format", "PCM16 mono 24000 Hz"); entry.addProperty("language", "ja-JP");
        entry.addProperty("reuse_before_inference", true); entry.addProperty("cache_version", version);
        entry.addProperty("wav", wav); return entry;
    }

    private static byte[] silentWav() {
        int samples = 120; ByteArrayOutputStream out = new ByteArrayOutputStream(44 + samples * 2);
        put(out, new byte[]{'R','I','F','F'}); putInt(out, 36 + samples * 2);
        put(out, new byte[]{'W','A','V','E','f','m','t',' '}); putInt(out, 16);
        putInt16(out, 1); putInt16(out, 1); putInt(out, 24000); putInt(out, 48000);
        putInt16(out, 2); putInt16(out, 16); put(out, new byte[]{'d','a','t','a'}); putInt(out, samples * 2);
        put(out, new byte[samples * 2]); return out.toByteArray();
    }
    private static void put(ByteArrayOutputStream out, byte[] bytes) { out.writeBytes(bytes); }
    private static void putInt(ByteArrayOutputStream out, int v) { putInt16(out, v); putInt16(out, v >>> 16); }
    private static void putInt16(ByteArrayOutputStream out, int v) { out.write(v & 255); out.write((v >>> 8) & 255); }
    private static String sha256(byte[] bytes) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
    private static void require(boolean ok, String msg) { if (!ok) throw new AssertionError(msg); }
}
