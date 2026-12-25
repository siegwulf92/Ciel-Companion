package com.cielcompanion.service;

import com.cielcompanion.util.ProjectPaths;
import com.google.gson.JsonObject;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

/** Synthetic plumbing acceptance for fresh profiles and guarded update retention. */
public final class FixedLineCachePolicyRegression {
    public static void main(String[] args) throws Exception {
        Path root = ProjectPaths.root().toRealPath();
        Path scratch = Files.createTempDirectory(root, ".fixed-cache-policy-");
        String[] props = {"ciel.fixedLineCacheManifest", "ciel.fixedLineCacheStore",
                "ciel.fixedLineCache.voiceId", "ciel.fixedLineCache.modelSha256",
                "ciel.fixedLineCache.referenceSha256", "ciel.fixedLineCache.language"};
        String[] prior = new String[props.length];
        try {
            for (int i = 0; i < props.length; i++) {
                prior[i] = System.getProperty(props[i]);
                System.clearProperty(props[i]);
            }
            if (FixedLineSpeechCache.tryPlay("テスト", "fresh_line", "ja-JP")
                    != FixedLineSpeechCache.Result.MISS) {
                throw new AssertionError("fresh profile attempted an unconfigured cache/download");
            }

            Path wav = scratch.resolve("line.wav");
            byte[] pcm = new byte[4_800];
            AudioFormat format = new AudioFormat(24_000f, 16, 1, true, false);
            try (AudioInputStream audio = new AudioInputStream(new ByteArrayInputStream(pcm), format,
                    pcm.length / format.getFrameSize())) {
                AudioSystem.write(audio, AudioFileFormat.Type.WAVE, wav.toFile());
            }
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(Files.readAllBytes(wav)));
            Path source = scratch.resolve("source.json");
            JsonObject manifest = new JsonObject();
            manifest.addProperty("voice_id", "shuna-qwen-phonokana");
            manifest.addProperty("line_id", "fresh_line");
            manifest.addProperty("text", "テスト");
            manifest.addProperty("wav", root.relativize(wav).toString().replace('\\', '/'));
            manifest.addProperty("wav_sha256", digest);
            manifest.addProperty("format", "PCM16 mono 24000 Hz");
            manifest.addProperty("model_sha256", "1".repeat(64));
            manifest.addProperty("reference_sha256", "2".repeat(64));
            manifest.addProperty("text_mode", "phonokana");
            manifest.addProperty("provider", "qwen-local");
            manifest.addProperty("language", "ja-JP");
            manifest.addProperty("reuse_before_inference", true);
            System.setProperty("ciel.fixedLineCache.modelSha256", "1".repeat(64));
            System.setProperty("ciel.fixedLineCache.referenceSha256", "2".repeat(64));
            System.setProperty("ciel.fixedLineCache.language", "ja-JP");
            Files.writeString(source, manifest.toString(), StandardCharsets.UTF_8);

            Path store = scratch.resolve("store");
            String v1 = FixedLineSpeechCacheStore.ingest(source, store);
            manifest.addProperty("cache_version", "v2");
            Path sourceV2 = scratch.resolve("source-v2.json");
            Files.writeString(sourceV2, manifest.toString(), StandardCharsets.UTF_8);
            String v2 = FixedLineSpeechCacheStore.ingest(sourceV2, store);
            if (!v1.equals(v2)) throw new AssertionError("same identity was not idempotent");
            FixedLineSpeechCacheStore.rollback(store, v1);
            JsonObject current = com.google.gson.JsonParser.parseString(
                    Files.readString(FixedLineSpeechCacheStore.currentManifest(store))).getAsJsonObject();
            String selectedVersion = current.has("cache_version") ? current.get("cache_version").getAsString()
                    : current.getAsJsonArray("entries").get(0).getAsJsonObject().get("cache_version").getAsString();
            if (!v1.equals(selectedVersion)) {
                throw new AssertionError("rollback did not restore the prior current.json");
            }
            System.out.println("PASS: fresh profile misses without download; cache update and rollback retained atomically");
        } finally {
            for (int i = 0; i < props.length; i++) {
                if (prior[i] == null) System.clearProperty(props[i]); else System.setProperty(props[i], prior[i]);
            }
            deleteTree(scratch);
        }
    }

    private static void deleteTree(Path path) throws Exception {
        if (!Files.exists(path)) return;
        try (var walk = Files.walk(path)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (java.io.IOException e) { throw new RuntimeException(e); }
            });
        }
    }
}
