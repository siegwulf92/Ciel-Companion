package com.cielcompanion.service;

import com.cielcompanion.CielCompanion;
import com.cielcompanion.CielState;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Read-only APC PowerChute observer and guarded power-failover coordinator.
 * Unknown, stale, or contradictory telemetry never triggers a shutdown.
 */
public final class ApcUpsService {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Pattern STATUS_REGISTER = Pattern.compile(
            "StatusRegister.*?\\b(\\d+)\\s+0x([0-9a-f]+)", Pattern.CASE_INSENSITIVE);
    private static final DateTimeFormatter FILE_STAMP = DateTimeFormatter.ofPattern(
            "yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter POWERCHUTE_STATUS_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss,SSS");
    private static final DateTimeFormatter POWERCHUTE_DATA_TIME =
            DateTimeFormatter.ofPattern("M/d/yyyy HH:mm:ss");
    private static final Pattern STATUS_TIME = Pattern.compile(
            "^(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2},\\d{3})");
    private static final Object LOCK = new Object();
    private static volatile boolean started;
    private static volatile boolean quiesced;
    private static ScheduledExecutorService scheduler;
    private static ScheduledFuture<?> forcedShutdown;
    private static Path root, statePath, logPath;
    private static Path batteryReminderPath;
    private static LocalDate batteryReferenceDate;
    private static LocalDate batteryReminderDueDate;
    private static boolean batteryReminderLogged;
    private static int confirmedBatterySamples;
    private static long lastUnknownLogMs;
    private static long onBatterySinceMs;
    private static long powerGeneration;

    private ApcUpsService() {}

    public record Snapshot(boolean utilityKnown, boolean onBattery, OptionalInt batteryPercent,
                           OptionalLong remainingSeconds, boolean endpointReachable,
                           String source, Instant observedAt) {}

