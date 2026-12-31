package com.cielcompanion.service;

import com.cielcompanion.service.SystemMonitor.SystemMetrics;

import java.util.Set;

public class GameWindowClassifierLeagueHonRegression {
    private static SystemMetrics metrics(String process, String title) {
        return new SystemMetrics(5, 25, 0, Long.toString(ProcessHandle.current().pid()),
                title, process, false, false, true, false, false, Set.of(process));
    }

    private static void expectPresent(SystemMetrics metrics, String command, String name) {
        var game = GameWindowClassifier.identify(metrics, command);
        if (game.isEmpty() || !game.get().displayName().equals(name)) {
            throw new AssertionError("Expected " + name + " for " + command);
        }
    }

    private static void expectAbsent(SystemMetrics metrics, String command) {
        if (GameWindowClassifier.identify(metrics, command).isPresent()) {
            throw new AssertionError("Unexpected game classification for " + command);
        }
    }

    public static void main(String[] args) {
        AppProfilerService.initialize();
        expectPresent(metrics("League of Legends.exe", "League of Legends"),
                "J:\\Games\\Riot Games\\League of Legends\\Game\\League of Legends.exe",
                "League of Legends");
        expectPresent(metrics("heroesofnewerth.exe", "Heroes of Newerth"),
                "J:\\Games\\Juvio\\bin\\heroesofnewerth.exe",
                "Heroes of Newerth");
        expectAbsent(metrics("LeagueClientUx.exe", "League of Legends"),
                "J:\\Games\\Riot Games\\League of Legends\\LeagueClientUx.exe");
        expectAbsent(metrics("juvio.exe", "Juvio"),
                "J:\\Games\\Juvio\\bin\\juvio.exe");
        expectAbsent(metrics("League of Legends.exe", "League of Legends"),
                "C:\\Temp\\League of Legends.exe");
        expectAbsent(metrics("firefox.exe", "League of Legends - YouTube"),
                "C:\\Program Files\\Mozilla Firefox\\firefox.exe");
        if (GameLaunchCommentary.shouldAnnounceLaunch("League of Legends")
                || GameLaunchCommentary.shouldAnnounceLaunch("Heroes of Newerth")) {
            throw new AssertionError("Match entry must not trigger launch commentary");
        }
        if (!GameLaunchCommentary.shouldAnnounceLaunch("Kingdom Hearts Final Mix")) {
            throw new AssertionError("Existing game launch commentary policy changed");
        }
        System.out.println("League/HoN recognition regressions passed: exact game paths accepted; clients, launchers, wrong paths, and browser titles rejected.");
    }
}
