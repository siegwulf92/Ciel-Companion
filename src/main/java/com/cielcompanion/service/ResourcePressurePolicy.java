package com.cielcompanion.service;

/**
 * Small state machine for routine resource pressure.  It deliberately knows
 * nothing about speech providers or process enumeration so pressure handling
 * can be tested without creating pressure or starting audio.
 */
public final class ResourcePressurePolicy {
    public static final long SUSTAINED_PRESSURE_MS = 45_000L;
    public static final long STABLE_RECOVERY_MS = 60_000L;
    public static final long MAX_SAMPLE_GAP_MS = 90_000L;
    public static final long RELEASE_SETTLE_MS = 10_000L;
    public static final double RECOVERY_MAX_PERCENT = 90.0;

    public enum Action { NONE, RECLAIM_SILENT, WAIT_FOR_SETTLE, ATTEMPT_CACHED_WARNING }

    public record Decision(Action action, String reason) { }

    private long lastObserved = -1L;
    private long highSince = -1L;
    private long recoverySince = -1L;
    private long reclaimedAt = -1L;
    private boolean episode;
    private boolean reclaimIssued;
    private boolean warningAttempted;

    public synchronized Decision observe(double cpuPercent, double ramPercent, long now,
                                         boolean gaming, boolean readyForAction) {
        if (now < 0L || (lastObserved >= 0L && (now < lastObserved
                || now - lastObserved > MAX_SAMPLE_GAP_MS))) {
            // A telemetry gap breaks sustained-pressure timing, but it is not
            // proof of stable recovery. Preserve an already-attempted warning
            // and reclaim state until valid low samples rearm the episode.
            highSince = -1L;
            recoverySince = -1L;
            lastObserved = now;
            return new Decision(Action.NONE, "stale-or-reordered-sample");
        }
        lastObserved = now;

        boolean valid = Double.isFinite(cpuPercent) && Double.isFinite(ramPercent)
                && cpuPercent >= 0.0 && cpuPercent <= 100.0
                && ramPercent >= 0.0 && ramPercent <= 100.0;
        if (!valid) {
            highSince = -1L;
            recoverySince = -1L;
            return new Decision(Action.NONE, "invalid-sample");
        }

        boolean high = ramPercent > 95.0;
        if (!high) {
            highSince = -1L;
            if (!episode) return new Decision(Action.NONE, "below-pressure-threshold");
            if (ramPercent > RECOVERY_MAX_PERCENT) {
                recoverySince = -1L;
                return new Decision(Action.NONE, "recovery-not-low-enough");
            }
            if (recoverySince < 0L) recoverySince = now;
            if (now - recoverySince >= STABLE_RECOVERY_MS) {
                resetEpisode();
                lastObserved = now;
                return new Decision(Action.NONE, "stable-recovery");
            }
            return new Decision(Action.NONE, "recovering");
        }

        recoverySince = -1L;
        if (highSince < 0L) highSince = now;
        if (now - highSince < SUSTAINED_PRESSURE_MS) {
            return new Decision(Action.NONE, "pressure-not-sustained");
        }
        episode = true;

        if (gaming) {
            if (!reclaimIssued && readyForAction) {
                reclaimIssued = true;
                reclaimedAt = now;
                return new Decision(Action.RECLAIM_SILENT, "gaming-pressure");
            }
            return new Decision(Action.NONE, readyForAction ? "gaming-pressure-already-reclaimed"
                    : "gaming-pressure-action-busy");
        }

        if (!reclaimIssued) {
            if (!readyForAction) return new Decision(Action.WAIT_FOR_SETTLE, "action-busy-before-reclaim");
            reclaimIssued = true;
            reclaimedAt = now;
            return new Decision(Action.RECLAIM_SILENT, "pressure-reclaim-before-warning");
        }
        if (now - reclaimedAt < RELEASE_SETTLE_MS) {
            return new Decision(Action.WAIT_FOR_SETTLE, "release-settling");
        }
        if (!warningAttempted) {
            if (!readyForAction) return new Decision(Action.WAIT_FOR_SETTLE, "action-busy-before-warning");
            warningAttempted = true;
            return new Decision(Action.ATTEMPT_CACHED_WARNING, "sustained-pressure-cache-only");
        }
        return new Decision(Action.NONE, "warning-already-attempted");
    }

    private void resetEpisode() {
        highSince = -1L;
        recoverySince = -1L;
        reclaimedAt = -1L;
        episode = false;
        reclaimIssued = false;
        warningAttempted = false;
    }
}
