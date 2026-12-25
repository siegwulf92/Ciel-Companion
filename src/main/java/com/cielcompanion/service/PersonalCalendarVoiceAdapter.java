package com.cielcompanion.service;

import java.util.stream.Collectors;

/** Explicit wake-word command adapter used by CommandService; never listens on its own. */
public final class PersonalCalendarVoiceAdapter {
    private final PersonalCalendarService calendar;
    public PersonalCalendarVoiceAdapter() { this(new PersonalCalendarService()); }
    public PersonalCalendarVoiceAdapter(PersonalCalendarService calendar) { this.calendar = calendar; }

    public String handle(String text, boolean wakeWord) {
        PersonalCalendarCommandRouter.Action action = PersonalCalendarCommandRouter.parse(text, wakeWord);
        if (action.type() == PersonalCalendarCommandRouter.Type.IGNORED) return null;
        try {
            return switch (action.type()) {
                case LIST -> calendar.list().stream().map(e -> e.label() + "'s " + e.kind() + " is " + e.month() + "/" + e.day()).collect(Collectors.joining("; ", "I have ", "."));
                case DELETE -> {
                    PersonalCalendarService.Result result = calendar.delete(action.label(), action.kind(), action.confirmed());
                    yield result.confirmationRequired() ? "I found a matching local occasion. Please confirm before I remove it." : "I could not find that local occasion.";
                }
                case ADD, EDIT -> {
                    PersonalCalendarService.Result result = calendar.upsert(action.label(), action.kind(), action.month(), action.day());
                    yield result.ok() ? "Saved that local occasion." : "I did not change the local calendar: " + result.reason() + ".";
                }
                default -> null;
            };
        } catch (IllegalArgumentException e) { return "I did not change the local calendar because that date or name is invalid."; }
    }
}