    public static void start(Path companionRoot) {
        synchronized (LOCK) {
            if (started || !Settings.isUpsEnabled()) return;
            root = companionRoot.toAbsolutePath().normalize();
            statePath = root.resolve(".local/ups/ups-state.json");
            logPath = root.resolve("Ciel/logs/ups-power-failover.log");
            batteryReminderPath = root.resolve(".local/ups/battery-reminder.json");
            try {
                Files.createDirectories(statePath.getParent());
                Files.createDirectories(logPath.getParent());
            } catch (IOException e) {
                System.err.println("Ciel UPS Warning: cannot create UPS state directory: " + e.getMessage());
                return;
            }
            initializeBatteryReminder();
            started = true;
            scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "Ciel-APC-UPS-Monitor");
                t.setDaemon(true);
                return t;
            });
            scheduler.scheduleWithFixedDelay(ApcUpsService::pollSafely, 0,
                    Settings.getUpsPollIntervalSeconds(), TimeUnit.SECONDS);
            appendLog("monitor_started host=" + Settings.getUpsHost() + " port=" + Settings.getUpsPort());
            System.out.println("Ciel UPS: APC monitor active (PowerChute port " + Settings.getUpsPort() + ").");
        }
    }

    public static void stop() {
        synchronized (LOCK) {
            started = false;
            if (forcedShutdown != null) forcedShutdown.cancel(false);
            forcedShutdown = null;
            if (scheduler != null) scheduler.shutdownNow();
            scheduler = null;
            onBatterySinceMs = 0L;
            confirmedBatterySamples = 0;
            quiesced = false;
            batteryReminderLogged = false;
        }
    }

    public static boolean isQuiesced() { return quiesced; }

    public static Snapshot readSnapshot() {
        boolean endpoint = canConnect(Settings.getUpsHost(), Settings.getUpsPort());
        StatusSignal status = readStatusSignal(Path.of(Settings.getUpsLogPath()));
        DataSignal data = readDataSignal(Path.of(Settings.getUpsDataLogPath()));
        ReconciledSignal reconciled = reconcileSignals(status, data);
        return new Snapshot(reconciled.known, reconciled.onBattery, data.capacity, data.remainingSeconds,
                endpoint, reconciled.source, Instant.now());
    }

    private static void pollSafely() {
        try {
            Snapshot snapshot = readSnapshot();
            if (snapshot.utilityKnown() && snapshot.onBattery()) {
                if (onBatterySinceMs == 0L) onBatterySinceMs = System.currentTimeMillis();
            } else if (snapshot.utilityKnown()) {
                onBatterySinceMs = 0L;
            }
            persistSnapshot(snapshot);
            checkBatteryReminder();
            if (!snapshot.utilityKnown()) {
                if (confirmedBatterySamples != 0) appendLog("sample_unknown reset_confirmation");
                confirmedBatterySamples = 0;
                long now = System.currentTimeMillis();
                if (now - lastUnknownLogMs >= 300_000L) {
                    lastUnknownLogMs = now;
                    appendLog("signal_unknown endpoint_reachable=" + snapshot.endpointReachable()
                            + " source=" + snapshot.source());
                    System.err.println("Ciel UPS Warning: PowerChute telemetry is unavailable or stale; shutdown guard is disarmed.");
                }
                return;
            }
            if (snapshot.onBattery()) {
                confirmedBatterySamples++;
                if (!quiesced && confirmedBatterySamples >= Settings.getUpsConfirmationSamples()) beginQuiesce(snapshot);
                return;
            }
            confirmedBatterySamples = 0;
            if (quiesced) restoreFromQuiesce(snapshot);
        } catch (Exception e) {
            appendLog("monitor_error=" + e.getClass().getSimpleName());
            System.err.println("Ciel UPS Warning: monitor sample failed: " + e.getMessage());
        }
    }

    private static void beginQuiesce(Snapshot snapshot) {
        synchronized (LOCK) {
            if (quiesced) return;
            quiesced = true;
            powerGeneration++;
            CielState.setPowerFailoverPending(true);
            CielState.setPerformingColdShutdown(true);
            CielState.setLockedOut(true);
            CielState.setNextSpeakAt(Long.MAX_VALUE);
            SessionRecoveryService.requestShutdown("planned_ups_power_failure");
            writeWorkCheckpoint(snapshot);
            SpeechService.cancelSequentialSpeech();
            SpeechService.stopCurrentPlayback();
            try { CielCompanion.killJarvis(); } catch (Exception e) { appendLog("local_router_stop_failed=" + e.getClass().getSimpleName()); }
            long shutdownDelay = snapshot.remainingSeconds().isPresent()
                    && snapshot.remainingSeconds().getAsLong() <= Settings.getUpsForceShutdownRemainingSeconds()
                    ? 0L : Settings.getUpsShutdownDelaySeconds();
            appendLog("utility_lost confirmed_samples=" + confirmedBatterySamples +
                    " battery_percent=" + formatCapacity(snapshot.batteryPercent()) +
                    " remaining_seconds=" + formatRemaining(snapshot.remainingSeconds()) +
                    " forced_shutdown_after_seconds=" + shutdownDelay);
            System.err.println("Ciel UPS: utility loss confirmed; Ciel is quiesced while the UPS is on battery.");
            if (scheduler != null) forcedShutdown = scheduler.schedule(ApcUpsService::forceShutdownIfStillOnBattery,
                    shutdownDelay, TimeUnit.SECONDS);
        }
    }

    private static void restoreFromQuiesce(Snapshot snapshot) {
        synchronized (LOCK) {
            if (!quiesced) return;
            if (forcedShutdown != null) forcedShutdown.cancel(false);
            forcedShutdown = null;
            quiesced = false;
            CielState.setPowerFailoverPending(false);
            CielState.setPerformingColdShutdown(false);
            CielState.setLockedOut(false);
            CielState.setNextSpeakAt(System.currentTimeMillis() + Settings.getMinGlobalGapSec() * 1000L);
            long generation = powerGeneration;
            appendLog("utility_restored battery_percent=" + formatCapacity(snapshot.batteryPercent()));
            System.out.println("Ciel UPS: utility restored; pending power-failover shutdown cancelled.");
            // The quiesce path deliberately stopped OpenJarvis.  Restore it
            // asynchronously now that utility power is confirmed; otherwise
            // the JVM survives but media scraping, finance, and speech-routing
            // requests remain connection-refused until a full restart.
            CielCompanion.restartJarvisAfterPowerRestore(
                    () -> isPowerRestoreRecoveryValid(generation));
        }
    }

    /** A recovery started for an earlier power transition must not revive the
     * router after a second battery transition has quiesced Ciel again. */
    public static boolean isPowerRestoreRecoveryValid(long generation) {
        synchronized (LOCK) { return isRecoveryGenerationValid(quiesced, powerGeneration, generation); }
    }

    static boolean isRecoveryGenerationValid(boolean currentlyQuiesced, long currentGeneration,
                                              long requestedGeneration) {
        return !currentlyQuiesced && currentGeneration == requestedGeneration;
    }

    private static void forceShutdownIfStillOnBattery() {
        Snapshot snapshot;
        try { snapshot = readSnapshot(); }
        catch (RuntimeException e) { appendLog("forced_shutdown_cancelled reason=read_failed"); return; }
        if (!snapshot.utilityKnown() || !snapshot.onBattery()) {
            appendLog("forced_shutdown_cancelled reason=utility_restored_or_signal_unknown");
            if (snapshot.utilityKnown()) restoreFromQuiesce(snapshot);
            return;
        }
        if (!Settings.isUpsForceShutdownEnabled()) {
            appendLog("forced_shutdown_disabled_by_settings");
            System.err.println("Ciel UPS Warning: battery still draining after grace period; forced shutdown disabled.");
            return;
        }
        if (snapshot.batteryPercent().isPresent()
                && snapshot.batteryPercent().getAsInt() <= Settings.getUpsForceShutdownBatteryPercent()) {
            appendLog("battery_threshold_reached percent=" + snapshot.batteryPercent().getAsInt()
                    + " threshold=" + Settings.getUpsForceShutdownBatteryPercent());
        }
        if (snapshot.remainingSeconds().isPresent()
                && snapshot.remainingSeconds().getAsLong() <= Settings.getUpsForceShutdownRemainingSeconds()) {
            appendLog("remaining_runtime_threshold_reached seconds=" + snapshot.remainingSeconds().getAsLong()
                    + " threshold=" + Settings.getUpsForceShutdownRemainingSeconds());
        }
        appendLog("forced_shutdown_requested battery_percent=" + formatCapacity(snapshot.batteryPercent())
                + " remaining_seconds=" + formatRemaining(snapshot.remainingSeconds()));
        // Do not exit the JVM unless the OS command was actually launched;
        // a failed shutdown request must remain visible and retryable.
        if (CielCompanion.forcePowerShutdown()) return;
        appendLog("forced_shutdown_launch_failed");
        System.err.println("Ciel UPS Error: Windows shutdown could not be launched; Ciel remains quiesced.");
    }

    private static void writeWorkCheckpoint(Snapshot snapshot) {
        if (root == null) return;
        try {
            Path drafts = root.resolve("Ciel/requests/drafts");
            Files.createDirectories(drafts);
            String stamp = FILE_STAMP.format(Instant.now());
            Path draft = drafts.resolve("UPS-Power-Failure-" + stamp + ".md");
            String text = "# UPS power-failure checkpoint\n\n" +
                    "Ciel entered a protected quiescent state after PowerChute reported utility loss.\n\n" +
                    "- Observed at: " + snapshot.observedAt() + "\n" +
                    "- Signal source: " + snapshot.source() + "\n" +
                    "- Battery capacity: " + formatCapacity(snapshot.batteryPercent()) + "\n" +
                    "- Estimated runtime remaining: " + formatRemaining(snapshot.remainingSeconds()) + "\n" +
                    "- Grace period: " + Settings.getUpsShutdownDelaySeconds() + " seconds\n";
            Files.writeString(draft, text, StandardCharsets.UTF_8);
            appendLog("checkpoint_written=" + draft);
        } catch (IOException e) { appendLog("checkpoint_write_failed=" + e.getClass().getSimpleName()); }
    }

    private static void persistSnapshot(Snapshot snapshot) {
        if (statePath == null) return;
        try {
            JsonObject json = new JsonObject();
            json.addProperty("observed_at", snapshot.observedAt().toString());
            json.addProperty("utility_known", snapshot.utilityKnown());
            json.addProperty("on_battery", snapshot.onBattery());
            json.addProperty("endpoint_reachable", snapshot.endpointReachable());
            json.addProperty("source", snapshot.source());
            if (snapshot.batteryPercent().isPresent()) json.addProperty("battery_percent", snapshot.batteryPercent().getAsInt());
            if (snapshot.remainingSeconds().isPresent()) json.addProperty("remaining_seconds", snapshot.remainingSeconds().getAsLong());
            json.addProperty("battery_threshold_percent", Settings.getUpsForceShutdownBatteryPercent());
            json.addProperty("remaining_seconds_threshold", Settings.getUpsForceShutdownRemainingSeconds());
            json.addProperty("shutdown_delay_seconds", Settings.getUpsShutdownDelaySeconds());
            json.addProperty("shutdown_guard_state", quiesced ? "quiesced" : "armed-or-disarmed");
            if (batteryReferenceDate != null) json.addProperty("battery_reference_date", batteryReferenceDate.toString());
            if (batteryReminderDueDate != null) json.addProperty("battery_reminder_due", batteryReminderDueDate.toString());
            json.addProperty("battery_reminder_years", Settings.getUpsBatteryReminderYears());
            if (onBatterySinceMs > 0L) {
                json.addProperty("on_battery_since", Instant.ofEpochMilli(onBatterySinceMs).toString());
                json.addProperty("on_battery_duration_seconds",
                        Math.max(0L, (System.currentTimeMillis() - onBatterySinceMs) / 1000L));
            }
            Path temp = statePath.resolveSibling(statePath.getFileName() + ".tmp");
            Files.writeString(temp, GSON.toJson(json), StandardCharsets.UTF_8);
            Files.move(temp, statePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) { appendLog("state_write_failed=" + e.getClass().getSimpleName()); }
    }

    private static void initializeBatteryReminder() {
        if (!Settings.isUpsBatteryReminderEnabled()) return;
        LocalDate configured = parseDate(Settings.getUpsBatteryReferenceDate());
        if (configured != null) {
            batteryReferenceDate = configured;
        } else {
            batteryReferenceDate = readReminderDate("reference_date");
            if (batteryReferenceDate == null) batteryReferenceDate = LocalDate.now();
        }
        batteryReminderDueDate = batteryReferenceDate.plusYears(Settings.getUpsBatteryReminderYears());
        writeReminderState(false);
    }

    private static void checkBatteryReminder() {
        if (!Settings.isUpsBatteryReminderEnabled() || batteryReminderDueDate == null) return;
        if (LocalDate.now().isBefore(batteryReminderDueDate)) return;
        writeReminderState(true);
        if (batteryReminderLogged) return;
        batteryReminderLogged = true;
        String message = "UPS battery age reminder due; verify runtime and plan a battery test/replacement. due="
                + batteryReminderDueDate;
        appendLog("battery_reminder_due reference_date=" + batteryReferenceDate
                + " due=" + batteryReminderDueDate);
        System.out.println("Ciel UPS Reminder: " + message);
        try {
            Path request = root.resolve("Ciel/requests/UPS-Battery-Reminder.md");
            Files.createDirectories(request.getParent());
            Files.writeString(request, "# UPS battery maintenance reminder\n\n"
                    + "The advisory replacement/test window has arrived.\n\n"
                    + "- Reference date: " + batteryReferenceDate + "\n"
                    + "- Reminder window: " + Settings.getUpsBatteryReminderYears() + " years\n"
                    + "- Due date: " + batteryReminderDueDate + "\n"
                    + "- Check observed runtime against the UPS rating before replacing.\n",
                    StandardCharsets.UTF_8);
        } catch (IOException e) { appendLog("battery_reminder_write_failed=" + e.getClass().getSimpleName()); }
    }

    private static LocalDate readReminderDate(String key) {
        if (batteryReminderPath == null || !Files.isRegularFile(batteryReminderPath)) return null;
        try {
            JsonObject json = GSON.fromJson(Files.readString(batteryReminderPath), JsonObject.class);
            if (json != null && json.has(key)) return parseDate(json.get(key).getAsString());
        } catch (Exception ignored) {}
        return null;
    }

    private static LocalDate parseDate(String value) {
        if (value == null || value.isBlank()) return null;
        try { return LocalDate.parse(value.trim()); } catch (RuntimeException ignored) { return null; }
    }

    private static void writeReminderState(boolean due) {
        if (batteryReminderPath == null || batteryReferenceDate == null) return;
        try {
            JsonObject json = new JsonObject();
            json.addProperty("reference_date", batteryReferenceDate.toString());
            json.addProperty("reference_source", Settings.getUpsBatteryReferenceDate().isBlank() ? "first_observation" : "settings");
            json.addProperty("reminder_years", Settings.getUpsBatteryReminderYears());
            json.addProperty("due_date", batteryReminderDueDate == null ? "" : batteryReminderDueDate.toString());
            json.addProperty("due", due);
            json.addProperty("updated_at", Instant.now().toString());
            Path temporary = batteryReminderPath.resolveSibling(batteryReminderPath.getFileName() + ".tmp");
            Files.writeString(temporary, GSON.toJson(json), StandardCharsets.UTF_8);
            Files.move(temporary, batteryReminderPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) { appendLog("battery_reminder_state_write_failed=" + e.getClass().getSimpleName()); }
    }

    private static StatusSignal readStatusSignal(Path path) {
        if (!Files.isRegularFile(path)) return new StatusSignal(false, false);
        try {
            List<String> lines = readTailLines(path, 128 * 1024);
            for (int i = lines.size() - 1; i >= 0; i--) {
                String line = lines.get(i);
                Matcher m = STATUS_REGISTER.matcher(line);
                if (m.find()) {
                    Instant eventAt = parseStatusTimestamp(line);
                    if (!isFreshEvent(eventAt)) return new StatusSignal(false, false, eventAt);
                    int value = Integer.parseInt(m.group(1));
                    int hex = Integer.parseInt(m.group(2), 16);
                    return new StatusSignal(true, (hex & 0x10) != 0 || (value & 0x10) != 0, eventAt);
                }
            }
        } catch (Exception ignored) {}
        return new StatusSignal(false, false);
    }

    private static DataSignal readDataSignal(Path path) {
        if (!Files.isRegularFile(path)) return new DataSignal(false, false, OptionalInt.empty(), OptionalLong.empty());
        try {
            List<String> lines = readTailLines(path, 128 * 1024);
            String latest = null;
            String header = null;
            int latestIndex = -1;
            for (int i = lines.size() - 1; i >= 0; i--) {
                String line = lines.get(i).trim();
                if (!line.isBlank() && !line.startsWith("Date and Time")) { latest = line; latestIndex = i; break; }
            }
            if (latest == null) return new DataSignal(false, false, OptionalInt.empty(), OptionalLong.empty());
            Instant eventAt = parseDataTimestamp(latest);
            if (!isFreshEvent(eventAt)) {
                return new DataSignal(false, false, OptionalInt.empty(), OptionalLong.empty(), eventAt);
            }
            for (int i = latestIndex - 1; i >= 0; i--) {
                String candidate = lines.get(i).trim();
                if (candidate.toLowerCase().contains("runtime") || candidate.toLowerCase().contains("remaining")) {
                    header = candidate;
                    break;
                }
            }
            String[] columns = latest.split("\\t", -1);
            if (columns.length < 4) return new DataSignal(false, false, OptionalInt.empty(), OptionalLong.empty());
            OptionalInt capacity = OptionalInt.empty();
            if (columns.length >= 15) try { capacity = OptionalInt.of((int) Math.round(Double.parseDouble(columns[14].trim()))); } catch (NumberFormatException ignored) {}
            String lineVoltage = columns[3].trim();
            boolean onBattery = lineVoltage.equalsIgnoreCase("N/A") || lineVoltage.isBlank();
            OptionalLong remaining = parseRemainingSeconds(header, columns);
            return new DataSignal(onBattery || lineVoltage.matches("[-+]?\\d+(\\.\\d+)?"), onBattery, capacity, remaining, eventAt);
        } catch (Exception ignored) { return new DataSignal(false, false, OptionalInt.empty(), OptionalLong.empty()); }
    }

    private static OptionalLong parseRemainingSeconds(String header, String[] columns) {
        if (header == null || columns == null) return OptionalLong.empty();
        String[] labels = header.split("\\t", -1);
        for (int i = 0; i < Math.min(labels.length, columns.length); i++) {
            String label = labels[i].toLowerCase();
            if (!label.contains("runtime") && !label.contains("remaining")) continue;
            try {
                double value = Double.parseDouble(columns[i].trim());
                if (!Double.isFinite(value) || value < 0) continue;
                long seconds = (label.contains("second") || label.matches(".*\\bsec\\b.*"))
                        ? Math.round(value) : Math.round(value * 60.0);
                return OptionalLong.of(Math.max(0L, seconds));
            } catch (NumberFormatException ignored) {}
        }
        return OptionalLong.empty();
    }

    private static String formatRemaining(OptionalLong value) {
        return value != null && value.isPresent() ? Long.toString(value.getAsLong()) : "unknown";
    }

    private static boolean isFresh(Path path) {
        try {
            if (!Files.isRegularFile(path)) return false;
            long age = Math.max(0L, System.currentTimeMillis() - Files.getLastModifiedTime(path).toMillis());
            return age <= Settings.getUpsStatusFreshSeconds() * 1000L;
        } catch (IOException e) { return false; }
    }

    /** Freshness is based on the timestamp of the actual UPS event, never on
     * an unrelated write elsewhere in PowerChute's log file. */
    private static boolean isFreshEvent(Instant eventAt) {
        if (eventAt == null) return false;
        long age = java.time.Duration.between(eventAt, Instant.now()).toMillis();
        long maxAge = Settings.getUpsStatusFreshSeconds() * 1000L;
        // A clock-skewed future record is not current evidence either.
        return age >= -300_000L && age <= maxAge;
    }

    private static Instant parseStatusTimestamp(String line) {
        Matcher m = STATUS_TIME.matcher(line == null ? "" : line);
        if (!m.find()) return null;
        try {
            return LocalDateTime.parse(m.group(1), POWERCHUTE_STATUS_TIME)
                    .atZone(ZoneId.systemDefault()).toInstant();
        } catch (DateTimeParseException e) { return null; }
    }

    private static Instant parseDataTimestamp(String line) {
        if (line == null) return null;
        String first = line.split("\\t", -1)[0].trim();
        try {
            return LocalDateTime.parse(first, POWERCHUTE_DATA_TIME)
                    .atZone(ZoneId.systemDefault()).toInstant();
        } catch (DateTimeParseException e) { return null; }
    }

    /** Read only the tail of a potentially unbounded PowerChute log. */
    private static List<String> readTailLines(Path path, int maxBytes) throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(path.toFile(), "r")) {
            long length = file.length();
            long start = Math.max(0L, length - maxBytes);
            file.seek(start);
            if (start > 0) file.readLine(); // discard a partial first line
            List<String> lines = new java.util.ArrayList<>();
            String line;
            while ((line = file.readLine()) != null) {
                lines.add(new String(line.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8));
            }
            return lines;
        }
    }

    private static boolean canConnect(String host, int port) {
        try (Socket socket = new Socket()) { socket.connect(new InetSocketAddress(host, port), 300); return true; }
        catch (IOException e) { return false; }
    }

    private static String formatCapacity(OptionalInt value) { return value.isPresent() ? value.getAsInt() + "%" : "unknown"; }

    private static void appendLog(String message) {
        try {
            if (logPath == null) return;
            Files.writeString(logPath, Instant.now() + " " + message + System.lineSeparator(), StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE,
                    java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException ignored) {}
    }

    static ReconciledSignal reconcileSignals(StatusSignal status, DataSignal data) {
        if (status.known && data.known && status.onBattery != data.onBattery) {
            return new ReconciledSignal(false, false, "contradictory PowerChute status/data");
        }
        if (status.known) return new ReconciledSignal(true, status.onBattery, "PowerChute status register");
        if (data.known) return new ReconciledSignal(true, data.onBattery, "PowerChute DataLog");
        return new ReconciledSignal(false, false, "no fresh UPS signal");
    }

    record StatusSignal(boolean known, boolean onBattery, Instant eventAt) {
        StatusSignal(boolean known, boolean onBattery) { this(known, onBattery, null); }
    }
    record DataSignal(boolean known, boolean onBattery, OptionalInt capacity,
                      OptionalLong remainingSeconds, Instant eventAt) {
        DataSignal(boolean known, boolean onBattery, OptionalInt capacity,
                   OptionalLong remainingSeconds) {
            this(known, onBattery, capacity, remainingSeconds, null);
        }
    }
    record ReconciledSignal(boolean known, boolean onBattery, String source) {}
}
