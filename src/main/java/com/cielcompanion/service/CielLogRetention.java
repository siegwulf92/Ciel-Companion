package com.cielcompanion.service;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** Bounded retention for Ciel-created diagnostic logs only. */
public final class CielLogRetention {
    private static final Pattern RUNTIME_NAME =
            Pattern.compile("^ciel_companion_\\d{8}_\\d{6}\\.log$");
    private static final Set<String> AUXILIARY_NAMES = Set.of(
            "ups-power-failover.log", "device-power.log");

    private CielLogRetention() {}

    public enum Action { DELETE, ROTATE }

    public record Policy(Duration maxAge, long maxBytes, Duration minAgeForSize) {
        public Policy {
            if (maxAge == null || maxAge.isNegative() || maxAge.isZero())
                throw new IllegalArgumentException("maxAge must be positive");
            if (minAgeForSize == null || minAgeForSize.isNegative())
                throw new IllegalArgumentException("minAgeForSize must be non-negative");
            if (maxBytes < 1) throw new IllegalArgumentException("maxBytes must be positive");
        }
    }

    public record Candidate(Path path, Path scanRoot, long bytes, Instant modifiedAt,
                            String fileKey, String reason, Action action) {}

    public record Report(Path root, List<Candidate> candidates, long scannedBytes,
                         long retainedBytes, int deleted, int rotated, int skipped,
                         boolean applied) {
        public Report {
            root = root.toAbsolutePath().normalize();
            candidates = List.copyOf(candidates);
        }
    }

    /** Builds a plan without mutating or opening any log. */
    public static Report plan(Path root, Instant now, Policy policy, Set<Path> protectedPaths)
            throws IOException {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Set<Path> protectedSet = normalize(protectedPaths);
        List<Entry> entries = collect(normalizedRoot, protectedSet);
        long total = entries.stream().mapToLong(entry -> entry.bytes).sum();
        Instant ageCutoff = now.minus(policy.maxAge());
        Instant sizeCutoff = now.minus(policy.minAgeForSize());
        Set<Path> selected = new HashSet<>();
        List<Candidate> candidates = new ArrayList<>();

        for (Entry entry : entries) {
            if (entry.modifiedAt.isBefore(ageCutoff)) {
                selected.add(entry.path);
                candidates.add(entry.candidate("age"));
            }
        }
        long projected = total - candidates.stream().filter(c -> c.action() == Action.DELETE)
                .mapToLong(Candidate::bytes).sum();
        if (projected > policy.maxBytes()) {
            for (Entry entry : entries) {
                if (projected <= policy.maxBytes()) break;
                if (selected.contains(entry.path) || entry.action != Action.DELETE
                        || !entry.modifiedAt.isBefore(sizeCutoff)) continue;
                selected.add(entry.path);
                projected -= entry.bytes;
                candidates.add(entry.candidate("size"));
            }
        }
        candidates.sort(Comparator.comparing(Candidate::modifiedAt));
        return new Report(normalizedRoot, candidates, total, Math.max(0, projected),
                0, 0, 0, false);
    }

    /** Applies only an unchanged, still-contained allowlisted plan. */
    public static Report apply(Report report) throws IOException {
        int deleted = 0, rotated = 0, skipped = 0;
        for (Candidate candidate : report.candidates()) {
            if (!validCandidate(report.root(), candidate)) {
                skipped++;
                continue;
            }
            try {
                if (candidate.action() == Action.ROTATE) {
                    Path archive = candidate.scanRoot().resolve("archive");
                    if (!safeDirectory(report.root(), candidate.scanRoot())) {
                        skipped++;
                        continue;
                    }
                    Files.createDirectories(archive);
                    if (!safeDirectory(report.root(), archive)) {
                        skipped++;
                        continue;
                    }
                    boolean unlockedAndUnchanged;
                    try (FileChannel channel = FileChannel.open(candidate.path(), StandardOpenOption.WRITE);
                         FileLock ignored = tryLock(channel)) {
                        unlockedAndUnchanged = ignored != null && validCandidate(report.root(), candidate);
                    }
                    if (!unlockedAndUnchanged || !validCandidate(report.root(), candidate)) {
                        skipped++;
                        continue;
                    }
                    Path destination = archive.resolve(candidate.path().getFileName() + "."
                            + candidate.modifiedAt().toEpochMilli() + ".rotated");
                    Files.move(candidate.path(), destination, StandardCopyOption.ATOMIC_MOVE);
                    rotated++;
                } else {
                    boolean lockedAndUnchanged;
                    try (FileChannel channel = FileChannel.open(candidate.path(), StandardOpenOption.WRITE);
                         FileLock ignored = tryLock(channel)) {
                        lockedAndUnchanged = ignored != null && validCandidate(report.root(), candidate);
                    }
                    // Closing our verification handle is required on Windows before delete.
                    // Revalidate immediately after close; a changed/open file is skipped.
                    if (!lockedAndUnchanged || !validCandidate(report.root(), candidate)) {
                        skipped++;
                        continue;
                    }
                    if (Files.deleteIfExists(candidate.path())) deleted++;
                    else skipped++;
                }
            } catch (IOException | SecurityException | OverlappingFileLockException ex) {
                skipped++;
            }
        }
        return new Report(report.root(), report.candidates(), report.scannedBytes(),
                report.retainedBytes(), deleted, rotated, skipped, true);
    }

