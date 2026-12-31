package com.cielcompanion.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.time.MonthDay;
import java.time.ZoneId;
import java.util.Base64;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Local-only, yearless personal occasions.  The file is deliberately plain JSON
 * so an owner can inspect and edit it without Ciel or a vendor account.
 * No default entries are created: an absent file means an empty calendar.
 */
public final class PersonalCalendarService {
    public static final int SCHEMA_VERSION = 1;
    private static final ZoneId EASTERN = ZoneId.of("America/New_York");
    private static final Pattern OBJECT = Pattern.compile("\\{([^{}]*)\\}");
    private static final Pattern FIELD = Pattern.compile("\\\"(label|kind)\\\"\\s*:\\s*\\\"((?:\\\\.|[^\\\"])*+)\\\"|\\\"(month|day)\\\"\\s*:\\s*(\\d+)");
    private static final Object LOCK = new Object();

    private final Path file;
    private final Path deliveryFile;
    private static final List<Stage> STAGE_PRIORITY = List.of(Stage.CURRENT, Stage.ADVANCE, Stage.FOLLOW_UP);
    private List<Entry> entries = List.of();
    private long loadedStamp = Long.MIN_VALUE;

    public PersonalCalendarService() {
        this(Path.of(System.getProperty("user.home"), ".cielcompanion", "personal-calendar.json"));
    }

    public PersonalCalendarService(Path file) {
        this.file = Objects.requireNonNull(file).toAbsolutePath().normalize();
        this.deliveryFile = this.file.resolveSibling("personal-calendar-delivery.properties");
        reloadIfChanged();
    }

    public Path file() { return file; }
    public static java.time.ZonedDateTime nowInConfiguredZone() {
        try { return java.time.ZonedDateTime.now(java.time.ZoneId.of(LocationService.getTimezone())); }
        catch (RuntimeException ignored) { return java.time.ZonedDateTime.now(java.time.ZoneId.systemDefault()); }
    }
    public List<Entry> list() { synchronized (LOCK) { reloadIfChanged(); return List.copyOf(entries); } }

    public Result upsert(String label, String kind, int month, int day) {
        Entry replacement = validate(label, kind, month, day);
        synchronized (LOCK) {
            reloadIfChanged();
            List<Entry> next = new ArrayList<>(entries);
            int byLabel = findLabel(next, replacement.label(), replacement.kind());
            if (byLabel >= 0) next.set(byLabel, replacement); else next.add(replacement);
            write(next);
            entries = sorted(next);
            return Result.success(replacement);
        }
    }

    public Result delete(String label, String kind, boolean confirmed) {
        if (!confirmed) return Result.needsConfirmation("delete requires confirmation");
        synchronized (LOCK) {
            reloadIfChanged();
            List<Integer> matches = new ArrayList<>();
            for (int i = 0; i < entries.size(); i++) {
                if (entries.get(i).label().equalsIgnoreCase(label.trim()) &&
                        (kind == null || kind.isBlank() || entries.get(i).kind().equalsIgnoreCase(kind.trim()))) matches.add(i);
            }
            if (matches.size() != 1) return matches.isEmpty() ? Result.failure("not found") : Result.needsConfirmation("ambiguous delete");
            List<Entry> next = new ArrayList<>(entries); Entry removed = next.remove((int) matches.get(0));
            write(next); entries = sorted(next); return Result.success(removed);
        }
    }

    /** Returns one due stage without marking it delivered. */
    public Optional<Due> due(LocalDate now) {
        return due(now, configuredAdvanceDays());
    }

    public Optional<Due> due(LocalDate now, int advanceDays) {
        LocalDate date = now == null ? LocalDate.now(EASTERN) : now;
        synchronized (LOCK) {
            reloadIfChanged();
            for (Stage wanted : STAGE_PRIORITY) {
                for (Entry entry : entries) {
                    int delta = daysUntil(entry.monthDay(), date);
                    Stage stage = stageFor(delta, advanceDays);
                    if (stage == wanted) {
                        int occurrenceYear = date.plusDays(delta).getYear();
                        if (!delivered(entry, occurrenceYear, stage, entries)) {
                            return Optional.of(new Due(entry, stage, occurrenceYear, delta));
                        }
                    }
                }
            }
            return Optional.empty();
        }
    }

