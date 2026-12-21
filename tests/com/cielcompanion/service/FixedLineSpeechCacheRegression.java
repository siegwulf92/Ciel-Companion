package com.cielcompanion.service;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import silent.SilentMixerProvider;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Production SpeechService call-path test with no runner, cloud, or physical audio. */
public final class FixedLineSpeechCacheRegression {
    private static final String TEXT = "ウェルカム バック。エヴリスィング イズ レディ、ジャスト ハウ ユー ライク イット。シャル ウィー。";
    private static final Path SOURCE_WAV = Path.of("C:\\Ciel Companion\\.local\\voice-clone-lab\\outputs\\phonokana-live-test2.wav");

    public static void main(String[] args) throws Exception {
        Path home = Files.createTempDirectory("ciel-fixed-cache-home-");
        String priorHome = System.getProperty("user.home");
        String[] names = {"ciel.fixedLineCacheManifest", "ciel.fixedLineCacheStore", "ciel.fixedLineCache.voiceId",
                "ciel.fixedLineCache.modelSha256", "ciel.fixedLineCache.referenceSha256"};
        String[] prior = new String[names.length];
        try {
            System.setProperty("user.home", home.toString());
            Files.createDirectories(home.resolve(".cielcompanion"));
            Files.writeString(home.resolve(".cielcompanion/profile.properties"),
                    "ciel.tts.primaryProvider=breeze\n", StandardCharsets.UTF_8);
            Settings.initialize();
            Path fixtureDir = Path.of("target", "fixed-line-fixture").toAbsolutePath().normalize();
            Files.createDirectories(fixtureDir);
            Files.copy(SOURCE_WAV, fixtureDir.resolve("warm_boot_return.wav"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            JsonObject manifest = new JsonObject();
            manifest.addProperty("voice_id", "shuna-qwen-phonokana");
            manifest.addProperty("line_id", "warm_boot_return");
            manifest.addProperty("text", TEXT);
            manifest.addProperty("wav", fixtureDir.resolve("warm_boot_return.wav").toString());
            manifest.addProperty("wav_sha256", "8ACBE381F33E36C7493699EA1F460673391061AAF8937A984A1E8CA06AE5EF69");
            manifest.addProperty("format", "PCM16 mono 24000 Hz");
            manifest.addProperty("model_sha256", "92641A8022D521EFD79A5DB45E952589B3F2B781680F9ABFCF26F075D37B86C6");
            manifest.addProperty("reference_sha256", "D268CEDAB88BCC81A04EE9DFE5BEC563C7FEB7622E4311CF260B28E248229D0E");
            manifest.addProperty("text_mode", "phonokana");
            manifest.addProperty("reuse_before_inference", true);
            Path manifestPath = fixtureDir.resolve("manifest.json");
            Files.writeString(manifestPath, manifest.toString(), StandardCharsets.UTF_8);
            Path store = fixtureDir.resolve("store");
            FixedLineSpeechCacheStore.ingest(manifestPath, store);
            System.clearProperty(names[0]);
            System.setProperty(names[1], store.toString());
            System.setProperty(names[2], "shuna-qwen-phonokana");
            System.setProperty(names[3], "92641A8022D521EFD79A5DB45E952589B3F2B781680F9ABFCF26F075D37B86C6");
            System.setProperty(names[4], "D268CEDAB88BCC81A04EE9DFE5BEC563C7FEB7622E4311CF260B28E248229D0E");
            FixedLineSpeechCache.resetForTests();

            Method execute = SpeechService.class.getDeclaredMethod("executeSpeechBlocking",
                    String.class, String.class, int.class, String.class, String.class,
                    String.class, long.class, boolean.class);
            execute.setAccessible(true);
            boolean first = (Boolean) execute.invoke(null, TEXT, "warm_boot_return", 0,
                    "default", "+0%", "ja-JP", 0L, false);
            boolean duplicate = (Boolean) execute.invoke(null, TEXT, "warm_boot_return", 0,
                    "default", "+0%", "ja-JP", 0L, false);
            if (!first || !duplicate || SilentMixerProvider.getStartedClips() != 1) {
                throw new AssertionError("valid fixed line did not deliver exactly once: first="
                        + first + " duplicate=" + duplicate + " clips=" + SilentMixerProvider.getStartedClips());
            }

            // The default writer and reader roots must agree without an external
            // store property. Explicit properties remain supported for overrides.
            Path defaultStore = com.cielcompanion.util.ProjectPaths.root().resolve(Path.of("voice_cache", "Shuna"));
            FixedLineSpeechCacheStore.ingest(manifestPath, defaultStore);
            System.clearProperty(names[0]);
            System.clearProperty(names[1]);
            Path defaultHit = FixedLineSpeechCache.resolveVerifiedWavForTests(TEXT, "warm_boot_return", "ja-JP");
            if (defaultHit == null || !defaultHit.toAbsolutePath().normalize().startsWith(defaultStore.toAbsolutePath().normalize())) {
                throw new AssertionError("default voice_cache/Shuna root was not readable by the cache path: " + defaultHit);
            }
            deleteTree(defaultStore);

            System.setProperty(names[2], "wrong-voice");
            if (FixedLineSpeechCache.tryPlay(TEXT, "wrong-identity", "ja-JP") != FixedLineSpeechCache.Result.MISS) {
                throw new AssertionError("wrong voice identity was accepted");
            }
            System.setProperty(names[2], "shuna-qwen-phonokana");
            JsonObject wrongHash = JsonParser.parseString(Files.readString(manifestPath)).getAsJsonObject();
            wrongHash.addProperty("wav_sha256", "0".repeat(64));
            Path bad = fixtureDir.resolve("bad-manifest.json");
            Files.createDirectories(bad.getParent());
            Files.writeString(bad, wrongHash.toString(), StandardCharsets.UTF_8);
            System.setProperty(names[0], bad.toString());
            if (FixedLineSpeechCache.tryPlay(TEXT, "warm_boot_return", "ja-JP") != FixedLineSpeechCache.Result.MISS) {
                throw new AssertionError("wrong WAV hash was accepted");
            }
            Files.deleteIfExists(bad);
            System.setProperty(names[0], fixtureDir.resolve("missing-manifest.json").toString());
            if (FixedLineSpeechCache.tryPlay(TEXT, "warm_boot_return", "ja-JP") != FixedLineSpeechCache.Result.MISS) {
                throw new AssertionError("missing cache manifest was not treated as a miss");
            }
            System.out.println("PASS: production cache-first path delivered one valid clip; duplicate, identity, and hash controls were rejected safely");
        } finally {
            for (int i = 0; i < names.length; i++) {
                if (prior[i] == null) System.clearProperty(names[i]); else System.setProperty(names[i], prior[i]);
            }
            if (priorHome == null) System.clearProperty("user.home"); else System.setProperty("user.home", priorHome);
        }
    }

    private static void deleteTree(Path root) throws Exception {
        if (!Files.exists(root)) return;
        try (var walk = Files.walk(root)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); } catch (Exception e) { throw new RuntimeException(e); }
            });
        }
    }
}
