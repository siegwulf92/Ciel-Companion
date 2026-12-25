package com.cielcompanion.service;

import com.cielcompanion.service.LineManager.DialogueLine;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class ShunaFixedLineCatalogRegression {
    public static void main(String[] args) {
        LineManager.load();
        List<DialogueLine> lines = ShunaFixedLineCatalog.linesForTests();
        require(lines.size() >= 300, "catalog unexpectedly small: " + lines.size());
        require("boot_greeting.0".equals(lines.get(0).key()), "boot lines must lead priority");
        int firstLogin = indexOf(lines, "login_greeting.0");
        int firstWarm = indexOf(lines, "warm_login_greeting.0");
        int fallback = indexOf(lines, "warm_login_fallback");
        int firstCommon = indexOf(lines, "phase1.common.0");
        require(firstLogin > 0 && firstWarm > firstLogin && fallback > firstWarm && firstCommon > fallback,
                "startup/login/common priority order");
        require(firstLogin < 5 && firstWarm < 8, "login and warm variants were not interleaved early");
        Set<String> identities = new HashSet<>();
        for (DialogueLine line : lines) {
            require(line.key() != null && !line.key().isBlank(), "blank key");
            require(line.text() != null && !line.text().isBlank(), "blank text: " + line.key());
            require(!line.text().matches(".*(\\{[^}]+}|%[a-zA-Z]|<[^>]+>|\\$\\{).*"),
                    "template retained: " + line.key());
            require(!line.text().matches(".*\\[[A-Za-z]+\\].*"), "emotion tag retained: " + line.key());
            require(identities.add(line.key() + "\n" + line.text()), "duplicate line: " + line.key());
            DialogueLine prepared = ShunaFixedLinePrewarmer.prepareForCacheForTests(line);
            require(prepared.key() != null && !prepared.key().isBlank() && prepared.text().equals(line.text()),
                    "production cache preparation changed literal line: " + line.key());
        }
        require(indexOf(lines, "phase1.eclipse.lunar.today") < 0, "eclipse template included");
        require(indexOf(lines, "return_to_game.0") < 0, "game template included");
        for (String key : LineManager.getEasterEggKeys()) {
            var line = LineManager.getEasterEggLine(key).orElseThrow();
            require(indexOf(lines, line.key()) >= 0, "space-containing Easter egg missing: " + key);
        }
        System.out.println("ShunaFixedLineCatalogRegression: PASS count=" + lines.size());
    }

    private static int indexOf(List<DialogueLine> lines, String key) {
        for (int i = 0; i < lines.size(); i++) if (key.equals(lines.get(i).key())) return i;
        return -1;
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
