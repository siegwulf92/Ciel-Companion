package com.cielcompanion.service;

import com.google.gson.JsonObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import com.cielcompanion.util.ProjectPaths;
import java.util.UUID;

/** Optional loopback-only Qwen3-TTS adapter served by KoboldCpp. */
public final class KoboldLocalTtsService {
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
        if (!isConfigured() || text == null || text.isBlank()) return false;
        if (!KoboldLocalTtsManager.requestReady()) {
            System.out.println("[Local Qwen TTS] skipped reason=runner-not-ready");
            return false;
        }
        HttpURLConnection connection = null;
        Path wav = null;
        try {
            URI endpoint = URI.create(Settings.getLocalTtsKoboldEndpoint().replaceAll("/+$", "") + "/v1/audio/speech");
            connection = (HttpURLConnection) endpoint.toURL().openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(1_500);
            long readTimeout = Math.max(30_000L, Math.min(180_000L,
                    SpeechService.estimateSpeechDuration(text) + 30_000L));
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
            int status = connection.getResponseCode();
            InputStream response = status >= 200 && status < 300
                    ? connection.getInputStream() : connection.getErrorStream();
            byte[] audio = response == null ? new byte[0] : readAll(response);
            if (status < 200 || status >= 300 || audio.length < 64) {
                System.out.println("[Local Qwen TTS] Failed status=" + status + " reason=empty-or-http");
                return false;
            }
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
            if (connection != null) connection.disconnect();
        }
    }

    private static Path referenceFile() {
        String configured = Settings.getLocalTtsReferenceDirectory();
        Path directory = Path.of(configured == null || configured.isBlank() ? "Music" : configured);
        if (!directory.isAbsolute()) {
            // Keep the owner default in the user's Music folder while allowing
            // an explicitly configured isolated lab directory on either PC.
            if ("Music".equalsIgnoreCase(configured)) {
                directory = Path.of(System.getProperty("user.home", ""), "Music");
            } else {
                directory = ProjectPaths.root().resolve(directory).normalize();
            }
        }
        return directory.resolve(Settings.getLocalTtsReferenceFileName()).normalize();
    }

    private static byte[] readAll(InputStream input) throws Exception {
        try (InputStream in = input; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) >= 0) if (read > 0) out.write(buffer, 0, read);
            return out.toByteArray();
        }
    }
}
