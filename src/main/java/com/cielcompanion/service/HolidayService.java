package com.cielcompanion.service;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.Month;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.nio.charset.StandardCharsets;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import com.cielcompanion.util.ProjectPaths;
import com.cielcompanion.service.LineManager.DialogueLine;

public class HolidayService {

    private static final Object GREETING_LOCK = new Object();
    private static final List<String> FIXED_HOLIDAYS = List.of(
            "New Year's Day", "Valentine's Day", "Mario Day", "Pi Day", "St. Patrick's Day",
            "Star Wars Day", "Independence Day", "Halloween", "N7 Day", "Christmas Eve",
            "Christmas", "New Year's Eve", "Martin Luther King Jr. Day", "Presidents' Day",
            "Memorial Day", "Mother's Day", "Father's Day", "Juneteenth", "Labor Day",
            "Columbus Day", "Veterans Day", "Thanksgiving");
    private static final List<String> POST_EVENT_HOLIDAYS = List.of(
            "Thanksgiving", "Christmas", "New Year's Eve", "Valentine's Day", "Mother's Day", "Father's Day");
    private static String deliveredGreetingKey = "";
    private static String inFlightGreetingKey = "";
    private static long inFlightReservationId;
    private static final Set<String> deliveredGreetingKeys = new HashSet<>();
    private static boolean stateLoaded;
    private static boolean newYearStatePresent;
    private static int newYearWatermarkYear = -1;
    private static int newYearDeliveredYear = -1;
    private static boolean persistencePending;
    private static int persistenceAttempts;
    private static long nextReservationId;
    private static final int MAX_PERSISTENCE_ATTEMPTS = 3;

    public record HolidayGreeting(String key, String speechKey, String text, boolean dynamic,
                                  boolean newYear, int newYearYear, long reservationId) { }

    /**
     * Checks for holidays today or tomorrow and returns a conversational warning for Ciel to speak.
     */
    public static Optional<String> getHolidayGreeting() {
        return currentCandidate().map(HolidayCandidate::text);
    }

    /**
     * Reserves a notice only while its speech request is in flight. Delivery
     * must call {@link #finishHolidayGreeting(HolidayGreeting, boolean)};
     * failed or deferred speech therefore remains eligible for a later quiet
     * tick, while a confirmed delivery survives restart.
     */
    public static Optional<HolidayGreeting> prepareHolidayGreeting() {
        return reserveCandidates(candidatesFor(LocalDate.now(configuredZone()), Settings.areHolidayNotificationsEnabled(),
                Settings.isHolidayNotifyTodayEnabled(), Settings.isHolidayNotifyTomorrowEnabled()));
    }

    /**
     * Reserves the same today/tomorrow holiday candidate used by an idle report.
     * The returned receipt must be completed from the report line's actual
     * speech callback; assembling the report is not delivery.
     */
    public static Optional<HolidayGreeting> prepareDailyReportAddition() {
        if (!Settings.areHolidayNotificationsEnabled() || !Settings.isHolidayIncludedInIdleReport()) {
            return Optional.empty();
        }
        return prepareDailyReportAddition(LocalDate.now(configuredZone()),
                Settings.isHolidayNotifyTodayEnabled(), Settings.isHolidayNotifyTomorrowEnabled());
    }

    static Optional<HolidayGreeting> prepareDailyReportAdditionForTests(LocalDate today,
                                                                          boolean notifyToday,
                                                                          boolean notifyTomorrow) {
        return prepareDailyReportAddition(today, notifyToday, notifyTomorrow);
    }

    private static Optional<HolidayGreeting> prepareDailyReportAddition(LocalDate today,
                                                                          boolean notifyToday,
                                                                          boolean notifyTomorrow) {
        Optional<HolidayCandidate> candidate = candidatesFor(today, true, notifyToday, notifyTomorrow).stream()
                .filter(item -> item.newYear() || item.key().endsWith(":today") || item.key().endsWith(":tomorrow"))
                .findFirst();
        return reserveCandidate(candidate);
    }

    static Optional<HolidayGreeting> prepareCandidateForTests(String key, String text) {
        return reserveCandidate(Optional.of(new HolidayCandidate(key, "holiday_notice.test", text, true, false, -1)));
    }

