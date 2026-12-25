import com.cielcompanion.service.PersonalCalendarService;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;

/** Focused, fixture-only regression; no personal names or production paths. */
public final class PersonalCalendarRegression {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("personal-calendar-regression-");
        Path file = root.resolve("personal-calendar.json");
        PersonalCalendarService service = new PersonalCalendarService(file);
        check(service.list().isEmpty(), "fresh install must be empty");
        check(service.upsert("Alpha", "birthday", 2, 28).ok(), "create");
        check(!service.upsert("Beta", "birthday", 2, 28).ok(), "same date/kind collision");
        check(service.upsert("Alpha", "birthday", 3, 1).ok(), "upsert edit");
        check(service.list().get(0).month() == 3, "edited date");
        check(service.delete("Alpha", "birthday", false).confirmationRequired(), "delete confirmation");
        check(service.delete("Alpha", "birthday", true).ok(), "confirmed delete");
        check(service.upsert("Leap", "birthday", 2, 29).ok(), "valid leap date");
        check(service.due(LocalDate.of(2025, 2, 28)).isEmpty(), "Feb29 must not guess Feb28");
        check(service.due(LocalDate.of(2028, 2, 29)).isPresent(), "Feb29 leap year");
        PersonalCalendarService.Due due = service.due(LocalDate.of(2028, 2, 29)).orElseThrow();
        check(!service.finish(due, false), "failed speech cannot claim");
        check(service.finish(due, true), "successful speech claims");
        check(service.due(LocalDate.of(2028, 2, 29)).isEmpty(), "year/stage dedupe");
        service.upsert("Lead", "birthday", 7, 10);
        System.setProperty("ciel.personalCalendar.advanceDays", "3");
        check(service.due(LocalDate.of(2025, 7, 7)).isPresent(), "configurable advance lead");
        System.clearProperty("ciel.personalCalendar.advanceDays");
        String valid = Files.readString(file, StandardCharsets.UTF_8);
        Files.writeString(file, "{\"schemaVersion\":1,\"entries\":[{\"label\":\"broken\",\"kind\":\"birthday\",\"month\":99,\"day\":1}]}", StandardCharsets.UTF_8);
        service.reloadIfChanged();
        check(service.list().size() == 2 && service.list().stream().anyMatch(e -> e.label().equals("Leap")), "malformed edit preserves prior state");
        Files.writeString(file, valid, StandardCharsets.UTF_8);
        service.reloadIfChanged();
        check(service.list().size() == 2, "valid manual reload");
        System.out.println("Personal calendar regression passed: local-only CRUD, atomic state, malformed preservation, strict Feb29, callback delivery and yearly dedupe.");
    }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
