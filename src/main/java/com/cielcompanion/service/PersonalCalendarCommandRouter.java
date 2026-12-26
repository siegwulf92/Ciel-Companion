package com.cielcompanion.service;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Pure command boundary for the existing wake-word CommandService. */
public final class PersonalCalendarCommandRouter {
    private static final Pattern UPSERT = Pattern.compile("(?i)\\b(add|edit|change)\\s+(?:a\\s+)?(birthday|anniversary|occasion)\\s+(?:for\\s+)?(.+?)\\s+(?:on|to)\\s+([a-z]+)\\s+(\\d{1,2})\\s*$");
    private static final Pattern DELETE = Pattern.compile("(?i)\\b(delete|remove)\\s+(?:the\\s+)?(birthday|anniversary|occasion)\\s+(?:for\\s+)?(.+?)\\s*$");
    private static final Pattern CONFIRM_DELETE = Pattern.compile("(?i)\\b(confirm|yes)\\s+(?:delete|remove)\\s+(?:the\\s+)?(birthday|anniversary|occasion)\\s+(?:for\\s+)?(.+?)\\s*$");
    private static final Pattern LIST = Pattern.compile("(?i)\\b(list|show)\\s+(?:my\\s+)?(?:birthdays|personal calendar|occasions)\\s*$");

    private PersonalCalendarCommandRouter() { }

    public static Action parse(String text, boolean hasWakeWord) {
        if (!hasWakeWord || text == null || text.isBlank()) return Action.ignored();
        String normalized = text.trim();
        Matcher list = LIST.matcher(normalized);
        if (list.matches()) return new Action(Type.LIST, "", "", 0, 0, true);
        Matcher confirmedDelete = CONFIRM_DELETE.matcher(normalized);
        if (confirmedDelete.matches()) return new Action(Type.DELETE, confirmedDelete.group(3).trim(), confirmedDelete.group(2).toLowerCase(Locale.ROOT), 0, 0, true);
        Matcher delete = DELETE.matcher(normalized);
        if (delete.matches()) return new Action(Type.DELETE, delete.group(3).trim(), delete.group(2).toLowerCase(Locale.ROOT), 0, 0, false);
        Matcher upsert = UPSERT.matcher(normalized);
        if (upsert.matches()) {
            int month = month(upsert.group(4));
            int day = Integer.parseInt(upsert.group(5));
            return new Action(upsert.group(1).equalsIgnoreCase("add") ? Type.ADD : Type.EDIT,
                    upsert.group(3).trim(), upsert.group(2).toLowerCase(Locale.ROOT), month, day, false);
        }
        return Action.ignored();
    }

    private static int month(String value) {
        try { return Integer.parseInt(value); } catch (NumberFormatException ignored) { }
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "january", "jan" -> 1; case "february", "feb" -> 2; case "march", "mar" -> 3;
            case "april", "apr" -> 4; case "may" -> 5; case "june", "jun" -> 6;
            case "july", "jul" -> 7; case "august", "aug" -> 8; case "september", "sep", "sept" -> 9;
            case "october", "oct" -> 10; case "november", "nov" -> 11; case "december", "dec" -> 12;
            default -> 0;
        };
    }

    public enum Type { ADD, EDIT, DELETE, LIST, IGNORED }
    public record Action(Type type, String label, String kind, int month, int day, boolean confirmed) {
        static Action ignored() { return new Action(Type.IGNORED, "", "", 0, 0, false); }
        public boolean requiresConfirmation() { return type == Type.DELETE || type == Type.EDIT && (month == 0 || day == 0); }
    }
}
