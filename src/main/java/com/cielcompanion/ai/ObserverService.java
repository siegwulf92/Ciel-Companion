package com.cielcompanion.ai;

import com.cielcompanion.CielState;
import com.cielcompanion.service.OperatingMode;
import com.cielcompanion.service.Settings;
import com.cielcompanion.service.SpeechService;
import com.cielcompanion.service.SystemMonitor;
import com.cielcompanion.service.SystemMonitor.SystemMetrics;
import com.cielcompanion.service.ApcUpsService;
import com.cielcompanion.service.FixedLineSpeechCache;
import com.cielcompanion.service.KoboldLocalTtsManager;
import com.cielcompanion.service.ResourcePressurePolicy;
import com.cielcompanion.mood.Emotion;
import com.cielcompanion.dnd.CombatTrackerService;
import com.cielcompanion.memory.stwm.ShortTermMemoryService;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.util.LinkedList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

public class ObserverService {

    private static final int MAX_BUFFER_LINES = 15;
    private static final LinkedList<String> transcriptBuffer = new LinkedList<>();
    private static ScheduledExecutorService observerScheduler;
    
    private static final ResourcePressurePolicy resourcePressurePolicy = new ResourcePressurePolicy();
    private static final String RESOURCE_WARNING_KEY = "alert.resource.pressure";
    private static final String RESOURCE_WARNING_TEXT =
            "システム リソース ガ タカクナッテ イマス。 ヒツヨウ ニ オウジテ オプショナル リソース オ リリース シマス。";
    private static volatile String currentForegroundApp = "";
    private static long appFocusStartTime = System.currentTimeMillis();
    private static volatile boolean hasWarnedForFatigue = false;
    private static volatile CombatTrackerService combatTrackerService;
    private static final AtomicBoolean urgentEvaluationQueued = new AtomicBoolean(false);
    private static volatile String lastObserverSpeech = "";
    private static volatile long lastObserverSpeechAt;

    // Fatigue threshold set to 2 hours
    private static final long FATIGUE_THRESHOLD_MS = 2 * 60 * 60 * 1000L;
    
    // Quick truncator to stop massive JSON prompts from bloating the AI Context
    private static String truncateLog(String text) {
        if (text == null) return "";
        return text.length() > 80 ? text.substring(0, 80) + "..." : text;
    }

    public static void initialize() {
        if (!Settings.isAiObserverEnabled()) {
            System.out.println("Ciel Debug: AI Observer is disabled in settings.");
            return;
        }

        observerScheduler = Executors.newSingleThreadScheduledExecutor();
        observerScheduler.scheduleWithFixedDelay(ObserverService::evaluateBuffer, 45, 45, TimeUnit.SECONDS);
        System.out.println("Ciel Debug: AI Observer Service started (Evaluator Core).");
    }

    public static void setCombatTrackerService(CombatTrackerService tracker) {
        combatTrackerService = tracker;
        System.out.println("Ciel Debug: D&D table observer connected to combat tracker.");
    }

    public static synchronized void appendTranscript(String text) {
        if (!Settings.isAiObserverEnabled()) return;
        
        transcriptBuffer.add(text);
        if (transcriptBuffer.size() > MAX_BUFFER_LINES) {
            transcriptBuffer.removeFirst();
        }
        if (CielState.getCurrentMode() == OperatingMode.DND_ASSISTANT
                && observerScheduler != null && looksLikeTableQuestion(text)
                && urgentEvaluationQueued.compareAndSet(false, true)) {
            observerScheduler.execute(() -> {
                try { evaluateBuffer(); }
                finally { urgentEvaluationQueued.set(false); }
            });
        }
    }

    private static boolean looksLikeTableQuestion(String text) {
        if (text == null) return false;
        String lower = text.toLowerCase(java.util.Locale.ROOT);
        return text.contains("?") || lower.contains("what does") || lower.contains("how does")
                || lower.contains("is it a rule") || lower.contains("ruling") || lower.contains("initiative")
                || lower.contains("whose turn") || lower.contains("bloodied") || lower.contains("hit point")
                || lower.contains("ciel");
    }

