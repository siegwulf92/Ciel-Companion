package com.cielcompanion.service;

import com.cielcompanion.util.LocalRouter;

import com.cielcompanion.CielCompanion;
import com.cielcompanion.service.Settings;
import com.cielcompanion.CielState;
import com.cielcompanion.memory.SpokenLine;
import com.cielcompanion.memory.MemoryService;
import com.cielcompanion.memory.stwm.ShortTermMemory;
import com.cielcompanion.memory.stwm.ShortTermMemoryService;
import com.cielcompanion.service.AppLauncherService;
import com.cielcompanion.service.AppProfilerService;
import com.cielcompanion.service.AppProfilerService.AppProfile;
import com.cielcompanion.service.AstronomyService;
import com.cielcompanion.service.AstronomyService.AstronomyReport;
import com.cielcompanion.service.HabitTrackerService;
import com.cielcompanion.service.HolidayService;
import com.cielcompanion.service.LineManager;
import com.cielcompanion.service.LineManager.DialogueLine;
import com.cielcompanion.service.SpeechService;
import com.cielcompanion.service.SystemMonitor;
import com.cielcompanion.service.SystemMonitor.SystemMetrics;
import com.cielcompanion.service.VaultService;
import com.cielcompanion.util.EnglishNumber;
import com.cielcompanion.mood.MoodConfig;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

public class CielController {
    private static final long AUTOMATIC_ASTRONOMY_RETRY_MILLIS = 15 * 60 * 1000L;

    private static final Random random = new Random();
    private static final int REQUIRED_ACTIVE_TICKS_FOR_RETURN = 1;
    private static final AtomicLong idleReportGeneration = new AtomicLong();
    private static volatile AutomaticAstronomyDeliveryBatch pendingAutomaticAstronomyBatch;

    private static final AppLauncherService appLauncher = new AppLauncherService();
    private static ScheduledExecutorService logoutScheduler;
    
    // --- AI Emotion Polling Trackers ---
    // Give the Python router time to finish bringing up its chat endpoint before
    // the first background poll. A reachable /docs page alone is not sufficient
    // during the short JVM/Python startup handoff.
    private static volatile long lastEmotionPollTime = System.currentTimeMillis();
    private static volatile long lastEmotionPollFailureLog;
    private static volatile int suppressedEmotionPollFailures;
    
    // Diagnostic flags for logs
    private static volatile boolean loggedWaitingFor5s = false;
    private static volatile boolean loggedWaitingFor2m = false;
    private static volatile long nextWarmBootRetryAt;
    // Warm-boot checks run from the monitoring loop.  Keep the greeting
    // one-shot even if the loop is re-entered while TTS is still generating
    // or while the audio backend reports a failed completion.  Without this
    // guard every 15-second retry could enqueue the same offline message and
    // consume another cloud TTS request.
    private static final AtomicBoolean warmBootGreetingInFlight = new AtomicBoolean(false);
    private static final PersonalCalendarService personalCalendar = new PersonalCalendarService();
    private static final PersonalCalendarProductionDispatcher personalCalendarDispatcher = new PersonalCalendarProductionDispatcher(personalCalendar);
    private static final AtomicInteger warmBootGreetingAttempts = new AtomicInteger(0);
    private static final int MAX_WARM_BOOT_GREETING_ATTEMPTS = 2;
    private static volatile long lastAudioIdleDiagnostic;
    private static volatile String lastAudioIdleSignature = "";
    private static volatile boolean sessionWasLocked;
    private static volatile boolean laptopLockRequested;
    private static final java.util.concurrent.ConcurrentLinkedQueue<String> majorAwayEvents =
            new java.util.concurrent.ConcurrentLinkedQueue<>();

    public static void noteMajorBackgroundActivity(String event) {
        if (event == null || event.isBlank() || (!sessionWasLocked && !WindowsApiService.isSessionLocked())) return;
        synchronized (majorAwayEvents) {
            if (majorAwayEvents.size() < 8) majorAwayEvents.add(event);
        }
    }

