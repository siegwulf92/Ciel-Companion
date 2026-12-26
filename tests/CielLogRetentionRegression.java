import com.cielcompanion.service.CielLogRetention;

import java.nio.file.Files;
import java.nio.file.FileSystems;
import java.nio.file.StandardOpenOption;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.nio.file.attribute.FileTime;
import java.util.Set;

public class CielLogRetentionRegression {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("ciel-log-retention-");
        Path logs = Files.createDirectories(root.resolve("logs"));
        Path aux = Files.createDirectories(root.resolve("Ciel/logs"));
        Instant now = Instant.parse("2026-12-25T19:00:00Z");
        Path oldRuntime = logs.resolve("ciel_companion_20261101_000000.log");
        Path freshRuntime = logs.resolve("ciel_companion_20261225_180000.log");
        Path foreign = logs.resolve("finance_scraper.log");
        Path oldUps = aux.resolve("ups-power-failover.log");
        Path nested = Files.createDirectories(logs.resolve("nested")).resolve("ciel_companion_nested.log");
        write(oldRuntime, 10); write(freshRuntime, 20); write(foreign, 30); write(oldUps, 40); write(nested, 50);
        Files.setLastModifiedTime(oldRuntime, FileTime.from(now.minus(Duration.ofDays(60))));
        Files.setLastModifiedTime(oldUps, FileTime.from(now.minus(Duration.ofDays(60))));
        Files.setLastModifiedTime(freshRuntime, FileTime.from(now.minus(Duration.ofHours(1))));
        Files.setLastModifiedTime(foreign, FileTime.from(now.minus(Duration.ofDays(60))));

        CielLogRetention.Policy policy = new CielLogRetention.Policy(
                Duration.ofDays(30), 1024, Duration.ofDays(1));
        CielLogRetention.Report dryRun = CielLogRetention.plan(root, now, policy, Set.of(freshRuntime));
        check(dryRun.candidates().size() == 2, "dry-run allowlist/age candidates");
        check(Files.exists(oldRuntime) && Files.exists(oldUps), "dry-run does not delete");
        check(dryRun.candidates().stream().allMatch(c -> c.reason().equals("age")), "age reason");
        CielLogRetention.Report applied = CielLogRetention.apply(dryRun);
        System.out.println("apply deleted=" + applied.deleted() + " rotated=" + applied.rotated()
                + " skipped=" + applied.skipped());
        check(!Files.exists(oldRuntime) && !Files.exists(oldUps), "apply deletes only planned Ciel logs");
        check(Files.exists(freshRuntime) && Files.exists(foreign) && Files.exists(nested),
                "fresh, foreign, and nested files preserved");

        Path changed = logs.resolve("ciel_companion_20261001_000000.log");
        write(changed, 10);
        Files.setLastModifiedTime(changed, FileTime.from(now.minus(Duration.ofDays(60))));
        CielLogRetention.Report changedPlan = CielLogRetention.plan(root, now, policy, Set.of());
        write(changed, 11); // candidate identity/size changed after planning
        CielLogRetention.Report changedApply = CielLogRetention.apply(changedPlan);
        check(Files.exists(changed) && changedApply.skipped() > 0, "changed file skipped");

        Path active = logs.resolve("ciel_companion_20261002_000000.log");
        write(active, 10);
        Files.setLastModifiedTime(active, FileTime.from(now.minus(Duration.ofDays(60))));
        CielLogRetention.Report activePlan = CielLogRetention.plan(root, now, policy, Set.of());
        try (FileChannel channel = FileChannel.open(active, StandardOpenOption.WRITE);
             java.nio.channels.FileLock lock = channel.lock()) {
            CielLogRetention.Report activeApply = CielLogRetention.apply(activePlan);
            check(Files.exists(active) && activeApply.skipped() > 0, "active writer skipped");
        }

        Path outside = Files.createTempDirectory("ciel-retention-outside-");
        Path link = root.resolve("linked-logs");
        try {
            Files.createSymbolicLink(link, outside);
            write(link.resolve("ciel_companion_20260101_000000.log"), 10);
            CielLogRetention.Report reparsePlan = CielLogRetention.plan(root, now, policy, Set.of());
            check(reparsePlan.candidates().stream().noneMatch(c -> c.path().startsWith(link)),
                    "reparse ancestor excluded");
        } catch (UnsupportedOperationException | java.io.IOException ignored) {
            System.out.println("reparse test skipped: symbolic links unavailable");
        }
        System.out.println("CielLogRetention regression passed: dry-run, allowlist, age, protected, changed-file, active-writer, and no-recurse/reparse checks.");
    }

    private static void write(Path path, int bytes) throws Exception {
        Files.write(path, new byte[bytes], StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
