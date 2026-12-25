package com.cielcompanion.service;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import com.cielcompanion.util.ProjectPaths;
import java.time.LocalDateTime;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoField;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class FileLogger {

    private static final String LOG_DIRECTORY_PATH = ProjectPaths.root().resolve("logs").toString();
    private static final DateTimeFormatter TIMESTAMP_FORMATTER = new DateTimeFormatterBuilder()
            .appendValue(ChronoField.HOUR_OF_DAY, 2)
            .appendLiteral(':')
            .appendValue(ChronoField.MINUTE_OF_HOUR, 2)
            .appendLiteral(':')
            .appendValue(ChronoField.SECOND_OF_MINUTE, 2)
            .appendLiteral('.')
            .appendValue(ChronoField.MILLI_OF_SECOND, 3)
            .toFormatter();
    private static final CielLogRetention.Policy LOG_RETENTION_POLICY =
            new CielLogRetention.Policy(Duration.ofDays(30), 128L * 1024L * 1024L,
                    Duration.ofDays(1));
    private static volatile ScheduledExecutorService retentionScheduler;

    public static void initialize() {
        try {
            File logDir = new File(LOG_DIRECTORY_PATH);
            if (!logDir.exists()) {
                if (!logDir.mkdirs()) {
                    System.err.println("Ciel Error: Failed to create log directory: " + logDir.getAbsolutePath());
                    return;
                }
            }

            String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
            String logFileName = logDir.getAbsolutePath() + File.separator + "ciel_companion_" + timestamp + ".log";
            
            FileOutputStream fos = new FileOutputStream(logFileName, true);
            TimestampedPrintStream timestampedPrintStream = new TimestampedPrintStream(fos, true, StandardCharsets.UTF_8);

            System.setOut(timestampedPrintStream);
            System.setErr(timestampedPrintStream);
            System.out.println("Ciel Debug: File logger initialized. All output redirected to " + logFileName);
            boolean applyRetention = Boolean.parseBoolean(
                    System.getProperty("ciel.logRetention.apply", "false"));
            CielLogRetention.Report retention = retainLogs(applyRetention, new File(logFileName).toPath());
            if (retention != null) {
                System.out.println("Ciel log retention " + (retention.applied() ? "applied" : "dry-run")
                        + ": candidates=" + retention.candidates().size()
                        + " scannedBytes=" + retention.scannedBytes()
                        + " retainedBytes=" + retention.retainedBytes()
                        + " deleted=" + retention.deleted()
                        + " rotated=" + retention.rotated()
                        + " skipped=" + retention.skipped());
            }
            startDailyRetentionMaintenance();
        } catch (IOException e) {
            System.err.println("Ciel Error: Failed to initialize file logger: " + e.getMessage());
        }
    }

    /** Preview by default; applying requires the explicit JVM property. */
    static CielLogRetention.Report retainLogs(boolean apply) {
        return retainLogs(apply, null);
    }

    static CielLogRetention.Report retainLogs(boolean apply, Path activeLog) {
        try {
            CielLogRetention.Report plan = CielLogRetention.plan(
                    ProjectPaths.root(), Instant.now(), LOG_RETENTION_POLICY,
                    activeLog == null ? Set.of() : Set.of(activeLog));
            return apply ? CielLogRetention.apply(plan) : plan;
        } catch (IOException e) {
            System.err.println("Ciel log retention skipped: " + e.getClass().getSimpleName());
            return null;
        }
    }

    private static synchronized void startDailyRetentionMaintenance() {
        if (retentionScheduler != null) return;
        retentionScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "Ciel-Log-Retention");
            thread.setDaemon(true);
            return thread;
        });
        retentionScheduler.scheduleWithFixedDelay(() -> {
            try {
                boolean apply = Boolean.parseBoolean(
                        System.getProperty("ciel.logRetention.apply", "false"));
                CielLogRetention.Report report = retainLogs(apply, null);
                if (report != null) {
                    System.out.println("Ciel daily log retention "
                            + (report.applied() ? "applied" : "dry-run")
                            + ": candidates=" + report.candidates().size()
                            + " deleted=" + report.deleted()
                            + " rotated=" + report.rotated()
                            + " skipped=" + report.skipped());
                }
            } catch (RuntimeException error) {
                System.err.println("Ciel daily log retention skipped: "
                        + error.getClass().getSimpleName());
            }
        }, 24, 24, TimeUnit.HOURS);
    }

    public static synchronized void shutdownRetentionMaintenance() {
        if (retentionScheduler != null) retentionScheduler.shutdownNow();
        retentionScheduler = null;
    }

    // Custom PrintStream to add timestamps to every line.
    private static class TimestampedPrintStream extends PrintStream {
        public TimestampedPrintStream(OutputStream out, boolean autoFlush, java.nio.charset.Charset charset) {
            super(out, autoFlush, charset);
        }

        private String getTimestamp() {
            return "[" + LocalDateTime.now().format(TIMESTAMP_FORMATTER) + "] ";
        }

        @Override
        public void println(String x) {
            super.println(getTimestamp() + x);
        }

        @Override
        public void println(Object x) {
            super.println(getTimestamp() + String.valueOf(x));
        }
        
        /**
         * CORRECTED: The return type is now PrintStream to match the overridden method,
         * and it returns `this` to allow for method chaining.
         */
        @Override
        public PrintStream printf(String format, Object... args) {
            super.print(getTimestamp() + String.format(format, args));
            return this;
        }
    }
}