    private static int configuredAdvanceDays() {
        try { return Math.max(1, Math.min(30, Integer.parseInt(System.getProperty("ciel.personalCalendar.advanceDays", "1")))); }
        catch (RuntimeException ignored) { return 1; }
    }

    /** Marks a due occasion only after speech reports successful delivery. */
    public boolean finish(Due due, boolean delivered) {
        if (due == null || !delivered) return false;
        synchronized (LOCK) {
            Properties p = readDelivery();
            p.setProperty(deliveryKey(due), "delivered");
            try { writePropertiesAtomically(deliveryFile, p); return true; } catch (IOException e) { return false; }
        }
    }

    public void reloadIfChanged() {
        synchronized (LOCK) {
            try {
                long stamp = Files.isRegularFile(file) ? (Files.getLastModifiedTime(file).toMillis() ^ (Files.size(file) << 1)) : -1L;
                if (stamp == loadedStamp) return;
                if (!Files.isRegularFile(file)) { entries = List.of(); loadedStamp = stamp; return; }
                List<Entry> parsed = parse(Files.readString(file, StandardCharsets.UTF_8));
                entries = sorted(parsed); loadedStamp = stamp;
            } catch (Exception e) {
                // Keep the last known valid state.  A malformed manual edit must not erase it.
                System.err.println("[PersonalCalendar] reload deferred: malformed or unreadable local file");
            }
        }
    }

    public static String commandHelp() { return "Use a wake-word command: add, edit, delete, or list personal birthdays."; }

    private static Entry validate(String label, String kind, int month, int day) {
        String l = label == null ? "" : label.trim(); String k = kind == null ? "birthday" : kind.trim();
        if (l.isBlank() || l.length() > 80 || !l.matches("[\\p{L}\\p{N}][\\p{L}\\p{N} ._'’-]*")) throw new IllegalArgumentException("invalid label");
        if (k.isBlank() || k.length() > 32 || !k.matches("[A-Za-z][A-Za-z -]*")) throw new IllegalArgumentException("invalid kind");
        try { MonthDay.of(month, day); } catch (RuntimeException e) { throw new IllegalArgumentException("invalid month/day", e); }
        return new Entry(l, k.toLowerCase(Locale.ROOT), month, day);
    }

    private static List<Entry> parse(String text) {
        if (!text.contains("\"schemaVersion\"") || !text.matches("(?s).*\\\"schemaVersion\\\"\\s*:\\s*1.*")) throw new IllegalArgumentException("schema");
        List<Entry> result = new ArrayList<>();
        Matcher objects = OBJECT.matcher(text);
        while (objects.find()) {
            String body = objects.group(1); Map<String,String> fields = new LinkedHashMap<>(); Matcher f = FIELD.matcher(body);
            while (f.find()) fields.put(f.group(1) != null ? f.group(1) : f.group(3), f.group(1) != null ? unescape(f.group(2)) : f.group(4));
            if (!fields.containsKey("label") && !fields.containsKey("kind")) continue;
            Entry e = validate(fields.get("label"), fields.getOrDefault("kind", "birthday"), Integer.parseInt(fields.get("month")), Integer.parseInt(fields.get("day")));
            if (result.stream().anyMatch(x -> x.sameIdentity(e))) throw new IllegalArgumentException("duplicate");
            result.add(e);
        }
        return result;
    }