    public static void checkAndSpeak() {
        try {
            // Profile and secret changes are picked up on the next safe loop
            // without restarting the companion. Reload is throttled inside
            // Settings and reinitializes the selected TTS provider only when
            // the external files actually changed.
            Settings.reloadIfChanged();
            if (WindowsApiService.isSessionLocked()) {
                if (!sessionWasLocked) {
                    sessionWasLocked = true;
                    synchronized (majorAwayEvents) { majorAwayEvents.clear(); }
                    CielState.setBootGreetingPlayed(true);
                    CielState.setLoginGreetingPlayed(true);
                    idleReportGeneration.incrementAndGet();
                    SpeechService.cancelSequentialSpeech();
                    SpeechService.stopCurrentPlayback();
                    System.out.println("[Session] Windows locked; Ciel remains active and silent.");
                }
                return;
            }
            if (sessionWasLocked) {
                sessionWasLocked = false;
                laptopLockRequested = false;
                SystemMonitor.resetVirtualIdle();
                ShortTermMemoryService.getMemory().setCurrentPhase(0);
                ShortTermMemoryService.getMemory().setInPhase4Monologue(false);
                CielState.setFinalPlayed(false);
                CielState.setNextSpeakAt(System.currentTimeMillis() + 60_000);
                System.out.println("[Session] Windows unlocked; background monitoring resumed without an idle-return greeting.");
                String summary = null;
                synchronized (majorAwayEvents) {
                    if (!majorAwayEvents.isEmpty()) {
                        summary = String.join("; ", majorAwayEvents);
                        majorAwayEvents.clear();
                    }
                }
                if (summary != null) {
                    SpeechService.speakPreformatted("[Focused] Master, while you were away: " + summary + ".",
                            "session_return", false, false);
                }
                return;
            }
            long currentTime = System.currentTimeMillis();
            ShortTermMemory memory = ShortTermMemoryService.getMemory();
            SystemMetrics metrics = SystemMonitor.getSystemMetrics();
            if (metrics.idleTimeMinutes() < 2) laptopLockRequested = false;
            if (Settings.isIdleAutoLockEnabled() && !laptopLockRequested && metrics.idleTimeMinutes() >= Settings.getPhase2ThresholdMin()
                    && !metrics.isPlayingMedia() && !"Media".equalsIgnoreCase(HabitTrackerService.getCurrentCategory())
                    && !memory.isInGamingSession()
                    && "laptop".equalsIgnoreCase(DeviceProfileService.getSnapshot().has("form_factor")
                        ? DeviceProfileService.getSnapshot().get("form_factor").getAsString() : "")) {
                laptopLockRequested = true;
                if (WindowsApiService.INSTANCE.LockWorkStation().booleanValue()) {
                    System.out.println("[Session] Laptop idle threshold reached; Windows locked without signing out.");
                    return;
                }
                laptopLockRequested = false;
                System.err.println("[Session] Windows refused laptop lock request; retry on next tick.");
            }
            
            // --- Safely wrapped Background AI Emotion Polling ---
            try {
                pollSwarmForEmotionalState(metrics, memory, currentTime);
            } catch (Throwable t) {
                System.err.println("Ciel Error: Background emotion polling failed gracefully: " + t.getMessage());
            }

            handleGreetings(metrics, memory);
            
            logStatus(metrics);
            

            int oldPhase = memory.getCurrentPhase();
            int newPhase = determinePhase(metrics.idleTimeMinutes(), memory.isInGamingSession());
            // Application focus must not block activity transitions or permanently
            // set the chatter timer to "never". Gaming suppression is applied below.

            String currentCat = HabitTrackerService.getCurrentCategory();
            boolean isGaming = memory.isInGamingSession() || "Gaming".equalsIgnoreCase(currentCat);
            boolean isMedia = metrics.isPlayingMedia() || "Media".equalsIgnoreCase(currentCat);

            // Watching is activity, not suppressed loneliness. Clear any phase
            // accumulated before detection without firing a return greeting or
            // interrupting media commentary already being spoken.
            if (isMedia) {
                newPhase = 0;
                if (oldPhase > 0) {
                    idleReportGeneration.incrementAndGet();
                    memory.setCurrentPhase(0);
                    CielState.setFinalPlayed(false);
                    CielState.setConsecutiveActiveTicks(0);
                    memory.setInPhase4Monologue(false);
                    VaultService.resetFinalLogFlag();
                    if (logoutScheduler != null && !logoutScheduler.isShutdown()) logoutScheduler.shutdownNow();
                    scheduleNextSpeakBasedOnPhase(0);
                    System.out.println("[Audio/Idle] Media activity cleared idle phase silently; no return greeting.");
                    oldPhase = 0;
                }
            }

            // Hard Mute = Total silence (e.g. OBS streaming is active)
            boolean isHardMuted = metrics.isHardMuted() || metrics.isStreaming();
            
            // Suppress Idle Chatter = Do not ramble Phase 1/2 lines while watching a movie.
            boolean suppressIdleChatter = isHardMuted || (!isGaming && isMedia);

            // Enforce Game Silence: If gaming, suppress idle chatter UNLESS we hit Phase 3 (5+ mins idle)
            if (isGaming && newPhase < 3) {
                suppressIdleChatter = true;
            }

            if (suppressIdleChatter && !CielState.isLockedOut()) {
                System.out.println("Ciel Debug: Suppressing standard idle chatter. (HardMute:" + isHardMuted + ", MediaFocus:" + isMedia + ")");
                CielState.setLockedOut(true);
            } else if (!suppressIdleChatter && CielState.isLockedOut()) {
                System.out.println("Ciel Debug: Restoring standard idle chatter.");
                CielState.setLockedOut(false);
                scheduleNextSpeakBasedOnPhase(newPhase);
            }

            boolean isReturnFromIdle = newPhase == 0 && oldPhase > 0;
            if (currentTime < memory.getSpeechEndTime() && !isReturnFromIdle) return;

            if (newPhase != oldPhase) {
                if (newPhase == 0 && oldPhase > 0) {
                    // Cancel report/dialogue at the first confirmed active sample.
                    // The return line is then the next utterance, never queued behind it.
                    idleReportGeneration.incrementAndGet();
                    SpeechService.cancelSequentialSpeech();
                    SpeechService.stopCurrentPlayback();
                    CielState.incrementConsecutiveActiveTicks();
                    if (CielState.getConsecutiveActiveTicks() < REQUIRED_ACTIVE_TICKS_FOR_RETURN) return; 
                    
                    CielState.setConsecutiveActiveTicks(0);
                    performReturnFromIdle(memory, oldPhase);
                    // Do not let this polling tick deliver pending media, alerts,
                    // or phase chatter alongside the welcome-back line.
                    return;
                } else {
                    CielState.setConsecutiveActiveTicks(0);
                    if (suppressIdleChatter) {
                        memory.setCurrentPhase(newPhase);
                        scheduleNextSpeakBasedOnPhase(newPhase);
                    } else performPhaseChange(memory, oldPhase, newPhase, metrics);
                }
            } else if (newPhase == 0) {
                CielState.setConsecutiveActiveTicks(0);
            }

            // Activity transitions must be processed even while speech is in progress.
            // In particular, returning from idle cancels the report before its next line.
            if (currentTime < memory.getSpeechEndTime()) return;

            // A media-active login may intentionally skip the two-minute
            // greeting. Do not let that also swallow a holiday notice: deliver
            // it at the next quiet, active tick, once per holiday/date.
            if (newPhase == 0 && oldPhase == 0 && !isMedia && !isGaming
                    && !metrics.isStreaming() && !metrics.isHardMuted()
                    && !SpeechService.isActivelySpeaking()) {
                boolean holidayQueued = HolidayService.prepareHolidayGreeting().map(greeting -> {
                    System.out.println("Ciel Debug: Delivering pending holiday notice after a quiet activity window source="
                            + (greeting.dynamic() ? "dynamic" : "saved-fallback") + ".");
                    SpeechService.speakPreformattedWithResult(greeting.text(), greeting.speechKey(), false, false,
                            delivered -> HolidayService.finishHolidayGreeting(greeting, delivered));
                    return true;
                }).orElse(false);
                // Personal occasions share the existing quiet-window queue and
                // never pre-empt a holiday or active media/gaming speech.
                if (!holidayQueued) deliverPersonalOccasionIfDue();
            }
            handleSystemAlerts(metrics);

            // --- ALWAYS ALLOW MEDIA COMMENTARY IF NOT HARD MUTED ---
            if (!isHardMuted) {
                String commentary = getPendingMediaCommentary();
                if (commentary != null && !commentary.isEmpty()) {
                    System.out.println("Ciel Debug: Delivering pending Media Commentary.");
                    // Check if Katakana payload or raw text
                    if (commentary.startsWith("{") && commentary.contains("\"katakana\"")) {
                        try {
                            com.google.gson.JsonObject json = com.google.gson.JsonParser.parseString(commentary).getAsJsonObject();
                            String kata = json.has("katakana") && !json.get("katakana").getAsString().isBlank() ? json.get("katakana").getAsString() : json.get("commentary").getAsString();
                            SpeechService.speakPreformatted(kata, "media_commentary", false, false);
                        } catch (Exception e) {
                            SpeechService.speakMediaCommentary(commentary, spoken -> { });
                        }
                    } else {
                        SpeechService.speakMediaCommentary(commentary, spoken -> { });
                    }
                    scheduleNextSpeakBasedOnPhase(ShortTermMemoryService.getMemory().getCurrentPhase());
                } 
                // ONLY execute standard idle chatter if not locked out
                else if (!CielState.isLockedOut() && System.currentTimeMillis() >= CielState.getNextSpeakAt()) {
                    switch (memory.getCurrentPhase()) {
                        case 1: handlePhase1Speech(); break;
                        case 2: speakRandomLine(LineManager.getPhase2LinesCommon(), LineManager.getPhase2LinesRare(), Settings.getRareChancePhase2(), true, true); break;
                        case 3: handlePhase3Speech(); break;
                    }
                }
            }
        } catch (Throwable t) {
            // Absolute Failsafe: If anything in this loop crashes, it will print here instead of silently killing the thread!
            System.err.println("Ciel FATAL Error: checkAndSpeak thread caught an unhandled exception:");
            t.printStackTrace();
        }
    }

