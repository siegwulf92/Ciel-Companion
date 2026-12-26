package com.cielcompanion.service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;

public final class PersonalCalendarLocalSpeechRegression {
    public static void main(String[] args) throws Exception {
        Path file = Files.createTempDirectory("personal-local-speech-").resolve("calendar.json");
        PersonalCalendarService service = new PersonalCalendarService(file);
        service.upsert("Fixture", "birthday", 7, 10);
        System.setProperty("ciel.personalCalendar.advanceDays", "7");
        PersonalCalendarService.Due due = service.due(LocalDate.of(2025, 7, 3)).orElseThrow();
        check(due.daysUntil() == 7, "lead distance retained");
        check(PersonalCalendarLocalSpeech.dynamicText(due).contains("seven days"), "lead wording is accurate");
        check(ShunaFixedLineCatalog.personalLine("birthday", PersonalCalendarService.Stage.ADVANCE).key().equals("personal_birthday.0"), "birthday advance selector");
        check(ShunaFixedLineCatalog.personalLine("unknown-kind", PersonalCalendarService.Stage.CURRENT).key().equals("personal_occasion.1"), "unknown kind uses neutral occasion fallback");
        System.clearProperty("ciel.personalCalendar.advanceDays");
        System.out.println("Personal local speech regression passed: accurate lead wording and category/stage-specific generic Shuna selector.");
    }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
