import com.cielcompanion.service.AutomaticAstronomyDeliveryBatch;
import com.cielcompanion.service.LineManager.DialogueLine;

import java.time.LocalDate;
import java.util.List;

/** Date, expiry, generation, and partial-delivery safety regression. */
public final class AutomaticAstronomyDeliveryBatchRegression {
    public static void main(String[] args) {
        LocalDate date = LocalDate.of(2026, 12, 31);
        long now = 1_000_000L;
        var batch = new AutomaticAstronomyDeliveryBatch(7L, date, now + 900_000L,
                List.of(new DialogueLine("one", "one"), new DialogueLine("two", "two")));
        require(batch.isCurrent(7L, date, now), "current batch accepted");
        require(!batch.isCurrent(8L, date, now), "late generation rejected");
        require(!batch.isCurrent(7L, date.plusDays(1), now), "date rollover rejected");
        require(!batch.isCurrent(7L, date, now + 900_001L), "expired batch rejected");
        require(!batch.recordResult(false) && batch.deliveredCount() == 0, "failed first line stays pending");
        require(!batch.recordResult(true) && batch.deliveredCount() == 1, "partial result advances once");
        require(batch.recordResult(true) && batch.complete(), "final result completes batch");
        System.out.println("Automatic astronomy delivery-batch regression passed.");
    }

    private static void require(boolean value, String label) {
        if (!value) throw new AssertionError(label + " failed");
    }
}
