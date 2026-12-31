package com.cielcompanion.service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** Verifies shared holiday reservation and stale callback protection. */
public final class HolidayAstronomyReservationRegression {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("holiday-astronomy-reservation-");
        System.setProperty("ciel.holiday.deliveryStatePath", root.resolve("holiday.properties").toString());
        HolidayService.resetDeliveryStateForTests();

        var reportClaim = HolidayService.prepareDailyReportAdditionForTests(
                LocalDate.of(2026, 12, 31), true, true).orElseThrow();
        check(reportClaim.key().contains("New Year's")
                        && (reportClaim.key().endsWith(":today") || reportClaim.key().endsWith(":tomorrow")),
                "daily report reserved the New Year candidate");
        check(HolidayService.prepareHolidayGreetingForTests(LocalDate.of(2026, 12, 31), true, true).isEmpty(),
                "standalone path duplicated the report reservation");
        HolidayService.finishHolidayGreeting(reportClaim, false);

        var standaloneRetry = HolidayService.prepareHolidayGreetingForTests(
                LocalDate.of(2026, 12, 31), true, true).orElseThrow();
        check(standaloneRetry.key().equals(reportClaim.key()), "failed report claim was not released");
        HolidayService.finishHolidayGreeting(standaloneRetry, true);
        check(HolidayService.prepareDailyReportAdditionForTests(
                LocalDate.of(2026, 12, 31), true, true).isEmpty(),
                "successful standalone delivery did not suppress the report duplicate");

        HolidayService.resetDeliveryStateForTests();
        var oldClaim = HolidayService.prepareCandidateForTests("same-key", "old").orElseThrow();
        var oldBatch = new AutomaticAstronomyDeliveryBatch(9L, LocalDate.of(2026, 12, 31),
                1L, List.of(new LineManager.DialogueLine("holiday", oldClaim.text())), Map.of(0, oldClaim));
        check(oldBatch.beginSpeech(0), "old holiday speech was not marked in flight");
        check(oldBatch.releasableHolidayClaims().isEmpty(),
                "expired batch released a holiday claim before its callback");
        check(!oldBatch.isCurrent(9L, LocalDate.of(2026, 12, 31), 2L),
                "expired old batch remained current");
        oldBatch.completeSpeech(0);
        HolidayService.finishHolidayGreeting(oldClaim, true);
        check(HolidayService.prepareCandidateForTests("same-key", "duplicate").isEmpty(),
                "successful stale callback did not retain the exact delivered claim");
        HolidayService.resetDeliveryStateForTests();

        oldClaim = HolidayService.prepareCandidateForTests("same-key-2", "old").orElseThrow();
        HolidayService.finishHolidayGreeting(oldClaim, false);
        var newerClaim = HolidayService.prepareCandidateForTests("same-key-2", "newer").orElseThrow();
        HolidayService.finishHolidayGreeting(oldClaim, true);
        check(HolidayService.prepareCandidateForTests("same-key-2", "duplicate").isEmpty(),
                "late old callback released a newer same-key reservation");
        HolidayService.finishHolidayGreeting(newerClaim, true);

        System.clearProperty("ciel.holiday.deliveryStatePath");
        System.out.println("Holiday/astronomy reservation regression passed.");
    }
}