    private static FileLock tryLock(FileChannel channel) throws IOException {
        try { return channel.tryLock(); }
        catch (OverlappingFileLockException ex) { return null; }
    }

    private static boolean validCandidate(Path root, Candidate candidate) throws IOException {
        Path path = candidate.path().toAbsolutePath().normalize();
        if (!path.equals(candidate.path()) || !isExpectedPath(root, candidate)) return false;
        if (hasReparseAncestor(root) || hasReparseAncestor(candidate.scanRoot())) return false;
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(path)
                || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return false;
        Path realRoot = root.toRealPath();
        Path realPath = path.toRealPath();
        if (!realPath.startsWith(realRoot)) return false;
        BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
        return attrs.size() == candidate.bytes()
                && attrs.lastModifiedTime().toInstant().equals(candidate.modifiedAt())
                && (candidate.fileKey() == null || candidate.fileKey().equals(String.valueOf(attrs.fileKey())));
    }

    private static boolean isExpectedPath(Path root, Candidate candidate) {
        Path logs = root.resolve("logs").toAbsolutePath().normalize();
        Path aux = root.resolve("Ciel").resolve("logs").toAbsolutePath().normalize();
        Path scan = candidate.scanRoot().toAbsolutePath().normalize();
        String name = candidate.path().getFileName().toString();
        return (candidate.action() == Action.DELETE && scan.equals(logs)
                && RUNTIME_NAME.matcher(name).matches())
                || (candidate.action() == Action.ROTATE && scan.equals(aux)
                && AUXILIARY_NAMES.contains(name));
    }

    private static Set<Path> normalize(Set<Path> paths) {
        Set<Path> normalized = new HashSet<>();
        if (paths != null) for (Path path : paths)
            if (path != null) normalized.add(path.toAbsolutePath().normalize());
        return normalized;
    }

    private static List<Entry> collect(Path root, Set<Path> protectedPaths) throws IOException {
        List<Entry> result = new ArrayList<>();
        Path logs = root.resolve("logs");
        Path aux = root.resolve("Ciel").resolve("logs");
        scan(root, logs, name -> RUNTIME_NAME.matcher(name).matches(), Action.DELETE,
                protectedPaths, result);
        scan(root, aux, AUXILIARY_NAMES::contains, Action.ROTATE, protectedPaths, result);
        result.sort(Comparator.comparing(entry -> entry.modifiedAt));
        return result;
    }

    private static void scan(Path root, Path directory, Predicate<String> allowlist,
                             Action action, Set<Path> protectedPaths, List<Entry> result)
            throws IOException {
        if (!safeDirectory(root, directory)) return;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            for (Path path : stream) {
                if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
                if (!allowlist.test(path.getFileName().toString())) continue;
                Path normalized = path.toAbsolutePath().normalize();
                if (protectedPaths.contains(normalized)) continue;
                BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                result.add(new Entry(normalized, directory.toAbsolutePath().normalize(), attrs.size(),
                        attrs.lastModifiedTime().toInstant(), String.valueOf(attrs.fileKey()), action));
            }
        }
    }

    private static boolean safeDirectory(Path root, Path directory) throws IOException {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path normalized = directory.toAbsolutePath().normalize();
        if (hasReparseAncestor(normalizedRoot) || hasReparseAncestor(normalized)) return false;
        if (!Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)) return false;
        Path realRoot = normalizedRoot.toRealPath();
        Path realDirectory = normalized.toRealPath();
        return realDirectory.startsWith(realRoot);
    }

    private static boolean hasReparseAncestor(Path path) throws IOException {
        Path current = path.toAbsolutePath().normalize();
        while (current != null) {
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                BasicFileAttributes attrs = Files.readAttributes(current, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                if (attrs.isOther() || Files.isSymbolicLink(current)) return true;
            }
            current = current.getParent();
        }
        return false;
    }

    private record Entry(Path path, Path scanRoot, long bytes, Instant modifiedAt,
                         String fileKey, Action action) {
        Candidate candidate(String reason) {
            return new Candidate(path, scanRoot, bytes, modifiedAt, fileKey, reason, action);
        }
    }
}
