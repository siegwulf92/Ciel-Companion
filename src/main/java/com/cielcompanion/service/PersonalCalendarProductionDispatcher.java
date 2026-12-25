package com.cielcompanion.service;

import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicBoolean;

/** The production quiet-window seam: one due item, one local delivery, one callback claim. */
final class PersonalCalendarProductionDispatcher {
    private final PersonalCalendarService calendar;
    private final AtomicBoolean inFlight = new AtomicBoolean(false);

    PersonalCalendarProductionDispatcher(PersonalCalendarService calendar) { this.calendar = calendar; }

    boolean dispatch(LocalDate date, boolean safeWindow, LocalDelivery delivery) {
        if (!safeWindow || !inFlight.compareAndSet(false, true)) return false;
        try {
            PersonalCalendarService.Due due = calendar.due(date).orElse(null);
            if (due == null) return false;
            boolean delivered = delivery != null && delivery.deliver(due);
            if (delivered) calendar.finish(due, true);
            return delivered;
        } finally { inFlight.set(false); }
    }

    @FunctionalInterface interface LocalDelivery { boolean deliver(PersonalCalendarService.Due due); }
}
