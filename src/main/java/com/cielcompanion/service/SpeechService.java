package com.cielcompanion.service;

import com.cielcompanion.ai.AIEngine;
import com.cielcompanion.memory.stwm.ShortTermMemoryService;
import com.cielcompanion.ui.CielGui;
import com.cielcompanion.service.AzureSpeechService;
import com.cielcompanion.service.CielVoiceManager;
import com.cielcompanion.service.VoiceListener;
import com.cielcompanion.service.TranslationService;
import com.cielcompanion.mood.MoodConfig;
import com.cielcompanion.CielState;
import com.cielcompanion.service.LineManager.DialogueLine;
import com.cielcompanion.mood.Emotion;
import com.cielcompanion.util.PhonoKana;

import java.awt.AWTException;
import java.awt.Robot;
import java.awt.event.KeyEvent;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public class SpeechService {

    private record SpeechMood(String source, String style, String pitch, double intensity) {}

    /** Package-private deterministic seam for provider-boundary regression tests. */
    interface ProviderHooks {
        boolean qwenPrimary();
        boolean qwenConfigured();
        boolean qwenSpeak(String text);
        boolean azureAvailable();
        boolean azureSpeak(String text, String key, String style, String pitch, String langCode);
    }

    private static volatile ProviderHooks providerHooksForTests;

    static void setProviderHooksForTests(ProviderHooks hooks) {
        providerHooksForTests = hooks;
    }

    private static final ExecutorService speechExecutor = Executors.newSingleThreadExecutor();
    // A microphone-toggle acknowledgement must not wait behind a stalled
    // provider request or a long sequential dialogue task.
    private static final ExecutorService prioritySpeechExecutor = Executors.newCachedThreadPool();
    private static volatile Future<?> sequentialSpeechTask = null;
    private static volatile Future<?> currentSpeechTask = null;
    private static final AtomicBoolean isActivelySpeaking = new AtomicBoolean(false);
    // Invalidates already queued/in-flight speech when a higher-priority event
    // (especially returning from idle) interrupts the current utterance.
    private static final AtomicLong speechGeneration = new AtomicLong(0);
    private static volatile boolean sequenceCancelled = false;
    private static final AtomicReference<Process> activeProcess = new AtomicReference<>();
    private static VoiceListener voiceListener;
    private static final Random random = new Random();
    private static boolean providersInitialized = false;

    private static final AtomicInteger speechQueueCount = new AtomicInteger(0);
    private static volatile boolean mediaWasPausedForSpeech = false;
    private static volatile boolean mediaPauseDeferredForSpeech = false;
    private static volatile boolean mediaPauseFailedForSpeech = false;
    private static volatile boolean gameWasPausedForSpeech = false;
    private static final Object pauseLock = new Object();
    // Keep the media/GUI handoff tight without leaving the orb visible for a
    // long post-speech grace period. The queue count still protects chained
    // lines from resuming playback between utterances.
    private static final long SPEECH_HANDOFF_SETTLE_MS = 180L;
    /**
     * Final, manager-reviewed phonokana prepared before a timed media comment.
     * The English source remains the identity and log text; only the final TTS
     * payload uses this value.  The bounded map is repopulated from the durable
     * media draft when Ciel restarts.
     */
    private static final Map<String, String> preparedPhonokana = new ConcurrentHashMap<>();

    /**
     * Boot invokes this once for the priority path and once after the heavy
     * services bind their command listener.  Reinitializing providers on the
     * second call can race cache loading and duplicate warm-up work, so keep
     * the listener binding idempotent while initializing providers once.
     */
    public static synchronized void initialize(VoiceListener listener) {
        voiceListener = listener;
        if (!providersInitialized) {
            try {
                AzureSpeechService.initialize();
                BreezeSpeechService.initialize();
                LocalTtsProfile.logReferenceStatus();
                providersInitialized = true;
                // Cached startup/fixed lines remain first-class and do not
                // wait on Qwen.  Warm the optional owned runner in the
                // manager's background executor so an uncached line can use
                // it later without a foreground cold-start stall.
                KoboldLocalTtsManager.warmAsync();
            } catch (RuntimeException failure) {
                // Allow the next boot phase to retry if a provider was still
                // unavailable during startup.
                providersInitialized = false;
                throw failure;
            }
        } else {
            System.out.println("Ciel Debug: Speech providers already initialized; refreshed listener binding.");
            KoboldLocalTtsManager.warmAsync();
        }
        System.out.println("Ciel Debug: SpeechService initialized.");
    }

    public static boolean isInitialized() {
        return providersInitialized;
    }

    public static Optional<VoiceListener> getVoiceListener() {
        return Optional.ofNullable(voiceListener);
    }

    public static boolean isActivelySpeaking() {
        return isActivelySpeaking.get();
    }

    /** True while speech is active or already admitted ahead of the renderer. */
    public static boolean hasPendingSpeechWork() {
        return isActivelySpeaking.get() || speechQueueCount.get() > 0;
    }

    private static final ThreadLocal<java.util.function.BooleanSupplier> gameLaunchWindow = new ThreadLocal<>();

    static boolean gameLaunchWindowOpen() {
        var window = gameLaunchWindow.get();
        return window == null || (!WindowsApiService.isSessionLocked() && window.getAsBoolean());
    }

    private static boolean enqueueSpeech(boolean deferMediaPause) {
        synchronized (pauseLock) {
            boolean mediaActiveForQueue = false;
            boolean gamingActive = ShortTermMemoryService.getMemory().isInGamingSession()
                    || "Gaming".equalsIgnoreCase(HabitTrackerService.getCurrentCategory());
            if (speechQueueCount.getAndIncrement() == 0) {
                mediaPauseFailedForSpeech = false;
                SystemMonitor.SystemMetrics metrics = SystemMonitor.getSystemMetrics();
                String currentCategory = HabitTrackerService.getCurrentCategory();
                String activeProcLower = metrics.activeProcessName() != null ? metrics.activeProcessName().toLowerCase() : "";

                boolean isMediaActive = metrics.isPlayingMedia() ||
                        "Media".equalsIgnoreCase(currentCategory) ||
                        HabitTrackerService.isMediaTitle(metrics.activeWindowTitle()) ||
                        activeProcLower.contains("stremio") ||
                        activeProcLower.contains("crunchyroll");
                mediaActiveForQueue = isMediaActive;

                boolean isGamingActive = gamingActive;

                if (isMediaActive && !isGamingActive) {
                    if (deferMediaPause) {
                        // Keep playback running while synthesis proceeds, but
                        // require a read-only native identity/timeline first.
                        // The final pause still happens immediately before
                        // playback and is bound to this same media item by the
                        // transport preflight file.
                        if (!HabitTrackerService.verifyMediaSessionForSpeech()) {
                            mediaPauseFailedForSpeech = true;
                            System.out.println("[Media Transport] Deferring commentary: native identity/timeline unavailable.");
                            return false;
                        }
                        mediaPauseDeferredForSpeech = true;
                        System.out.println("[Media Transport] Verified media identity; deferring pause until provider audio is ready.");
                    } else {
                        mediaWasPausedForSpeech = HabitTrackerService.pauseMediaForSpeech();
                        System.out.println("[Media Transport] Speech owns pause=" + mediaWasPausedForSpeech);
                    }
                }

                if (isGamingActive && gameLaunchWindow.get() == null) {
                    if (HabitTrackerService.isCurrentGamePausable()) {
                        System.out.println("Ciel Debug: Global Speech Queue active. Requesting a verified game pause.");
                    } else {
                        System.out.println("Ciel Debug: Game speech deferred; this game has no verified pause adapter.");
                    }
                    gameWasPausedForSpeech = sendGamePauseKey();
                    if (!gameWasPausedForSpeech) {
                        System.err.println("[Media Transport] Game pause was not verified; speech and Breeze generation deferred.");
                    }
                }
            } else {
                // A chained line inherits the first line's media ownership
                // decision; do not accidentally treat it as non-media.
                mediaActiveForQueue = mediaWasPausedForSpeech || HabitTrackerService.isMediaPlaybackPaused();
            }
            // A player that was already paused is safe to speak over even
            // though no pause transition occurred.  Previously this returned
            // false and media commentary was discarded as an unconfirmed
            // pause, which made paused YouTube videos appear silently ignored.
            if (gamingActive && !gameWasPausedForSpeech && gameLaunchWindow.get() == null) return false;
            if (gamingActive && gameLaunchWindow.get() != null) return gameLaunchWindowOpen();
            return !mediaActiveForQueue || mediaWasPausedForSpeech
                    || mediaPauseDeferredForSpeech || HabitTrackerService.isMediaPlaybackPaused();
        }
    }

    /** Called by the provider playback path at the final audio handoff. */
    public static boolean ensureMediaPausedBeforePlayback() {
        synchronized (pauseLock) {
            if (gameLaunchWindow.get() != null) return gameLaunchWindowOpen();
            if (!mediaPauseDeferredForSpeech) return !mediaPauseFailedForSpeech;
            if (mediaWasPausedForSpeech || HabitTrackerService.isMediaPlaybackPaused()) {
                mediaPauseDeferredForSpeech = false;
                return true;
            }
            mediaWasPausedForSpeech = false;
            for (int attempt = 1; attempt <= 3 && !mediaWasPausedForSpeech; attempt++) {
                mediaWasPausedForSpeech = HabitTrackerService.pauseMediaForSpeech();
                System.out.println("[Media Transport] pause-before-audio attempt=" + attempt
                        + " confirmed=" + mediaWasPausedForSpeech);
                if (!mediaWasPausedForSpeech && attempt < 3) {
                    try { Thread.sleep(350L); }
                    catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            mediaPauseDeferredForSpeech = false;
            mediaPauseFailedForSpeech = !mediaWasPausedForSpeech;
            System.out.println("[Media Transport] Speech owns pause=" + mediaWasPausedForSpeech + " (audio handoff)");
            return mediaWasPausedForSpeech;
        }
    }

    /**
     * Send the game-local pause key only for a game already classified as
     * pausable.  The flag is set only after Robot successfully sends the key,
     * so cleanup cannot send a second Esc to an unpaused game after a failed
     * attempt.  Online or unknown games never reach this helper.
     */
    private static boolean sendGamePauseKey() {
        // Esc is only a request, not proof that a game paused. Ciel has no
        // generic Windows game-state API that can verify that transition, so
        // do not press Esc speculatively and risk opening a menu, cancelling a
        // scene, or leaving the game paused while no speech is played.
        System.out.println("[Media Transport] No verified game pause adapter is available; leaving game untouched.");
        return false;
    }

    private static void dequeueSpeech() {
        boolean becameEmpty;
        synchronized (pauseLock) {
            int queued = speechQueueCount.get();
            if (queued <= 0) {
                // A cancelled task can reach its finally block after the
                // queue was already drained. Never let the counter go
                // negative and accidentally restore media/game state early.
                speechQueueCount.set(0);
                return;
            }
            becameEmpty = speechQueueCount.decrementAndGet() == 0;
            if (becameEmpty) {
                mediaPauseDeferredForSpeech = false;
                mediaPauseFailedForSpeech = false;
            }
        }
        if (becameEmpty) {
            CompletableFuture.delayedExecutor(SPEECH_HANDOFF_SETTLE_MS, TimeUnit.MILLISECONDS).execute(() -> {
                synchronized (pauseLock) {
                    if (speechQueueCount.get() == 0) {
                        try {
                            if (mediaWasPausedForSpeech) {
                                boolean orbHidden = CielState.getCielGui()
                                        .map(gui -> gui.hideBeforeMediaResume())
                                        .orElse(true);
                                if (orbHidden) {
                                    System.out.println("Ciel Debug: Global Speech Queue empty. Restoring media playback.");
                                    mediaWasPausedForSpeech = false;
                                    HabitTrackerService.resumeMediaAfterSpeech();
                                } else {
                                    System.err.println("[Media Transport] Orb hide did not complete; leaving owned media paused.");
                                }
                            }
                            if (gameWasPausedForSpeech) {
                                System.out.println("Ciel Debug: Global Speech Queue empty. Restoring game.");
                                gameWasPausedForSpeech = false;
                                try {
                                    Robot robot = new Robot();
                                    AzureSpeechService.isSimulatingKeystroke = true;
                                    AzureSpeechService.lastSimulatedInputTime = System.currentTimeMillis();
                                    robot.keyPress(KeyEvent.VK_ESCAPE);
                                    robot.keyRelease(KeyEvent.VK_ESCAPE);
                                    Thread.sleep(100);
                                    AzureSpeechService.isSimulatingKeystroke = false;
                                } catch (AWTException | InterruptedException ignored) {}
                            }
                        } finally {
                            CielState.getCielGui().ifPresent(gui -> gui.setState(CielGui.GuiState.IDLE));
                        }
                    }
                }
            });
        }
    }

    public static void stopCurrentPlayback() {
        speechGeneration.incrementAndGet();
        if (currentSpeechTask != null && !currentSpeechTask.isDone()) {
            currentSpeechTask.cancel(true);
        }
        Process p = activeProcess.get();
        if (p != null && p.isAlive()) {
            p.destroyForcibly();
        }
        if (AzureSpeechService.isAvailable()) {
            AzureSpeechService.stopAllAudio();
        }
        try {
            Thread.sleep(250);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        isActivelySpeaking.set(false);
        if (voiceListener != null) voiceListener.setInternalMute(false);
        CielState.getCielGui().ifPresent(gui -> gui.setState(CielGui.GuiState.IDLE));
    }

    public static void cancelSequentialSpeech() {
        speechGeneration.incrementAndGet();
        sequenceCancelled = true;
        if (sequentialSpeechTask != null) {
            sequentialSpeechTask.cancel(true);
        }
        AzureSpeechService.isIntentionalCancellation = true;
        if (currentSpeechTask != null) {
            currentSpeechTask.cancel(true);
        }
        AzureSpeechService.stopAllAudio();
        ShortTermMemoryService.getMemory().setSpeechEndTime(System.currentTimeMillis());
        isActivelySpeaking.set(false);
        // A cancelled thought must not leave the activity indicator stranded.
        CielState.getCielGui().ifPresent(gui -> gui.setState(CielGui.GuiState.IDLE));
    }

    public static void speak(String text) { speakPreformatted(text, null, false, true); }
    public static void speak(String text, boolean isRare) { speakPreformatted(text, null, isRare, true); }
    public static void speak(String text, String key) { speakPreformatted(text, key, false, true); }

    public static void speakPreformatted(String text) { speakPreformatted(text, null, false, true); }
    public static void speakPreformatted(String text, String key) { speakPreformatted(text, key, false, true); }
    public static void speakPreformatted(String text, String key, boolean isRare) { speakPreformatted(text, key, isRare, true); }

    public static void speakAnnoyed(String text) { speakPreformatted(text, null, false, true); }

    public static void speakChunk(String text) { speakPreformatted(text, null, false, false); }

    public static void speakPreformatted(String text, String key, boolean isRare, boolean flushQueue) {
        queuePreformatted(text, key, isRare, flushQueue, null);
    }

    /**
     * Explicit escape hatch for deliberate native-Japanese dialogue.
     * Ordinary dialogue must remain English internally and is converted to
     * Katakana-English at the final speech boundary; callers use this method
     * only when the content is intentionally Japanese (for example a lore,
     * affection, or phase-specific line).
     */
    public static void speakNativeJapanese(String text, String key) {
        queuePreformatted(text, key, false, true, null, "ja-JP", true);
    }

    /** Speak a short control acknowledgement independently of the dialogue queue. */
    public static void speakImmediateAcknowledgement(String text, String key) {
        if (text == null || text.isBlank()) return;
        prioritySpeechExecutor.submit(() -> {
            boolean enqueued = false;
            try {
                String cleanText = text.replaceAll("\\[([a-zA-Z]+)\\]", "").trim();
                if (containsSemanticJapaneseScript(cleanText)) {
                    System.err.println("[Speech Guard] Rejected semantic Japanese acknowledgement; expected Katakana phonetic text.");
                    return;
                }
                String langCode = CielVoiceManager.getActiveLanguageCode();
                String speechKey = com.cielcompanion.util.SpeechText.cacheKey(
                        stableSpeechKey(key, cleanText), cleanText, langCode);
                enqueued = enqueueSpeech(false);
                if (!enqueued) return;
                boolean delivered = executeSpeechBlocking(cleanText, speechKey, Settings.getTtsRate(),
                        "default", "+0%", langCode, speechGeneration.get(),
                        shouldUseBreeze(key, false));
                System.out.println("[Speech Acknowledgement] status=" + (delivered ? "completed" : "failed")
                        + " key=" + safeSpeechLogKey(key));
            } catch (Throwable failure) {
                System.err.println("[Speech Acknowledgement] status=failed reason="
                        + failure.getClass().getSimpleName());
            } finally {
                if (enqueued) dequeueSpeech();
            }
        });
    }

    /** Report whether the utterance reached an audible TTS completion. */
    public static void speakPreformattedWithResult(String text, String key, boolean isRare,
                                                    boolean flushQueue,
                                                    java.util.function.Consumer<Boolean> onComplete) {
        queuePreformatted(text, key, isRare, flushQueue, onComplete, null);
    }

    public static void speakMediaCommentary(String text, java.util.function.Consumer<Boolean> onComplete) {
        // Generated commentary stays English internally; the active Japanese
        // voice receives final-stage phonokana only when it is about to speak.
        queuePreformatted(text, "media_commentary", false, false, spoken -> {
            // Media detection may have put the orb into THINKING before the
            // speech queue rejects the request (lock, gaming suppression,
            // failed pause confirmation, or a stale episode). Never leave a
            // cancelled thought visible.
            if (!spoken) CielState.getCielGui().ifPresent(gui -> gui.setState(CielGui.GuiState.IDLE));
            if (onComplete != null) onComplete.accept(spoken);
        }, null);
    }

    static void speakGameLaunch(String text, java.util.function.BooleanSupplier stillForeground,
                                java.util.function.Consumer<Boolean> onComplete) {
        queuePreformatted(text, "game_launch", false, false, onComplete, null, false, stillForeground);
    }

    public static boolean registerPreparedPhonokana(String english, String phonokana) {
        String normalizedEnglish = normalizePreparedSpeechKey(english);
        if (normalizedEnglish.isBlank() || !isSafePhonokana(phonokana)) {
            System.err.println("[Speech Phonetics] prepared registration rejected reason=invalid_payload");
            return false;
        }
        if (preparedPhonokana.size() >= 64 && !preparedPhonokana.containsKey(normalizedEnglish)) {
            preparedPhonokana.clear();
        }
        preparedPhonokana.put(normalizedEnglish, phonokana.trim());
        return true;
    }

    /** Keep durable media drafts aligned with the queue's final text cleanup. */
    private static String normalizePreparedSpeechKey(String text) {
        if (text == null) return "";
        return text.replaceAll("\\[([a-zA-Z]+)\\]", "")
                .replaceAll("\\*.*?\\*", "").trim();
    }

    public static boolean isSafePreparedPhonokana(String text) {
        return isSafePhonokana(text);
    }

    /** Final local-Qwen boundary: source identity stays unchanged, while
     * Latin text sent to Japanese Shuna is converted to safe Katakana. */
    public static String prepareQwenLocalText(String text, String key, String languageCode) {
        if (text == null || text.isBlank()) return "";
        if (!"ja-JP".equalsIgnoreCase(languageCode)
                || !Pattern.compile("[a-zA-Z]").matcher(text).find()) return text;
        String converted = PhonoKana.getInstance().toKatakana(text);
        return isSafePhonokana(converted) ? converted : "";
    }

    static String prepareQwenLocalTextForTests(String text, String key, String languageCode) {
        return prepareQwenLocalText(text, key, languageCode);
    }

    private static void queuePreformatted(String text, String key, boolean isRare, boolean flushQueue,
                                          java.util.function.Consumer<Boolean> onComplete) {
        queuePreformatted(text, key, isRare, flushQueue, onComplete, null, false);
    }

    private static void queuePreformatted(String text, String key, boolean isRare, boolean flushQueue,
                                          java.util.function.Consumer<Boolean> onComplete,
                                          String forcedLanguageCode) {
        queuePreformatted(text, key, isRare, flushQueue, onComplete, forcedLanguageCode, false);
    }

    private static void queuePreformatted(String text, String key, boolean isRare, boolean flushQueue,
                                          java.util.function.Consumer<Boolean> onComplete,
                                          String forcedLanguageCode,
                                          boolean allowSemanticJapanese) {
        queuePreformatted(text, key, isRare, flushQueue, onComplete, forcedLanguageCode, allowSemanticJapanese, null);
    }

    private static void queuePreformatted(String text, String key, boolean isRare, boolean flushQueue,
                                          java.util.function.Consumer<Boolean> onComplete,
                                          String forcedLanguageCode,
                                          boolean allowSemanticJapanese,
                                          java.util.function.BooleanSupplier launchWindow) {
        try {
            if (text == null || text.isBlank()) {
                if (onComplete != null) onComplete.accept(false);
                return;
            }
            if (WindowsApiService.isSessionLocked()) {
                if (onComplete != null) onComplete.accept(false);
                return;
            }

            boolean isGreeting = isGreetingKey(key);

            if (!isGreeting && ShortTermMemoryService.getMemory().isInGamingSession() && !ShortTermMemoryService.getMemory().isInPrivilegedMode()) {
                boolean isGameLaunch = "game_launch".equals(key);
                boolean isPhase3Or4 = ShortTermMemoryService.getMemory().getCurrentPhase() >= 3;

                if (!isGameLaunch && !isPhase3Or4) {
                    System.out.println("Ciel Debug: Suppressing non-critical speech (" + key + ") due to active Gaming Mode.");
                    if (onComplete != null) onComplete.accept(false);
                    return;
                }
            }

            if (flushQueue) {
                stopCurrentPlayback();
            }
            final long taskGeneration = speechGeneration.get();

            Matcher matcher = Pattern.compile("\\[([a-zA-Z]+)\\]").matcher(text);
            String emotionToTrigger = null;
            while (matcher.find()) {
                emotionToTrigger = matcher.group(1);
            }
            String cleanText = matcher.replaceAll("").trim();
            cleanText = cleanText.replaceAll("\\*.*?\\*", "").trim();
            final String speechKeyBase = stableSpeechKey(key, cleanText);

            // All dialogue remains English internally. The Japanese voice
            // receives Katakana-English at the final speech boundary for
            // ordinary dialogue; deliberate native-Japanese callers opt in
            // explicitly so accidental semantic-Japanese model output is
            // still rejected.
            if (containsSemanticJapaneseScript(cleanText) && !allowSemanticJapanese) {
                System.err.println("[Speech Guard] Rejected semantic Japanese "
                        + (key == null ? "unkeyed" : key)
                        + " payload; expected English source before Katakana conversion.");
                if (onComplete != null) onComplete.accept(false);
                return;
            }

            if (emotionToTrigger != null && !emotionToTrigger.isBlank()) {
                final String finalEmotion = emotionToTrigger;
                CielState.getEmotionManager().ifPresent(em -> em.triggerEmotion(finalEmotion, 0.8, "Dialogue Tag"));
            }

            System.out.println("[Ciel Dialogue]: " + cleanText);

            if (isRare) {
                CielState.getEmotionManager().ifPresent(em -> em.triggerEmotion("Excited", 0.8, "RareDialogue"));
            }

            String langCode = forcedLanguageCode != null
                    ? forcedLanguageCode : CielVoiceManager.getActiveLanguageCode();

            String style = "default";
            String pitch = "+0%";
            String attitude = "Professional";

            if (CielState.getEmotionManager().isPresent()) {
                attitude = CielState.getEmotionManager().get().getCurrentAttitude();
                if (!"Professional".equals(attitude)) {
                    Optional<MoodConfig.AttitudeDefinition> attDef = MoodConfig.getAttitudeDef(attitude);
                    if (attDef.isPresent()) {
                        style = attDef.get().styleModifier();
                        pitch = attDef.get().pitchModifier();
                    }
                } else {
                    List<Emotion> activeEmotions = CielState.getEmotionManager().get().getEmotionalState().getActiveEmotions().values().stream()
                            .sorted(Comparator.comparingDouble(Emotion::intensity).reversed())
                            .collect(Collectors.toList());

                    if (!activeEmotions.isEmpty()) {
                        Emotion dominant = CielState.getEmotionManager().get().getSpeechEmotion().orElse(activeEmotions.get(0));
                        Optional<MoodConfig.EmotionDefinition> domDef = MoodConfig.getEmotionDef(dominant.name());
                        if (domDef.isPresent()) {
                            pitch = domDef.get().pitch();
                            style = domDef.get().ssmlStyle();
                        }
                    }
                }
                pitch = applyHumanVariance(pitch);
            }

            final String finalStyle = style;
            final String finalPitch = pitch;
            final String finalCleanText = cleanText;
            String deliverySource = attitude;
            if ("Professional".equals(attitude)) {
                deliverySource = CielState.getEmotionManager().flatMap(com.cielcompanion.mood.EmotionManager::getSpeechEmotion)
                        .map(Emotion::name).orElse("Professional");
            }
            System.out.printf("Ciel Debug (Voice): delivery emotion=%s style=%s pitch=%s%n",
                    deliverySource, finalStyle, finalPitch);

            currentSpeechTask = speechExecutor.submit(() -> {
                if (taskGeneration != speechGeneration.get()) {
                    System.out.println("[Speech Delivery] status=cancelled reason=generation_changed_before_start key="
                            + safeSpeechLogKey(speechKeyBase));
                    if (onComplete != null) onComplete.accept(false);
                    return;
                }
                boolean hasEnqueued = false;
                boolean completed = false;
                try {
                    if (launchWindow != null) {
                        if (WindowsApiService.isSessionLocked() || !launchWindow.getAsBoolean()) return;
                        gameLaunchWindow.set(launchWindow);
                    }
                    String textToSpeak = finalCleanText;

                    boolean needsLanguageConversion = false;
                    boolean requiresPhonokana = !isGreeting && langCode.equals("ja-JP")
                            && Pattern.compile("[a-zA-Z]").matcher(finalCleanText).find();
                    // Keep dynamic keys uncached, and version reusable clips
                    // generated before the manager-reviewed phonetics path.
                    String cacheKey = requiresPhonokana && !AzureSpeechService.isDynamicKey(speechKeyBase)
                            ? "phonokana-v8-reviewed:" + speechKeyBase : speechKeyBase;
                    String speechKey = com.cielcompanion.util.SpeechText.cacheKey(cacheKey, finalCleanText, langCode);
                    boolean isAlreadyCached = AzureSpeechService.isCached(speechKey, finalStyle, langCode);

                    if (!isAlreadyCached) {
                        if (requiresPhonokana) {
                            needsLanguageConversion = true;
                        }

                        if (needsLanguageConversion) {
                            CielState.getCielGui().ifPresent(gui -> gui.setState(CielGui.GuiState.THINKING));
                        }

                        if (requiresPhonokana) {
                            String converted = preparedPhonokana.get(normalizePreparedSpeechKey(textToSpeak));
                            if (isSafePhonokana(converted)) {
                                System.out.println("[Speech Phonetics] status=ready source=media-prepared");
                            } else {
                                converted = com.cielcompanion.ai.AIEngine.transliterateToKatakanaSync(textToSpeak);
                            }
                            if (!isSafePhonokana(converted)) {
                                System.err.println("[Speech Phonetics] status=aborted reason=model-output-unavailable; refusing non-Katakana TTS input.");
                                return;
                            }
                            textToSpeak = converted;
                            System.out.println("[Ciel World Voice]: Contextual model produced Katakana speech input.");
                        } else if (!isGreeting && CielVoiceManager.isLanguageLocked()) {
                            textToSpeak = TranslationService.toJapanese(textToSpeak);
                            System.out.println("[Ciel World Voice]: Translated to: " + textToSpeak);
                        }
                    } else {
                        System.out.println("Ciel Debug: Audio is locally cached (" + key + "). Bypassing Swarm translation pipeline.");
                    }

                    if (!hasEnqueued) {
                        // Preflight identity read-only; pause is still delayed
                        // until the already-rendered WAV is ready.
                        boolean ownsMediaPause = enqueueSpeech(true);
                        hasEnqueued = true;
                        // Never speak over active media when pause was not
                        // confirmed. The old conditional only deferred when a
                        // callback was supplied, so greetings and other
                        // unkeyed lines could continue over YouTube/Netflix.
                        if (!ownsMediaPause) {
                            System.out.println("[Media Transport] Commentary deferred: playback pause was not confirmed.");
                            return;
                        }
                    }

                    if (taskGeneration != speechGeneration.get() || Thread.currentThread().isInterrupted()) {
                        System.out.println("[Speech Delivery] status=cancelled reason=generation_changed_before_provider key="
                                + safeSpeechLogKey(speechKeyBase));
                        return;
                    }
                    if (launchWindow != null && !ensureMediaPausedBeforePlayback()) return;

                    boolean audible = executeSpeechBlocking(textToSpeak, speechKey, Settings.getTtsRate(),
                            finalStyle, finalPitch, langCode, taskGeneration,
                            shouldUseBreeze(speechKeyBase, isAlreadyCached));
                    completed = audible && taskGeneration == speechGeneration.get() && !Thread.currentThread().isInterrupted();
                } catch (Throwable failure) {
                    System.err.println("[Speech Delivery] status=failed reason=task_exception type="
                            + failure.getClass().getSimpleName() + " key=" + safeSpeechLogKey(speechKeyBase));
                    // Keep the bounded failure visible enough to repair the
                    // exact handoff without flooding normal success logs.
                    failure.printStackTrace(System.err);
                } finally {
                    if (launchWindow != null) gameLaunchWindow.remove();
                    if (hasEnqueued) {
                        dequeueSpeech();
                    }
                    // Phonetic conversion can fail before enqueueSpeech() is
                    // reached.  In that path the worker used to return while
                    // leaving the GUI in THINKING forever.  Clear only when no
                    // speech is active/queued so chained utterances retain
                    // their visible handoff.
                    if (!isActivelySpeaking.get() && speechQueueCount.get() == 0) {
                        CielState.getCielGui().ifPresent(gui -> gui.setState(CielGui.GuiState.IDLE));
                    }
                    if (onComplete != null) onComplete.accept(completed);
                }
            });
        } catch (Throwable t) {
            System.err.println("Ciel FATAL Error: Exception caught during speakPreformatted initialization:");
            t.printStackTrace();
            if (onComplete != null) onComplete.accept(false);
        }
    }

    private static boolean containsSemanticJapaneseScript(String text) {
        // Katakana is the phonetic-English output sent to the Japanese voice.
        // Only Hiragana/Kanji are semantic Japanese and must be rejected here.
        return text != null && text.matches("(?s).*[ぁ-ゟ一-鿿].*");
    }

    /** Warm-return greetings must not depend on the startup phonokana router. */
    private static boolean isGreetingKey(String key) {
        return key != null && (key.startsWith("boot_greeting")
                || key.startsWith("login_greeting")
                || key.startsWith("warm_login")
                || key.startsWith("warm_boot_return"));
    }

    private static boolean containsPhoneticJapaneseScript(String text) {
        return text != null && text.matches("(?s).*[ァ-ヺ].*");
    }

    /** English speech may reach Nanami only after a complete model conversion. */
    private static boolean isSafePhonokana(String text) {
        return text != null && !text.isBlank()
                && !Pattern.compile("[a-zA-Z]").matcher(text).find()
                && containsPhoneticJapaneseScript(text);
    }

    /** Give generated/unkeyed lines a readable, deterministic cache namespace. */
    private static String stableSpeechKey(String key, String text) {
        if (key != null && !key.isBlank()) return key;
        return "dynamic." + Integer.toUnsignedString(text == null ? 0 : text.hashCode(), 16);
    }

    public static void speakSequentially(List<DialogueLine> lines, long delayMs, boolean preformatted, Runnable onComplete) {
        if (WindowsApiService.isSessionLocked()) {
            if (onComplete != null) onComplete.run();
            return;
        }
        if (lines == null || lines.isEmpty()) {
            if (onComplete != null) onComplete.run();
            return;
        }

        sequenceCancelled = false;
        final long taskGeneration = speechGeneration.get();

        sequentialSpeechTask = speechExecutor.submit(() -> {
            boolean hasEnqueued = false;
            try {
                CielState.getEmotionManager().ifPresent(em -> em.triggerEmotion("Curious", 0.7, "SequenceDialogue"));
                SpeechMood sequenceMood = resolveSpeechMood();
                String sequencePitch = applyHumanVariance(sequenceMood.pitch());
                for (int i = 0; i < lines.size(); i++) {

                    if (WindowsApiService.isSessionLocked() || sequenceCancelled || Thread.currentThread().isInterrupted()
                            || taskGeneration != speechGeneration.get()) {
                        System.out.println("Ciel Debug: Sequential speech loop explicitly broken via flag.");
                        break;
                    }

                    DialogueLine line = lines.get(i);
                    if (line != null && line.text() != null && !line.text().isBlank()) {
                        String textToSpeak = line.text();

                        Matcher matcher = Pattern.compile("\\[([a-zA-Z]+)\\]").matcher(textToSpeak);
                        String emotionToTrigger = null;
                        while (matcher.find()) {
                            emotionToTrigger = matcher.group(1);
                        }
                        textToSpeak = matcher.replaceAll("").trim();
                        textToSpeak = textToSpeak.replaceAll("\\*.*?\\*", "").trim();
                        String lineKey = stableSpeechKey(line.key(), textToSpeak);

                        if (emotionToTrigger != null && !emotionToTrigger.isBlank()) {
                            final String finalEmotion = emotionToTrigger;
                            CielState.getEmotionManager().ifPresent(em -> em.triggerEmotion(finalEmotion, 0.8, "Dialogue Tag"));
                            sequenceMood = resolveSpeechMood();
                            sequencePitch = applyHumanVariance(sequenceMood.pitch());
                            System.out.println("Ciel Debug (Voice): Dialogue emotion tag changed sequence delivery to "
                                    + sequenceMood.source() + ".");
                        } else {
                            SpeechMood observedMood = resolveSpeechMood();
                            if (isMajorSpeechMoodShift(sequenceMood, observedMood)) {
                                sequenceMood = observedMood;
                                sequencePitch = applyHumanVariance(sequenceMood.pitch());
                                System.out.println("Ciel Debug (Voice): Speech delivery shifted to "
                                        + sequenceMood.source() + " after a high-intensity mood change.");
                            }
                        }

                        String style = sequenceMood.style();
                        String pitch = sequencePitch;

                        String langCode = CielVoiceManager.getActiveLanguageCode();

                        boolean needsLanguageConversion = false;
                        boolean requiresPhonokana = !isGreetingKey(lineKey)
                                && langCode.equals("ja-JP")
                                && Pattern.compile("[a-zA-Z]").matcher(textToSpeak).find();
                        String cacheKey = requiresPhonokana && !AzureSpeechService.isDynamicKey(lineKey)
                                ? "phonokana-v8-reviewed:" + lineKey : lineKey;
                        String speechKey = com.cielcompanion.util.SpeechText.cacheKey(cacheKey, textToSpeak, langCode);
                        boolean isAlreadyCached = AzureSpeechService.isCached(speechKey, style, langCode);

                        if (!isAlreadyCached) {
                            if (requiresPhonokana) {
                                needsLanguageConversion = true;
                            }

                            if (needsLanguageConversion) {
                                CielState.getCielGui().ifPresent(gui -> gui.setState(CielGui.GuiState.THINKING));
                            }

                            if (requiresPhonokana) {
                                String converted = com.cielcompanion.ai.AIEngine.transliterateToKatakanaSync(textToSpeak);
                                if (!isSafePhonokana(converted)) {
                                    System.err.println("[Speech Phonetics] status=skipped reason=model-output-unavailable; line not sent to TTS.");
                                    continue;
                                }
                                textToSpeak = converted;
                            } else if (!isGreetingKey(lineKey) && CielVoiceManager.isLanguageLocked()) {
                                textToSpeak = TranslationService.toJapanese(textToSpeak);
                            }
                        }

                        if (!hasEnqueued) {
                            enqueueSpeech(false);
                            hasEnqueued = true;
                            try { Thread.sleep(600); } catch (Exception ignored) {}
                        }

                        if (taskGeneration != speechGeneration.get() || Thread.currentThread().isInterrupted()) break;
                        executeSpeechBlocking(textToSpeak, speechKey, Settings.getTtsRate(), style, pitch, langCode, taskGeneration,
                                shouldUseBreeze(lineKey, isAlreadyCached));

                        if (sequenceCancelled || Thread.currentThread().isInterrupted()
                                || taskGeneration != speechGeneration.get()) {
                            System.out.println("Ciel Debug: Sequential speech loop explicitly broken via flag.");
                            break;
                        }

                        if (i < lines.size() - 1) {
                            try {
                                Thread.sleep(delayMs);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                    }
                }
            } catch (Exception e) {
                Thread.currentThread().interrupt();
            } finally {
                if (hasEnqueued) {
                    dequeueSpeech();
                }
                if (onComplete != null) onComplete.run();
                sequentialSpeechTask = null;
            }
        });
    }

    private static boolean executeSpeechBlocking(String text, String key, int rate, String style, String pitch,
                                              String langCode, long taskGeneration, boolean breezeEligible) {
        if (WindowsApiService.isSessionLocked() || speechCancellationRequested(taskGeneration)) return false;

        try {
            if (voiceListener != null) voiceListener.setInternalMute(true);
            isActivelySpeaking.set(true);
            AzureSpeechService.isIntentionalCancellation = false;

            FixedLineSpeechCache.Result fixedLine = FixedLineSpeechCache.tryPlay(text, key, langCode);
            if (abortSpeechAfterCancellation(taskGeneration)) return false;
            if (fixedLine == FixedLineSpeechCache.Result.HIT
                    || fixedLine == FixedLineSpeechCache.Result.DUPLICATE) {
                System.out.println("[Speech Delivery] status=completed key=" + safeSpeechLogKey(key)
                        + " provider=local-fixed-cache result=" + fixedLine);
                return true;
            }

            boolean breezeSuccess = false;
            boolean localSuccess = false;
            String deliveryProvider = "none";
            boolean qwenLocalAttempted = false;
            // Qwen/Kobold is an explicit opt-in provider. Keep the existing
            // "local" provider mapped to Windows SAPI for compatibility.
            boolean qwenLocalPrimary = providerHooksForTests != null
                    ? providerHooksForTests.qwenPrimary()
                    : "qwen-local".equalsIgnoreCase(Settings.getTtsPrimaryProvider());
            if (qwenLocalPrimary) {
                qwenLocalAttempted = true;
                if (providerHooksForTests != null ? providerHooksForTests.qwenConfigured()
                        : KoboldLocalTtsService.isConfigured()) {
                    String qwenText = prepareQwenLocalText(text, key, langCode);
                    if (qwenText.isBlank()) {
                        System.out.println("[Local Qwen TTS] Primary skipped reason=phonokana-unavailable; continuing fallback chain.");
                    } else if (abortSpeechAfterCancellation(taskGeneration)) {
                        return false;
                    } else {
                        localSuccess = providerHooksForTests != null
                                ? providerHooksForTests.qwenSpeak(qwenText)
                                : KoboldLocalTtsService.speak(qwenText);
                    }
                    if (localSuccess) {
                        deliveryProvider = "qwen-local";
                    } else if (abortSpeechAfterCancellation(taskGeneration)) {
                        return false;
                    } else {
                        System.out.println("[Local Qwen TTS] Primary render failed; continuing fallback chain.");
                    }
                } else {
                    System.out.println("[Local Qwen TTS] Primary skipped reason=not-configured; continuing fallback chain.");
                }
            }
            // A user-selected local profile is tried first and does not spend
            // Breeze/Azure credits.  If Windows cannot provide that voice,
            // the normal hosted fallback chain remains available.
            if (!localSuccess && "local".equalsIgnoreCase(Settings.getTtsPrimaryProvider())) {
                localSuccess = speakWithLocalSapi(text, langCode, taskGeneration);
                if (localSuccess) deliveryProvider = "sapi-local";
            }
            // Once a Breeze file exists, it is the preferred local voice. A
            // miss does not spend credits or delay speech: Azure supplies the
            // line immediately and queues a one-time Breeze prefetch below.
            if (!qwenLocalPrimary && !localSuccess && BreezeSpeechService.isAvailable() && breezeEligible) {
                boolean breezeCacheHit = BreezeSpeechService.isCached(text, key, style, pitch, langCode);
                boolean warmupComplete = Settings.isBreezeDynamicPrimary()
                        && BreezeSpeechService.isWarmupComplete();
                boolean reportPolicyAllows = ReportSpeechPolicy.useBreeze(
                        key, breezeCacheHit, Settings.isBreezeReportSynthesisEnabled());
                if (!breezeCacheHit && !warmupComplete) {
                    System.out.println("[Breeze TTS] Skipped reason=warmup-incomplete key=" + safeSpeechLogKey(key));
                } else if (!reportPolicyAllows) {
                    System.out.println("[Breeze TTS] Skipped reason=report-synthesis-disabled key=" + safeSpeechLogKey(key));
                } else {
                    if (abortSpeechAfterCancellation(taskGeneration)) return false;
                    breezeSuccess = BreezeSpeechService.speak(text, key, style, pitch, langCode);
                    if (abortSpeechAfterCancellation(taskGeneration)) return false;
                    if (breezeSuccess) {
                        deliveryProvider = "breeze";
                        System.out.println(breezeCacheHit
                                ? "[Breeze TTS] Cached line selected before Azure."
                                : "[Breeze TTS] Warm-up threshold reached; generated line selected before Azure.");
                    } else {
                        System.out.println("[Breeze TTS] Attempt failed; continuing fallback chain key="
                                + safeSpeechLogKey(key));
                    }
                }
            } else if (qwenLocalPrimary) {
                System.out.println("[Breeze TTS] Skipped reason=qwen-primary");
            } else if (!BreezeSpeechService.isAvailable()) {
                System.out.println("[Breeze TTS] Skipped reason=unavailable key=" + safeSpeechLogKey(key));
            } else if (!breezeEligible) {
                System.out.println("[Breeze TTS] Skipped reason=not-eligible key=" + safeSpeechLogKey(key));
            }

            // A local voice is the only fallback that avoids consuming a
            // second hosted quota. This is enabled for the owner profile by
            // default, but remains opt-in for public builds.
            if (!localSuccess && !breezeSuccess && !qwenLocalAttempted && Settings.isLocalTtsFallbackBeforeAzure()
                    && !ReportSpeechPolicy.isReportKey(key)) {
                if (abortSpeechAfterCancellation(taskGeneration)) return false;
                if (KoboldLocalTtsService.isConfigured()) {
                    localSuccess = KoboldLocalTtsService.speak(text);
                    if (localSuccess) {
                        deliveryProvider = "qwen-local";
                    } else if (abortSpeechAfterCancellation(taskGeneration)) {
                        return false;
                    }
                }
            }
            if (!qwenLocalPrimary && !localSuccess && !breezeSuccess && Settings.isLocalTtsFallbackBeforeAzure()
                    && !ReportSpeechPolicy.isReportKey(key)) {
                if (abortSpeechAfterCancellation(taskGeneration)) return false;
                localSuccess = speakWithLocalSapi(text, langCode, taskGeneration);
                if (localSuccess) {
                    deliveryProvider = "sapi-local";
                    System.out.println("[Local TTS] Selected before Azure after Breeze was unavailable.");
                } else {
                    System.out.println("[Local TTS] Unavailable; continuing to Azure.");
                }
            }

            boolean azureSuccess = false;
            if (!localSuccess && !breezeSuccess && !speechCancellationRequested(taskGeneration)
                    && gameLaunchWindowOpen()
                    && (providerHooksForTests != null
                            ? providerHooksForTests.azureAvailable() : AzureSpeechService.isAvailable())) {
                azureSuccess = providerHooksForTests != null
                        ? providerHooksForTests.azureSpeak(text, key, style, pitch, langCode)
                        : AzureSpeechService.speak(text, key, style, pitch, langCode);
                if (azureSuccess) {
                    deliveryProvider = "azure";
                    System.out.println("Ciel Debug: Azure Speech successful (Key: " + (key != null ? key : "Dynamic") + ", Style: " + style + ")");
                    if (abortSpeechAfterCancellation(taskGeneration)) return false;
                    if (!qwenLocalPrimary && !isNonPrefetchableSpeechKey(key)) {
                        queueBreezePrefetch(text, key, style, pitch, langCode);
                    }
                } else {
                    System.out.println(ReportSpeechPolicy.maySynthesize(key, Settings.isBreezeReportSynthesisEnabled())
                            ? "Ciel Warning: Azure Speech failed or skipped; trying Breeze generation."
                            : "Ciel Warning: Azure report speech failed or skipped; report policy selects local speech fallback.");
                }
            }

            // If both the Breeze cache and Azure are unavailable, a direct
            // Breeze request is still the last hosted-provider fallback.
            if (!qwenLocalPrimary && !breezeSuccess && !azureSuccess && !speechCancellationRequested(taskGeneration)
                    && gameLaunchWindowOpen()
                    && BreezeSpeechService.isAvailable() && breezeEligible
                    && ReportSpeechPolicy.maySynthesize(key, Settings.isBreezeReportSynthesisEnabled())) {
                if (abortSpeechAfterCancellation(taskGeneration)) return false;
                breezeSuccess = BreezeSpeechService.speak(text, key, style, pitch, langCode);
                if (abortSpeechAfterCancellation(taskGeneration)) return false;
                if (breezeSuccess) {
                    deliveryProvider = "breeze";
                    System.out.println("Ciel Debug: Breeze Speech successful (generated fallback).");
                }
            }

            if (abortSpeechAfterCancellation(taskGeneration)) return false;
            boolean sapiSuccess = localSuccess;
            if (!localSuccess && !azureSuccess && !breezeSuccess && gameLaunchWindowOpen()
                    && !speechCancellationRequested(taskGeneration)
                    && !AzureSpeechService.isIntentionalCancellation) {
                System.out.println("Ciel Debug: SAPI Speaking (Clean Fallback): \"" + text + "\"");

                String safeSsml = AzureSpeechService.buildFallbackSsml(text, langCode).replace("'", "''");
                File fallbackWav = null;
                String psScript = "$OutputEncoding = [Console]::OutputEncoding = [System.Text.Encoding]::UTF8; "
                        + "Add-Type -AssemblyName System.Speech; "
                        + "$s = New-Object System.Speech.Synthesis.SpeechSynthesizer; "
                        + "$s.SetOutputToWaveFile('";
                try {
                    File localDir = new File(".local");
                    if (!localDir.exists()) localDir.mkdirs();
                    fallbackWav = File.createTempFile("ciel_sapi_fallback_", ".wav", localDir);
                    String safeWavPath = fallbackWav.getAbsolutePath().replace("'", "''");
                    psScript += safeWavPath + "'); "
                        + "try { $s.SelectVoice('" + escapePowerShellSingleQuoted(Settings.getLocalTtsVoiceName()) + "'); } catch { try { $s.SelectVoiceByHints('Female') } catch {} } "
                        + "$s.Rate = " + Settings.getLocalTtsRate() + "; "
                        + "$s.SpeakSsml('" + safeSsml + "'); "
                        + "$s.Dispose();";
                } catch (Exception e) {
                    System.err.println("Ciel Warning: Could not prepare the SAPI WAV fallback: " + e.getMessage());
                    psScript = null;
                }
                if (psScript != null && fallbackWav != null) {
                    String encodedCommand = Base64.getEncoder().encodeToString(psScript.getBytes(StandardCharsets.UTF_16LE));
                    ProcessBuilder pb = new ProcessBuilder(com.cielcompanion.util.ProjectPaths.windowlessCommand(java.util.List.of(
                            "pwsh.exe", "-NoProfile", "-NonInteractive", "-EncodedCommand", encodedCommand)))
                            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                            .redirectError(ProcessBuilder.Redirect.DISCARD);
                    try {
                        Process p = pb.start();
                        activeProcess.set(p);
                        long sapiTimeoutSeconds = Math.max(15, Math.min(90, (estimateSpeechDuration(text) / 1000) + 10));
                        if (p.waitFor(sapiTimeoutSeconds, TimeUnit.SECONDS) && p.exitValue() == 0) {
                            // Reuse the exact provider playback loop so SAPI
                            // speech gets the same PCM envelope, word timing,
                            // GUI state, and media handoff as Breeze/Azure.
                            sapiSuccess = AzureSpeechService.playProviderWavFile(fallbackWav, "SapiFallback", false, text);
                            if (abortSpeechAfterCancellation(taskGeneration)) return false;
                            if (sapiSuccess) deliveryProvider = "sapi";
                        } else if (p.isAlive()) {
                            p.destroyForcibly();
                        }
                    } catch (Exception ignored) {
                    } finally {
                        activeProcess.set(null);
                        try { java.nio.file.Files.deleteIfExists(fallbackWav.toPath()); }
                        catch (Exception ignored) { fallbackWav.deleteOnExit(); }
                    }
                }
            }
            boolean delivered = azureSuccess || breezeSuccess || sapiSuccess;
            if (delivered) {
                System.out.println("[Speech Delivery] status=completed key=" + safeSpeechLogKey(key)
                        + " provider=" + deliveryProvider + " chars=" + text.codePointCount(0, text.length()));
            } else {
                System.err.println("[Speech Delivery] status=failed key=" + safeSpeechLogKey(key)
                        + " reason=all-providers-unavailable");
            }
            return delivered;
        } finally {
            isActivelySpeaking.set(false);
            if (voiceListener != null) voiceListener.setInternalMute(false);

            long exactEndTime = System.currentTimeMillis();

            if (text.length() < 15 && ShortTermMemoryService.getMemory().isInPrivilegedMode()) {
                System.out.println("Ciel Debug: Short acknowledgment detected. Backdating speech timer to bypass Ghost Echo filter.");
                ShortTermMemoryService.getMemory().setSpeechEndTime(exactEndTime - 3100);
            } else {
                ShortTermMemoryService.getMemory().setSpeechEndTime(exactEndTime);
            }

            if (ShortTermMemoryService.getMemory().isInPrivilegedMode()) {
                ShortTermMemoryService.getMemory().setPrivilegedMode(true, 15);
            }
        }
    }

    static boolean shouldAbortProviderFallback(long taskGeneration, long currentGeneration,
                                               boolean interrupted) {
        return taskGeneration != currentGeneration || interrupted;
    }

    private static boolean abortSpeechAfterCancellation(long taskGeneration) {
        if (!speechCancellationRequested(taskGeneration)) return false;
        System.out.println("[Speech Delivery] status=cancelled reason=provider_boundary");
        return true;
    }

    private static boolean speechCancellationRequested(long taskGeneration) {
        return shouldAbortProviderFallback(taskGeneration, speechGeneration.get(),
                Thread.currentThread().isInterrupted());
    }

    private static String escapePowerShellSingleQuoted(String value) {
        return (value == null ? "" : value).replace("'", "''");
    }

    /** Try the explicitly selected local Windows voice without network use. */
    private static boolean speakWithLocalSapi(String text, String langCode, long taskGeneration) {
        if (text == null || text.isBlank() || taskGeneration != speechGeneration.get()
                || Thread.currentThread().isInterrupted()) return false;
        File fallbackWav = null;
        try {
            File localDir = new File(".local");
            if (!localDir.exists()) localDir.mkdirs();
            fallbackWav = File.createTempFile("ciel_sapi_local_", ".wav", localDir);
            String safeWavPath = fallbackWav.getAbsolutePath().replace("'", "''");
            String safeSsml = AzureSpeechService.buildFallbackSsml(text, langCode).replace("'", "''");
            String psScript = "$OutputEncoding = [Console]::OutputEncoding = [System.Text.Encoding]::UTF8; "
                    + "Add-Type -AssemblyName System.Speech; "
                    + "$s = New-Object System.Speech.Synthesis.SpeechSynthesizer; "
                    + "$s.SetOutputToWaveFile('" + safeWavPath + "'); "
                    + "try { $s.SelectVoice('" + escapePowerShellSingleQuoted(Settings.getLocalTtsVoiceName()) + "'); } catch { exit 12 } "
                    + "$s.Rate = " + Settings.getLocalTtsRate() + "; "
                    + "$s.SpeakSsml('" + safeSsml + "'); $s.Dispose();";
            String encoded = Base64.getEncoder().encodeToString(psScript.getBytes(StandardCharsets.UTF_16LE));
            ProcessBuilder pb = new ProcessBuilder(com.cielcompanion.util.ProjectPaths.windowlessCommand(java.util.List.of(
                    "pwsh.exe", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded)))
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD);
            Process process = pb.start();
            activeProcess.set(process);
            boolean finished = process.waitFor(Math.max(15, Math.min(90, (estimateSpeechDuration(text) / 1000) + 10)), TimeUnit.SECONDS);
            if (!finished || process.exitValue() != 0 || taskGeneration != speechGeneration.get()) {
                if (finished && process.exitValue() == 12) {
                    System.out.println("[Local TTS] Voice unavailable name="
                            + Settings.getLocalTtsVoiceName());
                } else if (!finished) {
                    System.out.println("[Local TTS] Failed reason=timeout name="
                            + Settings.getLocalTtsVoiceName());
                }
                if (process.isAlive()) process.destroyForcibly();
                return false;
            }
            boolean played = AzureSpeechService.playProviderWavFile(fallbackWav, "SapiLocal", false, text);
            if (speechCancellationRequested(taskGeneration)) return false;
            return played;
        } catch (Exception ignored) {
            return false;
        } finally {
            activeProcess.set(null);
            if (fallbackWav != null) try { Files.deleteIfExists(fallbackWav.toPath()); } catch (Exception ignored) { fallbackWav.deleteOnExit(); }
        }
    }

    private static boolean shouldUseBreeze(String originalKey, boolean alreadyCached) {
        // Provider order is enforced in executeSpeechBlocking. This flag keeps
        // Breeze available for cache hits and for the final hosted fallback.
        return BreezeSpeechService.isAvailable();
    }

    private static String safeSpeechLogKey(String key) {
        return (key == null || key.isBlank()) ? "dynamic" : key.replaceAll("[^A-Za-z0-9._:-]", "_");
    }

    private static boolean isNonPrefetchableSpeechKey(String key) {
        if (key == null || key.isBlank()) return true;
        String normalized = key.toLowerCase(java.util.Locale.ROOT);
        return normalized.equals("game_launch") || normalized.equals("media_commentary")
                || normalized.startsWith("dynamic.");
    }

    private static void queueBreezePrefetch(String text, String key, String style, String pitch, String langCode) {
        if (!ReportSpeechPolicy.maySynthesize(key, Settings.isBreezeReportSynthesisEnabled())) return;
        if (!Settings.isBreezePrefetchEnabled() || key == null || key.isBlank()
                || !BreezeSpeechService.isAvailable()
                || BreezeSpeechService.isCached(text, key, style, pitch, langCode)) return;
        CompletableFuture.runAsync(() -> {
            if (BreezeSpeechService.prefetch(text, key, style, pitch, langCode)) {
                System.out.println("[Breeze TTS] Cached companion line for future fallback use.");
            }
        });
    }

    private static String applyHumanVariance(String basePitch) {
        if (basePitch.equals("default")) return "+0%";
        try {
            String clean = basePitch.replace("%", "").replace("+", "");
            if (clean.isEmpty()) return "+0%";
            int val = Integer.parseInt(clean);
            int variance = random.nextInt(5) - 2;
            int newVal = val + variance;
            return (newVal >= 0 ? "+" : "") + newVal + "%";
        } catch (Exception e) {
            return basePitch;
        }
    }

    public static long estimateSpeechDuration(String text) {
        if (text == null || text.isBlank()) return 0;
        return (long) (text.length() * 115) + 400;
    }

    public static void cleanup() {
        speechExecutor.shutdownNow();
    }

    private static SpeechMood resolveSpeechMood() {
        return CielState.getEmotionManager().map(manager -> {
            String attitude = manager.getCurrentAttitude();
            if (!"Professional".equals(attitude)) {
                Optional<MoodConfig.AttitudeDefinition> definition = MoodConfig.getAttitudeDef(attitude);
                if (definition.isPresent()) {
                    MoodConfig.AttitudeDefinition value = definition.get();
                    return new SpeechMood("attitude:" + attitude, normalizeSpeechStyle(value.styleModifier()),
                            normalizeSpeechPitch(value.pitchModifier()), 1.0);
                }
            }

            return manager.getSpeechEmotion()
                    .map(emotion -> MoodConfig.getEmotionDef(emotion.name())
                            .map(definition -> new SpeechMood(emotion.name(),
                                    normalizeSpeechStyle(definition.ssmlStyle()),
                                    normalizeSpeechPitch(definition.pitch()), emotion.intensity()))
                            .orElse(new SpeechMood(emotion.name(), "default", "+0%", emotion.intensity())))
                    .orElse(new SpeechMood("Professional", "default", "+0%", 0.0));
        }).orElse(new SpeechMood("Professional", "default", "+0%", 0.0));
    }

    private static boolean isMajorSpeechMoodShift(SpeechMood current, SpeechMood candidate) {
        return !current.source().equals(candidate.source())
                && !current.style().equals(candidate.style())
                && candidate.intensity() >= 0.9;
    }

    private static String normalizeSpeechStyle(String style) {
        return style == null || style.isBlank() ? "default" : style;
    }

    private static String normalizeSpeechPitch(String pitch) {
        return pitch == null || pitch.isBlank() || pitch.equalsIgnoreCase("default") ? "+0%" : pitch;
    }

}
