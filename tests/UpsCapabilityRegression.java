import com.cielcompanion.service.DeviceProfileService;
import com.google.gson.JsonObject;

/** Deterministic UPS capability matrix; does not require APC hardware. */
public final class UpsCapabilityRegression {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static JsonObject capability(boolean endpoint, boolean log) {
        JsonObject value = new JsonObject();
        DeviceProfileService.addUpsAvailability(value, endpoint, log);
        return value;
    }

    public static void main(String[] args) {
        JsonObject neither = capability(false, false);
        check("not_available".equals(neither.get("status").getAsString()),
                "neither endpoint nor file should be unavailable");
        JsonObject endpointOnly = capability(true, false);
        check("available".equals(endpointOnly.get("status").getAsString()),
                "reachable endpoint should be available");
        JsonObject fileOnly = capability(false, true);
        check("available".equals(fileOnly.get("status").getAsString()),
                "telemetry file should be available");
        JsonObject both = capability(true, true);
        check("available".equals(both.get("status").getAsString()),
                "endpoint and telemetry file should be available");
        check(!neither.get("endpoint_reachable").getAsBoolean()
                        && !neither.get("telemetry_file_present").getAsBoolean(),
                "independent observations must remain false when absent");
        System.out.println("UPS capability matrix regression passed.");
    }
}
