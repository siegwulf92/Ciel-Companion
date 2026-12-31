package com.cielcompanion.service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;

/** Synthetic boundary coverage for consecutive holiday and year-wrap stages. */
public final class HolidayPersonalCalendarBoundaryRegression {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("holiday-calendar-boundary-");
        System.setProperty("ciel.holiday.deliveryStatePath", root.resolve("holiday.properties").toString());
        HolidayService.resetDeliveryStateForTests();

        LocalDate christmasEve = LocalDate.of(2026, 12, 24);
        var eve = HolidayService.prepareCandidateForTests(christmasEve, true, true).orElseThrow();
        check(eve.key().contains("Christmas Eve") && eve.key().endsWith(":today"), "today holiday priority");
        check(HolidayService.prepareCandidateForTests(christmasEve, true, true).isEmpty(),
                "one in-flight holiday reservation at a time");
        HolidayService.finishHolidayGreeting(eve, false);
        var retry = HolidayService.prepareCandidateForTests(christmasEve, true, true).orElseThrow();
        check(retry.key().equals(eve.key()), "failed delivery remains retryable");
        HolidayService.finishHolidayGreeting(retry, true);

        var christmasDay = HolidayService.prepareCandidateForTests(christmasEve, true, true).orElseThrow();
        check(christmasDay.key().contains("Christmas") && christmasDay.key().endsWith(":tomorrow"),
                "delivered today advances to tomorrow");
        HolidayService.finishHolidayGreeting(christmasDay, true);
        HolidayService.resetDeliveryStateForTests();
        check(HolidayService.prepareCandidateForTests(christmasEve, true, true).isEmpty(),
                "both consecutive deliveries survive reload");
        System.clearProperty("ciel.holiday.deliveryStatePath");
        check(HolidayService.fixedHolidayLinesForTests().stream()
                        .anyMatch(line -> line.key().equals("holiday_notice.new_year.greeting")),
                "generic New Year fallback remains in the fixed cache catalog");

        var newYearEveReport = HolidayService.dailyReportAdditionForTests(
                LocalDate.of(2026, 12, 31), true, true).orElseThrow();
        check(newYearEveReport.contains("year is nearly over")
                        && !newYearEveReport.contains("December 31")
                        && !newYearEveReport.startsWith("Today is "),
                "New Year's Eve report uses natural fallback instead of a date readout");
        var newYearDayReport = HolidayService.dailyReportAdditionForTests(
                LocalDate.of(2027, 1, 1), true, true).orElseThrow();
        check(newYearDayReport.startsWith("Happy New Year, Master.")
                        && !newYearDayReport.contains("January 1"),
                "New Year's Day report uses a concise greeting");
        var fixedNewYear = HolidayService.fixedHolidayLinesForTests(LocalDate.of(2026, 12, 31));
        check(fixedNewYear.stream().anyMatch(line -> line.key().equals("holiday_notice.new_year_s_eve.today")
                        && line.text().contains("year is nearly over")
                        && !line.text().contains("December 31")),
                "fixed New Year's Eve fallback is natural and date-independent");
        check(fixedNewYear.stream().anyMatch(line -> line.key().equals("holiday_notice.new_year_s_day.tomorrow")
                        && line.text().contains("new year begins tomorrow")),
                "fixed New Year's Day tomorrow fallback is available");
        check(HolidayService.validDynamicForTests(
                        HolidayService.dynamicHolidayForTests("New Year's Eve", "today", LocalDate.of(2026, 12, 31))),
                "dynamic New Year's Eve path remains eligible");

        Path newYearState = root.resolve("new-year.properties");
        System.setProperty("ciel.holiday.deliveryStatePath", newYearState.toString());
        HolidayService.resetDeliveryStateForTests();
        var newYear = HolidayService.prepareNewYearForTests(LocalDate.of(2027, 1, 1)).orElseThrow();
        check(newYear.key().equals("new-year:2027"), "New Year starts at local midnight");
        HolidayService.finishHolidayGreeting(newYear, false);
        var retryNewYear = HolidayService.prepareNewYearForTests(LocalDate.of(2027, 1, 1)).orElseThrow();
        HolidayService.finishHolidayGreeting(retryNewYear, false);
        var deliveredNewYear = HolidayService.prepareNewYearForTests(LocalDate.of(2027, 1, 1)).orElseThrow();
        HolidayService.finishHolidayGreeting(deliveredNewYear, true);
        var afterNewYear = HolidayService.prepareNewYearForTests(LocalDate.of(2027, 1, 1));
        check(afterNewYear.isEmpty() || !afterNewYear.orElseThrow().key().startsWith("new-year:"),
                "delivered New Year greeting is once per calendar year");
        afterNewYear.ifPresent(greeting -> HolidayService.finishHolidayGreeting(greeting, false));
        check(HolidayService.prepareNewYearForTests(LocalDate.of(2027, 1, 2)).isEmpty(),
                "New Year does not duplicate after the day");

        Path flagState = root.resolve("notify-flags.properties");
        System.setProperty("ciel.holiday.deliveryStatePath", flagState.toString());
        HolidayService.resetDeliveryStateForTests();
        var disabledNewYear = HolidayService.prepareHolidayGreetingForTests(LocalDate.of(2028, 1, 1), false, false);
        check(disabledNewYear.isEmpty() || !disabledNewYear.orElseThrow().key().startsWith("new-year:"),
                "New Year respects today notification setting");
        disabledNewYear.ifPresent(greeting -> HolidayService.finishHolidayGreeting(greeting, false));
        var tomorrowNewYear = HolidayService.prepareHolidayGreetingForTests(LocalDate.of(2027, 12, 31), false, true).orElseThrow();
        check(tomorrowNewYear.key().contains("New Year's Day") && tomorrowNewYear.key().endsWith(":tomorrow"),
                "tomorrow New Year's Day remains available when today notices are disabled");
        HolidayService.finishHolidayGreeting(tomorrowNewYear, false);