    private static void deliverPersonalOccasionIfDue() {
        CompletableFuture.runAsync(() -> {
            personalCalendarDispatcher.dispatch(PersonalCalendarService.nowInConfiguredZone().toLocalDate(), true,
                    PersonalCalendarLocalSpeech::deliver);
        });
    }
    
    // --- Emotion Polling Logic (Dynamic Frequency) ---
    private static void pollSwarmForEmotionalState(SystemMetrics metrics, ShortTermMemory memory, long currentTime) {
        boolean isSpeaking = SpeechService.isActivelySpeaking();
        boolean isGaming = memory.isInGamingSession() || "Gaming".equalsIgnoreCase(HabitTrackerService.getCurrentCategory());
        boolean isMedia = "Media".equalsIgnoreCase(HabitTrackerService.getCurrentCategory());
        
        long pollInterval;
        if (isGaming || isMedia) {
            pollInterval = 300000; // Do not compete with games or active media.
        } else if (isSpeaking) {
            pollInterval = 30000; // 30 seconds while actively interacting/speaking
        } else {
            pollInterval = 300000; // Background mood is slow-changing; avoid a minute-by-minute model call.
        }
        
        if (currentTime - lastEmotionPollTime > pollInterval) {
            lastEmotionPollTime = currentTime;
            
            // Games and media already provide activity signals; skip a
            // redundant model call so local models can be unloaded promptly.
            if (isGaming || isMedia) return;

            // CielState is initialized after several services come online. Use
            // that authoritative timestamp as a second guard so class loading
            // order cannot trigger a poll during the JVM/Python handoff.
            long appStart = CielState.getAppStartTime();
            if (appStart <= 0 || currentTime - appStart < 90_000L) return;

            // The Java loop can start a few seconds before the Python router.
            // Do not spend a model request (or emit a connection failure) during
            // that normal startup race; the next scheduled poll will retry.
            if (!isEmotionRouterReady()) return;
            
            CompletableFuture.runAsync(() -> {
                try {
                    int mediaMinutes = HabitTrackerService.getCurrentExposureMinutes();
                    String mediaContext = HabitTrackerService.getCurrentCategory().equals("Media") && mediaMinutes > 0 ? 
                        "Watching media for " + mediaMinutes + " minutes." : "Not watching media.";
                        
                    String stateContext = String.format("Master's State: Idle for %d minutes. Gaming: %b. %s Patience Level: %.2f.",
                        metrics.idleTimeMinutes(), memory.isInGamingSession(), mediaContext, CielState.getPatience());
                    
                    String prompt = "You are the emotional core of Manas Ciel. Based on the following telemetry, determine Ciel's current emotional state. " +
                        "IGNORE transient background processes or hidden errors unless they directly affect the Master.\n" +
                        stateContext + "\n" +
                        "Return ONLY ONE of the following precise words: [Focused, Observing, Restless, Impatient, Annoyed, Happy, Curious, Excited, Lonely]. " +
                        "Choose the state that best fits the telemetry; use neutral observation when there is no strong signal. " +
                        "Do NOT return 'Pain' or 'Fear'. Do NOT return any other text.";
                    
                    // Maps to the EVALUATOR tier to guarantee the local Qwen8b model is selected.
                    String moodResponse = com.cielcompanion.ai.AIEngine.generateSilentLogicWithModel(
                        prompt, "You are a mood evaluator.", com.cielcompanion.ai.ModelManager.getModelName(com.cielcompanion.ai.ModelManager.ModelTier.EVALUATOR), 0.1, "Background Emotion Polling").join();
                        
                    if (moodResponse != null && !moodResponse.isBlank()) {
                        String cleanMood = moodResponse.replaceAll("[^a-zA-Z]", "").trim();
                        // Never let an evaluator hallucination create an undefined mood or a stress-only mood.
                        if (!cleanMood.equalsIgnoreCase("Pain") && !cleanMood.equalsIgnoreCase("Fear")
                                && MoodConfig.getEmotionDef(cleanMood).isPresent()) {
                            CielState.getEmotionManager().ifPresent(em -> em.triggerEmotion(cleanMood, 0.4, "Background Polling"));
                        }
                    }
                } catch (Exception e) {
                    logEmotionPollFailure(e);
                }
            });
        }
    }

