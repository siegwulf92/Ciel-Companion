package com.cielcompanion.service;

import com.google.gson.JsonObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import com.cielcompanion.util.ProjectPaths;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Optional loopback-only Qwen3-TTS adapter served by KoboldCpp. */
public final class KoboldLocalTtsService {
    private static final long MAX_WAV_BYTES = 16L * 1024L * 1024L;
    private static final AtomicBoolean PREWARM_IN_FLIGHT = new AtomicBoolean();
    private KoboldLocalTtsService() {}

    public static boolean isConfigured() {
        if (!Settings.isLocalTtsKoboldEnabled()) return false;
        try {
            URI uri = URI.create(Settings.getLocalTtsKoboldEndpoint());
            String host = uri.getHost();
            return ("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host) || "::1".equals(host))
                    && Files.isRegularFile(referenceFile());
        } catch (Exception ignored) {
            return false;
        }
    }

    public static boolean speak(String text) {
        Path wav = null;
        try {
            byte[] audio = generateWav(text);
            if (audio == null) return false;
            Files.createDirectories(Path.of(".local"));
            wav = Path.of(".local", "qwen-local-" + UUID.randomUUID() + ".wav");
            Files.write(wav, audio);
            boolean played = AzureSpeechService.playProviderWavFile(wav.toFile(), "QwenLocal", false, text);
            System.out.println("[Local Qwen TTS] " + (played ? "completed" : "failed") + " voice="
                    + Settings.getLocalTtsReferenceFileName());
            return played;
        } catch (Exception failure) {
            System.out.println("[Local Qwen TTS] Failed reason=" + failure.getClass().getSimpleName());
            return false;
        } finally {
            if (wav != null) try { Files.deleteIfExists(wav); } catch (Exception ignored) { wav.toFile().deleteOnExit(); }
        }
    }

    /** Generate validated local WAV bytes without playing them. */
    static byte[] generateWav(String text) {
        return generateWav(text, normalReadTimeoutMillis(text), false);
    }

    /** Background fixed-line renders get a generous bounded budget. */
    static byte[] generateWavForPrewarm(String text) {
        if (!PREWARM_IN_FLIGHT.compareAndSet(false, true)) {
            System.out.println("[Local Qwen TTS] skipped reason=prewarm-already-in-flight");
            return null;
        }
        try {
            return generateWav(text, backgroundReadTimeoutMillis(text), true);
        } finally {
            PREWARM_IN_FLIGHT.set(false);
        }
    }

    static long backgroundReadTimeoutMillisForTests(String text) {
        return backgroundReadTimeoutMillis(text);
    }

    private static long normalReadTimeoutMillis(String text) {
        return Math.max(30_000L, Math.min(180_000L,
                SpeechService.estimateSpeechDuration(text) + 30_000L));
    }

    private static long backgroundReadTimeoutMillis(String text) {
        long estimate = Math.max(1_000L, SpeechService.estimateSpeechDuration(text));
        // Fixed-line generation is deliberately background-only: allow a
        // measured slow CPU render to finish, but keep an absolute cap.
        return Math.min(180_000L, Math.max(120_000L, estimate * 8L + 30_000L));
    }

    private static byte[] generateWav(String text, long readTimeout, boolean background) {
        if (!isConfigured() || text == null || text.isBlank()) return null;
        if (!KoboldLocalTtsManager.requestReady()) {
            System.out.println("[Local Qwen TTS] skipped reason=runner-not-ready");
            return null;
        }
        HttpURLConnection connection = null;
        long startedNanos = System.nanoTime();
        try {
            URI endpoint = URI.create(Settings.getLocalTtsKoboldEndpoint().replaceAll("/+$", "") + "/v1/audio/speech");
            connection = (HttpURLConnection) endpoint.toURL().openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(1_500);
            connection.setReadTimeout((int) readTimeout);
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            JsonObject body = new JsonObject();
            body.addProperty("model", "qwen3-tts");
            body.addProperty("input", text);
            body.addProperty("voice", Settings.getLocalTtsReferenceFileName());
            body.addProperty("language", "en");
            body.addProperty("response_format", "wav");
            try (OutputStream out = connection.getOutputStream()) {
                out.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            long headerStartedNanos = System.nanoTime();
            int status = connection.getResponseCode();
            long headerMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - headerStartedNanos);
            InputStream response = status >= 200 && status < 300
                    ? connection.getInputStream() : connection.getErrorStream();
            long deadlineNanos = startedNanos + TimeUnit.MILLISECONDS.toNanos(readTimeout);
            byte[] audio = response == null ? new byte[0] : readAll(response, deadlineNanos, MAX_WAV_BYTES);
            if (status < 200 || status >= 300 || audio.length < 64) {
                System.out.println("[Local Qwen TTS] Failed status=" + status
                        + " reason=empty-or-http mode=" + (background ? "prewarm" : "speech"));
                return null;
            }
            if (background) {
                long totalMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
                System.out.println("[Local Qwen TTS] prewarm response=accepted budget_ms=" + readTimeout
                        + " header_ms=" + headerMillis + " total_ms=" + totalMillis);
            }
            return audio;
        } catch (Exception failure) {
            System.out.println("[Local Qwen TTS] Failed reason=" + failure.getClass().getSimpleName());
            return null;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static Path referenceFile() {
        return LocalTtsProfile.resolveReferenceFile(Settings.getLocalTtsReferenceFileName());
    }

    private static byte[] readAll(InputStream input, long deadlineNanos, long maxBytes) throws Exception {
        try (InputStream in = input; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                if (System.nanoTime() > deadlineNanos) throw new TimeoutException("tts-total-deadline");
                if (read > 0) {
                    if ((long) out.size() + read > maxBytes) throw new IOException("tts-response-too-large");
                    out.write(buffer, 0, read);
                }
            }
            if (System.nanoTime() > deadlineNanos) throw new TimeoutException("tts-total-deadline");
            return out.toByteArray();
        }
    }
}