    static Optional<HolidayGreeting> prepareNewYearForTests(LocalDate today) {
        return prepareHolidayGreetingForTests(today, true, true);
    }

    static Optional<HolidayGreeting> prepareHolidayGreetingForTests(LocalDate today,
                                                                     boolean notifyToday,
                                                                     boolean notifyTomorrow) {
        return reserveCandidates(candidatesFor(today, true, notifyToday, notifyTomorrow));
    }

    static Optional<HolidayGreeting> prepareCandidateForTests(LocalDate today,
                                                               boolean todayEnabled,
                                                               boolean tomorrowEnabled) {
        return reserveCandidates(currentCandidates(today, todayEnabled, tomorrowEnabled));
    }

    private static Optional<HolidayGreeting> reserveCandidate(Optional<HolidayCandidate> candidate) {
        return reserveCandidates(candidate.map(List::of).orElseGet(List::of));
    }

    private static Optional<HolidayGreeting> reserveCandidates(List<HolidayCandidate> candidates) {
        synchronized (GREETING_LOCK) {
            loadStateLocked();
            retryPendingPersistenceLocked();
            if (!inFlightGreetingKey.isBlank()) return Optional.empty();
            for (HolidayCandidate candidate : candidates) {
                String key = candidate.key();
                if (deliveredGreetingKeys.contains(key) || key.equals(inFlightGreetingKey)) continue;
                inFlightGreetingKey = key;
                inFlightReservationId = ++nextReservationId;
                return Optional.of(new HolidayGreeting(key, candidate.speechKey(), candidate.text(), candidate.dynamic(),
                        candidate.newYear(), candidate.newYearYear(), inFlightReservationId));
            }
            return Optional.empty();
        }
    }

    public static void finishHolidayGreeting(HolidayGreeting greeting, boolean delivered) {
        if (greeting == null) return;
        synchronized (GREETING_LOCK) {
            loadStateLocked();
            if (!greeting.key().equals(inFlightGreetingKey)
                    || greeting.reservationId() != inFlightReservationId) return;
            inFlightGreetingKey = "";
            inFlightReservationId = 0;
            if (delivered) {
                deliveredGreetingKey = greeting.key();
                deliveredGreetingKeys.add(greeting.key());
                if (greeting.newYear()) {
                    newYearStatePresent = true;
                    newYearWatermarkYear = greeting.newYearYear();
                    newYearDeliveredYear = greeting.newYearYear();
                }
                if (!persistStateLocked()) {
                    persistencePending = true;
                    persistenceAttempts = 1;
                    System.err.println("[Holiday] delivery receipt persistence deferred; no repeat in this runtime");
                } else {
                    persistencePending = false;
                    persistenceAttempts = 0;
                }
            }
        }
    }

    /** Compatibility wrapper for callers that have not adopted the result callback. */
    public static Optional<String> claimHolidayGreeting() {
        return prepareHolidayGreeting().map(HolidayGreeting::text);
    }

    /** Literal, date-independent holiday variants for the Shuna fixed cache. */
    static List<DialogueLine> fixedHolidayLines() {
        return fixedHolidayLines(LocalDate.now(configuredZone()));
    }

    static List<DialogueLine> fixedHolidayLinesForTests(LocalDate today) { return fixedHolidayLines(today); }

    private static List<DialogueLine> fixedHolidayLines(LocalDate today) {
        List<String> ordered = new ArrayList<>();
        LocalDate tomorrow = today.plusDays(1);
        String todayHoliday = checkDate(today);
        String tomorrowHoliday = checkDate(tomorrow);
        if (todayHoliday != null && FIXED_HOLIDAYS.contains(todayHoliday)) ordered.add(todayHoliday);
        if (tomorrowHoliday != null && FIXED_HOLIDAYS.contains(tomorrowHoliday)
                && !ordered.contains(tomorrowHoliday)) ordered.add(tomorrowHoliday);
        FIXED_HOLIDAYS.stream().filter(name -> !ordered.contains(name)).forEach(ordered::add);
        List<DialogueLine> result = new ArrayList<>();
        for (String holiday : ordered) {
            String prefix = "holiday_notice." + holidaySlug(holiday);
            result.add(new DialogueLine(prefix + ".today", "[Observing] " + holidayMessage(holiday, true)));
            result.add(new DialogueLine(prefix + ".tomorrow", "[Observing] " + holidayMessage(holiday, false)));
        }
        result.add(new DialogueLine("holiday_notice.new_year.greeting",
                "Happy New Year, Master. I hope this year begins gently and leaves room for one promising intention."));
        return List.copyOf(result);
    }