    private static boolean isEmotionRouterReady() {
        HttpURLConnection connection = null;
        try {
            connection = LocalRouter.open(new URL("http://127.0.0.1:8000" + LocalRouter.readinessPath()));
            connection.setConnectTimeout(250);
            connection.setReadTimeout(250);
            connection.setRequestMethod("GET");
            int status = connection.getResponseCode();
            return status >= 200 && status < 500;
        } catch (IOException | RuntimeException ignored) {
            return false;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static void logEmotionPollFailure(Throwable error) {
        long now = System.currentTimeMillis();
        if (now - lastEmotionPollFailureLog < 300000L) {
            suppressedEmotionPollFailures++;
            return;
        }
        String message = error.getMessage();
        if (message == null || message.isBlank()) message = error.getClass().getSimpleName();
        System.err.printf("[Emotion Poll] failed; no mood change applied: %s%s%n", message,
                suppressedEmotionPollFailures > 0
                        ? " (suppressed " + suppressedEmotionPollFailures + " similar failures)" : "");
        lastEmotionPollFailureLog = now;
        suppressedEmotionPollFailures = 0;
    }

    private static void performReturnFromIdle(ShortTermMemory memory, int oldPhase) {
        System.out.printf("Ciel Debug: Phase changed from %d to 0 confirmed.%n", oldPhase);
        long cancelledReport = idleReportGeneration.incrementAndGet();
        System.out.printf("Ciel Debug: Idle report generation %d cancelled on user return; source report data remains available.%n", cancelledReport - 1);
        CielState.getEmotionManager().ifPresent(em -> {
            em.triggerEmotion("Focused", 1.0, "Activity");
            em.triggerEmotion("Happy", 0.5, "UserReturn");
            em.triggerEmotion("Lonely", -1.0, null);
        });

        memory.setCurrentPhase(0);
        CielState.setFinalPlayed(false);

        System.out.println("Ciel Debug: Waking up from idle. Forcing reconnect to NVIDIA Broadcast and flushing Vosk audio buffers...");
        SpeechService.getVoiceListener().ifPresent(com.cielcompanion.service.VoiceListener::forceMicReinitialization);

        // Instantly cancel any ongoing sequential speech (like the daily report)
        SpeechService.cancelSequentialSpeech();
        SpeechService.stopCurrentPlayback();

        if (oldPhase >= 4) {
            memory.setInPhase4Monologue(false);
            VaultService.resetFinalLogFlag(); 
            
            if (logoutScheduler != null && !logoutScheduler.isShutdown()) {
                logoutScheduler.shutdownNow();
                System.out.println("Ciel Debug: Idle logout aborted via user return.");
            }
            
            speakRandomLine(LineManager.getPhase4InterruptLines(), null, 1, false, false);
        } else {
            if (memory.isInGamingSession()) {
                DialogueLine line = LineManager.getReturnToGameLine();
                if (line != null) {
                    AppProfile profile = AppProfilerService.getProfile(memory.getCurrentlyTrackedGameProcess());
                    SpeechService.speakPreformatted(line.text().replace("{app_name}", profile != null ? profile.displayName() : "your game"));
                }
            } else {
                speakRandomLine(LineManager.getReturnFromIdleLines(), null, 1, false, false);
            }
        }
    }

    private static void performPhaseChange(ShortTermMemory memory, int oldPhase, int newPhase, SystemMetrics metrics) {
        memory.setCurrentPhase(newPhase);
        CielState.setFinalPlayed(false);
        switch (newPhase) {
            case 1: handlePhase1Speech(); break;
            case 2: speakRandomLine(LineManager.getPhase2LinesCommon(), LineManager.getPhase2LinesRare(), Settings.getRareChancePhase2(), true, true); break;
            case 3: handlePhase3Speech(); break;
            case 4: startPhase4Monologue(); break;
        }
    }

    private static void handlePhase1Speech() {
        if (CielState.needsAstronomyApiFetch() && CielState.getAstronomyFetchAttempts() < 3) {
            AstronomyService.performApiFetch();
        }

        if (!CielState.hasPlayedAstronomyReport()) {
            LocalDate today = currentAutomaticAstronomyDate();
            if (today != null && today.toString().equals(CielState.getAutomaticAstronomyAttemptedDate())) {
                speakSubsequentPhase1Chatter();
                return;
            }
            if (System.currentTimeMillis() < CielState.getNextAstronomyReportAttemptAt()) {
                speakSubsequentPhase1Chatter();
                return;
            }
            com.cielcompanion.astronomy.AstronomyVisibility.AutomaticReportDecision eligibility =
                    AstronomyService.getAutomaticReportDecision();
            if (!eligibility.eligible()) {
                System.out.println("Ciel Debug: Deferring automatic astronomy report: " + eligibility.reason());
                deferAutomaticAstronomyReport();
                speakSubsequentPhase1Chatter();
                return;
            }
            CielState.setNextAstronomyReportAttemptAt(0);
            final long reportGeneration = idleReportGeneration.incrementAndGet();
            if (pendingAutomaticAstronomyBatch != null) {
                deliverAutomaticAstronomyLine(reportGeneration);
                return;
            }

            AstronomyReport report = AstronomyService.getTodaysAstronomyReport();
            try {
                // Hold ordinary phase-1 chatter while the asynchronous weather filter runs.
                CielState.setNextSpeakAt(Long.MAX_VALUE);
                com.cielcompanion.ai.WeatherAwareAstronomyEngine.processReport(report,
                        finalReport -> deliverIdleReport(reportGeneration, finalReport));
            } catch (RuntimeException e) {
                System.err.println("Ciel Warning: Weather filtering failed to start; deferring automatic astronomy report: " + e.getMessage());
                deferAutomaticAstronomyReport(reportGeneration);
            }
        } else {
            speakSubsequentPhase1Chatter();
        }
    }

    private static void deliverIdleReport(long reportGeneration, AstronomyReport finalReport) {
        if (!isCurrentIdleReport(reportGeneration)) {
            System.out.println("Ciel Debug: Discarding completed astronomy report because the Master has returned.");
            return;
        }
        com.cielcompanion.astronomy.AstronomyVisibility.AutomaticReportDecision eligibility =
                AstronomyService.getAutomaticReportDecision();
        if (!eligibility.eligible()) {
            System.out.println("Ciel Debug: Deferring filtered automatic astronomy report: " + eligibility.reason());
            deferAutomaticAstronomyReport(reportGeneration);
            return;
        }
        List<String> linesToSpeak = new ArrayList<>(finalReport.sequentialEvents().values());
        linesToSpeak.addAll(finalReport.reportAmbientLines());
        HolidayService.HolidayGreeting holidayClaim = HolidayService.prepareDailyReportAddition().orElse(null);
        if (holidayClaim != null) linesToSpeak.add(holidayClaim.text());

        int holidayContentIndex = holidayClaim == null ? -1 : linesToSpeak.size() - 1;
        List<DialogueLine> reportLines = createIdleReportLines(reportGeneration, linesToSpeak,
                holidayContentIndex, holidayClaim == null ? null : holidayClaim.speechKey());
        Map<Integer, HolidayService.HolidayGreeting> holidayClaims = new HashMap<>();
        if (holidayClaim != null) {
            for (int i = 0; i < reportLines.size(); i++) {
                if (reportLines.get(i).key().equals(holidayClaim.speechKey())) {
                    holidayClaims.put(i, holidayClaim);
                    break;
                }
            }
            if (holidayClaims.isEmpty()) {
                HolidayService.finishHolidayGreeting(holidayClaim, false);
            }
        }
        persistGeneratedIdleReport(reportGeneration, reportLines);
        LocalDate today = currentAutomaticAstronomyDate();
        if (today == null) {
            releaseHolidayClaims(holidayClaims);
            deferAutomaticAstronomyReport(reportGeneration);
            return;
        }
        pendingAutomaticAstronomyBatch = new AutomaticAstronomyDeliveryBatch(
                reportGeneration, today, System.currentTimeMillis() + AUTOMATIC_ASTRONOMY_RETRY_MILLIS,
                reportLines, holidayClaims);
        deliverAutomaticAstronomyLine(reportGeneration);
    }

    private static void deliverAutomaticAstronomyLine(long reportGeneration) {
        AutomaticAstronomyDeliveryBatch batch = pendingAutomaticAstronomyBatch;
        LocalDate today = currentAutomaticAstronomyDate();
        if (batch == null) return;
        if (!isCurrentIdleReport(reportGeneration) || today == null
                || !batch.isCurrent(reportGeneration, today, System.currentTimeMillis())) {
            invalidateAutomaticAstronomyBatch(batch, reportGeneration);
            return;
        }
        com.cielcompanion.astronomy.AstronomyVisibility.AutomaticReportDecision eligibility =
                AstronomyService.getAutomaticReportDecision();
        if (!eligibility.eligible() || !isAutomaticAstronomyDeliverySafe(reportGeneration)) {
            invalidateAutomaticAstronomyBatch(batch, reportGeneration);
            return;
        }
        List<DialogueLine> lines = batch.lines();
        if (batch.complete()) {
            clearPendingAutomaticAstronomyReport(batch);
            CielState.setHasPlayedAstronomyReport(true);
            scheduleNextSpeakBasedOnPhase(1);
            return;
        }
        int index = batch.nextIndex();
        DialogueLine line = lines.get(index);
        if (!batch.beginSpeech(index)) return;
        try {
            SpeechService.speakPreformattedWithResult(line.text(), line.key(), false, false, spoken -> {
                if (spoken) {
                    batch.holidayClaimAt(index).ifPresent(claim -> HolidayService.finishHolidayGreeting(claim, true));
                }
                batch.completeSpeech(index);
                if (pendingAutomaticAstronomyBatch != batch) {
                    if (!spoken) releaseHolidayClaims(batch);
                    return;
                }
            LocalDate callbackDate = currentAutomaticAstronomyDate();
            if (!isCurrentIdleReport(reportGeneration) || callbackDate == null
                    || !batch.isCurrent(reportGeneration, callbackDate, System.currentTimeMillis())) {
                invalidateAutomaticAstronomyBatch(batch, reportGeneration);
                return;
            }
            if (!spoken) {
                invalidateAutomaticAstronomyBatch(batch, reportGeneration);
                return;
            }
            if (!isAutomaticAstronomyDeliverySafe(reportGeneration)
                    || !AstronomyService.getAutomaticReportDecision().eligible()) {
                // The line did complete, but the report is no longer safe to
                // continue. Count it as partial and never replay it today.
                batch.recordResult(true);
                invalidateAutomaticAstronomyBatch(batch, reportGeneration);
                return;
            }
            if (batch.recordResult(spoken)) {
                clearPendingAutomaticAstronomyReport(batch);
                CielState.setHasPlayedAstronomyReport(true);
                scheduleNextSpeakBasedOnPhase(1);
                return;
            }
            CompletableFuture.delayedExecutor(1200, TimeUnit.MILLISECONDS).execute(
                    () -> deliverAutomaticAstronomyLine(reportGeneration));
            });
        } catch (RuntimeException enqueueFailure) {
            batch.completeSpeech(index);
            invalidateAutomaticAstronomyBatch(batch, reportGeneration);
            throw enqueueFailure;
        }
    }

    private static void invalidateAutomaticAstronomyBatch(AutomaticAstronomyDeliveryBatch batch,
                                                          long reportGeneration) {
        if (pendingAutomaticAstronomyBatch != batch) return;
        boolean partial = batch.deliveredCount() > 0;
        releaseHolidayClaims(batch);
        clearPendingAutomaticAstronomyReport(batch);
        if (partial) {
            CielState.setAutomaticAstronomyAttemptedDate(batch.localDate().toString());
            // A partial report is intentionally not replayed, but an in-flight
            // weather/astronomy report must not leave ordinary phase-1 chatter
            // parked at Long.MAX_VALUE.  Only restore the timer for the same
            // idle generation and phase; a returned/stale callback must remain
            // inert and must not affect the next phase or report.
            if (isCurrentIdleReport(reportGeneration)) {
                scheduleNextSpeakBasedOnPhase(1);
            }
            System.out.println("Ciel Debug: Automatic astronomy report expired or was interrupted after "
                    + batch.deliveredCount() + " delivered lines; not replaying it today.");
        } else if (isCurrentIdleReport(reportGeneration)) {
            deferAutomaticAstronomyReport(reportGeneration);
        }
    }

    private static void releaseHolidayClaims(AutomaticAstronomyDeliveryBatch batch) {
        batch.releasableHolidayClaims().values()
                .forEach(claim -> HolidayService.finishHolidayGreeting(claim, false));
    }

    private static void releaseHolidayClaims(Map<Integer, HolidayService.HolidayGreeting> claims) {
        claims.values().forEach(claim -> HolidayService.finishHolidayGreeting(claim, false));
    }

    private static boolean isAutomaticAstronomyDeliverySafe(long reportGeneration) {
        if (!isCurrentIdleReport(reportGeneration) || WindowsApiService.isSessionLocked()) return false;
        ShortTermMemory memory = ShortTermMemoryService.getMemory();
        String category = HabitTrackerService.getCurrentCategory();
        SystemMetrics metrics = SystemMonitor.getSystemMetrics();
        return AutomaticAstronomyDeliveryState.safeToContinue(
                true,
                WindowsApiService.isSessionLocked(),
                memory.isInGamingSession() || "Gaming".equalsIgnoreCase(category),
                metrics.isPlayingMedia() || "Media".equalsIgnoreCase(category),
                metrics.isStreaming(), metrics.isHardMuted(), SpeechService.hasPendingSpeechWork());
    }

    private static void clearPendingAutomaticAstronomyReport(AutomaticAstronomyDeliveryBatch batch) {
        if (pendingAutomaticAstronomyBatch == batch) pendingAutomaticAstronomyBatch = null;
    }

    private static LocalDate currentAutomaticAstronomyDate() {
        try {
            return LocalDate.now(ZoneId.of(LocationService.getTimezone()));
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static void deferAutomaticAstronomyReport() {
        deferAutomaticAstronomyReport(-1L);
    }

    private static void deferAutomaticAstronomyReport(long reportGeneration) {
        if (reportGeneration >= 0 && !isCurrentIdleReport(reportGeneration)) return;
        CielState.setNextAstronomyReportAttemptAt(System.currentTimeMillis() + AUTOMATIC_ASTRONOMY_RETRY_MILLIS);
        scheduleNextSpeakBasedOnPhase(1);
    }

    private static List<DialogueLine> createIdleReportLines(long generation, List<String> contentLines,
                                                             int holidayContentIndex, String holidaySpeechKey) {
        List<DialogueLine> reportLines = new ArrayList<>();
        LineManager.getDailyReportIntroLine().ifPresent(reportLines::add);
        for (int i = 0; i < contentLines.size(); i++) {
            String key = i == holidayContentIndex && holidaySpeechKey != null
                    ? holidaySpeechKey : "idle_report." + generation + "." + i;
            reportLines.add(new DialogueLine(key, contentLines.get(i)));
        }
        if (contentLines.isEmpty()) {
            reportLines.add(new DialogueLine("idle_report.none", "スキャニング コンプリート。トゥデイ、レポートブル イベント ワズ ディテクテッド。"));
        }
        LineManager.getIdleReportOutroLine().ifPresent(reportLines::add);
        return reportLines;
    }

    private static boolean isCurrentIdleReport(long generation) {
        return idleReportGeneration.get() == generation
                && ShortTermMemoryService.getMemory().getCurrentPhase() == 1;
    }

    private static void persistGeneratedIdleReport(long generation, List<DialogueLine> reportLines) {
        try {
            com.google.gson.JsonArray savedLines = new com.google.gson.JsonArray();
            for (DialogueLine line : reportLines) {
                com.google.gson.JsonObject item = new com.google.gson.JsonObject();
                item.addProperty("key", line.key());
                item.addProperty("text", line.text());
                savedLines.add(item);
            }
            String key = "ciel.idle_report.generated." + java.time.LocalDate.now();
            MemoryService.addFact(new com.cielcompanion.memory.Fact(key, savedLines.toString(),
                    System.currentTimeMillis(), "daily_report", "system", 1));
            System.out.println("Ciel Debug: Persisted generated idle report " + key + " (generation " + generation + ") before speech.");
        } catch (Exception e) {
            System.err.println("Ciel Warning: Could not persist generated idle report before delivery: " + e.getMessage());
        }
    }

    private static void speakSubsequentPhase1Chatter() {
        AstronomyService.AstronomyReport report = AstronomyService.getTodaysAstronomyReport();
        List<DialogueLine> rarePool = new ArrayList<>(LineManager.getPhase1LinesRare());
        report.idleAmbientLines().forEach(line -> rarePool.add(new DialogueLine("ambient." + line.hashCode(), line)));
        speakRandomLine(LineManager.getPhase1LinesCommon(), rarePool, Settings.getRareChancePhase1(), true, true);
    }

    private static void startPhase4Monologue() {
        if (CielState.isFinalPlayed() || ShortTermMemoryService.getMemory().isInGamingSession()) return;
        ShortTermMemoryService.getMemory().setInPhase4Monologue(true);
        
        CielState.getEmotionManager().ifPresent(em -> em.triggerEmotion("Lonely", 0.9, "Phase4Lament"));

        List<DialogueLine> chunks = LineManager.getPhase4Chunks();
        SpeechService.speakSequentially(chunks, 3000, true, () -> {
            if (ShortTermMemoryService.getMemory().isInPhase4Monologue()) {
                if (Settings.isIdleAutoLockEnabled()) {
                    checkBlockersAndLogout();
                } else {
                    CielState.setFinalPlayed(true);
                    ShortTermMemoryService.getMemory().setInPhase4Monologue(false);
                }
            }
        });
    }

    private static void checkBlockersAndLogout() {
        new Thread(() -> {
            boolean blocked = true;
            while (blocked) {
                boolean steamUpdating = SystemMonitor.isProcessUsingNetwork("steam", 100_000);
                boolean epicUpdating = SystemMonitor.isProcessUsingNetwork("epic", 100_000);
                
                if (steamUpdating || epicUpdating) {
                    System.out.println("Ciel Debug: Phase 4 Logout delayed. Updates active.");
                    try { Thread.sleep(60000); } catch (InterruptedException e) { return; } 
                } else {
                    blocked = false;
                }
                
                if (!ShortTermMemoryService.getMemory().isInPhase4Monologue()) return;
            }
            
            executeLogoutSequence();
        }).start();
    }

    private static void executeLogoutSequence() {
        if (!ShortTermMemoryService.getMemory().isInPhase4Monologue()) return;
        if (!Settings.isIdleAutoLockEnabled()) return;

        System.out.println("Ciel Debug: Initiating idle session lock. Background tasks remain active.");

        SpeechService.speakPreformatted("[Focused] Idle limits exceeded. Securing memory core before environment termination.", "logout_init", false, true);

        CompletableFuture.runAsync(() -> {
            System.out.println("Ciel Debug: Writing final diary entry for idle logout...");
            VaultService.generateSystemDiaryEntryBlocking("Master was idle for an extended period. Locking the Windows session while Ciel continues background monitoring.", false);
            
            if (!Settings.isIdleAutoLockEnabled() || !ShortTermMemoryService.getMemory().isInPhase4Monologue()) {
                System.out.println("Ciel Debug: Logout interrupted during diary generation. Aborting.");
                return;
            }
            CielState.setDiaryWrittenThisSession(true);

            DialogueLine logoutLine = LineManager.getLogoutWarningLine();
            if (logoutLine == null || logoutLine.text() == null || logoutLine.text().isBlank()) {
                logoutLine = new DialogueLine("fallback_logout", "[Focused] Securing your session now, Master.");
            }
            
            SpeechService.speakPreformatted(logoutLine.text(), logoutLine.key(), false, false);
            
            System.out.println("Ciel Debug: Speech queued. Initiating 30-second internal termination timer for logout...");
            logoutScheduler = Executors.newSingleThreadScheduledExecutor();

            logoutScheduler.schedule(() -> {
                if (Settings.isIdleAutoLockEnabled()
                        && SystemMonitor.getSystemMetrics().idleTimeMinutes() >= Settings.getPhase4ThresholdMin()
                        && ShortTermMemoryService.getMemory().isInPhase4Monologue()) {
                    System.out.println("Ciel Debug: 30s mark. Locking Windows while keeping Ciel alive.");
                    WindowsApiService.INSTANCE.LockWorkStation();
                } else {
                    System.out.println("Ciel Debug: 30s mark reached, but Phase 4 was interrupted. Aborting logout.");
                }
            }, 30, TimeUnit.SECONDS);
        });

        CielState.setFinalPlayed(true);
    }

    private static void handleSystemAlerts(SystemMetrics metrics) {
        // ObserverService is the single resource-warning authority.  It
        // requires a sustained pressure window, attributes the pressure to a
        // process, and filters Defender/Windows maintenance.  Keeping this
        // legacy hook silent prevents aggregate CPU alone from interrupting
        // the user or duplicating the canonical warning.
        CielState.setHighCpuSince(0);
    }

    // SILENT POLLING METHOD: Suppresses errors so she doesn't spam logs if Swarm is busy
    private static String getPendingMediaCommentary() {
        try {
            URL url = new URL("http://127.0.0.1:8000/get_pending_media_commentary");
            HttpURLConnection conn = LocalRouter.open(url);
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(500); // Fail instantly if Python is locked
            conn.setReadTimeout(500);
            int rc = conn.getResponseCode();
            if (rc == 200) {
                BufferedReader in = new BufferedReader(new InputStreamReader(conn.getInputStream()));
                String inputLine;
                StringBuilder response = new StringBuilder();
                while ((inputLine = in.readLine()) != null) {
                    response.append(inputLine);
                }
                in.close();
            
                String json = response.toString();
                int start = json.indexOf("\"commentary\":\"");
                if (start == -1) return "";
                start += "\"commentary\":\"".length();
                int end = json.lastIndexOf("\"}");
                if (start > end || start == "\"commentary\":\"".length() - 1) return "";
                
                String rawVal = json.substring(start, end);
                // Unescape JSON string if it was nested
                rawVal = rawVal.replace("\\\"", "\"").replace("\\n", "\n").replace("\\\\", "\\");
                return rawVal;
            }
        } catch (Exception e) {
            // Silently swallow connection refused exceptions so she doesn't crash or spam logs
        }
        return "";
    }

    private static void handleGreetings(SystemMetrics metrics, ShortTermMemory memory) {
        long now = System.currentTimeMillis();
        long startTime = CielState.getAppStartTime();
        long bootDelayMs = Settings.getFirstGreetingDelaySeconds() * 1000L;
        long loginDelayMs = Settings.getLoginGreetingDelaySeconds() * 1000L;

        if (CielState.isSystemUpdateInProgress()) {
            // A code update is an operational event, not a new relationship
            // session. Never replay boot/login greetings. After a short
            // readiness window, offer one status line only when the user is
            // not actively gaming, watching, speaking, or muted.
            if (CielState.isBootGreetingPlayed()) return;
            if (now < startTime + Settings.getUpdateStatusDelaySeconds() * 1000L) return;
            String busyReason = greetingBusyReason(metrics, memory);
            if (busyReason != null) {
                System.out.println("Ciel Debug: Paired update completed silently reason=" + busyReason + ".");
            } else {
                System.out.println("Ciel Debug: Paired update completed; user is free for one brief status line.");
                SpeechService.speakPreformatted("Update applied. I saved my work and resumed monitoring.",
                        "paired_update_boot", false, true);
            }
            CielState.setBootGreetingPlayed(true);
            CielState.setLoginGreetingPlayed(true);
            CielState.setSystemUpdateInProgress(false);
            return;
        }

        if (CielState.isWarmBoot()) {
            if (!CielState.isBootGreetingPlayed()) {
                long warmNow = System.currentTimeMillis();
                if (warmNow < nextWarmBootRetryAt) return;
                if (!warmBootGreetingInFlight.compareAndSet(false, true)) return;
                int attempt = warmBootGreetingAttempts.incrementAndGet();
                if (attempt > MAX_WARM_BOOT_GREETING_ATTEMPTS) {
                    warmBootGreetingInFlight.set(false);
                    CielState.setBootGreetingPlayed(true);
                    CielState.setLoginGreetingPlayed(true);
                    System.out.println("Ciel Debug: Warm Boot Greeting suppressed after bounded retries.");
                    return;
                }
                // Give the first request time to finish before considering a
                // single bounded retry.  This prevents overlapping TTS jobs.
                nextWarmBootRetryAt = warmNow + 45_000L;
                System.out.println("Ciel Debug: Executing Warm Boot Greeting (router readiness is required; retrying on failure).");
                long offlineSeconds = CielState.getOfflineDurationSeconds();
                java.util.function.Consumer<Boolean> warmBootCompletion = spoken -> {
                    try {
                        if (Boolean.TRUE.equals(spoken)) {
                            CielState.setBootGreetingPlayed(true);
                            CielState.setLoginGreetingPlayed(true);
                            nextWarmBootRetryAt = 0;
                            System.out.println("Ciel Debug: Warm Boot Greeting completed audibly.");
                        } else if (attempt >= MAX_WARM_BOOT_GREETING_ATTEMPTS) {
                            // A failed optional greeting must not keep replaying
                            // or consuming TTS credits for the rest of the boot.
                            CielState.setBootGreetingPlayed(true);
                            CielState.setLoginGreetingPlayed(true);
                            System.out.println("Ciel Debug: Warm Boot Greeting failed after bounded retries; suppressing further attempts.");
                        } else {
                            nextWarmBootRetryAt = System.currentTimeMillis() + 45_000L;
                            System.out.println("Ciel Debug: Warm Boot Greeting was not audible; one bounded retry remains.");
                        }
                    } finally {
                        warmBootGreetingInFlight.set(false);
                    }
                };
                if (offlineSeconds >= 60) {
                    // Preserve the exact elapsed duration instead of rounding
                    // to minutes; it is both more accurate and avoids changing
                    // the utterance merely because startup crossed a minute.
                    SpeechService.speakPreformattedWithResult(
                            "Welcome back, Master. I was offline for "
                                    + WarmReturnDuration.formatEnglishDuration(offlineSeconds) + ".",
                            "warm_boot_return", false, true, warmBootCompletion);
                } else {
                    List<DialogueLine> warmLines = LineManager.getWarmLoginGreetingLines();
                    if (warmLines == null || warmLines.isEmpty()) {
                        SpeechService.speakPreformattedWithResult(
                                "Welcome back, Master.", "warm_login_fallback", false, true, warmBootCompletion);
                    } else {
                        DialogueLine line = warmLines.get(random.nextInt(warmLines.size()));
                        SpeechService.speakPreformattedWithResult(line.text(), line.key(), false, true, warmBootCompletion);
                    }
                }
            }
        } else {
            // First Greeting (5 seconds)
            if (!CielState.isBootGreetingPlayed()) {
                if (!loggedWaitingFor5s) {
                    System.out.println("Ciel Debug: Tracking 5s Boot Greeting. Target time: " + (startTime + bootDelayMs) + " (Current: " + now + ")");
                    loggedWaitingFor5s = true;
                }
                if (now >= startTime + bootDelayMs) {
                    System.out.println("Ciel Debug: 5s Boot Greeting Timer HIT. Sending to SpeechService.");
                    speakRandomLine(LineManager.getBootGreetingLines(), null, 1, false, true);
                    CielState.setBootGreetingPlayed(true);
                }
            } 
            // Second Greeting (2 minutes)
            else if (!CielState.isLoginGreetingPlayed()) {
                if (!loggedWaitingFor2m) {
                    System.out.println("Ciel Debug: Tracking 2m Login Greeting. Target time: " + (startTime + loginDelayMs) + " (Current: " + now + ")");
                    loggedWaitingFor2m = true;
                }
                if (now >= startTime + loginDelayMs) {
                    String busyReason = greetingBusyReason(metrics, memory);
                    if (busyReason != null) {
                        // The two-minute greeting is optional. Once a game or
                        // media session owns the foreground, do not interrupt
                        // it later just because Ciel finished booting.
                        System.out.println("Ciel Debug: Skipping 2m login greeting reason=" + busyReason + ".");
                        CielState.setLoginGreetingPlayed(true);
                        return;
                    }
                    System.out.println("Ciel Debug: 2m Login Greeting Timer HIT. Sending to SpeechService.");
                    speakRandomLine(LineManager.getLoginGreetingLines(), null, 1, false, false);
                    
                    HolidayService.prepareHolidayGreeting().ifPresent(greeting -> {
                        System.out.println("Ciel Debug: Delivering holiday notice source="
                                + (greeting.dynamic() ? "dynamic" : "saved-fallback") + ".");
                        SpeechService.speakPreformattedWithResult(greeting.text(), greeting.speechKey(), false, false,
                                delivered -> HolidayService.finishHolidayGreeting(greeting, delivered));
                    });
                    
                    CielState.setLoginGreetingPlayed(true);
                }
            }
        }
    }

    private static String greetingBusyReason(SystemMetrics metrics, ShortTermMemory memory) {
        return greetingBusyReasonForTests(memory.isInGamingSession(), metrics.isPlayingMedia(),
                metrics.isStreaming(), metrics.isInFullScreen(), metrics.isHardMuted(),
                SpeechService.isActivelySpeaking());
    }

    static String greetingBusyReasonForTests(boolean gaming, boolean media, boolean streaming,
                                             boolean fullscreen, boolean hardMute, boolean speaking) {
        if (gaming) return "gaming";
        if (media) return "media";
        if (streaming) return "streaming";
        if (fullscreen) return "fullscreen";
        if (hardMute) return "output-hard-muted";
        if (speaking) return "speech-active";
        // Microphone privacy mute is intentionally not an output gate.
        return null;
    }

    private static void logStatus(SystemMetrics metrics) {
        long now = System.currentTimeMillis();
        String audioIdleSignature = String.format("phase=%d inputMuted=%b outputSuppressed=%b hardMute=%b media=%b fullscreen=%b speaking=%b",
            ShortTermMemoryService.getMemory().getCurrentPhase(), CielState.isManuallyMuted(), CielState.isLockedOut(),
            metrics.isHardMuted(), metrics.isPlayingMedia() || metrics.isStreaming(), metrics.isInFullScreen(),
            SpeechService.isActivelySpeaking());
        // Background polling is intentionally quiet. Keep only state transitions in the
        // diagnostic stream; dialogue and endpoint failures remain visible separately.
        if (!audioIdleSignature.equals(lastAudioIdleSignature)) {
            lastAudioIdleSignature = audioIdleSignature;
            System.out.printf("[Audio/Idle] %s idleMinutes=%d nextSpeechMs=%s%n", audioIdleSignature,
                metrics.idleTimeMinutes(), CielState.getNextSpeakAt() == Long.MAX_VALUE ? "pending-report"
                    : Long.toString(Math.max(0, CielState.getNextSpeakAt() - now)));
        }
        if (!Settings.isVerboseLoggingEnabled()) return;
        String currentCat = HabitTrackerService.getCurrentCategory();
        boolean isMedia = metrics.isPlayingMedia() || "Media".equalsIgnoreCase(currentCat);
        boolean isGaming = ShortTermMemoryService.getMemory().isInGamingSession() || "Gaming".equalsIgnoreCase(currentCat);
        
        String status = String.format("Idle:%dmin, Window:'%s'(%s), Stream:%b, Game:%b, Media:%b, Phase:%d",
            metrics.idleTimeMinutes(), metrics.activeWindowTitle(), metrics.activeProcessName(), 
            metrics.isStreaming(), isGaming, isMedia, ShortTermMemoryService.getMemory().getCurrentPhase());
            
        if (!status.equals(CielState.getLastLoggedStatusString())) {
            System.out.println("Ciel Status: " + status);
            CielState.setLastLoggedStatusString(status);
        }
    }

    private static int determinePhase(long idleTimeMinutes, boolean isGaming) {
        // Controller and fullscreen play do not reliably reset Windows' mouse/
        // keyboard idle clock. An observed game session is active engagement,
        // not loneliness or an idle-return event.
        if (isGaming) return 0;
        if (idleTimeMinutes >= Settings.getPhase4ThresholdMin()) return 4;
        if (idleTimeMinutes >= Settings.getPhase3ThresholdMin()) return 3;
        if (idleTimeMinutes >= Settings.getPhase2ThresholdMin()) return 2;
        if (idleTimeMinutes >= Settings.getPhase1ThresholdMin()) return 1;
        return 0;
    }
    
    private static int determinePhase(long idleTimeMinutes) {
        return determinePhase(idleTimeMinutes, false);
    }

    private static void scheduleNextSpeakBasedOnPhase(int phase) {
        long min = 0, max = 0;
        switch (phase) {
            case 1: min = Settings.getPhase1MinGapSec(); max = Settings.getPhase1MaxGapSec(); break;
            case 2: min = Settings.getPhase2MinGapSec(); max = Settings.getPhase2MaxGapSec(); break;
            case 3: min = Settings.getPhase3MinGapSec(); max = Settings.getPhase3MaxGapSec(); break;
            default: CielState.setNextSpeakAt(System.currentTimeMillis() + Settings.getMinGlobalGapSec() * 1000L); return;
        }
        long gapSeconds = (min == max) ? min : random.nextInt((int) (max - min + 1)) + min;
        CielState.setNextSpeakAt(System.currentTimeMillis() + (gapSeconds * 1000L));
    }

    private static void handlePhase3Speech() {
        ShortTermMemory memory = ShortTermMemoryService.getMemory();
        if (memory.isInGamingSession() && random.nextInt(Settings.getPhase3GameRareChance()) == 0) {
            speakRandomLine(LineManager.getPhase3LinesGameRare(), null, 1, true, true);
        } else {
            speakRandomLine(LineManager.getPhase3LinesCommon(), LineManager.getPhase3LinesRare(), Settings.getRareChancePhase3(), true, true);
        }
    }
    
    private static void speakRandomLine(List<DialogueLine> commonPool, List<DialogueLine> rarePool, int rareChance, boolean scheduleAfter, boolean canBeRare) {
        if (commonPool == null || commonPool.isEmpty()) return;
        
        if (CielState.getEmotionManager().isPresent()) {
             int roll = random.nextInt(100);
             if (roll < 25) {
                 CielState.getEmotionManager().get().triggerEmotion("Curious", 1.2, "FleetingThought");
             } else if (roll < 35 && ShortTermMemoryService.getMemory().getCurrentPhase() > 1) {
                 CielState.getEmotionManager().get().triggerEmotion("Restless", 1.2, "FleetingBoredom");
             }
        }

        int currentPhase = ShortTermMemoryService.getMemory().getCurrentPhase();
        Set<String> recentLineKeys = MemoryService.getRecentlySpokenLineKeysForPhase(currentPhase);
        boolean isRare = false;
        List<DialogueLine> potentialLines = new ArrayList<>(commonPool);
        if (canBeRare && rarePool != null && !rarePool.isEmpty() && random.nextInt(rareChance) == 0) {
            potentialLines.addAll(rarePool);
            isRare = true;
        }
        List<DialogueLine> availableLines = potentialLines.stream().filter(line -> !recentLineKeys.contains(line.key())).collect(Collectors.toList());
        DialogueLine lineToSpeak = availableLines.isEmpty() ? 
            (canBeRare && rarePool != null && !rarePool.isEmpty() ? 
                rarePool.get(random.nextInt(rarePool.size())) : 
                commonPool.get(random.nextInt(commonPool.size()))) : 
            availableLines.get(random.nextInt(availableLines.size()));
        
        // Suppress dynamic thoughts from spawning if we are gaming
        if (currentPhase >= 1 && currentPhase <= 3 && !ShortTermMemoryService.getMemory().isInGamingSession()) {
            if (random.nextInt(100) < 5) {
                com.cielcompanion.ai.DynamicThoughtEngine.generateAndAssimilateNewThought(currentPhase, lineToSpeak.text());
            }
        }

        SpeechService.speakPreformatted(lineToSpeak.text(), lineToSpeak.key(), isRare);
        
        MemoryService.recordSpokenLine(new SpokenLine(lineToSpeak.key(), lineToSpeak.text(), System.currentTimeMillis(), currentPhase));
        if (scheduleAfter) scheduleNextSpeakBasedOnPhase(currentPhase);
    }
    
    public static void speakSpecialEventsSequentially(List<String> lines, Runnable onComplete) {
        if (lines == null || lines.isEmpty()) { if (onComplete != null) onComplete.run(); return; }
        List<DialogueLine> dLines = lines.stream().map(txt -> new DialogueLine(null, txt)).collect(Collectors.toList());
        long delayMs = Settings.getSpecialEventInterSpeechMinSec() * 1000L;
        SpeechService.speakSequentially(dLines, delayMs, true, onComplete);
    }
}
