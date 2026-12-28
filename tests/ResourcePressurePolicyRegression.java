import com.cielcompanion.service.ResourcePressurePolicy;

/** Focused, side-effect-free regression for routine resource-pressure policy. */
public final class ResourcePressurePolicyRegression {
    private static final double CPU = 14.0;
    private static final double HIGH_RAM = 96.0;
    private static final double NORMAL_RAM = 72.0;

    public static void main(String[] args) {
        sustainedThresholdAndCpuOnlyRemainSilent();
        gamingReclaimsOnceWithoutWarning();
        outsideGamingReclaimsThenAttemptsCacheOnlyOnce();
        busySpeechOrUpsDoesNotRaceReclaimOrWarning();
        invalidStaleAndStableRecoveryRearmSafely();
        System.out.println("ResourcePressurePolicyRegression: PASS (5 cases)");
    }

    private static void sustainedThresholdAndCpuOnlyRemainSilent() {
        ResourcePressurePolicy p = new ResourcePressurePolicy();
        expect(p.observe(99.0, NORMAL_RAM, 0, false, true), ResourcePressurePolicy.Action.NONE,
                "CPU-only pressure must remain silent");
        expect(p.observe(CPU, HIGH_RAM, 0, false, true), ResourcePressurePolicy.Action.NONE,
                "first high sample");
        expect(p.observe(CPU, HIGH_RAM, 44_999, false, true), ResourcePressurePolicy.Action.NONE,
                "before sustained threshold");
        expect(p.observe(CPU, HIGH_RAM, 45_000, false, true), ResourcePressurePolicy.Action.RECLAIM_SILENT,
                "sustained pressure first releases owned optional resources");
    }

    private static void gamingReclaimsOnceWithoutWarning() {
        ResourcePressurePolicy p = new ResourcePressurePolicy();
        expect(p.observe(CPU, HIGH_RAM, 0, true, true), ResourcePressurePolicy.Action.NONE, "gaming first sample");
        expect(p.observe(CPU, HIGH_RAM, 45_000, true, true), ResourcePressurePolicy.Action.RECLAIM_SILENT,
                "gaming reclaim");
        expect(p.observe(CPU, HIGH_RAM, 60_000, true, true), ResourcePressurePolicy.Action.NONE,
                "gaming must not warn");
        expect(p.observe(CPU, HIGH_RAM, 120_000, true, true), ResourcePressurePolicy.Action.NONE,
                "gaming must not repeat reclaim");
    }

    private static void outsideGamingReclaimsThenAttemptsCacheOnlyOnce() {
        ResourcePressurePolicy p = new ResourcePressurePolicy();
        expect(p.observe(CPU, HIGH_RAM, 0, false, true), ResourcePressurePolicy.Action.NONE, "outside first sample");
        expect(p.observe(CPU, HIGH_RAM, 45_000, false, true), ResourcePressurePolicy.Action.RECLAIM_SILENT,
                "outside reclaim");
        expect(p.observe(CPU, HIGH_RAM, 54_999, false, true), ResourcePressurePolicy.Action.WAIT_FOR_SETTLE,
                "release settle window");
        expect(p.observe(CPU, HIGH_RAM, 55_000, false, true), ResourcePressurePolicy.Action.ATTEMPT_CACHED_WARNING,
                "one cache-only warning attempt");
        expect(p.observe(CPU, HIGH_RAM, 60_000, false, true), ResourcePressurePolicy.Action.NONE,
                "no repeated warning attempt");
        expect(p.observe(CPU, HIGH_RAM, 150_001, false, true), ResourcePressurePolicy.Action.NONE,
                "telemetry gap breaks continuity");
        expect(p.observe(CPU, HIGH_RAM, 195_002, false, true), ResourcePressurePolicy.Action.NONE,
                "telemetry gap must not rearm an already attempted warning");
    }

    private static void busySpeechOrUpsDoesNotRaceReclaimOrWarning() {
        ResourcePressurePolicy p = new ResourcePressurePolicy();
        expect(p.observe(CPU, HIGH_RAM, 0, false, false), ResourcePressurePolicy.Action.NONE, "busy first sample");
        expect(p.observe(CPU, HIGH_RAM, 45_000, false, false), ResourcePressurePolicy.Action.WAIT_FOR_SETTLE,
                "busy state blocks reclaim");
        expect(p.observe(CPU, HIGH_RAM, 45_001, false, true), ResourcePressurePolicy.Action.RECLAIM_SILENT,
                "reclaim begins only after busy state clears");
        expect(p.observe(CPU, HIGH_RAM, 55_001, false, false), ResourcePressurePolicy.Action.WAIT_FOR_SETTLE,
                "busy state blocks cache warning");
        expect(p.observe(CPU, HIGH_RAM, 55_002, false, true), ResourcePressurePolicy.Action.ATTEMPT_CACHED_WARNING,
                "warning waits for speech/UPS safety");
    }

    private static void invalidStaleAndStableRecoveryRearmSafely() {
        ResourcePressurePolicy p = new ResourcePressurePolicy();
        expect(p.observe(CPU, HIGH_RAM, 0, false, true), ResourcePressurePolicy.Action.NONE, "rearm first sample");
        expect(p.observe(CPU, Double.NaN, 10_000, false, true), ResourcePressurePolicy.Action.NONE, "invalid sample");
        expect(p.observe(CPU, HIGH_RAM, 10_001, false, true), ResourcePressurePolicy.Action.NONE,
                "invalid sample restarts continuity");
        expect(p.observe(CPU, HIGH_RAM, 100_002, false, true), ResourcePressurePolicy.Action.NONE,
                "stale gap cannot trigger from old sample");
        expect(p.observe(CPU, HIGH_RAM, 145_001, false, true), ResourcePressurePolicy.Action.NONE,
                "fresh pressure continuity restarts");
        expect(p.observe(CPU, HIGH_RAM, 145_002, false, true), ResourcePressurePolicy.Action.NONE,
                "fresh pressure remains below threshold");
        expect(p.observe(CPU, HIGH_RAM, 190_002, false, true), ResourcePressurePolicy.Action.RECLAIM_SILENT,
                "fresh episode can reclaim after a new sustained interval");
        expect(p.observe(CPU, NORMAL_RAM, 190_003, false, true), ResourcePressurePolicy.Action.NONE,
                "recovery begins");
        expect(p.observe(CPU, 92.0, 220_003, false, true), ResourcePressurePolicy.Action.NONE,
                "90-95 percent resets recovery timing");
        expect(p.observe(CPU, NORMAL_RAM, 220_004, false, true), ResourcePressurePolicy.Action.NONE,
                "low recovery restarts after intermediate pressure");
        expect(p.observe(CPU, NORMAL_RAM, 280_003, false, true), ResourcePressurePolicy.Action.NONE,
                "recovery is not yet stable");
        expect(p.observe(CPU, NORMAL_RAM, 280_004, false, true), ResourcePressurePolicy.Action.NONE,
                "stable recovery clears episode");
        expect(p.observe(CPU, HIGH_RAM, 280_005, false, true), ResourcePressurePolicy.Action.NONE,
                "new episode needs a fresh sustained interval");
    }

    private static void expect(ResourcePressurePolicy.Decision actual,
                               ResourcePressurePolicy.Action expected, String label) {
        if (actual.action() != expected) {
            throw new AssertionError(label + ": expected " + expected + " but got "
                    + actual.action() + " (" + actual.reason() + ")");
        }
    }
}
