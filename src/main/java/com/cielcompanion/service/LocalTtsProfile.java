package com.cielcompanion.service;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * Discovers the owner's local voice reference without copying it into the
 * release. A WAV is a sample, not a voice model; this metadata check gives
 * both devices a stable, privacy-preserving way to confirm the same sample is
 * present before a local engine is selected.
 */
public final class LocalTtsProfile {
    private LocalTtsProfile() {}

    public static void logReferenceStatus() {
        String name = Settings.getLocalTtsReferenceFileName();
        if (name == null || name.isBlank() || name.contains("..") || name.contains("\\") || name.contains("/")) {
            System.out.println("[Local TTS] Reference WAV unavailable reason=invalid-filename");
            return;
        }
        Path file = Path.of(System.getProperty("user.home", ""), "Music", name);
        if (!Files.isRegularFile(file)) {
            System.out.println("[Local TTS] Reference WAV unavailable reason=not-found name=" + name);
            return;
        }
        try {
            AudioFileFormat metadata = AudioSystem.getAudioFileFormat(file.toFile());
            AudioFormat format = metadata.getFormat();
            long frames = metadata.getFrameLength();
            double duration = frames > 0 && format.getFrameRate() > 0
                    ? frames / format.getFrameRate() : -1.0;
            System.out.println("[Local TTS] Reference WAV ready name=" + name
                    + " channels=" + format.getChannels()
                    + " rate=" + Math.round(format.getSampleRate())
                    + " sampleBits=" + format.getSampleSizeInBits()
                    + " durationMs=" + (duration < 0 ? -1 : Math.round(duration * 1000.0))
                    + " sha256=" + sha256(file));
        } catch (Exception failure) {
            System.out.println("[Local TTS] Reference WAV unavailable reason=invalid-audio name=" + name);
        }
    }

    private static String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read > 0) digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
