package com.cielcompanion.service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.security.MessageDigest;

/** Deterministic provider-boundary regression; no TTS, network, or audio calls. */
public final class SpeechCancellationRegression {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static List<String> simulatedChain(long taskGeneration, long currentGeneration,
                                               boolean interrupted, boolean qwenCancelled) {
        List<String> calls = new ArrayList<>();
        calls.add("qwen");
        if (qwenCancelled && SpeechService.shouldAbortProviderFallback(
                taskGeneration, currentGeneration, interrupted)) return calls;
        calls.add("azure");
        return calls;
    }

    private static boolean invokeProductionChain() throws Exception {
        Method method = SpeechService.class.getDeclaredMethod("executeSpeechBlocking",
                String.class, String.class, int.class, String.class, String.class,
                String.class, long.class, boolean.class);
        method.setAccessible(true);
        return (Boolean) method.invoke(null, "cancel-boundary-regression", "cancel-boundary",
                0, "default", "+0%", "en-US", 0L, false);
    }

    private static String sha256(Path file) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file));
        StringBuilder out = new StringBuilder();
        for (byte value : digest) out.append(String.format("%02x", value));
        return out.toString();
    }

    private static void cacheCancellationDoesNotDeduplicate() throws Exception {
        Path root = Files.createTempDirectory("ciel-cache-cancel-");
        String[] propertyNames = {
                "ciel.root", "ciel.fixedLineCacheManifest", "ciel.fixedLineCache.voiceId",
                "ciel.fixedLineCache.modelSha256", "ciel.fixedLineCache.referenceSha256"
        };
        String[] previous = new String[propertyNames.length];
        for (int i = 0; i < propertyNames.length; i++) previous[i] = System.getProperty(propertyNames[i]);
        try {
            Path wav = root.resolve("line.wav");
            AudioFormat format = new AudioFormat(24_000, 16, 1, true, false);
            byte[] pcm = new byte[2_400 * 2];
            try (AudioInputStream audio = new AudioInputStream(
                    new java.io.ByteArrayInputStream(pcm), format, 2_400)) {
                AudioSystem.write(audio, AudioFileFormat.Type.WAVE, wav.toFile());
            }
            String key = "cancel.cache.1";
            String spoken = "A verified cached cancellation line.";
            String manifest = "{\"entries\":[{"
                    + "\"line_id\":\"" + key + "\","
                    + "\"text\":\"" + spoken + "\","
                    + "\"wav\":\"line.wav\","
                    + "\"wav_sha256\":\"" + sha256(wav) + "\","
                    + "\"format\":\"PCM16 mono 24000 Hz\","
                    + "\"voice_id\":\"voice\","
                    + "\"text_mode\":\"phonokana\","
                    + "\"provider\":\"qwen-local\","
                    + "\"reuse_before_inference\":true,"
                    + "\"model_sha256\":\"model\","
                    + "\"reference_sha256\":\"reference\","
                    + "\"language\":\"en-US\"}]}";
            Path manifestFile = root.resolve("current.json");
            Files.writeString(manifestFile, manifest);
            System.setProperty("ciel.root", root.toString());
            System.setProperty("ciel.fixedLineCacheManifest", manifestFile.toString());
            System.setProperty("ciel.fixedLineCache.voiceId", "voice");
            System.setProperty("ciel.fixedLineCache.modelSha256", "model");
            System.setProperty("ciel.fixedLineCache.referenceSha256", "reference");
            FixedLineSpeechCache.resetForTests();

            AzureSpeechService.setProviderOutputSinkForTests((file, cacheKey, text) -> {
                Thread.currentThread().interrupt();
                return true;
            });
            check(FixedLineSpeechCache.tryPlay(spoken, key, "en-US") == FixedLineSpeechCache.Result.MISS,
                    "interrupted cache playback was marked finished");
            Thread.interrupted();

            AzureSpeechService.setProviderOutputSinkForTests((file, cacheKey, text) -> true);
            check(FixedLineSpeechCache.tryPlay(spoken, key, "en-US") == FixedLineSpeechCache.Result.HIT,
                    "cache did not remain eligible after interrupted playback");
            check(FixedLineSpeechCache.tryPlay(spoken, key, "en-US") == FixedLineSpeechCache.Result.DUPLICATE,
                    "successful cache playback was not deduplicated");
        } finally {
            AzureSpeechService.clearProviderOutputSinkForTests();
            FixedLineSpeechCache.resetForTests();
            for (int i = 0; i < propertyNames.length; i++) {
                if (previous[i] == null) System.clearProperty(propertyNames[i]);
                else System.setProperty(propertyNames[i], previous[i]);
            }
            try (var files = Files.walk(root)) {
                for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        check(!SpeechService.shouldAbortProviderFallback(4, 4, false), "valid generation aborted");
        check(SpeechService.shouldAbortProviderFallback(4, 5, false), "stale generation continued");
        check(SpeechService.shouldAbortProviderFallback(4, 4, true), "interrupted task continued");

        check(simulatedChain(4, 5, false, true).equals(List.of("qwen")),
                "cancelled Qwen crossed into Azure");
        check(simulatedChain(4, 4, false, false).equals(List.of("qwen", "azure")),
                "ordinary Qwen failure lost legitimate fallback");
        check(simulatedChain(4, 4, true, true).equals(List.of("qwen")),
                "interrupt crossed fallback boundary");

        AtomicInteger qwenCalls = new AtomicInteger();
        AtomicInteger azureCalls = new AtomicInteger();
        SpeechService.setProviderHooksForTests(new SpeechService.ProviderHooks() {
            @Override public boolean qwenPrimary() { return true; }
            @Override public boolean qwenConfigured() { return true; }
            @Override public boolean qwenSpeak(String text) {
                qwenCalls.incrementAndGet();
                Thread.currentThread().interrupt();
                return false;
            }
            @Override public boolean azureAvailable() { return true; }
            @Override public boolean azureSpeak(String text, String key, String style, String pitch, String langCode) {
                azureCalls.incrementAndGet();
                return true;
            }
        });
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        PrintStream original = System.out;
        boolean cancelled;
        try {
            System.setOut(new PrintStream(captured));
            cancelled = invokeProductionChain();
        } finally {
            System.setOut(original);
            Thread.interrupted();
            SpeechService.setProviderHooksForTests(null);
        }
        String cancelledOutput = captured.toString();
        check(!cancelled && qwenCalls.get() == 1 && azureCalls.get() == 0,
                "actual interrupted Qwen path reached a later provider");
        check(cancelledOutput.contains("status=cancelled")
                        && !cancelledOutput.contains("status=completed")
                        && !cancelledOutput.contains("all-providers-unavailable"),
                "cancelled path emitted a false completion/failure receipt: " + cancelledOutput);

        qwenCalls.set(0);
        azureCalls.set(0);
        SpeechService.setProviderHooksForTests(new SpeechService.ProviderHooks() {
            @Override public boolean qwenPrimary() { return true; }
            @Override public boolean qwenConfigured() { return true; }
            @Override public boolean qwenSpeak(String text) { qwenCalls.incrementAndGet(); return false; }
            @Override public boolean azureAvailable() { return true; }
            @Override public boolean azureSpeak(String text, String key, String style, String pitch, String langCode) {
                azureCalls.incrementAndGet();
                return true;
            }
        });
        try {
            check(invokeProductionChain() && qwenCalls.get() == 1 && azureCalls.get() == 1,
                    "ordinary Qwen failure did not retain Azure fallback");
        } finally {
            SpeechService.setProviderHooksForTests(null);
        }

        Path source = Path.of("src/main/java/com/cielcompanion/service/SpeechService.java");
        String text = Files.readString(source);
        int qwen = text.indexOf("providerHooksForTests.qwenSpeak(qwenText)");
        int guard = text.indexOf("abortSpeechAfterCancellation(taskGeneration)", qwen);
        int azure = text.indexOf("providerHooksForTests.azureSpeak", qwen);
        check(qwen >= 0 && guard > qwen && guard < azure,
                "production source lacks a Qwen-to-provider cancellation boundary");
        check(text.indexOf("FixedLineSpeechCache.Result.HIT") < qwen,
                "fixed-line cache preflight moved behind Qwen");
        check(text.contains("catch (InterruptedException interrupted)")
                        && text.contains("Thread.currentThread().interrupt();"),
                "Qwen interrupt is not restored at the renderer boundary");
        check(text.contains("playProviderWavFile(fallbackWav, \"SapiFallback\", false, text)")
                        && text.contains("abortSpeechAfterCancellation(taskGeneration)"),
                "SAPI playback lacks a post-return cancellation guard");
        cacheCancellationDoesNotDeduplicate();

        System.out.println("Speech cancellation regressions passed: interrupted Qwen/cache/SAPI stop receipts, ordinary failure falls back, cache remains first.");
    }
}
