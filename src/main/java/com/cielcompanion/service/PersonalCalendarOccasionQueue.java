package com.cielcompanion.service;

import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicBoolean;

/** Queue seam shared by the existing holiday idle path and personal occasions. */
public final class PersonalCalendarOccasionQueue {
    private final PersonalCalendarService calendar;
    private final AtomicBoolean inFlight = new AtomicBoolean(false);
    public PersonalCalendarOccasionQueue(PersonalCalendarService calendar) { this.calendar = calendar; }

    /**
     * Dynamic text is preferred.  A cached Shuna line is consulted only when
     * dynamic generation is unavailable; neither path claims delivery until
     * the speech callback reports success.
     */
    public boolean deliver(LocalDate date, boolean safeWindow, DynamicText dynamic,
                           CachedFallback cached, Delivery delivery) {
        if (!safeWindow) return false;
        if (!inFlight.compareAndSet(false, true)) return false;
        var due = calendar.due(date).orElse(null);
        try {
            if (due == null) return false;
            String text = dynamic == null ? null : dynamic.text(due);
            if (text == null || text.isBlank()) text = cached == null ? null : cached.text(due);
            if (text == null || text.isBlank()) return false;
            boolean delivered = delivery != null && delivery.speak(text, due);
            if (delivered) calendar.finish(due, true);
            return delivered;
        } finally { inFlight.set(false); }
    }
    @FunctionalInterface public interface DynamicText { String text(PersonalCalendarService.Due due); }
    @FunctionalInterface public interface CachedFallback { String text(PersonalCalendarService.Due due); }
    @FunctionalInterface public interface Delivery { boolean speak(String text, PersonalCalendarService.Due due); }
}
