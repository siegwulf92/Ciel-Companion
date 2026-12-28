package com.cielcompanion.service;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.lang.reflect.Method;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;

/** Production SpeechService call-path test with no runner, cloud, or physical audio. */
public final class ResourcePressureCacheOnlyRegression {
    private static final String TEXT = "ウェルカム バック。エヴリスィング イズ レディ、ジャスト ハウ ユー ライク イット。シャル ウィー。";
    private static final String RESOURCE_WARNING_KEY = "alert.resource.pressure";
    private static final String RESOURCE_WARNING_TEXT =
            "システム リソース ガ タカクナッテ イマス。 ヒツヨウ ニ オウジテ オプショナル リソース オ リリース シマス。";

    public static void main(String[] args) throws Exception {
        Path root = requireOwnedTempRoot();
        Path home = root.resolve("user-home");
        Files.createDirectories(home);
        String priorHome = System.getProperty("user.home");
        String[] names = {"ciel.fixedLineCacheManifest", "ciel.fixedLineCacheStore", "ciel.fixedLineCache.voiceId",
                "ciel.fixedLineCache.modelSha256", "ciel.fixedLineCache.referenceSha256"};
        String[] prior = new String[names.length];
        try {
            if (!root.equals(com.cielcompanion.util.ProjectPaths.root())) {
                throw new AssertionError("ProjectPaths root was not the exclusively-created test root");
            }
            System.setProperty("user.home", home.toString());
            Files.createDirectories(home.resolve(".cielcompanion"));
            Files.writeString(home.resolve(".cielcompanion/profile.properties"),
                    "ciel.tts.primaryProvider=breeze\n"
                            + "ciel.fixedLineCache.voiceId=shuna-qwen-phonokana\n"
                            + "ciel.localTts.koboldModelSha256=92641A8022D521EFD79A5DB45E952589B3F2B781680F9ABFCF26F075D37B86C6\n"
                            + "ciel.localTts.referenceSha256=D268CEDAB88BCC81A04EE9DFE5BEC563C7FEB7622E4311CF260B28E248229D0E\n",
                    StandardCharsets.UTF_8);
            Settings.initialize();
            boolean inventoryMatch = ShunaFixedLineCatalog.linesForTests().stream()
                    .anyMatch(line -> RESOURCE_WARNING_KEY.equals(line.key())
                            && RESOURCE_WARNING_TEXT.equals(line.text()));
            if (!inventoryMatch) throw new AssertionError("resource warning missing from Shuna prewarm inventory");
            Path fixtureDir = root.resolve("fixture").normalize();
            Files.createDirectories(fixtureDir);
            Path sourceWav = fixtureDir.resolve("warm_boot_return.wav");
            writeSyntheticWav(sourceWav);
            String wavHash = sha256(sourceWav);
            JsonObject manifest = new JsonObject();
            manifest.addProperty("voice_id", "shuna-qwen-phonokana");
            manifest.addProperty("line_id", "warm_boot_return");
            manifest.addProperty("text", TEXT);
            manifest.addProperty("wav", sourceWav.toString());
            manifest.addProperty("wav_sha256", wavHash);
            manifest.addProperty("format", "PCM16 mono 24000 Hz");
            manifest.addProperty("model_sha256", "92641A8022D521EFD79A5DB45E952589B3F2B781680F9ABFCF26F075D37B86C6");
            manifest.addProperty("reference_sha256", "D268CEDAB88BCC81A04EE9DFE5BEC563C7FEB7622E4311CF260B28E248229D0E");
            manifest.addProperty("text_mode", "phonokana");
            manifest.addProperty("provider", "qwen-local");
            manifest.addProperty("language", "ja-JP");
            manifest.addProperty("reuse_before_inference", true);
            Path manifestPath = fixtureDir.resolve("manifest.json");
            Files.writeString(manifestPath, manifest.toString(), StandardCharsets.UTF_8);
            Path store = fixtureDir.resolve("store");
            FixedLineSpeechCacheStore.ingest(manifestPath, store);
            System.clearProperty(names[0]);
            System.setProperty(names[1], store.toString());
            // Profile-backed identity must work without -D overrides so the
            // installed cache consumer can serve a desktop clip before any
            // local runner is ready.
            System.clearProperty(names[2]);
            System.clearProperty(names[3]);
            System.clearProperty(names[4]);
            FixedLineSpeechCache.resetForTests();
            AtomicInteger sinkCalls = new AtomicInteger();
            AzureSpeechService.setProviderOutputSinkForTests((file, key, speechText) -> {
                if (file == null || !file.isFile()) throw new AssertionError("cache sink received no WAV");
                sinkCalls.incrementAndGet();
                return true;
            });

            Method execute = SpeechService.class.getDeclaredMethod("executeSpeechBlocking",
                    String.class, String.class, int.class, String.class, String.class,
                    String.class, long.class, boolean.class);
            execute.setAccessible(true);
            boolean first = (Boolean) execute.invoke(null, TEXT, "warm_boot_return", 0,
                    "default", "+0%", "ja-JP", 0L, false);
            boolean duplicate = (Boolean) execute.invoke(null, TEXT, "warm_boot_return", 0,
                    "default", "+0%", "ja-JP", 0L, false);
            if (!first || !duplicate || sinkCalls.get() != 1) {
                throw new AssertionError("valid fixed line did not deliver exactly once: first="
                        + first + " duplicate=" + duplicate + " sinkCalls=" + sinkCalls.get());
            }

            FixedLineSpeechCache.resetForTests();
            AtomicBoolean firstCheck = new AtomicBoolean(true);
            FixedLineSpeechCache.Result blocked = FixedLineSpeechCache.tryPlayCachedOnly(
                    TEXT, "warm_boot_return", "ja-JP", () -> firstCheck.getAndSet(false));
            if (blocked != FixedLineSpeechCache.Result.BLOCKED || sinkCalls.get() != 1) {
                throw new AssertionError("last-moment cache safety gate did not block playback");
            }

            FixedLineSpeechCache.resetForTests();
            if (FixedLineSpeechCache.tryPlayCachedOnly(TEXT, "warm_boot_return", "ja-JP")
                    != FixedLineSpeechCache.Result.HIT
                    || FixedLineSpeechCache.tryPlayCachedOnly(TEXT, "warm_boot_return", "ja-JP")
                    != FixedLineSpeechCache.Result.DUPLICATE
                    || sinkCalls.get() != 2) {
                throw new AssertionError("public cache-only boundary did not deliver one verified clip");
            }

            // Explicit -D identity remains an override for diagnostics and
            // isolated operators, but is not required by normal startup.
            System.setProperty(names[2], "shuna-qwen-phonokana");
            System.setProperty(names[3], "92641A8022D521EFD79A5DB45E952589B3F2B781680F9ABFCF26F075D37B86C6");
            System.setProperty(names[4], "D268CEDAB88BCC81A04EE9DFE5BEC563C7FEB7622E4311CF260B28E248229D0E");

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

            Path outside = Files.createTempFile(root.getParent(), "ciel-fixed-cache-outside-sentinel-", ".txt");
            Files.writeString(outside, "sentinel", StandardCharsets.UTF_8);
            try {
                System.clearProperty(names[0]);
                System.setProperty(names[1], outside.toString());
                if (FixedLineSpeechCache.resolveVerifiedWavForTests(TEXT, "warm_boot_return", "ja-JP") != null) {
                    throw new AssertionError("outside cache root was accepted");
                }
                if (!"sentinel".equals(Files.readString(outside, StandardCharsets.UTF_8))) {
                    throw new AssertionError("outside sentinel changed");
                }
            } finally {
                System.clearProperty(names[1]);
                Files.deleteIfExists(outside);
            }

            System.setProperty(names[2], "wrong-voice");
            if (FixedLineSpeechCache.tryPlayCachedOnly(TEXT, "wrong-identity", "ja-JP") != FixedLineSpeechCache.Result.MISS) {
                throw new AssertionError("wrong voice identity was accepted");
            }
            System.setProperty(names[2], "shuna-qwen-phonokana");
            JsonObject wrongHash = JsonParser.parseString(Files.readString(manifestPath)).getAsJsonObject();
            wrongHash.addProperty("wav_sha256", "0".repeat(64));
            Path bad = fixtureDir.resolve("bad-manifest.json");
            Files.createDirectories(bad.getParent());
            Files.writeString(bad, wrongHash.toString(), StandardCharsets.UTF_8);
            System.setProperty(names[0], bad.toString());
            if (FixedLineSpeechCache.tryPlayCachedOnly(TEXT, "warm_boot_return", "ja-JP") != FixedLineSpeechCache.Result.MISS) {
                throw new AssertionError("wrong WAV hash was accepted");
            }
            Files.deleteIfExists(bad);
            System.setProperty(names[0], fixtureDir.resolve("missing-manifest.json").toString());
            if (FixedLineSpeechCache.tryPlayCachedOnly(TEXT, "warm_boot_return", "ja-JP") != FixedLineSpeechCache.Result.MISS) {
                throw new AssertionError("missing cache manifest was not treated as a miss");
            }
            if (sinkCalls.get() != 2) {
                throw new AssertionError("cache misses invoked the audio boundary");
            }
            System.out.println("PASS: production cache-first path delivered one valid clip; duplicate, identity, and hash controls were rejected safely");
        } finally {
            AzureSpeechService.clearProviderOutputSinkForTests();
            for (int i = 0; i < names.length; i++) {
                if (prior[i] == null) System.clearProperty(names[i]); else System.setProperty(names[i], prior[i]);
            }
            if (priorHome == null) System.clearProperty("user.home"); else System.setProperty("user.home", priorHome);
        }
    }

    private static Path requireOwnedTempRoot() throws Exception {
        String configured = System.getProperty("ciel.root", "").trim();
        if (configured.isBlank()) throw new AssertionError("-Dciel.root must point to a fresh temp test root");
        Path root = Path.of(configured).toAbsolutePath().normalize();
        Path temp = Path.of(System.getProperty("java.io.tmpdir")).toRealPath();
        if (!root.getParent().equals(temp)
                || root.getFileName() == null
                || !root.getFileName().toString().startsWith("ciel-fixed-cache-root-")) {
            throw new AssertionError("ciel.root is not an exclusively-created temp root: " + root);
        }
        if (Files.exists(root)) throw new AssertionError("test root must not exist before the regression starts: " + root);
        Files.createDirectory(root);
        return root;
    }

    private static void writeSyntheticWav(Path target) throws Exception {
        AudioFormat format = new AudioFormat(24_000f, 16, 1, true, false);
        byte[] pcm = new byte[24_000 / 10 * 2];
        try (AudioInputStream stream = new AudioInputStream(new ByteArrayInputStream(pcm), format, pcm.length / 2L)) {
            AudioSystem.write(stream, AudioFileFormat.Type.WAVE, target.toFile());
        }
    }

    private static String sha256(Path file) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }
}
