import com.cielcompanion.service.PersonalCalendarCommandRouter;

public final class PersonalCalendarCommandRegression {
    public static void main(String[] args) {
        check(PersonalCalendarCommandRouter.parse("add birthday Fixture on February 29", true).type() == PersonalCalendarCommandRouter.Type.ADD, "add wake route");
        check(PersonalCalendarCommandRouter.parse("add birthday Fixture on February 29", false).type() == PersonalCalendarCommandRouter.Type.IGNORED, "background speech ignored");
        check(PersonalCalendarCommandRouter.parse("delete birthday Fixture", true).requiresConfirmation(), "delete requires confirmation");
        check(PersonalCalendarCommandRouter.parse("confirm delete birthday Fixture", true).confirmed(), "explicit confirmation");
        check(PersonalCalendarCommandRouter.parse("list personal calendar", true).type() == PersonalCalendarCommandRouter.Type.LIST, "list route");
        System.out.println("Personal calendar command regression passed: wake-word gate and explicit deletion confirmation.");
    }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