        Path legacyState = root.resolve("legacy-new-year.properties");
        Files.writeString(legacyState, "deliveredKey.0=2027-01-01:New Year's Day:today\n");
        System.setProperty("ciel.holiday.deliveryStatePath", legacyState.toString());
        HolidayService.resetDeliveryStateForTests();
        var migrated = HolidayService.prepareHolidayGreetingForTests(LocalDate.of(2027, 1, 1), true, false);
        check(migrated.isEmpty() || !migrated.orElseThrow().key().startsWith("new-year:"),
                "legacy New Year's Day receipt prevents a same-year duplicate");
        migrated.ifPresent(greeting -> HolidayService.finishHolidayGreeting(greeting, false));

        Path knownYearState = root.resolve("known-year.properties");
        System.setProperty("ciel.holiday.deliveryStatePath", knownYearState.toString());
        HolidayService.resetDeliveryStateForTests();
        var knownYear = HolidayService.prepareNewYearForTests(LocalDate.of(2025, 1, 1)).orElseThrow();
        HolidayService.finishHolidayGreeting(knownYear, true);
        var missedYears = HolidayService.prepareNewYearForTests(LocalDate.of(2028, 1, 2)).orElseThrow();
        check(missedYears.text().contains("2 New Year's greetings"), "missed years are concise and bounded");
        HolidayService.finishHolidayGreeting(missedYears, true);

        Path newInstallState = root.resolve("new-install.properties");
        System.setProperty("ciel.holiday.deliveryStatePath", newInstallState.toString());
        HolidayService.resetDeliveryStateForTests();
        check(HolidayService.prepareNewYearForTests(LocalDate.of(2029, 1, 2)).isEmpty(),
                "new install after New Year does not invent a missed greeting");
        var reversedNewYear = HolidayService.prepareNewYearForTests(LocalDate.of(2029, 1, 1));
        check(reversedNewYear.isEmpty() || !reversedNewYear.orElseThrow().key().startsWith("new-year:"),
                "clock reversal does not replay an unknown year");
        reversedNewYear.ifPresent(greeting -> HolidayService.finishHolidayGreeting(greeting, false));
        check(HolidayService.prepareNewYearForTests(LocalDate.of(2030, 1, 1)).isPresent(),
                "next calendar year becomes eligible after known watermark");
        System.clearProperty("ciel.holiday.deliveryStatePath");

        Path failedState = root.resolve("state-directory");
        Files.createDirectories(failedState);
        System.setProperty("ciel.holiday.deliveryStatePath", failedState.toString());
        HolidayService.resetDeliveryStateForTests();
        var persistenceCandidate = HolidayService.prepareNewYearForTests(LocalDate.of(2031, 1, 1)).orElseThrow();
        HolidayService.finishHolidayGreeting(persistenceCandidate, true);
        var persistenceRetry = HolidayService.prepareNewYearForTests(LocalDate.of(2031, 1, 1));
        check(persistenceRetry.isEmpty() || !persistenceRetry.orElseThrow().key().startsWith("new-year:"),
                "persistence failure does not re-speak a successful New Year delivery in one runtime");
        persistenceRetry.ifPresent(greeting -> HolidayService.finishHolidayGreeting(greeting, false));
        System.clearProperty("ciel.holiday.deliveryStatePath");

        Path calendar = root.resolve("personal-calendar.json");
        PersonalCalendarService service = new PersonalCalendarService(calendar);
        check(service.upsert("YearStart", "birthday", 1, 1).ok(), "year-start fixture");
        check(service.due(LocalDate.of(2026, 12, 31), 1).orElseThrow().stage()
                == PersonalCalendarService.Stage.ADVANCE, "Dec 31 advances to Jan 1");
        check(service.due(LocalDate.of(2027, 1, 1), 1).orElseThrow().stage()
                == PersonalCalendarService.Stage.CURRENT, "Jan 1 is current");

        PersonalCalendarService yearEnd = new PersonalCalendarService(root.resolve("year-end.json"));
        check(yearEnd.upsert("YearEnd", "birthday", 12, 31).ok(), "year-end fixture");
        check(yearEnd.due(LocalDate.of(2027, 1, 1), 1).orElseThrow().stage()
                == PersonalCalendarService.Stage.FOLLOW_UP, "Jan 1 follows Dec 31");
        check(yearEnd.due(LocalDate.of(2027, 1, 2), 1).isEmpty(), "two-day-old Dec 31 is not replayed");

        PersonalCalendarService span = new PersonalCalendarService(root.resolve("year-span.json"));
        check(span.upsert("YearSpan", "birthday", 1, 2).ok(), "year-span fixture");
        PersonalCalendarService.Due advance = span.due(LocalDate.of(2026, 12, 30), 3).orElseThrow();
        check(advance.stage() == PersonalCalendarService.Stage.ADVANCE && advance.year() == 2027,
                "advance receipt uses occurrence year");
        check(span.finish(advance, true), "advance delivery claims");
        PersonalCalendarService restarted = new PersonalCalendarService(root.resolve("year-span.json"));
        check(restarted.due(LocalDate.of(2026, 12, 31), 3).isEmpty(),
                "advance does not duplicate across Dec/Jan after restart");

        PersonalCalendarService leap = new PersonalCalendarService(root.resolve("leap.json"));
        check(leap.upsert("Leap", "birthday", 2, 29).ok(), "leap fixture");
        check(leap.due(LocalDate.of(2027, 2, 28), 30).isEmpty(), "Feb 29 stays strict");
        System.out.println("Holiday/personal calendar boundary regression: PASS");
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
