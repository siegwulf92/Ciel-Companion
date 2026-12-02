import com.cielcompanion.service.LocationService;
import com.cielcompanion.service.Settings;

import java.nio.file.Files;
import java.nio.file.Path;

/** Exercises the runtime gate that prevents VPN/IP location leakage. */
public final class LocationPolicyRuntimeRegression {
    public static void main(String[] args) throws Exception {
        boolean expectedAvailable = args.length > 0 && Boolean.parseBoolean(args[0]);
        Settings.initialize();
        LocationService.initialize();
        if (LocationService.isLocationAvailable() != expectedAvailable) {
            throw new AssertionError("location availability mismatch: expected " + expectedAvailable);
        }
        Path snapshot = Path.of(System.getProperty("user.dir"), ".local", "current-location.json");
        if (!Files.isRegularFile(snapshot)) throw new AssertionError("location snapshot was not written");
        String json = Files.readString(snapshot);
        if (!Settings.isLocationCoordinateSharingEnabled()
                && (json.contains("\"latitude\"") || json.contains("\"longitude\""))) {
            throw new AssertionError("coordinates leaked into the shared snapshot");
        }
        System.out.println("Location policy runtime regression passed: available=" + expectedAvailable);
        System.exit(0);
    }
}
