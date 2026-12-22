import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;

/** Focused reflection regression against the isolated ApcUpsService candidate. */
public final class ApcUpsServiceTimestampRegression {
    private static final DateTimeFormatter STATUS = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss,SSS")
            .withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter DATA = DateTimeFormatter.ofPattern("M/d/uuuu HH:mm:ss")
            .withZone(ZoneId.systemDefault());

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static boolean bool(Object record, String accessor) throws Exception {
        Method method = record.getClass().getDeclaredMethod(accessor);
        method.setAccessible(true);
        return (Boolean) method.invoke(record);
    }

    private static Object invoke(Class<?> type, String name, Class<?>[] types, Object... args) throws Exception {
        Method method = type.getDeclaredMethod(name, types);
        method.setAccessible(true);
        return method.invoke(null, args);
    }

    private static void setFreshnessWindow() throws Exception {
        Class<?> settings = Class.forName("com.cielcompanion.service.Settings");
        var field = settings.getDeclaredField("UPS_STATUS_FRESH_SECONDS");
        field.setAccessible(true);
        field.setInt(null, 120);
    }

    private static String statusLine(Instant at, int value, String hex) {
        return STATUS.format(at) + " [GetRequestRunner] WARN - [device.StatusRegister.()] "
                + value + " " + hex;
    }

    private static String dataLine(Instant at, String voltage) {
        return DATA.format(at) + "\tN/A\tN/A\t" + voltage
                + "\tN/A\t27.1\tN/A\t31.0\tN/A\tN/A\tN/A\tN/A\tN/A\tN/A\t100";
    }

    public static void main(String[] args) throws Exception {
        Class<?> service = Class.forName("com.cielcompanion.service.ApcUpsService");
        setFreshnessWindow();
        Instant now = Instant.now();

        // An unrelated append makes the file mtime fresh, but the old event is not.
        Path staleStatus = Files.createTempFile("apc-status-stale-", ".log");
        Files.writeString(staleStatus, statusLine(now.minusSeconds(600), 16, "0x10") + "\n",
                StandardCharsets.UTF_8);
        Files.setLastModifiedTime(staleStatus, FileTime.from(now));
        Object stale = invoke(service, "readStatusSignal", new Class<?>[] { Path.class }, staleStatus);
        check(!bool(stale, "known"), "stale StatusRegister inherited a fresh file mtime");

        Path futureStatus = Files.createTempFile("apc-status-future-", ".log");
        Files.writeString(futureStatus, statusLine(now.plusSeconds(30), 16, "0x10") + "\n",
                StandardCharsets.UTF_8);
        check(!bool(invoke(service, "readStatusSignal", new Class<?>[] { Path.class }, futureStatus), "known"),
                "future StatusRegister was accepted");

        Path malformedStatus = Files.createTempFile("apc-status-malformed-", ".log");
        Files.writeString(malformedStatus, "2026-02-30 12:00:00,000 [device.StatusRegister] 16 0x10\n",
                StandardCharsets.UTF_8);
        check(!bool(invoke(service, "readStatusSignal", new Class<?>[] { Path.class }, malformedStatus), "known"),
                "impossible StatusRegister date was accepted");

        // Current online and battery records remain individually meaningful.
        Path onlineData = Files.createTempFile("apc-data-online-", ".log");
        Files.write(onlineData, List.of("Date and Time\tA\tB\tInput", dataLine(now, "119.0")),
                StandardCharsets.UTF_8);
        Object online = invoke(service, "readDataSignal", new Class<?>[] { Path.class }, onlineData);
        check(bool(online, "known") && !bool(online, "onBattery"), "fresh online DataLog was not accepted");

        Path batteryData = Files.createTempFile("apc-data-battery-", ".log");
        Files.write(batteryData, List.of("Date and Time\tA\tB\tInput", dataLine(now, "N/A")),
                StandardCharsets.UTF_8);
        Object battery = invoke(service, "readDataSignal", new Class<?>[] { Path.class }, batteryData);
        check(bool(battery, "known") && bool(battery, "onBattery"), "fresh battery DataLog was not protected");

        Files.deleteIfExists(staleStatus);
        Files.deleteIfExists(futureStatus);
        Files.deleteIfExists(malformedStatus);
        Files.deleteIfExists(onlineData);
        Files.deleteIfExists(batteryData);
        System.out.println("ApcUpsService timestamp regression passed: stale mtime, fresh utility, and fresh battery.");
    }
}
