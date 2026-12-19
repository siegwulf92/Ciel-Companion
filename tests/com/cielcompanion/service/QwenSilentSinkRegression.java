package com.cielcompanion.service;

import com.sun.net.httpserver.HttpServer;
import com.google.gson.JsonObject;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.lang.reflect.Method;

/**
 * Isolated production-route acceptance: Qwen output is delivered through an
 * injected in-memory sink, while the default Azure mixer path is never called.
 */
public final class QwenSilentSinkRegression {
    public static void main(String[] args) throws Exception {
        Path root = Path.of(System.getProperty("ciel.root", ".")).toRealPath();
        Path scratch = Files.createTempDirectory(root, ".qwen-silent-sink-");
        HttpServer server = null;
        FakeProcess process = new FakeProcess();
        AtomicBoolean launched = new AtomicBoolean();
        AtomicInteger requests = new AtomicInteger();
        AtomicInteger sinkCalls = new AtomicInteger();
        try {
            byte[] wav = wavBytes();
            // The disposable profile is prepared before this JVM starts; keep
            // its endpoint deterministic while still binding loopback only.
            int port = Integer.parseInt(System.getProperty("test.port", "5119"));
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
            server.createContext("/v1/audio/speech", exchange -> {
                int request = requests.incrementAndGet();
                byte[] body = request == 1 ? wav : new byte[0];
                int status = request == 1 ? 200 : 503;
                exchange.sendResponseHeaders(status, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
            });
            server.start();
            URI endpoint = URI.create("http://127.0.0.1:" + port);
            Path runner = scratch.resolve("runner.exe");
            Path model = scratch.resolve("model.gguf");
            Path referenceDirectory = Path.of(System.getProperty("test.reference.dir",
                    root.resolve(".qwen-test-reference").toString())).toAbsolutePath().normalize();
            Files.createDirectories(referenceDirectory);
            Path reference = referenceDirectory.resolve("reference.wav");
            Files.writeString(runner, "test-runner", StandardCharsets.UTF_8);
            Files.writeString(model, "test-model", StandardCharsets.UTF_8);
            Files.write(reference, wav);

            KoboldLocalTtsManager.Config config = new KoboldLocalTtsManager.Config(
                    endpoint, runner, model, scratch,
                    (command, directory) -> { launched.set(true); return process; },
                    ignored -> launched.get(),
                    () -> true, "silent-sink-profile");
            KoboldLocalTtsManager.setTestConfigForTests(config);
            AzureSpeechService.setProviderOutputSinkForTests((file, key, text) -> {
                if (file == null || !file.isFile()) throw new AssertionError("sink received no WAV");
                if (file.length() < 64) throw new AssertionError("sink received invalid WAV");
                sinkCalls.incrementAndGet();
                return true;
            });
            sinkIsolationRegression(reference.toFile());
            Settings.initialize();

            if (KoboldLocalTtsService.speak("fresh qwen line")
                    || sinkCalls.get() != 0) {
                // The first call must warm asynchronously; it must not block or
                // claim delivery before the owned helper is ready.
                throw new AssertionError("cold request did not fail closed");
            }
            long deadline = System.nanoTime() + 2_000_000_000L;
            while (System.nanoTime() < deadline && !KoboldLocalTtsManager.requestReady()) {
                Thread.sleep(10L);
            }
            if (!KoboldLocalTtsManager.requestReady()) throw new AssertionError("owned helper never became ready");

            boolean delivered = invokeSpeechRoute("fresh qwen line", "qwen-fresh");
            if (!delivered || requests.get() != 1 || sinkCalls.get() != 1) {
                throw new AssertionError("Qwen production route did not deliver exactly once to sink: delivered="
                        + delivered + " requests=" + requests.get() + " sink=" + sinkCalls.get()
                        + " configured=" + KoboldLocalTtsService.isConfigured());
            }
            // Exercise the adapter's failed request directly so the test does
            // not invoke the platform SAPI fallback or create a second output
            // device. The full SpeechService route was used for the success.
            if (KoboldLocalTtsService.speak("failing qwen line") || requests.get() != 2 || sinkCalls.get() != 1) {
                throw new AssertionError("HTTP failure bypassed the single silent fallback boundary");
            }

            fixedLineDedupe(root, scratch, wav, sinkCalls);
            System.out.println("PASS: Qwen route used owned helper and in-memory sink; 503 failed closed; fixed-line duplicate suppressed");
        } finally {
            AzureSpeechService.clearProviderOutputSinkForTests();
            KoboldLocalTtsManager.shutdown();
            KoboldLocalTtsManager.clearTestConfigForTests();
            if (server != null) server.stop(0);
            deleteTree(scratch);
        }
    }

    private static void sinkIsolationRegression(File wav) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger left = new AtomicInteger();
        AtomicInteger right = new AtomicInteger();
        try {
            var first = pool.submit(() -> {
                start.await();
                AzureSpeechService.setProviderOutputSinkForTests((file, key, text) -> {
                    if (!"left".equals(key)) throw new AssertionError("left sink saw another request");
                    left.incrementAndGet(); return true;
                });
                try { return AzureSpeechService.playProviderWavFile(wav, "left", false, "left"); }
                finally { AzureSpeechService.clearProviderOutputSinkForTests(); }
            });
            var second = pool.submit(() -> {
                start.await();
                AzureSpeechService.setProviderOutputSinkForTests((file, key, text) -> {
                    if (!"right".equals(key)) throw new AssertionError("right sink saw another request");
                    right.incrementAndGet(); return true;
                });
                try { return AzureSpeechService.playProviderWavFile(wav, "right", false, "right"); }
                finally { AzureSpeechService.clearProviderOutputSinkForTests(); }
            });
            start.countDown();
            if (!first.get() || !second.get() || left.get() != 1 || right.get() != 1) {
                throw new AssertionError("request-scoped sinks crossed concurrent calls");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static boolean invokeSpeechRoute(String text, String key) throws Exception {
        Method method = SpeechService.class.getDeclaredMethod("executeSpeechBlocking",
                String.class, String.class, int.class, String.class, String.class,
                String.class, long.class, boolean.class);
        method.setAccessible(true);
        return (Boolean) method.invoke(null, text, key, 0, "default", "+0%", "en-US", 0L, false);
    }

    private static void fixedLineDedupe(Path root, Path scratch, byte[] wav, AtomicInteger sinkCalls) throws Exception {
        Path cache = scratch.resolve("cache");
        Files.createDirectories(cache);
        Path line = cache.resolve("line.wav");
        Files.write(line, wav);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(wav));
        JsonObject manifest = new JsonObject();
        manifest.addProperty("voice_id", "test-voice");
        manifest.addProperty("line_id", "dedupe-line");
        manifest.addProperty("text", "テスト");
        manifest.addProperty("wav", root.relativize(line).toString().replace('\\', '/'));
        manifest.addProperty("wav_sha256", digest);
        manifest.addProperty("format", "PCM16 mono 24000 Hz");
        manifest.addProperty("model_sha256", "1".repeat(64));
        manifest.addProperty("reference_sha256", "2".repeat(64));
        manifest.addProperty("text_mode", "phonokana");
        manifest.addProperty("reuse_before_inference", true);
        Path manifestPath = cache.resolve("current.json");
        Files.writeString(manifestPath, manifest.toString(), StandardCharsets.UTF_8);
        String[] keys = {"ciel.fixedLineCacheManifest", "ciel.fixedLineCache.voiceId",
                "ciel.fixedLineCache.modelSha256", "ciel.fixedLineCache.referenceSha256"};
        String[] prior = new String[keys.length];
        try {
            for (int i = 0; i < keys.length; i++) { prior[i] = System.getProperty(keys[i]); }
            System.setProperty(keys[0], manifestPath.toString());
            System.setProperty(keys[1], "test-voice");
            System.setProperty(keys[2], "1".repeat(64));
            System.setProperty(keys[3], "2".repeat(64));
            FixedLineSpeechCache.resetForTests();
            int before = sinkCalls.get();
            if (FixedLineSpeechCache.tryPlay("テスト", "dedupe-line", "ja-JP") != FixedLineSpeechCache.Result.HIT) {
                throw new AssertionError("fixed-line cache did not hit");
            }
            if (FixedLineSpeechCache.tryPlay("テスト", "dedupe-line", "ja-JP") != FixedLineSpeechCache.Result.DUPLICATE) {
                throw new AssertionError("fixed-line duplicate was not suppressed");
            }
            if (sinkCalls.get() != before + 1) throw new AssertionError("fixed-line sink was called more than once");
        } finally {
            for (int i = 0; i < keys.length; i++) {
                if (prior[i] == null) System.clearProperty(keys[i]); else System.setProperty(keys[i], prior[i]);
            }
            FixedLineSpeechCache.resetForTests();
        }
    }

    private static byte[] wavBytes() throws Exception {
        byte[] pcm = new byte[4_800];
        AudioFormat format = new AudioFormat(24_000f, 16, 1, true, false);
        try (AudioInputStream audio = new AudioInputStream(new ByteArrayInputStream(pcm), format,
                pcm.length / format.getFrameSize());
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            AudioSystem.write(audio, AudioFileFormat.Type.WAVE, out);
            return out.toByteArray();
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

    private static final class FakeProcess implements KoboldLocalTtsManager.ProcessHandleLike {
        private boolean alive = true;
        @Override public boolean isAlive() { return alive; }
        @Override public void destroy() { alive = false; }
    }
}
