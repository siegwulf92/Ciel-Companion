package com.cielcompanion.service;

import com.cielcompanion.ai.AIEngine;
import com.cielcompanion.memory.stwm.ShortTermMemoryService;
import com.cielcompanion.service.LineManager.DialogueLine;
import com.cielcompanion.util.ProjectPaths;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/** Opt-in daily owner for missing Shuna fixed-line cache entries. */
public final class FixedLineSpeechMaintenance {
    private static final AtomicBoolean IN_FLIGHT = new AtomicBoolean();
    private static volatile LocalDate lastBlockedDate;
    private static volatile long lastBlockedAt;
    private static volatile long nextCheckAt;
    private static final long RETRY_DELAY_MS = 15 * 60 * 1000L;
    private static final long POWER_RECHECK_DELAY_MS = 60 * 1000L;
    private static final long CLAIM_RECHECK_DELAY_MS = 30 * 1000L;
    private static final SystemPressureWindow PRESSURE = new SystemPressureWindow();

    private FixedLineSpeechMaintenance() { }

    record Readiness(boolean enabled, boolean utilityKnown, boolean onBattery,
                     boolean media, boolean gaming, boolean speaking, boolean cacheConfigured) { }

    public static void tick() {
        if (!Settings.isFixedLineMaintenanceEnabled()) return;
        long now = System.currentTimeMillis();
        if (now < nextCheckAt) return;
        LocalDate today = LocalDate.now();
        if (!IN_FLIGHT.compareAndSet(false, true)) return;
        Readiness readiness = readReadiness();
        String blocked = blockedReason(readiness, resourcePressure(), AIEngine.getActiveTaskCount() > 0);
        if (blocked != null) {
            recordBlocked(today, blocked);
            return;
        }
        InitiativeLedgerService.initialize();
        String dailyKey = "fixed-line-cache-maintenance:" + today;
        String id = InitiativeLedgerService.rollForwardPending("fixed-line-cache-maintenance", dailyKey);
        if (id == null) id = InitiativeLedgerService.claim(dailyKey, "tts-cache", "daily Shuna fixed-line upkeep");
        if (id == null) {
            long persistedRetry = InitiativeLedgerService.nextAttemptAt(dailyKey);
            String status = InitiativeLedgerService.statusForKey(dailyKey);
            nextCheckAt = "completed".equals(status)
                    ? nextCheckAfter(today, now, null, 0)
                    : (persistedRetry > now ? persistedRetry : now + CLAIM_RECHECK_DELAY_MS);
            IN_FLIGHT.set(false);
            return;
        }
        final String ledgerId = id;
        nextCheckAt = now + CLAIM_RECHECK_DELAY_MS;
        CompletableFuture.runAsync(() -> {
            try {
                Path store = configuredStore();
                List<DialogueLine> lines = fixedLines();
                ShunaFixedLinePrewarmer.MaintenanceBatchResult result =
                        ShunaFixedLinePrewarmer.runBatchForMaintenance(
                                store, lines, FixedLineSpeechMaintenance::generate,
                                () -> blockedReason(readReadiness(), resourcePressure(), AIEngine.getActiveTaskCount() > 0) == null,
                                Settings.getFixedLineMaintenanceMaxLines());
                String detail = "generated=" + result.generated() + "; missing=" + result.initiallyMissing()
                        + "; pending=" + result.remainingMissing() + "; state=" + result.state();
                String ledgerState = ledgerState(result);
                long retryAt = nextCheckAfter(today, System.currentTimeMillis(), ledgerState, result.remainingMissing());
                if ("pending".equals(ledgerState)) {
                    InitiativeLedgerService.pending(ledgerId, detail, retryAt);
                } else if ("failed".equals(ledgerState)) {
                    InitiativeLedgerService.fail(ledgerId, detail, retryAt);
                } else {
                    InitiativeLedgerService.complete(ledgerId, detail);
                }
                nextCheckAt = retryAt;
            } catch (Exception failure) {
                long retryAt = System.currentTimeMillis() + RETRY_DELAY_MS;
                InitiativeLedgerService.fail(ledgerId, "generation_failed=" + failure.getClass().getSimpleName(), retryAt);
                nextCheckAt = retryAt;
            } finally { IN_FLIGHT.set(false); }
        });
    }

    private static void recordBlocked(LocalDate today, String blocked) {
        long now = System.currentTimeMillis();
        long retryAt = now + blockedRetryDelay(blocked);
        if (today.equals(lastBlockedDate) && now - lastBlockedAt < 900_000L) {
            nextCheckAt = retryAt;
            IN_FLIGHT.set(false); return;
        }
        lastBlockedDate = today; lastBlockedAt = now;
        nextCheckAt = retryAt;
        InitiativeLedgerService.initialize();
        String dailyKey = "fixed-line-cache-maintenance:" + today;
        String id = InitiativeLedgerService.rollForwardPending("fixed-line-cache-maintenance", dailyKey);
        if (id == null) id = InitiativeLedgerService.claim(dailyKey, "tts-cache", "daily Shuna fixed-line upkeep");
        if (id != null) InitiativeLedgerService.fail(id, blocked, retryAt);
        IN_FLIGHT.set(false);
    }

    static long blockedRetryDelay(String blocked) {
        return "power-unknown".equals(blocked) ? POWER_RECHECK_DELAY_MS : RETRY_DELAY_MS;
    }

