package com.cielcompanion.service;

import com.cielcompanion.service.LineManager.DialogueLine;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Deterministic catalog of literal, reusable dialogue lines for Shuna prewarm. */
final class ShunaFixedLineCatalog {
    private static final Pattern EMOTION = Pattern.compile("\\[[A-Za-z]+\\]");
    private static final Pattern STAR_VARIANT = Pattern.compile("\\*.*?\\*");
    private static final Pattern TEMPLATE = Pattern.compile("[{}]|%[a-zA-Z0-9]|<[^>]+>|\\$\\{");
    private static final List<String> PRIORITY = List.of(
            "boot_greeting.", "login_greeting.", "warm_login_greeting.",
            "return_from_idle.", "phase1.common.", "phase2.common.", "phase3.common.",
            "wake_word_ack.", "command_confirmation.", "phase4_interrupt.",
            "phase1.rare.", "phase2.rare.", "phase3.rare.", "phase3.game_rare.",
            "phase4.chunk.", "command.", "alert.", "logout.warning", "awareness.",
            "phase1.", "phase2.", "phase3.", "phase4."
    );
    private static final List<String> STARTUP_GROUPS = List.of(
            "boot_greeting.", "login_greeting.", "warm_login_greeting.");
    private static final int EARLY_VARIANTS_PER_GROUP = 8;

    private ShunaFixedLineCatalog() { }

    static List<DialogueLine> fixedLines() {
        Map<String, DialogueLine> ordered = new LinkedHashMap<>();
        Properties lines = load("/ciel_lines_ja.properties");
        Set<String> used = new HashSet<>();
        List<List<String>> startup = new ArrayList<>();
        for (String prefix : STARTUP_GROUPS) {
            startup.add(lines.stringPropertyNames().stream().filter(key -> key.startsWith(prefix))
                    .sorted(ShunaFixedLineCatalog::compareKeys).toList());
        }
        for (int round = 0; round < EARLY_VARIANTS_PER_GROUP; round++) {
            for (List<String> group : startup) {
                if (round < group.size()) {
                    String key = group.get(round);
                    addIfLiteral(ordered, used, key, lines.getProperty(key));
                }
            }
        }
        add(ordered, "warm_login_fallback", "Welcome back, Master.");
        for (DialogueLine personalLine : personalLines()) addIfLiteral(ordered, used, personalLine.key(), personalLine.text());
        // Holiday notices are literal, reusable lines. Put the current and
        // next-date variants first (HolidayService orders them that way), then
        // retain every other fixed holiday variant for later maintenance.
        for (DialogueLine holidayLine : HolidayService.fixedHolidayLines()) {
            addIfLiteral(ordered, used, holidayLine.key(), holidayLine.text());
        }
        for (String prefix : PRIORITY) {
            if (STARTUP_GROUPS.contains(prefix)) continue;
            List<String> keys = lines.stringPropertyNames().stream()
                    .filter(key -> key.startsWith(prefix))
                    .sorted(ShunaFixedLineCatalog::compareKeys)
                    .toList();
            for (String key : keys) addIfLiteral(ordered, used, key, lines.getProperty(key));
        }
        lines.stringPropertyNames().stream().sorted(ShunaFixedLineCatalog::compareKeys)
                .forEach(key -> addIfLiteral(ordered, used, key, lines.getProperty(key)));

        // LineManager owns the production parser because Easter-egg keys may contain spaces.
        // CielCompanion calls LineManager.load before maintenance starts.
        try {
            LineManager.getEasterEggKeys().stream().sorted(ShunaFixedLineCatalog::compareKeys)
                    .forEach(key -> LineManager.getEasterEggLine(key)
                            .ifPresent(line -> addIfLiteral(ordered, used, line.key(), line.text())));
        } catch (RuntimeException ignored) { }
        return List.copyOf(ordered.values());
    }

    private static void add(Map<String, DialogueLine> ordered, String key, String text) {
        ordered.putIfAbsent(key, new DialogueLine(key, text));
    }

    private static void addIfLiteral(Map<String, DialogueLine> ordered, Set<String> used,
                                     String key, String raw) {
        String text = clean(raw);
        if (key == null || key.isBlank() || text.isBlank() || TEMPLATE.matcher(text).find()) return;
        String identity = key + "\n" + text;
        if (used.add(identity)) ordered.putIfAbsent(key, new DialogueLine(key, text));
    }

    private static String clean(String raw) {
        if (raw == null) return "";
        return STAR_VARIANT.matcher(EMOTION.matcher(raw).replaceAll(""))
                .replaceAll("").trim();
    }

    private static Properties load(String resource) {
        Properties result = new Properties();
        try (InputStream stream = ShunaFixedLineCatalog.class.getResourceAsStream(resource)) {
            if (stream == null) return result;
            result.load(new InputStreamReader(stream, StandardCharsets.UTF_8));
            return result;
        } catch (IOException ignored) {
            return result;
        }
    }

    private static int compareKeys(String left, String right) {
        int prefix = left.compareTo(right);
        Matcher a = Pattern.compile("(.*?)(\\d+)$").matcher(left);
        Matcher b = Pattern.compile("(.*?)(\\d+)$").matcher(right);
        if (a.matches() && b.matches() && a.group(1).equals(b.group(1))) {
            int number = Integer.compare(Integer.parseInt(a.group(2)), Integer.parseInt(b.group(2)));
            if (number != 0) return number;
        }
        return prefix;
    }

    static List<DialogueLine> linesForTests() { return new ArrayList<>(fixedLines()); }

    static List<DialogueLine> personalLines() {
        return List.of(
                new DialogueLine("personal_birthday.0", "パーソナル バースデー オケージョン イズ カミング アップ。"),
                new DialogueLine("personal_birthday.1", "トゥデイ イズ ア パーソナル バースデー オケージョン。"),
                new DialogueLine("personal_birthday.2", "イエスタデイ ワズ ア パーソナル バースデー オケージョン。"),
                new DialogueLine("personal_anniversary.0", "パーソナル アニバーサリー イズ カミング アップ。"),
                new DialogueLine("personal_anniversary.1", "トゥデイ イズ ア パーソナル アニバーサリー。"),
                new DialogueLine("personal_anniversary.2", "イエスタデイ ワズ ア パーソナル アニバーサリー。"),
                new DialogueLine("personal_occasion.0", "ア パーソナル オケージョン イズ カミング アップ。"),
                new DialogueLine("personal_occasion.1", "トゥデイ イズ ア パーソナル オケージョン。"),
                new DialogueLine("personal_occasion.2", "イエスタデイ ワズ ア パーソナル オケージョン。")
        );
    }

    static DialogueLine personalLine(String kind, PersonalCalendarService.Stage stage) {
        String family = "personal_" + (kind == null ? "occasion" : kind.toLowerCase(java.util.Locale.ROOT));
        int index = stage == PersonalCalendarService.Stage.ADVANCE ? 0 : stage == PersonalCalendarService.Stage.CURRENT ? 1 : 2;
        String key = family + "." + index;
        return personalLines().stream().filter(line -> line.key().equals(key)).findFirst()
                .orElseGet(() -> personalLines().stream().filter(line -> line.key().equals("personal_occasion." + index)).findFirst().orElse(null));
    }
}
