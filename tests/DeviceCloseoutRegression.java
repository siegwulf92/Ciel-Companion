import com.cielcompanion.service.DeviceCloseoutService;
import com.google.gson.JsonParser;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/** No-network regression coverage for the silent 06:00 ET closeout boundary. */
public final class DeviceCloseoutRegression {
    private static final ZoneId ET = ZoneId.of("America/New_York");

    public static void main(String[] args) throws Exception {
        ZonedDateTime before = ZonedDateTime.of(LocalDate.of(2026, 12, 8), LocalTime.of(5, 59, 59), ET);
        ZonedDateTime onTime = ZonedDateTime.of(LocalDate.of(2026, 12, 8), LocalTime.of(6, 0, 5), ET);
        ZonedDateTime late = ZonedDateTime.of(LocalDate.of(2026, 12, 8), LocalTime.of(9, 0), ET);
        require(!DeviceCloseoutService.isDue(before), "before cutoff is not due");
        require(DeviceCloseoutService.isDue(onTime), "cutoff is due");
        require(DeviceCloseoutService.workdayFor(onTime).equals(LocalDate.of(2026, 12, 7)), "previous workday");
        require(DeviceCloseoutService.workdayFor(late).equals(LocalDate.of(2026, 12, 7)), "late catch-up workday");

        Path root = Files.createTempDirectory("ciel-closeout-");
        Path report = DeviceCloseoutService.generateForTest(root, "ThinkPad Taylor", onTime);
        require(report != null && Files.isRegularFile(report), "report generated");
        Path same = DeviceCloseoutService.generateForTest(root, "ThinkPad Taylor", late);
        require(report.equals(same), "same workday is idempotent");
        require(Files.readAllBytes(report).length < 64 * 1024, "report remains compact");
        var json = JsonParser.parseString(Files.readString(report)).getAsJsonObject();
        require("queued".equals(json.get("status").getAsString()), "queued status");
        require(json.get("silent").getAsBoolean(), "silent report");
        require(report.getFileName().toString().equals(json.get("report_name").getAsString()), "stable report name");
        System.out.println("Device closeout regression passed.");
    }

    private static void require(boolean value, String label) {
        if (!value) throw new AssertionError(label + " failed");
    }
}
