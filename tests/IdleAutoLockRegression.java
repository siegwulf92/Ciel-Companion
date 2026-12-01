import com.cielcompanion.service.Settings;

/** Runs in separate JVMs because the runtime profile is fixed at startup. */
public class IdleAutoLockRegression {
    public static void main(String[] args) {
        Settings.initialize();
        boolean expected = Boolean.parseBoolean(args[0]);
        if (Settings.isIdleAutoLockEnabled() != expected) {
            throw new AssertionError("Expected idle auto-lock to be " + expected);
        }
        System.out.println("Idle auto-lock configuration regression passed (enabled=" + expected + ").");
    }
}
