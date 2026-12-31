import com.cielcompanion.service.AutomaticAstronomyDeliveryState;

/** Result-state regression for cancellation, admission, partial, and complete delivery. */
public final class AutomaticAstronomyDeliveryStateRegression {
    public static void main(String[] args) {
        AutomaticAstronomyDeliveryState delivery = new AutomaticAstronomyDeliveryState(3);
        require(delivery.nextIndex() == 0 && !delivery.complete(), "initial pending state");
        require(!delivery.recordDelivered(), "first successful line is partial");
        require(delivery.nextIndex() == 1, "first line advances once");

        // A failed/no-play result does not advance or falsely complete the report.
        require(!delivery.recordResult(false), "failed line does not complete");
        require(delivery.nextIndex() == 1, "failed line remains pending");
        require(!delivery.recordDelivered(), "second successful line is partial");
        require(delivery.nextIndex() == 2, "second line advances once");
        require(delivery.recordDelivered() && delivery.complete(), "final successful line completes");
        require(delivery.nextIndex() == 3, "completed index is stable");

        require(!AutomaticAstronomyDeliveryState.safeToContinue(false, false, false, false, false, false, false), "stale report denied");
        require(!AutomaticAstronomyDeliveryState.safeToContinue(true, true, false, false, false, false, false), "locked session denied");
        require(!AutomaticAstronomyDeliveryState.safeToContinue(true, false, true, false, false, false, false), "gaming denied");
        require(!AutomaticAstronomyDeliveryState.safeToContinue(true, false, false, true, false, false, false), "media denied");
        require(!AutomaticAstronomyDeliveryState.safeToContinue(true, false, false, false, false, false, true), "pending speech denied");
        require(AutomaticAstronomyDeliveryState.safeToContinue(true, false, false, false, false, false, false), "quiet delivery admitted");
        System.out.println("Automatic astronomy delivery-state regression passed.");
    }

    private static void require(boolean value, String label) {
        if (!value) throw new AssertionError(label + " failed");
    }
}
