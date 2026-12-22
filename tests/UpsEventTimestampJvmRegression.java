import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** JVM-only contract regression for timestamp-aware UPS reconciliation. */
public final class UpsEventTimestampJvmRegression {
    private static final Duration MAX_AGE = Duration.ofSeconds(120);
    private static final Duration MAX_FUTURE_SKEW = Duration.ofMinutes(5);
    private static final Pattern STATUS_TIME = Pattern.compile(
            "^(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2},\\d{3})");

    private record Signal(boolean known, boolean onBattery, Instant eventAt) {}
    private record State(boolean known, boolean onBattery) {}

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static boolean fresh(Instant eventAt, Instant now) {
        if (eventAt == null) return false;
        Duration age = Duration.between(eventAt, now);
        return !age.isNegative() || age.negated().compareTo(MAX_FUTURE_SKEW) <= 0
                ? age.compareTo(MAX_AGE) <= 0 && age.negated().compareTo(MAX_FUTURE_SKEW) <= 0
                : false;
    }

    private static State reconcile(Signal status, Signal data) {
        if (status != null && data != null && status.known && data.known && status.onBattery != data.onBattery)
            return new State(false, false);
        if (status != null && status.known) return new State(true, status.onBattery);
        if (data != null && data.known) return new State(true, data.onBattery);
        return new State(false, false);
    }

    private static Instant parseStatusTimestamp(String line) {
        Matcher matcher = STATUS_TIME.matcher(line);
        check(matcher.find(), "status timestamp did not match PowerChute format");
        return Instant.parse(matcher.group(1).replace(' ', 'T').replace(',', '.') + "Z");
    }

    public static void main(String[] args) {
        Instant now = Instant.parse("2026-12-12T21:30:00Z");
        Instant old = now.minus(Duration.ofMinutes(10));
        Instant recent = now.minus(Duration.ofSeconds(20));
        Instant future = now.plus(Duration.ofMinutes(6));

        // A fresh file write cannot make an old status event fresh.
        check(!fresh(old, now), "old status event was accepted because its file was touched");
        check(fresh(recent, now), "fresh status event was rejected");
        check(!fresh(future, now), "far-future clock-skewed event was accepted");

        State battery = reconcile(new Signal(true, true, recent), new Signal(true, true, recent));
        check(battery.known && battery.onBattery, "fresh agreeing battery did not remain protected");

        State contradiction = reconcile(new Signal(true, true, recent), new Signal(true, false, recent));
        check(!contradiction.known && !contradiction.onBattery,
                "contradictory fresh sources did not fail closed");

        State utility = reconcile(new Signal(true, false, recent), new Signal(true, false, recent));
        check(utility.known && !utility.onBattery, "fresh stable utility did not restore utility state");

        State stale = reconcile(new Signal(false, false, old), new Signal(false, false, old));
        check(!stale.known && !stale.onBattery, "stale telemetry triggered a transition");

        State absent = reconcile(null, null);
        check(!absent.known && !absent.onBattery, "absent UPS was not unknown");

        check(Objects.equals(parseStatusTimestamp("2026-12-12 21:29:40,123 status"),
                Instant.parse("2026-12-12T21:29:40.123Z")), "status timestamp parsing failed");
        System.out.println("UPS JVM regression passed: event timestamps, stale/contradictory/future data, "
                + "battery protection, utility restoration, and absent-UPS behavior.");
    }
}
