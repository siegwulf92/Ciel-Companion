package com.cielcompanion.service;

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

/** Verifies normal profile identity is sufficient for cache-first selection. */
public final class FixedLineSpeechProfileRegression {
    private static final String TEXT = "テスト キャッシュ。";
    private static final String MODEL = "1".repeat(64);
    private static final String REFERENCE = "2".repeat(64);

    public static void main(String[] args) throws Exception {
        String configured = System.getProperty("ciel.root", "").trim();
        if (configured.isBlank()) throw new AssertionError("-Dciel.root is required");
        Path root = Path.of(configured).toAbsolutePath().normalize();
        Path temp = Path.of(System.getProperty("java.io.tmpdir")).toRealPath();
        if (!root.getParent().equals(temp) || !root.getFileName().toString().startsWith("ciel-fixed-profile-root-")) {
            throw new AssertionError("root is not an owned temporary test root: " + root);
        }
        Files.createDirectory(root);
        Path home = root.resolve("home");
        Files.createDirectories(home.resolve(".cielcompanion"));
        Files.writeString(home.resolve(".cielcompanion/profile.properties"),
                "ciel.fixedLineCache.voiceId=shuna-qwen-phonokana\n"
                        + "ciel.fixedLineCache.directory=voice_cache/Shuna\n"
                        + "ciel.localTts.koboldModelSha256=" + MODEL + "\n"
                        + "ciel.localTts.referenceSha256=" + REFERENCE + "\n",
                StandardCharsets.UTF_8);
        String priorHome = System.getProperty("user.home");
        String priorStore = System.getProperty("ciel.fixedLineCacheStore");
        try {
            System.setProperty("user.home", home.toString());
            Settings.initialize();
            Path store = root.resolve("voice_cache/Shuna");
            Files.createDirectories(store);
            Path wav = root.resolve("fixture.wav");
            AudioFormat format = new AudioFormat(24_000f, 16, 1, true, false);
            byte[] pcm = new byte[4_800];
            try (AudioInputStream audio = new AudioInputStream(new ByteArrayInputStream(pcm), format, pcm.length / 2L)) {
                AudioSystem.write(audio, AudioFileFormat.Type.WAVE, wav.toFile());
            }
            JsonObject line = new JsonObject();
            line.addProperty("voice_id", "shuna-qwen-phonokana");
            line.addProperty("line_id", "profile_line");
            line.addProperty("text", TEXT);
            line.addProperty("wav", root.relativize(wav).toString().replace('\\', '/'));
            line.addProperty("wav_sha256", sha256(wav));
            line.addProperty("format", "PCM16 mono 24000 Hz");
            line.addProperty("model_sha256", MODEL);
            line.addProperty("reference_sha256", REFERENCE);
            line.addProperty("text_mode", "phonokana");
            line.addProperty("reuse_before_inference", true);
            Path manifest = root.resolve("manifest.json");
            Files.writeString(manifest, line.toString(), StandardCharsets.UTF_8);
            FixedLineSpeechCacheStore.ingest(manifest, store);
            System.clearProperty("ciel.fixedLineCache.voiceId");
            System.clearProperty("ciel.fixedLineCache.modelSha256");
            System.clearProperty("ciel.fixedLineCache.referenceSha256");
            System.clearProperty("ciel.fixedLineCacheManifest");
            System.clearProperty("ciel.fixedLineCacheStore");
            Path hit = FixedLineSpeechCache.resolveVerifiedWavForTests(TEXT, "profile_line", "ja-JP");
            if (hit == null || !hit.startsWith(store.toRealPath())) {
                throw new AssertionError("profile-backed cache was not selected: " + hit);
            }
            System.setProperty("ciel.fixedLineCache.voiceId", "wrong-voice");
            if (FixedLineSpeechCache.resolveVerifiedWavForTests(TEXT, "profile_line", "ja-JP") != null) {
                throw new AssertionError("explicit identity override was ignored");
            }
            System.out.println("PASS: profile-backed Shuna identity selects canonical cache before runner readiness");
        } finally {
            if (priorHome == null) System.clearProperty("user.home"); else System.setProperty("user.home", priorHome);
            if (priorStore == null) System.clearProperty("ciel.fixedLineCacheStore"); else System.setProperty("ciel.fixedLineCacheStore", priorStore);
        }
    }

    private static String sha256(Path path) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    }
}
