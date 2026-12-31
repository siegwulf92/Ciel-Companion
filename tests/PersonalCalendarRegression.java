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
        check(service.upsert("Beta", "birthday", 2, 28).ok(), "different labels may share a date and kind");
        check(service.upsert("Alpha", "birthday", 3, 1).ok(), "upsert edit");
        check(service.list().get(0).month() == 3, "edited date");
        check(service.delete("Alpha", "birthday", false).confirmationRequired(), "delete confirmation");
        check(service.delete("Alpha", "birthday", true).ok(), "confirmed delete");
        check(service.delete("Beta", "birthday", true).ok(), "remove shared-date fixture");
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

        PersonalCalendarService exactIdentity = new PersonalCalendarService(root.resolve("exact-identity.json"));
        check(exactIdentity.upsert("A-B", "birthday", 6, 10).ok(), "first exact identity");
        check(exactIdentity.upsert("A B", "birthday", 6, 10).ok(), "punctuation-distinct identity");
        PersonalCalendarService.Due first = exactIdentity.due(LocalDate.of(2025, 6, 10)).orElseThrow();
        check(exactIdentity.finish(first, true), "first exact identity delivery");
        PersonalCalendarService.Due second = exactIdentity.due(LocalDate.of(2025, 6, 10)).orElseThrow();
        check(!second.entry().label().equals(first.entry().label()), "punctuation-distinct identity remains deliverable");
        PersonalCalendarService restartedExact = new PersonalCalendarService(root.resolve("exact-identity.json"));
        check(restartedExact.due(LocalDate.of(2025, 6, 10)).orElseThrow().entry().label()
                .equals(second.entry().label()), "punctuation-distinct identity survives reload");

        PersonalCalendarService priority = new PersonalCalendarService(root.resolve("stage-priority.json"));
        check(priority.upsert("A-advance", "birthday", 6, 11).ok(), "advance priority fixture");
        check(priority.upsert("Z-current", "birthday", 6, 10).ok(), "current priority fixture");
        check(priority.upsert("A-follow", "birthday", 6, 9).ok(), "follow-up priority fixture");
        PersonalCalendarService.Due current = priority.due(LocalDate.of(2025, 6, 10)).orElseThrow();
        check(current.stage() == PersonalCalendarService.Stage.CURRENT && current.entry().label().equals("Z-current"),
                "current stage wins over alphabetical advance/follow-up entries");
        check(priority.finish(current, true), "current priority delivery");
        PersonalCalendarService.Due advance = priority.due(LocalDate.of(2025, 6, 10)).orElseThrow();
        check(advance.stage() == PersonalCalendarService.Stage.ADVANCE && advance.entry().label().equals("A-advance"),
                "advance stage wins over follow-up after current delivery");

        Path legacyCollisionFile = root.resolve("legacy-collision.json");
        PersonalCalendarService collision = new PersonalCalendarService(legacyCollisionFile);
        check(collision.upsert("A-B", "birthday", 7, 10).ok(), "legacy collision first entry");
        check(collision.upsert("A B", "birthday", 7, 10).ok(), "legacy collision second entry");
        Files.writeString(legacyCollisionFile.resolveSibling("personal-calendar-delivery.properties"),
                "2025.birthday:a_b.current=delivered\n", StandardCharsets.UTF_8);
        PersonalCalendarService collisionReloaded = new PersonalCalendarService(legacyCollisionFile);
        check(collisionReloaded.due(LocalDate.of(2025, 7, 10)).isPresent(),
                "ambiguous legacy receipt cannot falsely mark both exact entries delivered");
        System.out.println("Personal calendar regression passed: local-only CRUD, atomic state, malformed preservation, strict Feb29, callback delivery and yearly dedupe.");
    }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
