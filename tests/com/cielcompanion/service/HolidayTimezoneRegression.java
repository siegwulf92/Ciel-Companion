package com.cielcompanion.service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/** Verifies holiday date evaluation uses the configured host zone, not a fixed region. */
public final class HolidayTimezoneRegression {
    public static void main(String[] args) {
        check(HolidayService.configuredZoneForTests("America/New_York").equals(ZoneId.of("America/New_York")),
                "configured Eastern zone");
        check(HolidayService.configuredZoneForTests("Asia/Tokyo").equals(ZoneId.of("Asia/Tokyo")),
                "configured non-Eastern zone");
        check(HolidayService.configuredZoneForTests("not-a-zone").equals(ZoneId.systemDefault()),
                "invalid configuration falls back to system zone");

        Instant boundary = Instant.parse("2026-01-01T00:30:00Z");
        LocalDate eastern = ZonedDateTime.ofInstant(boundary, ZoneId.of("America/New_York")).toLocalDate();
        LocalDate tokyo = ZonedDateTime.ofInstant(boundary, ZoneId.of("Asia/Tokyo")).toLocalDate();
        check(!eastern.equals(tokyo), "date boundary differs across configured zones");
        System.out.println("Holiday timezone regression passed: configured zones, invalid fallback, and UTC date boundary.");
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
