package com.cielcompanion.ui;

import com.cielcompanion.service.PersonalCalendarService;

import javax.swing.JOptionPane;
import java.awt.Component;

/** Adapter for the existing Ciel Control Center; it creates no second window. */
public final class PersonalCalendarPanelModel {
    private final PersonalCalendarService calendar;
    public PersonalCalendarPanelModel(PersonalCalendarService calendar) { this.calendar = calendar; }
    public String summary() { return calendar.list().size() + " local personal occasion(s)"; }
    public PersonalCalendarService.Result save(Component owner, String label, String kind, int month, int day) {
        try { return calendar.upsert(label, kind, month, day); }
        catch (IllegalArgumentException e) { JOptionPane.showMessageDialog(owner, "Use a name and a real month/day.", "Ciel", JOptionPane.WARNING_MESSAGE); return PersonalCalendarService.Result.failure("invalid date or label"); }
    }
    public PersonalCalendarService.Result remove(Component owner, String label, String kind) {
        int choice = JOptionPane.showConfirmDialog(owner, "Remove this local occasion?", "Confirm removal", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
        return calendar.delete(label, kind, choice == JOptionPane.YES_OPTION);
    }
}
