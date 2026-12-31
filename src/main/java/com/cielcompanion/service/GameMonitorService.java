package com.cielcompanion.service;

import com.cielcompanion.ai.AIEngine;
import com.cielcompanion.memory.stwm.ShortTermMemory;
import com.cielcompanion.memory.stwm.ShortTermMemoryService;
import com.cielcompanion.service.GameWindowClassifier.Game;

import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Owns game sessions from the foreground game's PID through its actual exit. */
public final class GameMonitorService {
    private static ScheduledExecutorService scheduler;
    private static volatile Game activeGame;
    private static volatile long sessionStartTime;
    private static long gameLostTimestamp;
    private static final long GRACE_PERIOD_MS = 30_000;
    private static final long LAUNCH_COMMENTARY_WINDOW_MS = 90_000;
    private static final long LEAGUE_LOBBY_COMMENTARY_WINDOW_MS = 60_000;
    private static final String LEAGUE_LOBBY_LINE =
            "[Friendly] Master, League of Legends is ready when you are.";
    private static volatile LeagueLobbyAnnouncement leagueLobbyAnnouncement;

    record LeagueLobbyAnnouncement(GameWindowClassifier.LeagueLobby lobby,
                                   long firstObservedAt, boolean attempted, boolean delivered,
                                   boolean expired) {}

    private GameMonitorService() {}

    public static synchronized void initialize() {
        if (scheduler != null && !scheduler.isShutdown()) return;
        scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduler.scheduleWithFixedDelay(GameMonitorService::checkGameState, 5, 10, TimeUnit.SECONDS);
        System.out.println("Ciel Debug: GameMonitorService initialized. Watching foreground game windows and tracked process exits.");
    }

    private static void checkGameState() {
        try {
            var metrics = SystemMonitor.getSystemMetrics();
            Optional<Game> foreground = GameWindowClassifier.identify(metrics);
            Game tracked = activeGame;
            if (foreground.isPresent()) {
                leagueLobbyAnnouncement = invalidateLobbyAnnouncement(leagueLobbyAnnouncement);
                Game game = foreground.get();
                if (tracked == null || tracked.pid() != game.pid()) startSession(game);
                else {
                    gameLostTimestamp = 0;
                    GameProgress.observe(game.displayName(), sessionStartTime, System.currentTimeMillis(), false);
                }
                return;
            }
            if (tracked == null) {
                observeLeagueLobby(metrics);
                return;
            }
            if (ProcessHandle.of(tracked.pid()).map(ProcessHandle::isAlive).orElse(false)) {
                gameLostTimestamp = 0; // Alt-tab or a transient launcher does not end the game.
                return;
            }
            if (gameLostTimestamp == 0) {
                gameLostTimestamp = System.currentTimeMillis();
                System.out.println("[Game Session] Tracked PID " + tracked.pid() + " exited; 30s close grace started.");
            } else if (System.currentTimeMillis() - gameLostTimestamp >= GRACE_PERIOD_MS) {
                endSession(tracked);
            }
        } catch (Exception error) {
            System.err.println("[Game Session] Poll failed: " + error.getClass().getSimpleName() + ": " + error.getMessage());
        }
    }

    private static void observeLeagueLobby(SystemMonitor.SystemMetrics metrics) {
        Optional<GameWindowClassifier.LeagueLobby> observed = GameWindowClassifier.identifyLeagueLobby(metrics);
        if (observed.isEmpty()) {
            if (leagueLobbyAnnouncement != null
                    && !GameWindowClassifier.isLeagueLobbyProcessAlive(leagueLobbyAnnouncement.lobby())) {
                leagueLobbyAnnouncement = null;
            }
            return;
        }

        GameWindowClassifier.LeagueLobby lobby = observed.get();
        long now = System.currentTimeMillis();
        LeagueLobbyAnnouncement state = reconcileLobbyState(leagueLobbyAnnouncement, observed, false, now);
        leagueLobbyAnnouncement = state;
        if (state == null) return;
        if (state.attempted() || state.expired()) return;
        if (now - state.firstObservedAt() > LEAGUE_LOBBY_COMMENTARY_WINDOW_MS) {
            leagueLobbyAnnouncement = new LeagueLobbyAnnouncement(lobby, state.firstObservedAt(),
                    false, false, true);
            return;
        }
        if (GameWindowClassifier.verifiedLeagueMatchProcessPresent()) {
            leagueLobbyAnnouncement = invalidateLobbyAnnouncement(state);
            return;
        }
        if (!leagueLobbySpeechPreflight(lobby, metrics,
                GameWindowClassifier.verifiedLeagueMatchProcessPresent(),
                SpeechService.hasPendingSpeechWork(), WindowsApiService.isSessionLocked(),
                ShortTermMemoryService.getMemory().isInGamingSession(),
                HabitTrackerService.getCurrentCategory(), HabitTrackerService.isMediaPlaybackPaused())) {
            return;
        }

        // Claim before enqueue so a slow queue/provider cannot create a second
        // line on the next ten-second poll. Delivery is recorded only in the
        // completion callback, and the callback remains fail-closed.
        leagueLobbyAnnouncement = new LeagueLobbyAnnouncement(lobby, state.firstObservedAt(),
                true, false, false);
        SpeechService.speakGameLaunch(LEAGUE_LOBBY_LINE,
                () -> isCurrentLeagueLobby(lobby), spoken -> {
                    LeagueLobbyAnnouncement current = leagueLobbyAnnouncement;
                    if (current != null && GameWindowClassifier.sameLeagueLobbyInstance(current.lobby(), lobby)) {
                        leagueLobbyAnnouncement = new LeagueLobbyAnnouncement(lobby, current.firstObservedAt(),
                                true, spoken, current.expired());
                    }
                    System.out.println("[Game Session] League pre-match commentary "
                            + (spoken ? "delivered" : "did not play") + ".");
                });
        System.out.println("[Game Session] League pre-match commentary queued for verified foreground lobby.");
    }