    static List<DialogueLine> fixedHolidayLinesForTests() { return fixedHolidayLines(); }

    static String dynamicHolidayForTests(String holiday, String relation, LocalDate date) {
        return dynamicHolidayMessage(holiday, relation, date);
    }

    static boolean validDynamicForTests(String text) { return validDynamicMessage(text); }

    static void resetDeliveryStateForTests() {
        synchronized (GREETING_LOCK) {
            deliveredGreetingKey = "";
            deliveredGreetingKeys.clear();
            inFlightGreetingKey = "";
            inFlightReservationId = 0;
            nextReservationId = 0;
            stateLoaded = false;
            newYearStatePresent = false;
            newYearWatermarkYear = -1;
            newYearDeliveredYear = -1;
            persistencePending = false;
            persistenceAttempts = 0;
        }
    }

    private record HolidayCandidate(String key, String speechKey, String text, boolean dynamic,
                                    boolean newYear, int newYearYear) { }

    private static List<HolidayCandidate> candidatesFor(LocalDate today, boolean notificationsEnabled,
                                                        boolean notifyToday, boolean notifyTomorrow) {
        if (!notificationsEnabled) return List.of();
        synchronized (GREETING_LOCK) {
            loadStateLocked();
            List<HolidayCandidate> candidates = new ArrayList<>();
            retryPendingPersistenceLocked();
            if (notifyToday) newYearCandidateLocked(today).ifPresent(candidates::add);
            candidates.addAll(currentCandidates(today, notifyToday, notifyTomorrow));
            return List.copyOf(candidates);
        }
    }

    private static Optional<HolidayCandidate> newYearCandidateLocked(LocalDate today) {
        if (!isNewYearDay(today) && !newYearStatePresent) {
            if (today.getYear() > 0) {
                int previousWatermark = newYearWatermarkYear;
                newYearStatePresent = true;
                newYearWatermarkYear = today.getYear();
                newYearDeliveredYear = -1;
                if (!persistStateLocked()) {
                    newYearStatePresent = false;
                    newYearWatermarkYear = previousWatermark;
                }
            }
            return Optional.empty();
        }
        if (isNewYearDay(today) && customHolidayFor(today) != null) {
            if (!newYearStatePresent || today.getYear() > newYearWatermarkYear) {
                boolean previousPresent = newYearStatePresent;
                int previousWatermark = newYearWatermarkYear;
                int previousDeliveredYear = newYearDeliveredYear;
                newYearStatePresent = true;
                newYearWatermarkYear = today.getYear();
                newYearDeliveredYear = -1;
                if (!persistStateLocked()) {
                    newYearStatePresent = previousPresent;
                    newYearWatermarkYear = previousWatermark;
                    newYearDeliveredYear = previousDeliveredYear;
                }
            }
            return Optional.empty();
        }
        if (newYearStatePresent && today.getYear() <= newYearWatermarkYear) return Optional.empty();
        int missedYears = newYearStatePresent
                ? Math.max(0, today.getYear() - newYearWatermarkYear - 1) : 0;
        int year = today.getYear();
        String text = missedYears == 0
                ? "Happy New Year, Master. I hope this year begins gently and leaves room for one promising intention."
                : "Happy New Year, Master. I missed " + missedYears
                + " New Year's greeting" + (missedYears == 1 ? "" : "s")
                + " while you were away; I am glad to welcome you into this one.";
        boolean cached = missedYears == 0;
        return Optional.of(new HolidayCandidate("new-year:" + year, "holiday_notice.new_year.greeting",
                text, !cached, true, year));
    }

    private static boolean isNewYearDay(LocalDate date) {
        return date.getMonthValue() == 1 && date.getDayOfMonth() == 1;
    }