    public static void logToPermanentTranscript(String text) {
        if (CielState.getCurrentMode() != OperatingMode.DND_ASSISTANT) return;

        String campaignPathStr = Settings.getDndCampaignPath();
        if (campaignPathStr == null || campaignPathStr.isBlank()) return;

        try {
            Path transcriptsDir = Paths.get(campaignPathStr, "Transcripts");
            Files.createDirectories(transcriptsDir);
            
            String dateStr = LocalDate.now().toString();
            Path file = transcriptsDir.resolve("Session_" + dateStr + ".txt");
            
            String logEntry = text + System.lineSeparator();
            Files.writeString(file, logEntry, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            System.err.println("Ciel Warning: Failed to write to session transcript.");
        }
    }

    public static void setHasWarnedForFatigue(boolean value) {
        hasWarnedForFatigue = value;
    }

    private static synchronized void evaluateBuffer() {
        if (CielState.getCurrentMode() == OperatingMode.DND_ASSISTANT && combatTrackerService != null) {
            combatTrackerService.refreshFromLiveNotes(Settings.getDndCampaignPath());
        }
        SystemMetrics metrics = SystemMonitor.getSystemMetrics();
        
        // --- 1. Proactive System Guardian (RAM/CPU Overload) ---
        long now = System.currentTimeMillis();
        boolean gaming = ShortTermMemoryService.getMemory().isInGamingSession()
                || "Gaming".equalsIgnoreCase(com.cielcompanion.service.HabitTrackerService.getCurrentCategory());
        boolean readyForResourceAction = !SpeechService.hasPendingSpeechWork()
                && AIEngine.getActiveTaskCount() == 0
                && !ApcUpsService.isQuiesced()
                && !metrics.isPlayingMedia();
        // The TTS manager owns the only pressure/release lifecycle. Do not
        // call shutdown here: that would clear its adaptive pressure lease and
        // let the supervisor immediately recreate the renderer.
        KoboldLocalTtsManager.handleRoutinePressure(
                gaming, metrics.cpuLoadPercent(), metrics.memoryUsagePercent(), now);
        ResourcePressurePolicy.Decision pressureDecision = resourcePressurePolicy.observe(
                metrics.cpuLoadPercent(), metrics.memoryUsagePercent(), now, gaming, readyForResourceAction);
        if (pressureDecision.action() != ResourcePressurePolicy.Action.NONE) {
            System.out.printf(java.util.Locale.ROOT,
                    "[System Guardian] pressure_action=%s gaming=%s reason=%s cpu=%.1f%% ram=%.1f%%%n",
                    pressureDecision.action(), gaming, pressureDecision.reason(),
                    metrics.cpuLoadPercent(), metrics.memoryUsagePercent());
        }
        if (pressureDecision.action() == ResourcePressurePolicy.Action.RECLAIM_SILENT) {
            // The manager has already applied the owner- and generation-fenced
            // release above. This branch is intentionally log-only.
            System.out.println("[System Guardian] pressure_reclaim_delegated=tts-manager");
        } else if (pressureDecision.action() == ResourcePressurePolicy.Action.ATTEMPT_CACHED_WARNING) {
            FixedLineSpeechCache.Result result = FixedLineSpeechCache.tryPlayCachedOnly(
                    RESOURCE_WARNING_TEXT, RESOURCE_WARNING_KEY, "ja-JP",
                    ObserverService::resourceWarningPlaybackAllowed);
            if (result == FixedLineSpeechCache.Result.BLOCKED) {
                System.out.println("[System Guardian] resource_warning_skipped reason=state-changed-before-cache-play");
            } else if (result == FixedLineSpeechCache.Result.MISS) {
                System.out.println("[System Guardian] resource_warning_skipped reason=verified-cache-miss");
            } else {
                System.out.printf("[System Guardian] resource_warning_cache_result=%s%n", result);
            }
        }

        // --- 2. Universal Perception (User Fatigue Monitor) ---
        String activeApp = metrics.activeProcessName().toLowerCase();
        if (!activeApp.equals("explorer.exe") && !activeApp.isBlank()) {
            if (!activeApp.equals(currentForegroundApp)) {
                currentForegroundApp = activeApp;
                appFocusStartTime = System.currentTimeMillis();
                hasWarnedForFatigue = false;
            } else {
                long elapsedMs = System.currentTimeMillis() - appFocusStartTime;
                if (elapsedMs > FATIGUE_THRESHOLD_MS && !hasWarnedForFatigue) { 
                    hasWarnedForFatigue = true;
                    String warningData = "SYSTEM ALERT: The Master has been actively focused on the application '" + truncateLog(metrics.activeWindowTitle()) + "' (" + activeApp + ") for over 2 hours straight without changing windows. Proactively suggest they take a brief break, hydrate, or check their posture.\n" +
                        "CRITICAL INSTRUCTION: You MUST respond ONLY with a valid JSON object containing a 'speech' key. The speech string MUST start with a bracketed emotion tag like [Concerned].\n" +
                        "Example: {\"speech\": \"[Concerned] Master, you have been focused for two hours. Please hydrate.\"}";
                        
                    String context = ContextBuilder.buildObserverContext();

                    AIEngine.evaluateBackground(warningData, context).thenAccept(result -> {
                        if (result != null && result.has("speech")) {
                            System.out.println("Ciel Debug: Universal Perception (Fatigue) triggered!");
                            extractAndSpeak(result.get("speech").getAsString());
                        }
                    });
                    return; 
                }
            }
        }

        // --- 3. Standard Observer Logic (Transcript analysis) ---
        if (transcriptBuffer.isEmpty()) return;

        String combinedTranscript = transcriptBuffer.stream().collect(Collectors.joining("\n"));
        transcriptBuffer.clear();

        String context = ContextBuilder.buildObserverContext();

        AIEngine.evaluateBackground(combinedTranscript, context).thenAccept(result -> {
            if (result != null && result.has("interject") && result.get("interject").getAsBoolean()) {
                
                System.out.println("Ciel Debug: Observer detected an interjection reason: " + result.get("reason").getAsString());
                
                if (result.has("speech")) {
                    String speech = result.get("speech").getAsString();
                    extractAndSpeak(speech);
                }
            }
        }).exceptionally(e -> {
            System.err.println("Ciel Warning: Observer evaluation failed.");
            return null;
        });
    }

    /** Rechecks mutable safety state immediately before a cached warning can play. */
    private static boolean resourceWarningPlaybackAllowed() {
        try {
            boolean gamingNow = ShortTermMemoryService.getMemory().isInGamingSession()
                    || "Gaming".equalsIgnoreCase(com.cielcompanion.service.HabitTrackerService.getCurrentCategory());
            return !gamingNow
                    && !SpeechService.hasPendingSpeechWork()
                    && AIEngine.getActiveTaskCount() == 0
                    && !ApcUpsService.isQuiesced()
                    && !SystemMonitor.getSystemMetrics().isPlayingMedia();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private static void extractAndSpeak(String text) {
        String cleanText = text.trim();
        
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("\\[(.*?)\\]").matcher(cleanText);
        
        String emotion = null;
        while (matcher.find()) {
            emotion = matcher.group(1);
        }
        
        cleanText = matcher.replaceAll("").trim();
        cleanText = cleanText.replaceAll("\\*.*?\\*", "").trim();
        
        if (emotion != null && !emotion.isBlank()) {
            final String finalEmotion = emotion;
            com.cielcompanion.CielState.getEmotionManager().ifPresent(em -> 
                em.triggerEmotion(finalEmotion, 0.9, "Observer Interjection")
            );
        }
        
        if (!cleanText.isEmpty()) {
            long now = System.currentTimeMillis();
            if (cleanText.equalsIgnoreCase(lastObserverSpeech)
                    && now - lastObserverSpeechAt < 90_000L) {
                System.out.println("Ciel Debug: Suppressed duplicate observer speech.");
                return;
            }
            lastObserverSpeech = cleanText;
            lastObserverSpeechAt = now;
            SpeechService.speak(cleanText);
        }
    }
}
