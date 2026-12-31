package com.cielcompanion.service;

import com.cielcompanion.service.GameWindowClassifier.LeagueLobby;
import com.cielcompanion.service.SystemMonitor.SystemMetrics;

import java.util.Set;

public class GameLeagueLobbyPreflightRegression {
    private static final String LOBBY_COMMAND =
            "J:\\Games\\Riot Games\\League of Legends\\LeagueClientUx.exe";

    private static SystemMetrics metrics(String process, String title, boolean media, boolean streaming) {
        return metrics(process, title, media, streaming, false);
    }

    private static SystemMetrics metrics(String process, String title, boolean media,
                                         boolean streaming, boolean hardMuted) {
        return new SystemMetrics(5, 25, 0, Long.toString(ProcessHandle.current().pid()),
                title, process, streaming, media, false, false, hardMuted, Set.of(process));
    }

    private static LeagueLobby lobby() {
        return new LeagueLobby(1234, "leagueclientux.exe", "League of Legends", LOBBY_COMMAND);
    }

    private static LeagueLobby lobby(String instanceId) {
        return new LeagueLobby(1234, "leagueclientux.exe", "League of Legends", LOBBY_COMMAND, instanceId);
    }

    private static LeagueLobby liveLobby() {
        String start = ProcessHandle.current().info().startInstant().map(Object::toString).orElseThrow();
        return new LeagueLobby((int) ProcessHandle.current().pid(), "leagueclientux.exe",
                "League of Legends", LOBBY_COMMAND, start);
    }

    private static void expect(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static void expectDenied(boolean value, String message) {
        if (value) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        SystemMonitor.SystemMetrics clean = metrics("LeagueClientUx.exe", "League of Legends", false, false);
        expect(GameWindowClassifier.identifyLeagueLobby(clean, LOBBY_COMMAND).isPresent(),
                "verified League lobby was not recognized");
        expect(GameMonitorService.leagueLobbySpeechPreflight(lobby(), clean,
                false, false, false, false, "Idle", false), "clean lobby was denied");
        expectDenied(GameMonitorService.leagueLobbySpeechPreflight(lobby(), clean,
                true, false, false, false, "Idle", false), "active match was not denied");
        expectDenied(GameMonitorService.leagueLobbySpeechPreflight(lobby(), clean,
                false, true, false, false, "Idle", false), "queued speech was not denied");
        expectDenied(GameMonitorService.leagueLobbySpeechPreflight(lobby(), clean,
                false, false, true, false, "Idle", false), "locked session was not denied");
        expectDenied(GameMonitorService.leagueLobbySpeechPreflight(lobby(), clean,
                false, false, false, true, "Idle", false), "gaming mode was not denied");
        expectDenied(GameMonitorService.leagueLobbySpeechPreflight(lobby(), clean,
                false, false, false, false, "Media", false), "media category was not denied");
        expectDenied(GameMonitorService.leagueLobbySpeechPreflight(lobby(), clean,
                false, false, false, false, "Idle", true), "paused media was not denied");
        expectDenied(GameMonitorService.leagueLobbySpeechPreflight(lobby(),
                metrics("LeagueClientUx.exe", "League of Legends", false, false, true),
                false, false, false, false, "Idle", false), "hard mute was not denied before enqueue");
        expectDenied(GameMonitorService.leagueLobbySpeechPreflight(lobby(),
                metrics("LeagueClientUx.exe", "League of Legends", true, false),
                false, false, false, false, "Idle", false), "active media was not denied");
        expect(GameWindowClassifier.isVerifiedLeagueMatchCommand("League of Legends.exe",
                "J:\\Games\\Riot Games\\League of Legends\\Game\\League of Legends.exe"),
                "verified match command was not recognized");
        expectDenied(GameWindowClassifier.isVerifiedLeagueMatchCommand("League of Legends.exe",
                LOBBY_COMMAND), "lobby client was treated as a match");
        expectDenied(GameWindowClassifier.identifyLeagueLobby(
                metrics("LeagueClientUx.exe", "League of Legends - Sign In", false, false),
                LOBBY_COMMAND).isPresent(), "non-exact lobby title was accepted");
        expectDenied(GameWindowClassifier.identifyLeagueLobby(
                metrics("LeagueClientUx.exe", "League of Legends", false, false),
                "J:\\Games\\Other\\LeagueClientUx.exe").isPresent(),
                "wrong client path was accepted");
        long now = 10_000L;
        LeagueLobby live = liveLobby();
        GameMonitorService.LeagueLobbyAnnouncement first =
                GameMonitorService.reconcileLobbyState(null, java.util.Optional.of(live), false, now);
        GameMonitorService.LeagueLobbyAnnouncement retained =
                GameMonitorService.reconcileLobbyState(first, java.util.Optional.empty(), false, now + 10_000L);
        expect(retained == first, "alt-tab cleared a live lobby claim");
        GameMonitorService.LeagueLobbyAnnouncement invalidated =
                GameMonitorService.reconcileLobbyState(retained, java.util.Optional.empty(), true, now + 11_000L);
        expect(invalidated != null && invalidated.expired() && invalidated.attempted(),
                "match transition did not invalidate the lobby claim");
        GameMonitorService.LeagueLobbyAnnouncement returned =
                GameMonitorService.reconcileLobbyState(invalidated,
                        java.util.Optional.of(live), false, now + 12_000L);
        expect(returned == invalidated, "same lobby replayed after match return");
        GameMonitorService.LeagueLobbyAnnouncement newInstance =
                GameMonitorService.reconcileLobbyState(invalidated,
                        java.util.Optional.of(lobby("start-b")), false, now + 13_000L);
        expect(newInstance != invalidated && !newInstance.expired(), "new process instance was not admitted");
        expect(!GameWindowClassifier.sameLeagueLobbyInstance(lobby("start-a"), lobby("start-b")),
                "PID reuse was not distinguished by process instance");
        GameMonitorService.LeagueLobbyAnnouncement claimed =
                new GameMonitorService.LeagueLobbyAnnouncement(live, now, true, false, false);
        expect(GameMonitorService.lobbyClaimWithinWindow(claimed, live, now + 59_000L),
                "valid lobby claim expired too early");
        expectDenied(GameMonitorService.lobbyClaimWithinWindow(claimed, live, now + 61_000L),
                "expired asynchronous lobby delivery remained valid");
        expect(GameMonitorService.leagueLobbyPlaybackPreflight(live, live, clean,
                false, false, false, false, "Idle"), "clean playback guard was denied");
        expectDenied(GameMonitorService.leagueLobbyPlaybackPreflight(live, live,
                metrics("LeagueClientUx.exe", "League of Legends", false, false, true),
                false, false, false, false, "Idle"),
                "hard mute was not denied at playback time");
        System.out.println("League lobby preflight regressions passed: exact lobby/match identity, media, speech, lock, and gaming gates fail closed.");
    }
}
