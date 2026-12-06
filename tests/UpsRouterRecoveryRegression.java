import java.nio.file.Files;
import java.nio.file.Path;

/** Focused source regression for the UPS quiesce -> utility restore path. */
public final class UpsRouterRecoveryRegression {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args.length == 0 ? "." : args[0]);
        String ups = Files.readString(root.resolve("src/main/java/com/cielcompanion/service/ApcUpsService.java"));
        String companion = Files.readString(root.resolve("src/main/java/com/cielcompanion/CielCompanion.java"));
        int restore = ups.indexOf("utility restored; pending power-failover shutdown cancelled.");
        check(restore >= 0, "restore path missing");
        int restartCall = ups.indexOf("CielCompanion.restartJarvisAfterPowerRestore(", restore);
        check(restartCall > restore, "utility restoration must request router recovery");
        check(companion.contains("public static void restartJarvisAfterPowerRestore()"),
                "router recovery entry point missing");
        check(companion.contains("ensureJarvisServerRunning()"),
                "router recovery must use the normal readiness path");
        System.out.println("UPS router recovery regression passed: restore schedules guarded OpenJarvis recovery.");
    }
}