    private static Readiness readReadiness() {
        SystemMonitor.SystemMetrics metrics = SystemMonitor.getSystemMetrics();
        String category = HabitTrackerService.getCurrentCategory();
        // UPS telemetry is intentionally not a prewarm prerequisite.  The
        // confirmed quiesce flag remains a separate shutdown safety fence.
        return new Readiness(Settings.isFixedLineMaintenanceEnabled(), true, false,
                metrics.isPlayingMedia() || metrics.isStreaming() || metrics.isInFullScreen()
                        || "Media".equalsIgnoreCase(category),
                ShortTermMemoryService.getMemory().isInGamingSession() || "Gaming".equalsIgnoreCase(category),
                SpeechService.isActivelySpeaking(), !configuredDirectory().isBlank());
    }

    static String blockedReason(Readiness readiness) {
        if (!readiness.enabled()) return "disabled";
        if (!readiness.cacheConfigured()) return "cache-store-unconfigured";
        if (readiness.speaking()) return "speech-active";
        return null;
    }

    /**
     * Silent fixed-line prewarming is background preparation, not user-facing
     * speech.  Media/fullscreen/gaming and stale or unknown UPS telemetry must
     * not suppress it; active speech, inference, or sustained measured memory
     * pressure still defer work.
     */
    static String blockedReason(Readiness readiness, boolean resourcePressure, boolean inferenceActive) {
        return blockedReason(readiness, resourcePressure, inferenceActive, ApcUpsService.isQuiesced());
    }

    static String blockedReason(Readiness readiness, boolean resourcePressure, boolean inferenceActive,
                                boolean upsQuiesced) {
        String blocked = blockedReason(readiness);
        if (blocked != null) return blocked;
        if (upsQuiesced) return "ups-quiesced";
        if (resourcePressure) return "resource-pressure";
        if (inferenceActive) return "inference-active";
        return null;
    }

    private static boolean resourcePressure() {
        SystemMonitor.SystemMetrics metrics = SystemMonitor.getSystemMetrics();
        return PRESSURE.observe(metrics.cpuLoadPercent(), metrics.memoryUsagePercent(), System.currentTimeMillis());
    }

    static String ledgerState(ShunaFixedLinePrewarmer.MaintenanceBatchResult result) {
        if (result == null || "invalid-limit".equals(result.state()) || result.state().startsWith("failed")
                || "generation-failed".equals(result.state()) || result.state().startsWith("deferred")) return "failed";
        if (result.remainingMissing() > 0) return "pending";
        return "completed";
    }

    /** Schedules a bounded retry for partial/failed work and rolls complete work to tomorrow. */
    static long nextCheckAfter(LocalDate today, long now, String state, int remainingMissing) {
        if ("pending".equals(state) && remainingMissing > 0) return now + RETRY_DELAY_MS;
        if ("failed".equals(state)) return now + RETRY_DELAY_MS;
        return today.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    private static Path configuredStore() {
        Path root = ProjectPaths.root().toAbsolutePath().normalize();
        Path store = root.resolve(configuredDirectory()).normalize();
        if (!store.startsWith(root) || store.equals(root)) throw new IllegalStateException("cache store outside project");
        return store;
    }

    private static String configuredDirectory() { return Settings.getFixedLineCacheDirectory(); }

    private static List<DialogueLine> fixedLines() {
        List<DialogueLine> lines = new ArrayList<>();
        add(lines, LineManager.getBootGreetingLines());
        add(lines, LineManager.getLoginGreetingLines());
        add(lines, LineManager.getWarmLoginGreetingLines());
        lines.add(new DialogueLine("warm_login_fallback", "Welcome back, Master."));
        return lines;
    }

    private static void add(List<DialogueLine> target, List<DialogueLine> source) {
        if (source != null) source.stream().filter(line -> line != null && line.key() != null).forEach(target::add);
    }

    private static byte[] generate(String text) {
        // Maintenance renders are long-running background work.  Keep the
        // generous bounded deadline and single-flight admission used by the
        // prewarmer; the interactive deadline is too short for the long
        // PhonoKana fixed lines.
        return KoboldLocalTtsService.generateWavForPrewarm(text);
    }

    static MaintenanceResult planForTests(List<DialogueLine> lines, java.util.Set<String> cached, int limit,
                                          java.util.function.BiFunction<DialogueLine, Path, Boolean> generator) throws Exception {
        int missing = 0, generated = 0, deferred = 0;
        Path scratch = java.nio.file.Files.createTempDirectory("ciel-fixed-line-plan-");
        try {
            for (DialogueLine line : lines) {
                if (line == null || line.key() == null || line.text() == null || line.text().isBlank()) continue;
                if (cached.contains(line.key())) continue;
                missing++;
                if (generated >= limit) { deferred++; continue; }
                if (Boolean.TRUE.equals(generator.apply(line, scratch.resolve(line.key() + ".wav")))) generated++;
                else deferred++;
            }
            return new MaintenanceResult(generated, missing, deferred);
        } finally {
            try (var walk = java.nio.file.Files.walk(scratch)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { java.nio.file.Files.deleteIfExists(path); } catch (Exception ignored) { }
                });
            }
        }
    }

    record MaintenanceResult(int generated, int missing, int deferred) { }
}