    static LeagueLobbyAnnouncement reconcileLobbyState(LeagueLobbyAnnouncement state,
                                                       Optional<GameWindowClassifier.LeagueLobby> observed,
                                                       boolean actualGameForeground, long now) {
        if (actualGameForeground && state != null) return invalidateLobbyAnnouncement(state);
        if (observed.isPresent()) {
            GameWindowClassifier.LeagueLobby lobby = observed.get();
            if (state == null || !GameWindowClassifier.sameLeagueLobbyInstance(state.lobby(), lobby)) {
                return new LeagueLobbyAnnouncement(lobby, now, false, false, false);
            }
            return state;
        }
        if (state != null && !GameWindowClassifier.isLeagueLobbyProcessAlive(state.lobby())) return null;
        return state;
    }

    private static LeagueLobbyAnnouncement invalidateLobbyAnnouncement(LeagueLobbyAnnouncement state) {
        if (state == null) return null;
        return new LeagueLobbyAnnouncement(state.lobby(), state.firstObservedAt(), true,
                state.delivered(), true);
    }

    static boolean lobbyClaimWithinWindow(LeagueLobbyAnnouncement claim,
                                          GameWindowClassifier.LeagueLobby lobby, long now) {
        return claim != null && claim.attempted() && !claim.expired()
                && GameWindowClassifier.sameLeagueLobbyInstance(claim.lobby(), lobby)
                && now >= claim.firstObservedAt()
                && now - claim.firstObservedAt() <= LEAGUE_LOBBY_COMMENTARY_WINDOW_MS;
    }

    /** Package-private for focused regressions; production supplies live guards below. */
    static boolean leagueLobbySpeechPreflight(GameWindowClassifier.LeagueLobby lobby,
                                              SystemMonitor.SystemMetrics metrics,
                                              boolean matchProcessPresent,
                                              boolean speechPending,
                                              boolean sessionLocked,
                                              boolean gaming,
                                              String currentCategory,
                                              boolean mediaPaused) {
        if (lobby == null || metrics == null || matchProcessPresent || speechPending || sessionLocked || gaming
                || metrics.isHardMuted()) {
            return false;
        }
        if (GameWindowClassifier.identify(metrics).isPresent()) return false;
        if (metrics.isPlayingMedia() || metrics.isStreaming() || mediaPaused) return false;
        if ("Media".equalsIgnoreCase(currentCategory) || "Gaming".equalsIgnoreCase(currentCategory)
                || HabitTrackerService.isMediaTitle(metrics.activeWindowTitle())) return false;
        return true;
    }

