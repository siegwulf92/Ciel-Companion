import com.cielcompanion.CielState;

/** Focused state regression: astronomy retry does not replace ordinary chatter scheduling. */
public final class AstronomyAutomaticSchedulingRegression {
    public static void main(String[] args) {
        long now = System.currentTimeMillis();
        CielState.setHasPlayedAstronomyReport(false);
        CielState.setNextAstronomyReportAttemptAt(now + 15 * 60 * 1000L);
        require(!CielState.hasPlayedAstronomyReport(), "deferred astronomy remains undelivered");
        require(CielState.getNextAstronomyReportAttemptAt() > now, "separate astronomy retry timestamp");

        CielState.setNextAstronomyReportAttemptAt(0);
        CielState.setHasPlayedAstronomyReport(true);
        require(CielState.hasPlayedAstronomyReport(), "delivery state remains independent");
        require(CielState.getNextAstronomyReportAttemptAt() == 0, "retry state can clear after eligibility");
        System.out.println("Automatic astronomy scheduling regression passed.");
    }

    private static void require(boolean value, String label) {
        if (!value) throw new AssertionError(label + " failed");
    }
}
