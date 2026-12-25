package com.cielcompanion.service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;

public final class PersonalCalendarProductionDispatcherRegression {
    public static void main(String[] args) throws Exception {
        Path file = Files.createTempDirectory("personal-dispatch-").resolve("calendar.json");
        PersonalCalendarService calendar = new PersonalCalendarService(file);
        calendar.upsert("Fixture", "occasion", 8, 4);
        PersonalCalendarProductionDispatcher dispatcher = new PersonalCalendarProductionDispatcher(calendar);
        check(!dispatcher.dispatch(LocalDate.of(2025, 8, 4), false, due -> true), "unsafe production window defers");
        check(dispatcher.dispatch(LocalDate.of(2025, 8, 4), true, due -> due.entry().kind().equals("occasion")), "production dispatch succeeds");
        check(!dispatcher.dispatch(LocalDate.of(2025, 8, 4), true, due -> true), "production dispatch dedupes after callback claim");
        check(!dispatcher.dispatch(LocalDate.of(2025, 8, 4), true, due -> { throw new AssertionError("not called after claim"); }), "claimed item does not replay");
        System.out.println("Personal calendar production dispatch regression passed: quiet gate, callback claim and no replay through controller seam.");
    }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
