import com.cielcompanion.astronomy.AstronomyVisibility;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/** No-network regression for the automatic idle astronomy gate. */
public final class AstronomyAutomaticGateRegression {
    private static final ZoneId ZONE = ZoneId.of("America/New_York");
    private static final LocalDate DATE = LocalDate.of(2026, 12, 31);

    public static void main(String[] args) {
        var daylight = decision(LocalTime.of(13, 0), true, true, false, 0, 10);
        require(!daylight.eligible() && daylight.reason().equals("daylight"), "daylight suppression");

        var twilight = decision(LocalTime.of(17, 35), true, true, false, 0, 10);
        require(!twilight.eligible() && twilight.reason().contains("twilight"), "twilight suppression");

        var stale = decision(LocalTime.of(22, 0), true, false, false, 0, 10);
        require(!stale.eligible() && stale.reason().contains("stale"), "stale weather suppression");

        var unknown = decision(LocalTime.of(22, 0), false, false, false, -1, Double.NaN);
        require(!unknown.eligible() && unknown.reason().contains("unknown"), "unknown weather suppression");

        var cloudy = decision(LocalTime.of(22, 0), true, true, false, 90, 10);
        require(!cloudy.eligible() && cloudy.reason().contains("unsuitable"), "cloud suppression");

        var clear = decision(LocalTime.of(22, 0), true, true, false, 10, 10);
        require(clear.eligible(), "clear dark-sky eligibility");

        var weatherDay = decision(LocalTime.of(22, 0), true, true, true, 0, 10);
        require(!weatherDay.eligible() && weatherDay.reason().contains("daylight"), "weather daylight suppression");

        var missingSolar = AstronomyVisibility.evaluateAutomaticReport(
                ZonedDateTime.of(DATE, LocalTime.of(22, 0), ZONE), null, null,
                true, true, false, 0, 10, 30);
        require(!missingSolar.eligible() && missingSolar.reason().contains("unknown"), "missing solar data suppression");

        System.out.println("Automatic astronomy gate regression passed.");
    }

    private static AstronomyVisibility.AutomaticReportDecision decision(
            LocalTime time, boolean present, boolean fresh, boolean daytime,
            int clouds, double visibilityKm) {
        return AstronomyVisibility.evaluateAutomaticReport(
                ZonedDateTime.of(DATE, time, ZONE), LocalTime.of(7, 49), LocalTime.of(17, 10),
                present, fresh, daytime, clouds, visibilityKm, 30);
    }

    private static void require(boolean value, String label) {
        if (!value) throw new AssertionError(label + " failed");
    }
}