    private static boolean isCurrentLeagueLobby(GameWindowClassifier.LeagueLobby lobby) {
        try {
            LeagueLobbyAnnouncement claim = leagueLobbyAnnouncement;
            long now = System.currentTimeMillis();
            if (!lobbyClaimWithinWindow(claim, lobby, now)) return false;
            if (WindowsApiService.isSessionLocked()
                    || ShortTermMemoryService.getMemory().isInGamingSession()
                    || GameWindowClassifier.verifiedLeagueMatchProcessPresent()) return false;
            SystemMonitor.SystemMetrics metrics = SystemMonitor.getSystemMetrics();
            Optional<GameWindowClassifier.LeagueLobby> current = GameWindowClassifier.identifyLeagueLobby(metrics);
            return leagueLobbyPlaybackPreflight(lobby, current.orElse(null), metrics,
                    WindowsApiService.isSessionLocked(),
                    ShortTermMemoryService.getMemory().isInGamingSession(),
                    GameWindowClassifier.verifiedLeagueMatchProcessPresent(),
                    HabitTrackerService.isMediaPlaybackPaused(),
                    HabitTrackerService.getCurrentCategory());
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /** Package-private for focused regressions; production supplies the live guards above. */
    static boolean leagueLobbyPlaybackPreflight(GameWindowClassifier.LeagueLobby expected,
                                                GameWindowClassifier.LeagueLobby current,
                                                SystemMonitor.SystemMetrics metrics,
                                                boolean sessionLocked,
                                                boolean gaming,
                                                boolean matchProcessPresent,
                                                boolean mediaPaused,
                                                String currentCategory) {
        if (expected == null || current == null || metrics == null
                || !GameWindowClassifier.sameLeagueLobbyInstance(current, expected)
                || sessionLocked || gaming || matchProcessPresent || metrics.isHardMuted()) {
            return false;
        }
        if (metrics.isPlayingMedia() || metrics.isStreaming() || mediaPaused
                || "Media".equalsIgnoreCase(currentCategory)
                || HabitTrackerService.isMediaTitle(metrics.activeWindowTitle())) return false;
        return true;
    }

    private static void startSession(Game game) {
        Game prior = activeGame;
        if (prior != null) {
            // Switching between actual games keeps the router in gaming mode.
            GameProgress.observe(prior.displayName(), sessionStartTime, System.currentTimeMillis(), true);
            ShortTermMemoryService.getMemory().addContext("System Event: The Master switched from "
                    + prior.displayName() + " to " + game.displayName() + ".");
        }
        activeGame = game;
        sessionStartTime = System.currentTimeMillis();
        gameLostTimestamp = 0;
        ShortTermMemory memory = ShortTermMemoryService.getMemory();
        memory.setInGamingSession(true);
        memory.setCurrentlyTrackedGameProcess(game.process());
        memory.addContext("System Event: The Master started playing " + game.displayName() + ".");
        if (prior == null) AIEngine.setGamingMode(true);
        System.out.println("[Game Session] Started: " + game.displayName() + " (pid=" + game.pid()
                + ", process=" + game.process() + ", title/window verified).");

        GameProgress.Context history = GameProgress.begin(game.displayName(), sessionStartTime);

        if (!GameLaunchCommentary.shouldAnnounceLaunch(game.displayName())) {
            System.out.println("[Game Session] Launch commentary suppressed for this game by owner preference.");
            return;
        }

        long launchTime = sessionStartTime;
        if (!GameProgress.mayAnnounceLaunch(game.displayName(), game.pid(), launchTime)) {
            System.out.println("[Game Session] Launch commentary suppressed; a recent launch line was delivered.");
            return;
        }

        String prompt = "The user just started playing " + game.displayName() + ". "
                + "Foreground executable: " + game.process() + ". "
                + GameLaunchCommentary.grounding(game.displayName()) + " "
                + history.promptContext() + " "
                + "Give one fresh, concise, specific, spoiler-safe sentence as Manas: Ciel. "
                + "Refer to a grounded character, mechanic, or setting when one is provided. "
                + "Use observed play history naturally when useful, but do not recite telemetry. "
                + "Write the sentence entirely in English. Address Master directly and start with one bracketed emotion tag. "
                + "Do not pretend to know gameplay events that were not observed.";
        AIEngine.generateSilentLogicWithModel(prompt, "You are Manas: Ciel.", null, 0.7, "Game Launch Commentary")
                .completeOnTimeout(null, 35, TimeUnit.SECONDS)
                .exceptionally(error -> null)
                .thenAccept(response -> {
                    if (!isCurrentLaunch(game, launchTime)) {
                        System.out.println("[Game Session] Launch commentary cancelled; game is no longer in its foreground launch window.");
                        return;
                    }
                    GameLaunchCommentary.Selection selected = GameLaunchCommentary.selectLine(game.displayName(), response, history);
                    SpeechService.speakGameLaunch(selected.line(), () -> isCurrentLaunch(game, launchTime), spoken -> {
                        if (spoken) {
                            GameProgress.recordLaunchDelivery(game.displayName(), game.pid(), selected.line(), System.currentTimeMillis());
                            System.out.println("[Game Session] Launch commentary delivered for pid=" + game.pid() + ".");
                        } else {
                            System.out.println("[Game Session] Launch commentary did not play for pid=" + game.pid() + ".");
                        }
                    });
                    System.out.println("[Game Session] Launch commentary queued for pid=" + game.pid()
                            + (selected.fromModel() ? " via model." : " via varied fallback: " + selected.reason() + "."));
                });
    }

    private static boolean isCurrentLaunch(Game game, long launchTime) {
        if (activeGame != game || sessionStartTime != launchTime
                || System.currentTimeMillis() - launchTime > LAUNCH_COMMENTARY_WINDOW_MS) return false;
        return game.pid() == SystemMonitor.foregroundProcessId()
                && ProcessHandle.of(game.pid()).map(ProcessHandle::isAlive).orElse(false);
    }

    private static void endSession(Game game) {
        if (activeGame == null || activeGame.pid() != game.pid()) return;
        long minutes = Math.max(0, (System.currentTimeMillis() - sessionStartTime) / 60_000);
        GameProgress.observe(game.displayName(), sessionStartTime, System.currentTimeMillis(), true);
        System.out.println("[Game Session] Ended: " + game.displayName() + " (" + minutes + "m, pid=" + game.pid() + ").");
        ShortTermMemory memory = ShortTermMemoryService.getMemory();
        memory.addContext("System Event: The Master finished playing " + game.displayName() + " after " + minutes + " minutes.");
        memory.setInGamingSession(false);
        memory.setCurrentlyTrackedGameProcess(null);
        activeGame = null;
        sessionStartTime = 0;
        gameLostTimestamp = 0;
        AIEngine.setGamingMode(false);
    }
}