    private void write(List<Entry> next) {
        StringBuilder out = new StringBuilder("{\n  \"schemaVersion\": 1,\n  \"entries\": [\n");
        for (int i = 0; i < next.size(); i++) { Entry e = next.get(i); out.append("    {\"label\":\"").append(escape(e.label())).append("\",\"kind\":\"").append(escape(e.kind())).append("\",\"month\":").append(e.month()).append(",\"day\":").append(e.day()).append("}").append(i + 1 == next.size() ? "\n" : ",\n"); }
        out.append("  ]\n}\n");
        try { Files.createDirectories(file.getParent()); Path tmp = file.resolveSibling(file.getFileName() + ".tmp"); Files.writeString(tmp, out, StandardCharsets.UTF_8); Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); loadedStamp = Files.getLastModifiedTime(file).toMillis() ^ (Files.size(file) << 1); } catch (IOException e) { throw new IllegalStateException("calendar write failed", e); }
    }

    private static String escape(String s) { return s.replace("\\", "\\\\").replace("\"", "\\\""); }
    private static String unescape(String s) { return s.replace("\\\"", "\"").replace("\\\\", "\\"); }
    private static List<Entry> sorted(List<Entry> in) { return in.stream().sorted(Comparator.comparing(Entry::label, String.CASE_INSENSITIVE_ORDER)).toList(); }
    private static int findLabel(List<Entry> list, String label, String kind) { for (int i=0;i<list.size();i++) if (list.get(i).label().equalsIgnoreCase(label) && list.get(i).kind().equalsIgnoreCase(kind)) return i; return -1; }
    private static int daysUntil(MonthDay md, LocalDate date) {
        // Feb 29 is strict: on non-leap years it is not silently moved to Feb 28
        // or Mar 1, which would create an unexpected personal announcement.
        if (md.equals(MonthDay.of(2, 29)) && !date.isLeapYear()) return 99;
        LocalDate d = md.atYear(date.getYear());
        int delta = (int) (d.toEpochDay() - date.toEpochDay());
        int previousDelta = (int) (md.atYear(date.getYear() - 1).toEpochDay() - date.toEpochDay());
        if (previousDelta == -1) return -1;
        if (delta >= -1) return delta;
        // The occurrence has passed in this calendar year. Resolve the next
        // occurrence instead of treating a year boundary as an unrelated date;
        // this keeps Dec 31 -> Jan 1 advance and Jan 1 -> Dec 31 follow-up
        // deterministic without weakening strict Feb 29 handling above.
        return (int) (md.atYear(date.getYear() + 1).toEpochDay() - date.toEpochDay());
    }
    private static Stage stageFor(int delta, int advanceDays) {
        return delta == 0 ? Stage.CURRENT
                : (delta >= 1 && delta <= advanceDays ? Stage.ADVANCE : (delta == -1 ? Stage.FOLLOW_UP : null));
    }

    private boolean delivered(Entry e, int year, Stage stage, List<Entry> currentEntries) {
        Properties delivery = readDelivery();
        Due due = new Due(e, stage, year, 0);
        if (delivery.containsKey(deliveryKey(due))) return true;
        long legacyMatches = currentEntries.stream()
                .filter(entry -> entry.legacyIdentity().equals(e.legacyIdentity()))
                .count();
        return legacyMatches == 1 && delivery.containsKey(legacyDeliveryKey(due));
    }
    private static String deliveryKey(Due d) { return d.year() + ".v2." + d.entry().identity() + "." + d.stage().name().toLowerCase(Locale.ROOT); }
    private static String legacyDeliveryKey(Due d) { return d.year() + "." + d.entry().legacyIdentity() + "." + d.stage().name().toLowerCase(Locale.ROOT); }
    private Properties readDelivery() { Properties p = new Properties(); try { if (Files.isRegularFile(deliveryFile)) try (var in = Files.newInputStream(deliveryFile)) { p.load(in); } } catch (IOException ignored) {} return p; }
    private static void writePropertiesAtomically(Path path, Properties p) throws IOException { Files.createDirectories(path.getParent()); Path tmp = path.resolveSibling(path.getFileName()+".tmp"); try (var out = Files.newOutputStream(tmp)) { p.store(out, "Ciel local personal occasion delivery state"); } Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }

    public record Entry(String label, String kind, int month, int day) {
        MonthDay monthDay() { return MonthDay.of(month, day); }
        String identity() {
            String exact = kind.toLowerCase(Locale.ROOT) + "\u0000" + label.toLowerCase(Locale.ROOT);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(exact.getBytes(StandardCharsets.UTF_8));
        }
        String legacyIdentity() { return kind.toLowerCase(Locale.ROOT) + ":" + label.toLowerCase(Locale.ROOT).replaceAll("[^\\p{Alnum}]+", "_"); }
        boolean sameIdentity(Entry o) { return label.equalsIgnoreCase(o.label) && kind.equalsIgnoreCase(o.kind); }
    }
    public enum Stage { ADVANCE, CURRENT, FOLLOW_UP }
    public record Due(Entry entry, Stage stage, int year, int daysUntil) {}
    public record Result(boolean ok, boolean confirmationRequired, String reason, Entry entry) { public static Result success(Entry e) { return new Result(true,false,"ok",e); } public static Result failure(String r) { return new Result(false,false,r,null); } public static Result needsConfirmation(String r) { return new Result(false,true,r,null); } }
}