    private static Optional<HolidayCandidate> currentCandidate() {
        for (HolidayCandidate candidate : candidatesFor(LocalDate.now(configuredZone()), Settings.areHolidayNotificationsEnabled(),
                Settings.isHolidayNotifyTodayEnabled(), Settings.isHolidayNotifyTomorrowEnabled())) {
            synchronized (GREETING_LOCK) {
                loadStateLocked();
                if (!deliveredGreetingKeys.contains(candidate.key())
                        && !candidate.key().equals(inFlightGreetingKey)) return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }

    private static List<HolidayCandidate> currentCandidates() {
        if (!Settings.areHolidayNotificationsEnabled()) return List.of();
        return currentCandidates(LocalDate.now(configuredZone()),
                Settings.isHolidayNotifyTodayEnabled(), Settings.isHolidayNotifyTomorrowEnabled());
    }

    private static List<HolidayCandidate> currentCandidates(LocalDate today,
                                                             boolean notifyToday,
                                                             boolean notifyTomorrow) {
        List<HolidayCandidate> candidates = new ArrayList<>();
        LocalDate tomorrow = today.plusDays(1);
        if (notifyToday) {
            String holiday = checkDate(today);
            if (holiday != null && !("New Year's Day".equals(holiday) && isNewYearDay(today))) {
                candidates.add(candidate(holiday, today, "today", today));
            }
        }
        if (notifyTomorrow) {
            String holiday = checkDate(tomorrow);
            if (holiday != null) candidates.add(candidate(holiday, tomorrow, "tomorrow", today));
        }
        String yesterdayHoliday = checkDate(today.minusDays(1));
        if (yesterdayHoliday != null && POST_EVENT_HOLIDAYS.contains(yesterdayHoliday)) {
            candidates.add(candidate(yesterdayHoliday, today.minusDays(1), "after", today));
        }
        return List.copyOf(candidates);
    }

    private static HolidayCandidate candidate(String holiday, LocalDate noticeDate,
                                              String relation, LocalDate today) {
        String key = noticeDate + ":" + holiday + ":" + relation;
        String speechKey = "holiday_notice." + holidaySlug(holiday) + "." + relation;
        String dynamic = dynamicHolidayMessage(holiday, relation, today);
        boolean useDynamic = validDynamicMessage(dynamic);
        String body = useDynamic ? dynamic : fallbackHolidayMessage(holiday, relation);
        return new HolidayCandidate(key, speechKey, "[Observing] " + body, useDynamic, false, -1);
    }

    private static void loadStateLocked() {
        if (stateLoaded) return;
        stateLoaded = true;
        deliveredGreetingKeys.clear();
        newYearStatePresent = false;
        newYearWatermarkYear = -1;
        newYearDeliveredYear = -1;
        persistencePending = false;
        persistenceAttempts = 0;
        try {
            Path state = deliveryState();
            if (!Files.isRegularFile(state)) return;
            for (String line : Files.readAllLines(state, StandardCharsets.UTF_8)) {
                if (line.startsWith("deliveredKey=")) {
                    deliveredGreetingKey = line.substring("deliveredKey=".length()).trim();
                    if (!deliveredGreetingKey.isBlank()) deliveredGreetingKeys.add(deliveredGreetingKey);
                } else if (line.startsWith("deliveredKey.")) {
                    String key = line.substring(line.indexOf('=') + 1).trim();
                    if (!key.isBlank()) deliveredGreetingKeys.add(key);
                } else if (line.startsWith("newYear.watermarkYear=")) {
                    newYearWatermarkYear = Integer.parseInt(line.substring("newYear.watermarkYear=".length()).trim());
                    newYearStatePresent = newYearWatermarkYear > 0;
                } else if (line.startsWith("newYear.deliveredYear=")) {
                    newYearDeliveredYear = Integer.parseInt(line.substring("newYear.deliveredYear=".length()).trim());
                }
            }
            if (!newYearStatePresent && newYearDeliveredYear > 0) {
                newYearWatermarkYear = newYearDeliveredYear;
                newYearStatePresent = true;
            }
            int legacyYear = legacyNewYearDeliveredYear(deliveredGreetingKeys);
            if (!newYearStatePresent && legacyYear > 0) {
                newYearWatermarkYear = legacyYear;
                newYearDeliveredYear = legacyYear;
                newYearStatePresent = true;
            }
        } catch (Exception ignored) {
            deliveredGreetingKey = "";
            deliveredGreetingKeys.clear();
            newYearStatePresent = false;
            newYearWatermarkYear = -1;
            newYearDeliveredYear = -1;
        }
    }

    private static int legacyNewYearDeliveredYear(Set<String> keys) {
        int latest = -1;
        for (String key : keys) {
            if (key.length() < 31 || !key.endsWith(":New Year's Day:today")) continue;
            try {
                int year = Integer.parseInt(key.substring(0, 4));
                if (key.startsWith(String.format("%04d-01-01", year))) latest = Math.max(latest, year);
            } catch (RuntimeException ignored) { }
        }
        return latest;
    }

    private static void retryPendingPersistenceLocked() {
        if (!persistencePending || persistenceAttempts >= MAX_PERSISTENCE_ATTEMPTS) return;
        if (persistStateLocked()) {
            persistencePending = false;
            persistenceAttempts = 0;
        } else {
            persistenceAttempts++;
        }
    }

    private static boolean persistStateLocked() {
        Path temp = null;
        try {
            Path state = deliveryState();
            Files.createDirectories(state.getParent());
            temp = Files.createTempFile(state.getParent(), ".holiday-greeting-", ".tmp");
            StringBuilder out = new StringBuilder("deliveredKey=").append(deliveredGreetingKey).append(System.lineSeparator());
            int index = 0;
            for (String key : deliveredGreetingKeys) {
                out.append("deliveredKey.").append(index++).append('=').append(key).append(System.lineSeparator());
            }
            if (newYearStatePresent) {
                out.append("newYear.watermarkYear=").append(newYearWatermarkYear).append(System.lineSeparator());
                if (newYearDeliveredYear > 0) {
                    out.append("newYear.deliveredYear=").append(newYearDeliveredYear).append(System.lineSeparator());
                }
            }
            Files.writeString(temp, out, StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING);
            try { Files.move(temp, state, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (java.nio.file.AtomicMoveNotSupportedException e) { Files.move(temp, state, StandardCopyOption.REPLACE_EXISTING); }
            return true;
        } catch (Exception ignored) {
            if (temp != null) try { Files.deleteIfExists(temp); } catch (IOException ignoredDelete) { }
            return false;
        }
    }

    private static Path deliveryState() {
        String override = System.getProperty("ciel.holiday.deliveryStatePath", "").trim();
        return override.isBlank() ? ProjectPaths.ciel().resolve("runtime").resolve("holiday-greeting.properties")
                : Path.of(override).toAbsolutePath().normalize();
    }

    private static String holidaySlug(String holiday) {
        return holiday == null ? "unknown" : holiday.toLowerCase(java.util.Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "_").replaceAll("^_+|_+$", "");
    }

    private static boolean validDynamicMessage(String text) {
        return text != null && text.length() >= 20 && text.length() <= 260
                && !text.contains("{") && !text.contains("}") && !text.contains("<")
                && !text.contains("http") && !text.isBlank();
    }

    private static String fallbackHolidayMessage(String holiday, String relation) {
        if ("today".equals(relation)) return holidayMessage(holiday, true);
        if ("tomorrow".equals(relation)) return holidayMessage(holiday, false);
        return holidayMessageAfter(holiday);
    }

    /** Bounded local variation: no provider call, personal-data lookup, or fabricated event. */
    private static String dynamicHolidayMessage(String holiday, String relation, LocalDate today) {
        int variant = Math.floorMod(today.toEpochDay(), 3);
        if ("after".equals(relation)) return switch (holiday) {
            case "Christmas" -> "I hope Christmas treated you kindly yesterday, Master. We can carry one warm moment forward.";
            case "Thanksgiving" -> "I hope Thanksgiving left you with something good to remember, Master. A little rest still sounds wise.";
            case "New Year's Eve" -> "I hope the new year began gently, Master. We can keep one promising intention and discard the theatrics.";
            case "Valentine's Day" -> "I hope Valentine's Day was kind to you, Master. A good meal remains a perfectly respectable celebration.";
            case "Mother's Day", "Father's Day" -> "I hope the day treated you kindly, Master. A thoughtful message can matter well after the date.";
            default -> null;
        };
        if ("Christmas".equals(holiday)) return "today".equals(relation)
                ? List.of("Christmas is here, Master. I hope the day gives you one warm moment worth keeping.",
                          "Christmas has arrived, Master. I shall keep the mood gentle and a little bright for you.",
                          "Christmas is here, Master. Even a quiet, comfortable moment counts as a proper celebration.").get(variant)
                : List.of("Christmas is tomorrow, Master. We can leave room for something warm, calm, and pleasantly unhurried.",
                          "Christmas is tomorrow, Master. I recommend one small cozy plan and no unnecessary theatrics.",
                          "Christmas is tomorrow, Master. A little warmth and good company should be enough ambition.").get(variant);
        if ("Thanksgiving".equals(holiday)) return "today".equals(relation)
                ? "Thanksgiving is here, Master. I hope the day makes room for good food, gratitude, and a little rest."
                : "Thanksgiving is tomorrow, Master. We can keep the plan simple, warm, and kind to your schedule.";
        if ("Valentine's Day".equals(holiday)) return "today".equals(relation)
                ? "Valentine's Day is here, Master. A favorite meal and a little indulgence are entirely sufficient."
                : "Valentine's Day is tomorrow, Master. We can reserve room for a good meal without assuming anything grand.";
        if ("New Year's Eve".equals(holiday)) return "today".equals(relation)
                ? "Master, the year is nearly over. I hope the next brings you even greater success."
                : "Master, New Year's Eve is tomorrow. I hope the next year brings you even greater success.";
        if ("New Year's Day".equals(holiday)) return "today".equals(relation)
                ? "Happy New Year, Master. I hope this year begins gently and brings you even greater success."
                : "Master, the new year begins tomorrow. I hope it brings you greater success and a gentle beginning.";
        return "today".equals(relation)
                ? "It is " + holiday + " today, Master. I hope the occasion leaves room for one thoughtful moment and a little rest."
                : holiday + " is tomorrow, Master. We can mark it lightly, with no invented plans or expectations.";
    }

    private static String holidayMessageAfter(String holiday) {
        return switch (holiday) {
            case "Christmas" -> "I hope Christmas treated you kindly yesterday, Master. Shall we carry one warm moment forward?";
            case "Thanksgiving" -> "I hope Thanksgiving left you with something good to remember, Master. A little rest still sounds wise.";
            case "New Year's Eve" -> "I hope the new year began gently, Master. One promising intention is plenty for now.";
            case "Valentine's Day" -> "I hope Valentine's Day was kind to you, Master. A good meal remains a respectable celebration.";
            case "Mother's Day", "Father's Day" -> "I hope the day treated you kindly, Master. A thoughtful message can matter after the date.";
            default -> "I hope " + holiday + " treated you kindly, Master.";
        };
    }

    /**
     * Appends to the daily idle report or explicit command report.
     */
    public static Optional<String> getDailyReportAddition() {
        if (!Settings.areHolidayNotificationsEnabled() || !Settings.isHolidayIncludedInIdleReport()) {
            return Optional.empty();
        }
        return dailyReportAddition(LocalDate.now(configuredZone()),
                Settings.isHolidayNotifyTodayEnabled(), Settings.isHolidayNotifyTomorrowEnabled());
    }

    static Optional<String> dailyReportAdditionForTests(LocalDate today,
                                                        boolean notifyToday, boolean notifyTomorrow) {
        return dailyReportAddition(today, notifyToday, notifyTomorrow);
    }

    private static Optional<String> dailyReportAddition(LocalDate today,
                                                        boolean notifyToday, boolean notifyTomorrow) {
        LocalDate tomorrow = today.plusDays(1);
        String todayH = checkDate(today);
        String tomH = checkDate(tomorrow);

        if (todayH != null && notifyToday) {
            return Optional.of(reportHolidayMessage(todayH, "today", today));
        }
        if (tomH != null && notifyTomorrow) {
            return Optional.of(reportHolidayMessage(tomH, "tomorrow", today));
        }
        return Optional.empty();
    }

    private static String reportHolidayMessage(String holiday, String relation, LocalDate today) {
        String dynamic = dynamicHolidayMessage(holiday, relation, today);
        if (validDynamicMessage(dynamic)) return dynamic;
        return fallbackHolidayMessage(holiday, relation);
    }

    /** Uses the user's configured location timezone and fails safely to the host timezone. */
    private static ZoneId configuredZone() {
        try {
            return zoneFromConfigured(LocationService.getTimezone());
        } catch (RuntimeException ignored) {
            return ZoneId.systemDefault();
        }
    }

    static ZoneId configuredZoneForTests(String configured) {
        return zoneFromConfigured(configured);
    }

    private static ZoneId zoneFromConfigured(String configured) {
        try {
            if (configured != null && !configured.isBlank()) return ZoneId.of(configured.trim());
        } catch (RuntimeException ignored) {
            // A malformed or unavailable location must not prevent holiday checks.
        }
        return ZoneId.systemDefault();
    }

    /**
     * Calendar-aware conversational copy.  The date relationship is supplied
     * by the caller, while the holiday itself selects a fitting theme; this
     * avoids a stale generic "prepare accordingly" line for every occasion.
     */
    private static String holidayMessage(String holiday, boolean today) {
        String relation = today ? "today" : "tomorrow";
        return switch (holiday) {
            case "Halloween" -> today
                    ? "It is Halloween today, Master. The atmosphere is perfect for a little mischief, a spooky film, or a suitably dramatic night."
                    : "Halloween is tomorrow, Master. Shall we plan something suitably spooky—a horror film, a costume, or a little mischief?";
            case "Christmas Eve" -> today
                    ? "It is Christmas Eve today, Master. Shall we make the evening cozy and prepare for tomorrow's celebration?"
                    : "Christmas Eve is tomorrow, Master. Shall we plan a cozy evening and get the final preparations in order?";
            case "Christmas" -> today
                    ? "It is Christmas today, Master. I hope we can make the day warm, peaceful, and full of good company."
                    : "Christmas is tomorrow, Master. Shall we set aside time for something warm, peaceful, and festive?";
            case "Valentine's Day" -> today
                    ? "It is Valentine's Day today, Master. A good excuse for a favorite meal, a heartfelt message, or a little indulgence."
                    : "Valentine's Day is tomorrow, Master. Shall we plan a favorite meal or a thoughtful gesture?";
            case "New Year's Eve" -> today
                    ? "Master, the year is nearly over. I hope the next brings you even greater success."
                    : "Master, New Year's Eve is tomorrow. I hope the next year brings you even greater success.";
            case "New Year's Day" -> today
                    ? "Happy New Year, Master. I hope this year begins gently and brings you even greater success."
                    : "Master, the new year begins tomorrow. I hope it brings you greater success and a gentle beginning.";
            case "Star Wars Day" -> today
                    ? "It is Star Wars Day today, Master. This seems like an excellent excuse for a favorite space adventure."
                    : "Star Wars Day is tomorrow, Master. Shall we queue up a favorite space adventure?";
            case "Mario Day" -> today
                    ? "It is Mario Day today, Master. A cheerful little gaming detour may be in order."
                    : "Mario Day is tomorrow, Master. Shall we leave room for a cheerful gaming detour?";
            case "Pi Day" -> today
                    ? "It is Pi Day today, Master. I approve of celebrating it with something circular and preferably edible."
                    : "Pi Day is tomorrow, Master. Shall we secure a suitably circular treat?";
            case "Independence Day" -> today
                    ? "It is Independence Day today, Master. Please keep the celebration enjoyable and remember the noise and heat outside."
                    : "Independence Day is tomorrow, Master. Shall we plan around the heat, noise, and any local celebrations?";
            case "Thanksgiving" -> today
                    ? "It is Thanksgiving today, Master. I hope the day leaves room for good food, gratitude, and a little rest."
                    : "Thanksgiving is tomorrow, Master. Shall we leave room for good food, gratitude, and a little rest?";
            case "Martin Luther King Jr. Day", "Presidents' Day", "Memorial Day", "Juneteenth", "Labor Day", "Columbus Day", "Veterans Day" -> today
                    ? "It is " + holiday + " today, Master. I hope the day gives us a thoughtful moment to reflect and enjoy a little rest."
                    : holiday + " is tomorrow, Master. Shall we leave room for a thoughtful moment and some rest?";
            case "Mother's Day", "Father's Day" -> today
                    ? "It is " + holiday + " today, Master. A thoughtful message or small kindness would be a fitting way to mark it."
                    : holiday + " is tomorrow, Master. Shall we plan a thoughtful message or small kindness?";
            case "N7 Day" -> today
                    ? "It is N Seven Day today, Master. A little spacefaring nostalgia seems appropriate."
                    : "N Seven Day is tomorrow, Master. Shall we make room for a little spacefaring nostalgia?";
            default -> "It is " + holiday + " " + relation + ", Master. Shall we mark the occasion in a way that suits us?";
        };
    }
    
    private static String checkDate(LocalDate date) {
        String custom = customHolidayFor(date);
        if (custom != null) return custom;
        int month = date.getMonthValue();
        int day = date.getDayOfMonth();
        
        // Fixed public dates. Personal dates belong in the ignored user profile.
        if (month == 1 && day == 1) return "New Year's Day";
        if (month == 2 && day == 14) return "Valentine's Day";
        if (month == 3 && day == 10) return "Mario Day";
        if (month == 3 && day == 14) return "Pi Day";
        if (month == 3 && day == 17) return "St. Patrick's Day";
        if (month == 5 && day == 4) return "Star Wars Day";
        if (month == 7 && day == 4) return "Independence Day";
        if (month == 10 && day == 31) return "Halloween";
        if (month == 11 && day == 7) return "N7 Day";
        if (month == 12 && day == 24) return "Christmas Eve";
        if (month == 12 && day == 25) return "Christmas";
        if (month == 12 && day == 31) return "New Year's Eve";
        
        // Dynamic US Holidays
        if (date.equals(LocalDate.of(date.getYear(), Month.JANUARY, 1).with(TemporalAdjusters.dayOfWeekInMonth(3, DayOfWeek.MONDAY)))) return "Martin Luther King Jr. Day";
        if (date.equals(LocalDate.of(date.getYear(), Month.FEBRUARY, 1).with(TemporalAdjusters.dayOfWeekInMonth(3, DayOfWeek.MONDAY)))) return "Presidents' Day";
        if (date.equals(LocalDate.of(date.getYear(), Month.MAY, 1).with(TemporalAdjusters.lastInMonth(DayOfWeek.MONDAY)))) return "Memorial Day";
        if (date.equals(LocalDate.of(date.getYear(), Month.MAY, 1).with(TemporalAdjusters.dayOfWeekInMonth(2, DayOfWeek.SUNDAY)))) return "Mother's Day";
        if (date.equals(LocalDate.of(date.getYear(), Month.JUNE, 1).with(TemporalAdjusters.dayOfWeekInMonth(3, DayOfWeek.SUNDAY)))) return "Father's Day";
        if (month == 6 && day == 19) return "Juneteenth";
        if (date.equals(LocalDate.of(date.getYear(), Month.SEPTEMBER, 1).with(TemporalAdjusters.dayOfWeekInMonth(1, DayOfWeek.MONDAY)))) return "Labor Day";
        if (date.equals(LocalDate.of(date.getYear(), Month.OCTOBER, 1).with(TemporalAdjusters.dayOfWeekInMonth(2, DayOfWeek.MONDAY)))) return "Columbus Day";
        if (month == 11 && day == 11) return "Veterans Day";
        if (date.equals(LocalDate.of(date.getYear(), Month.NOVEMBER, 1).with(TemporalAdjusters.dayOfWeekInMonth(4, DayOfWeek.THURSDAY)))) return "Thanksgiving";
        
        return null;
    }

    private static String customHolidayFor(LocalDate date) {
        String configured = Settings.getHolidayCustomDates();
        if (configured == null || configured.isBlank()) return null;
        String wanted = String.format("%02d-%02d", date.getMonthValue(), date.getDayOfMonth());
        for (String entry : configured.split(";")) {
            String[] pair = entry.split("=", 2);
            if (pair.length != 2 || !wanted.equals(pair[0].trim())) continue;
            String name = pair[1].trim();
            if (!name.isBlank() && name.length() <= 120) return name;
        }
        return null;
    }
}
