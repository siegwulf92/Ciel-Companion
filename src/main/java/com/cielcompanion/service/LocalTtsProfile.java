package com.cielcompanion.service;

import com.cielcompanion.util.ProjectPaths;
import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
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
        if (!isSafeFileName(name)) {
            System.out.println("[Local TTS] Reference WAV unavailable reason=invalid-filename");
            return;
        }
        Path file = resolveReferenceFile(name);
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

    /** Resolve the configured local reference, with a OneDrive Music fallback. */
    public static Path resolveReferenceFile(String name) {
        Path home = Path.of(System.getProperty("user.home", ""));
        if (!isSafeFileName(name)) {
            return home.resolve("Music").resolve("__invalid_reference__.wav");
        }
        String configured = Settings.getLocalTtsReferenceDirectory();
        String directoryName = configured == null || configured.isBlank() ? "Music" : configured;
        Path directory = Path.of(directoryName);
        if (directory.isAbsolute()) return directory.resolve(name).normalize();
        if ("Music".equalsIgnoreCase(directoryName)) {
            List<Path> candidates = new ArrayList<>();
            candidates.add(home.resolve("Music").resolve(name));
            candidates.add(home.resolve("OneDrive").resolve("Music").resolve(name));
            for (Path candidate : candidates) if (Files.isRegularFile(candidate)) return candidate;
            return candidates.get(0);
        }
        return ProjectPaths.root().resolve(directory).normalize().resolve(name).normalize();
    }

    private static boolean isSafeFileName(String name) {
        if (name == null || name.isBlank() || name.contains("\\") || name.contains("/")) return false;
        try {
            Path filename = Path.of(name);
            return !filename.isAbsolute() && filename.getNameCount() == 1
                    && !".".equals(name) && !"..".equals(name);
        } catch (RuntimeException invalidPath) {
            return false;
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
