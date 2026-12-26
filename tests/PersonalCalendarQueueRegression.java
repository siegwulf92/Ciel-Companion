import com.cielcompanion.service.PersonalCalendarOccasionQueue;
import com.cielcompanion.service.PersonalCalendarService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;

public final class PersonalCalendarQueueRegression {
    public static void main(String[] args) throws Exception {
        Path file = Files.createTempDirectory("calendar-queue-").resolve("calendar.json");
        PersonalCalendarService service = new PersonalCalendarService(file);
        service.upsert("Fixture", "birthday", 6, 10);
        PersonalCalendarOccasionQueue queue = new PersonalCalendarOccasionQueue(service);
        int[] calls = {0};
        check(!queue.deliver(LocalDate.of(2025, 6, 10), false, d -> "dynamic", d -> "cached", (t, d) -> true), "unsafe window defers");
        check(queue.deliver(LocalDate.of(2025, 6, 10), true, d -> "dynamic", d -> "cached", (t, d) -> { calls[0]++; check(t.equals("dynamic"), "dynamic first"); return true; }), "dynamic delivery");
        check(!queue.deliver(LocalDate.of(2025, 6, 10), true, d -> "again", d -> "cached", (t, d) -> true), "dedupe");
        service.finish(service.due(LocalDate.of(2025, 6, 11)).orElseThrow(), true);
        service.upsert("Other", "birthday", 6, 11);
        check(!queue.deliver(LocalDate.of(2025, 6, 11), true, d -> "", d -> "cached", (t, d) -> { check(t.equals("cached"), "cached fallback"); return false; }), "failed callback does not claim");
        check(queue.deliver(LocalDate.of(2025, 6, 11), true, d -> "", d -> "cached", (t, d) -> true), "retry after failure");
        check(queue.deliver(LocalDate.of(2025, 6, 11), true, d -> "", d -> "cached", (t, d) -> true) == false, "delivered stage is deduped");
        check(calls[0] == 1, "one successful dynamic callback");
        System.out.println("Personal calendar queue regression passed: safe deferral, dynamic-first, cached fallback, callback retry and no duplicate delivery.");
    }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
