package com.cielcompanion.service;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.URI;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

/** One-shot real local Qwen acceptance; never opens the Java Sound mixer. */
public final class QwenRealSilentAcceptance {
    private static final String RUNNER_SHA = "2307290B5DD7D8A2C37975344627A10AF892393C8DCF9A565EBE49B3E4406847";
    private static final String MODEL_SHA = "92641A8022D521EFD79A5DB45E952589B3F2B781680F9ABFCF26F075D37B86C6";
    private static final String REFERENCE_SHA = "D268CEDAB88BCC81A04EE9DFE5BEC563C7FEB7622E4311CF260B28E248229D0E";

    public static void main(String[] args) throws Exception {
        Path runner = Path.of(System.getProperty("qwen.runner")).toAbsolutePath().normalize();
        Path model = Path.of(System.getProperty("qwen.model")).toAbsolutePath().normalize();
        Path reference = Path.of(System.getProperty("qwen.reference")).toAbsolutePath().normalize();
        Path root = Path.of(System.getProperty("ciel.root", ".")).toRealPath();
        Path log = root.resolve(".local").resolve("qwen-real-silent-runner.log");
        Files.createDirectories(log.getParent());
        requireHash(runner, RUNNER_SHA);
        requireHash(model, MODEL_SHA);
        requireHash(reference, REFERENCE_SHA);
        URI endpoint = URI.create(System.getProperty("qwen.endpoint", "http://127.0.0.1:5119"));
        java.util.concurrent.atomic.AtomicBoolean runnerStarted = new java.util.concurrent.atomic.AtomicBoolean();
        KoboldLocalTtsManager.Config config = new KoboldLocalTtsManager.Config(
                endpoint, runner, model, runner.getParent(),
                (command, directory) -> {
                    try {
                        Files.writeString(log, String.join("\n", command) + "\n",
                                java.nio.charset.StandardCharsets.UTF_8);
                        ProcessBuilder builder = new ProcessBuilder(command)
                                .directory(directory.toFile())
                                .redirectErrorStream(true)
                                .redirectOutput(log.toFile());
                        Process process = builder.start();
                        runnerStarted.set(true);
                        return new ProcessHandleAdapter(process);
                    } catch (Exception failure) {
                        try { Files.writeString(log, "launch-failed=" + failure, java.nio.charset.StandardCharsets.UTF_8,
                                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND); }
                        catch (Exception ignored) { }
                        throw failure;
                    }
                }, ignored -> runnerStarted.get() && KoboldLocalTtsManager.probeForTests(endpoint), () -> true,
                endpoint + "\u001f" + runner + "\u001f" + model + "\u001f" + reference);
        KoboldLocalTtsManager.setTestConfigForTests(config);
        java.util.concurrent.atomic.AtomicInteger sinkCalls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicLong firstAudioNanos = new java.util.concurrent.atomic.AtomicLong();
        AzureSpeechService.setProviderOutputSinkForTests((file, key, text) -> {
            if (file == null || !file.isFile() || file.length() < 64) {
                throw new AssertionError("real Qwen response was not a valid WAV");
            }
            sinkCalls.incrementAndGet();
            firstAudioNanos.compareAndSet(0L, System.nanoTime());
            return true;
        });
        long started = System.nanoTime();
        try {
            Settings.initialize();
            if (!KoboldLocalTtsService.isConfigured()) throw new AssertionError("profile did not configure Qwen");
            if (!KoboldLocalTtsManager.ensureReady()) throw new AssertionError("owned Qwen runner did not become ready");
            Method route = SpeechService.class.getDeclaredMethod("executeSpeechBlocking",
                    String.class, String.class, int.class, String.class, String.class,
                    String.class, long.class, boolean.class);
            route.setAccessible(true);
            boolean delivered = (Boolean) route.invoke(null, "Arigatou, one silent local test.",
                    "qwen-real-silent", 0, "default", "+0%", "en-US", 0L, false);
            if (!delivered || sinkCalls.get() != 1) {
                throw new AssertionError("real SpeechService delivery failed: delivered=" + delivered
                        + " sinkCalls=" + sinkCalls.get());
            }
            long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
            long audioMs = firstAudioNanos.get() == 0L ? -1L
                    : (firstAudioNanos.get() - started) / 1_000_000L;
            System.out.println("PASS: real managed Qwen silent delivery sinkCalls=1 elapsedMs=" + elapsedMs
                    + " firstAudioMs=" + audioMs + " runnerSha=" + RUNNER_SHA
                    + " modelSha=" + MODEL_SHA + " referenceSha=" + REFERENCE_SHA);
        } finally {
            AzureSpeechService.clearProviderOutputSinkForTests();
            KoboldLocalTtsManager.shutdown();
            KoboldLocalTtsManager.clearTestConfigForTests();
        }
    }

    private static void requireHash(Path path, String expected) throws Exception {
        if (!Files.isRegularFile(path)) throw new IllegalStateException("missing asset: " + path);
        try (var input = Files.newInputStream(path)) {
            var digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[1024 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) if (read > 0) digest.update(buffer, 0, read);
            String actual = HexFormat.of().formatHex(digest.digest());
            if (!expected.equalsIgnoreCase(actual)) throw new SecurityException("asset hash mismatch: " + path);
        }
    }

    private static final class ProcessHandleAdapter implements KoboldLocalTtsManager.ProcessHandleLike {
        private final Process process;
        ProcessHandleAdapter(Process process) { this.process = process; }
        @Override public boolean isAlive() { return process.isAlive(); }
        @Override public void destroy() { process.destroy(); }
        @Override public void destroyTree() { process.destroy(); }
    }
}
