package com.cielcompanion;

import com.cielcompanion.util.LocalRouter;

import com.cielcompanion.dnd.CombatTrackerService;
import com.cielcompanion.dnd.DndCampaignService;
import com.cielcompanion.dnd.LoreService;
import com.cielcompanion.dnd.MasteryService;
import com.cielcompanion.dnd.RulebookService;
import com.cielcompanion.dnd.SpellCheckService;
import com.cielcompanion.memory.MemoryService;
import com.cielcompanion.mood.EmotionManager;
import com.cielcompanion.service.*;
import com.cielcompanion.service.conversation.ConversationService;
import com.cielcompanion.service.nlu.IntentService;
import com.cielcompanion.ui.CielGui;
import com.cielcompanion.ui.GuiSettings;
import com.cielcompanion.util.ProjectPaths;

import javax.swing.*;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.net.HttpURLConnection;
import java.net.URL;

public class CielCompanion {

    private static ScheduledExecutorService scheduler;
    private static VoiceListener voiceListener;
    private static CielGui cielGui;
    // Keep the singleton lock independent of launcher-specific LOCALAPPDATA
    // overrides. The Task Scheduler launcher uses the Codex profile for
    // bridge data, while a manual launch may use the normal Windows profile;
    // both must still resolve to one per-user Ciel instance.
    private static final Path INSTANCE_LOCK_PATH = Paths.get(
            System.getProperty("user.home"), ".cielcompanion", "ciel-instance.lock");
    private static FileChannel instanceLockChannel;
    private static FileLock instanceFileLock;
    private static final String COMMAND_TRIGGER_PASSPHRASE = localTriggerKey("command");
    private static final String SEARCH_TRIGGER_PASSPHRASE = localTriggerKey("search");
    private static final Path SHUTDOWN_FLAG_PATH = Paths.get(System.getenv("LOCALAPPDATA") + File.separator + "CielCompanion", "clean_shutdown.flag");
    private static Process jarvisProcess;
    private static final AtomicBoolean jarvisRecoveryInFlight = new AtomicBoolean();
    private static final AtomicLong lastJarvisRecoveryAttempt = new AtomicLong(0L);
    private static ScheduledExecutorService routerWatchdog;
    private static final long ROUTER_RECOVERY_COOLDOWN_MS = 60_000L;

    public static void main(String[] args) {
        System.setProperty("jdk.http.auth.tunneling.disabledSchemes", "");

        if (!acquireInstanceLock()) {
            System.err.println("Ciel Companion is already running. Exiting.");
            System.exit(0);
        }

        FileLogger.initialize();
        System.out.println("Ciel Companion starting... (Clean Lock Acquired)");
        // Initialize recovery bookkeeping before heavier services so a boot
        // failure is still visible on the next launch.
        SessionRecoveryService.startup(ProjectPaths.root());
        InitiativeLedgerService.initialize();
        boolean updateBoot = reportUpdaterStatus();
        
        try {
            Class.forName("org.sqlite.JDBC");
            System.out.println("Ciel Debug: SQLite Driver pre-loaded on main thread.");
        } catch (ClassNotFoundException e) {
            System.err.println("Ciel FATAL Error: SQLite Driver not found in classpath.");
        }

        try {
            boolean isWarmBoot = Files.exists(SHUTDOWN_FLAG_PATH);
            long offlineDurationSeconds = -1;
            if (isWarmBoot) {
                try {
                    String stamp = Files.readString(SHUTDOWN_FLAG_PATH, StandardCharsets.UTF_8).trim();
                    long shutdownAt = Long.parseLong(stamp);
                    offlineDurationSeconds = Math.max(0, (System.currentTimeMillis() - shutdownAt) / 1000L);
                } catch (Exception ignored) {
                    try { offlineDurationSeconds = Math.max(0, (System.currentTimeMillis() - Files.getLastModifiedTime(SHUTDOWN_FLAG_PATH).toMillis()) / 1000L); }
                    catch (IOException ignoredToo) { }
                }
                try { Files.delete(SHUTDOWN_FLAG_PATH); } catch (IOException ignored) {}
            }

            Settings.initialize();
            DeviceProfileService.initialize();
            OptionalToolsService.initialize(ProjectPaths.root());
            GuiSettings.initialize();
            // Game/media observers start immediately, so durable memory must be
            // ready before they can record a launch that happens during boot.
            MemoryService.initialize();
            LineManager.load();
            voiceListener = new VoiceListener(null);
            if (Settings.isHotkeyEnabled()) new HotkeyService(voiceListener).initialize();
            
            EmotionManager emotionManager = new EmotionManager();
            CielState.setEmotionManager(emotionManager);
            CielState.initialize(isWarmBoot, updateBoot, offlineDurationSeconds); 

            cielGui = new CielGui();
            SwingUtilities.invokeLater(cielGui::initialize);
            CielState.setCielGui(cielGui);
            
            SpeechService.initialize(voiceListener);
            HabitTrackerService.initialize();
            GameMonitorService.initialize();
            // Silent bookkeeping uses this existing loop; it never speaks,
            // invokes a provider, or creates another scheduler.
            DeviceCloseoutService.initialize();
            startMainLoop(emotionManager);
            
            System.out.println("Ciel Debug: Priority Speech & Tracking systems initialized. Proceeding with heavy loads.");
            
            CompletableFuture.runAsync(() -> {
                try {
                    com.cielcompanion.service.CodexAgentService.initialize();
                    VaultService.initialize();
                    ApcUpsService.start(ProjectPaths.root());
                    AppProfilerService.initialize();
                    PhoneticsService.initialize();
                    
                    IntentService intentService = new IntentService();
                    AppLauncherService appLauncherService = new AppLauncherService();
                    ConversationService conversationService = new ConversationService(intentService);
                    RoutineService routineService = new RoutineService(appLauncherService);
                    WebService webService = new WebService();
                    AppFinderService appFinderService = new AppFinderService();
                    AppScannerService appScannerService = new AppScannerService(appLauncherService);
                    SoundService soundService = new SoundService();
                    
                    LoreService loreService = new LoreService();
                    RulebookService rulebookService = new RulebookService();
                    rulebookService.initialize();
                    MasteryService masteryService = new MasteryService();
                    DndCampaignService dndCampaignService = new DndCampaignService();
                    CombatTrackerService combatTrackerService = new CombatTrackerService();
                    com.cielcompanion.ai.ObserverService.setCombatTrackerService(combatTrackerService);
                    com.cielcompanion.ai.ContextBuilder.setCombatTrackerService(combatTrackerService);
                    SpellCheckService spellCheckService = new SpellCheckService(); 
                    
                    CommandService commandService = new CommandService(
                        intentService, appLauncherService, conversationService, routineService, 
                        webService, appFinderService, appScannerService, emotionManager, 
                        soundService, loreService, rulebookService, 
                        masteryService, dndCampaignService,
                        combatTrackerService, spellCheckService 
                    );

                    voiceListener.setCommandService(commandService);
                    commandService.setVoiceListener(voiceListener);
                    
                    SpeechService.initialize(voiceListener); 
                    SkillCrafterService.initialize();
                    com.cielcompanion.ai.LoreAnalyzerService.initialize();
                    com.cielcompanion.ai.SkillEvolutionEngine.initialize();
                    com.cielcompanion.memory.stwm.ShortTermMemoryService.initialize();
                    // Start the optional Qwen watchdog only after the core
                    // services are bound. It is low-frequency and reuses the
                    // manager's non-blocking ownership/backoff path.
                    KoboldLocalTtsManager.startSupervisor();
                    // Optional, disabled-by-default fixed-line Shuna prewarm.
                    // It starts only after core services and the runner
                    // supervisor are bound; it never blocks startup or plays.
                    ShunaFixedLinePrewarmer.start();

                    System.out.println("Ciel Companion initialized successfully.");

                    startBackgroundInitialization(intentService, appLauncherService, routineService, conversationService, webService, appFinderService, appScannerService, soundService, loreService, rulebookService, commandService);
                } catch (Exception e) {
                    System.err.println("Ciel Error during heavy async boot.");
                    e.printStackTrace();
                }
            });

        } catch (Exception e) {
            e.printStackTrace();
            System.exit(1);
        }

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("Ciel Companion shutting down...");

            // Persist the intent before diary generation, audio cleanup, and
            // router teardown.  During a normal Windows Start-menu shutdown,
            // the OS may stop this task before the hook reaches its final
            // clean_shutdown write; this early marker keeps the next boot
            // from reporting a false crash while still leaving genuine
            // power loss/crash sessions unmarked.
            SessionRecoveryService.requestShutdown(
                    CielState.isPerformingColdShutdown()
                            ? "planned_ciel_shutdown"
                            : "windows_shutdown_pending");

            List<String> recentMemories = MemoryService.getRecentEpisodicMemories(50);
            String contextSummary = recentMemories.isEmpty() ? "No significant interactions recorded this session." : String.join("\n- ", recentMemories);
            boolean isReboot = !CielState.isPerformingColdShutdown();
            
            if (!CielState.isDiaryWrittenThisSession()) {
                VaultService.generateSystemDiaryEntryBlocking(contextSummary, isReboot);
                CielState.setDiaryWrittenThisSession(true);
            } else {
                System.out.println("Ciel Debug: Final diary already saved by the lifecycle command; skipping duplicate shutdown-hook entry.");
            }

            if (isReboot) {
                try {
                    Files.createDirectories(SHUTDOWN_FLAG_PATH.getParent());
                    Files.writeString(SHUTDOWN_FLAG_PATH, Long.toString(System.currentTimeMillis()), StandardCharsets.UTF_8);
                } catch (IOException ignored) {}
            }
            
            if (voiceListener != null) voiceListener.close();
            if (scheduler != null) scheduler.shutdown();
            if (routerWatchdog != null) routerWatchdog.shutdownNow();
            ApcUpsService.stop();
            SpeechService.cleanup();
            ShunaFixedLinePrewarmer.stop();
            com.cielcompanion.service.KoboldLocalTtsManager.shutdown();
            
            System.out.println("Ciel Debug: Initiating graceful Swarm shutdown (VRAM Purge)...");
            killJarvis();
            
            try { Thread.sleep(5000); } catch (InterruptedException ignored) {} 
            
            if (jarvisProcess != null && jarvisProcess.isAlive()) {
                System.out.println("Ciel Debug: Swarm process lingering. Executing native JVM forceful termination.");
                jarvisProcess.descendants().forEach(ProcessHandle::destroyForcibly);
                jarvisProcess.destroyForcibly();
            }
            
            releaseInstanceLock();
            SessionRecoveryService.markGracefulShutdown(
                    CielState.isPerformingColdShutdown() ? "planned_ciel_shutdown" : "planned_ciel_restart");
            System.out.println("Ciel Companion shutdown complete.");
        }));
    }

    private static synchronized String localTriggerKey(String name) {
        Path file = ProjectPaths.root().resolve(".local/trigger-keys.properties");
        java.util.Properties keys = new java.util.Properties();
        try {
            if (Files.isRegularFile(file)) {
                try (var input = Files.newInputStream(file)) { keys.load(input); }
            }
            String key = keys.getProperty(name);
            if (key == null) {
                byte[] bytes = new byte[32];
                new java.security.SecureRandom().nextBytes(bytes);
                key = java.util.HexFormat.of().formatHex(bytes);
                keys.setProperty(name, key);
                Files.createDirectories(file.getParent());
                Path staging = file.resolveSibling("trigger-keys.properties.tmp");
                try (var output = Files.newOutputStream(staging)) {
                    keys.store(output, "Device-local trigger keys; never commit or share");
                }
                Files.move(staging, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            // Preserve existing local VoiceAttack keys during migration.
            // Newly generated keys above remain 32 random bytes (64 hex characters).
            if (key.length() < 24 || key.contains("\n") || key.contains("\r"))
                throw new IllegalStateException("Invalid device-local trigger key: " + name);
            return key;
        } catch (IOException error) {
            throw new IllegalStateException("Cannot load device-local trigger keys", error);
        }
    }

    private static boolean acquireInstanceLock() {
        try {
            Files.createDirectories(INSTANCE_LOCK_PATH.getParent());
            instanceLockChannel = FileChannel.open(INSTANCE_LOCK_PATH,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            instanceFileLock = instanceLockChannel.tryLock();
            if (instanceFileLock != null) return true;
            instanceLockChannel.close();
            instanceLockChannel = null;
            System.err.println("Ciel instance lock is already held by another process.");
            return false;
        } catch (OverlappingFileLockException e) {
            closeInstanceLockChannel();
            System.err.println("Ciel instance lock is already held in this process.");
            return false;
        } catch (IOException e) {
            closeInstanceLockChannel();
            System.err.println("Could not acquire Ciel instance lock at " + INSTANCE_LOCK_PATH + ": " + e);
            return false;
        }
    }

    private static void releaseInstanceLock() {
        try { if (instanceFileLock != null && instanceFileLock.isValid()) instanceFileLock.release(); }
        catch (IOException e) { System.err.println("Could not release Ciel instance lock: " + e); }
        instanceFileLock = null;
        closeInstanceLockChannel();
    }

    private static void closeInstanceLockChannel() {
        try { if (instanceLockChannel != null && instanceLockChannel.isOpen()) instanceLockChannel.close(); }
        catch (IOException e) { System.err.println("Could not close Ciel instance lock channel: " + e); }
        instanceLockChannel = null;
    }

    private static void startMainLoop(EmotionManager emotionManager) {
        Runnable mainTask = () -> {
            try {
                if (ApcUpsService.isQuiesced()) return;
                FixedLineSpeechMaintenance.tick();
                CielController.checkAndSpeak();
                DeviceCloseoutService.check();
                emotionManager.update();
            } catch (Exception e) { e.printStackTrace(); }
        };
        scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduler.scheduleWithFixedDelay(mainTask, 0, Settings.getCheckIntervalMs(), TimeUnit.MILLISECONDS);
        startRouterWatchdog();
    }

    /**
     * Keep the local OpenJarvis child recoverable after a runtime failure.
     * Startup and UPS recovery are not enough: the Python child can exit or
     * lose its listener while the Java companion remains healthy.  This
     * watchdog only performs a bounded readiness probe and one background
     * restart attempt; it never starts a second child while one is in flight,
     * and it stays quiet while UPS quiesce or shutdown is active.
     */
    private static synchronized void startRouterWatchdog() {
        if (routerWatchdog != null && !routerWatchdog.isShutdown()) return;
        routerWatchdog = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "Ciel-Router-Watchdog");
            thread.setDaemon(true);
            return thread;
        });
        routerWatchdog.scheduleWithFixedDelay(CielCompanion::checkRouterAndRecover,
                20, 30, TimeUnit.SECONDS);
    }

    private static void checkRouterAndRecover() {
        try {
            if (CielState.isPerformingColdShutdown() || ApcUpsService.isQuiesced()) return;
            if (isJarvisAlive()) return;

            long now = System.currentTimeMillis();
            long previous = lastJarvisRecoveryAttempt.get();
            if (now - previous < ROUTER_RECOVERY_COOLDOWN_MS) return;
            if (!lastJarvisRecoveryAttempt.compareAndSet(previous, now)) return;
            if (!jarvisRecoveryInFlight.compareAndSet(false, true)) return;

            CompletableFuture.runAsync(() -> {
                try {
                    if (CielState.isPerformingColdShutdown() || ApcUpsService.isQuiesced()) return;
                    if (isJarvisAlive()) return;
                    System.err.println("Ciel Router Recovery: OpenJarvis is offline; attempting a bounded background restart.");
                    boolean ready = ensureJarvisServerRunning();
                    if (ready) {
                        System.out.println("Ciel Router Recovery: OpenJarvis restored after an offline detection.");
                    } else {
                        System.err.println("Ciel Router Recovery: OpenJarvis restart did not become ready; will retry after cooldown.");
                    }
                } catch (Exception e) {
                    System.err.println("Ciel Router Recovery: restart attempt failed: " + e.getClass().getSimpleName());
                } finally {
                    jarvisRecoveryInFlight.set(false);
                }
            });
        } catch (Exception e) {
            System.err.println("Ciel Router Recovery: watchdog probe failed: " + e.getClass().getSimpleName());
        }
    }

    private static void startBackgroundInitialization(
        IntentService intentService, AppLauncherService appLauncherService, RoutineService routineService, 
        ConversationService conversationService, WebService webService, AppFinderService appScannerService, 
        AppScannerService appScannerService2, SoundService soundService, LoreService loreService, 
        RulebookService rulebookService, CommandService commandService) {

        new Thread(() -> {
            try {
                CompletableFuture.runAsync(() -> {
                    if (!jarvisRecoveryInFlight.compareAndSet(false, true)) return;
                    try {
                        if (ensureJarvisServerRunning() && waitForInferenceEngines()) {
                            com.cielcompanion.ai.AIEngine.warmUpModels();
                        }
                    } finally {
                        jarvisRecoveryInFlight.set(false);
                    }
                });

                FinanceService.initialize();
                LocationService.initialize();
                AstronomyService.initializeApiState();
                WeatherService.initialize();
                intentService.initialize();
                appLauncherService.initialize();
                routineService.initialize();
                soundService.initialize();
                voiceListener.initialize();
                voiceListener.initializeMicrophoneAsync();
                
                // VoiceAttack mapping: 5555 is the search trigger; 5556 is the
                // authenticated command trigger that unlocks privileged actions.
                startTriggerListener(5555, SEARCH_TRIGGER_PASSPHRASE, () -> voiceListener.startListeningForSearchQuery());
                startTriggerListener(5556, COMMAND_TRIGGER_PASSPHRASE, () -> {
                    System.out.println("Ciel Debug: VoiceAttack Command Trigger received. Granting Privileged Mode.");
                    if (voiceListener != null) {
                        System.out.println("Ciel Debug: Forcing Watchdog Mic Reinitialization for VoiceAttack Trigger...");
                        voiceListener.forceMicReinitialization();
                    }
                    com.cielcompanion.memory.stwm.ShortTermMemoryService.getMemory().setPrivilegedMode(true, 60);
                    String pendingTask = com.cielcompanion.memory.stwm.ShortTermMemoryService.getMemory().getPendingSystemTask();
                    if (pendingTask != null) {
                        System.out.println("Ciel Debug: Executing pending system task: " + pendingTask);
                        SpeechService.speakPreformatted("Authorization confirmed. Processing queued system directive.");
                        com.cielcompanion.service.SkillCrafterService.synthesizeNewSkill(pendingTask);
                        com.cielcompanion.memory.stwm.ShortTermMemoryService.getMemory().clearPendingSystemTask();
                    } else {
                        voiceListener.startListeningForCommand();
                    }
                });
                

                
                System.out.println("Ciel Debug: Background initialization complete.");
            } catch (Exception e) {
                e.printStackTrace();
            }
        }, "Ciel-Background-Initializer").start();
    }

    private static boolean ensureJarvisServerRunning() {
        System.out.println("Ciel Debug: Checking for existing OpenJarvis Swarm server on port 8000...");
        
        if (isPortInUse(8000)) {
            if (isJarvisAlive()) {
                System.out.println("[Ciel Router Startup] OpenJarvis is already ready on port 8000.");
                return true;
            }
            System.err.println("[Ciel Router Startup] Port 8000 is occupied but its readiness endpoint is unavailable; leaving the unknown listener untouched.");
            return false;
        }

        if (jarvisProcess != null && jarvisProcess.isAlive()) {
            System.err.println("[Ciel Router Startup] The managed OpenJarvis process is alive but not ready; no duplicate process will be started.");
            return false;
        }

        System.out.println("Ciel Debug: Auto-starting local AI Swarm server...");
        try {
            long javaPid = ProcessHandle.current().pid();
            String python = ProjectPaths.pythonBackgroundExecutable();
            ProcessBuilder pb = new ProcessBuilder(python,
                    ProjectPaths.root().resolve("OpenJarvis-main/openjarvis.py").toString(), Long.toString(javaPid));
            pb.directory(ProjectPaths.root().resolve("OpenJarvis-main").toFile());
            LocalRouter.configureChild(pb);
            pb.redirectErrorStream(true); 
            
            jarvisProcess = pb.start();
            
            new Thread(() -> {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(jarvisProcess.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        System.out.println("[OpenJarvis Swarm] " + line);
                    }
                } catch (Exception e) {
                    System.err.println("Ciel Error: Lost connection to OpenJarvis console stream.");
                }
            }, "Jarvis-Console-Stream").start();
            
            int attempts = 0;
            while (!isJarvisAlive() && attempts < 120 && jarvisProcess.isAlive()) {
                Thread.sleep(1000);
                attempts++;
            }
            
            if (jarvisProcess.isAlive() && isJarvisAlive()) {
                System.out.println("Ciel Debug: OpenJarvis Swarm successfully auto-started in the background.");
                return true;
            } else {
                System.err.println("Ciel Error: OpenJarvis readiness failed after " + attempts
                        + " seconds; process_alive=" + jarvisProcess.isAlive()
                        + ". Check the [OpenJarvis Swarm] logs above for errors.");
            }
            
        } catch (Exception e) {
            System.err.println("Ciel Error: Failed to auto-launch OpenJarvis process.");
            e.printStackTrace();
        }
        return false;
    }

    private static boolean isPortInUse(int port) {
        try (Socket ignored = new Socket("localhost", port)) {
            return true; 
        } catch (IOException e) {
            return false; 
        }
    }

    public static void killJarvis() {
        killJarvisAndWait(4);
    }

    /**
     * Recreate the child router after a guarded UPS quiesce.  The UPS monitor
     * intentionally stops OpenJarvis while utility power is lost, but the JVM
     * remains alive so it can observe restoration.  Without this explicit
     * recovery the companion continues polling media with a permanently closed
     * router and all context-dependent speech is deferred indefinitely.
     */
    public static void restartJarvisAfterPowerRestore() {
        restartJarvisAfterPowerRestore(() -> true);
    }

    public static void restartJarvisAfterPowerRestore(BooleanSupplier stillValid) {
        if (isJarvisAlive()) {
            System.out.println("Ciel Debug: OpenJarvis already ready after utility restoration.");
            return;
        }
        if (!jarvisRecoveryInFlight.compareAndSet(false, true)) {
            System.out.println("Ciel Debug: OpenJarvis recovery already in progress; duplicate request ignored.");
            return;
        }
        CompletableFuture.runAsync(() -> {
            try {
                if (!stillValid.getAsBoolean()) return;
                if (isJarvisAlive()) return;
                boolean ready = ensureJarvisServerRunning();
                if (acceptPowerRestoreRecovery(ready, stillValid, () -> killJarvisAndWait(4))) {
                    System.out.println("Ciel Debug: OpenJarvis router restored after UPS utility recovery.");
                } else {
                    System.err.println("Ciel Warning: OpenJarvis router did not recover after UPS utility restoration.");
                }
            } catch (Exception e) {
                System.err.println("Ciel Warning: OpenJarvis router recovery failed after UPS utility restoration: "
                        + e.getClass().getSimpleName());
            } finally {
                jarvisRecoveryInFlight.set(false);
            }
        });
    }

    /**
     * Accept a recovery only if the UPS generation is still valid after the
     * readiness probe. If utility fails again during launch, roll back the
     * child we just started instead of leaving a stale router running while
     * Ciel is quiesced.
     */
    static boolean acceptPowerRestoreRecovery(boolean ready, BooleanSupplier stillValid, Runnable rollback) {
        if (ready && stillValid.getAsBoolean()) return true;
        if (ready && rollback != null) {
            try { rollback.run(); }
            catch (RuntimeException e) {
                System.err.println("Ciel Warning: Could not roll back invalid OpenJarvis recovery: "
                        + e.getClass().getSimpleName());
            }
        }
        return false;
    }

    public static boolean killJarvisAndWait(int timeoutSeconds) {
        if (jarvisProcess == null || !jarvisProcess.isAlive()) return true;
        if (!isJarvisAlive()) {
            System.out.println("Ciel Debug: OpenJarvis is already stopped.");
            return true;
        }
        try {
            System.out.println("Ciel Debug: Sending graceful shutdown signal to OpenJarvis...");
            java.net.HttpURLConnection connection = LocalRouter.open(new java.net.URL("http://localhost:8000/shutdown"));
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(2500);
            connection.setReadTimeout(2500);
            if (com.cielcompanion.util.RuntimeProfile.isPublicBuild()) {
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(0);
                connection.getOutputStream().close();
            }
            int status = connection.getResponseCode();
            System.out.println("Ciel Debug: OpenJarvis shutdown endpoint returned HTTP " + status + ".");
            connection.disconnect();
            long deadline = System.currentTimeMillis() + Math.max(1, timeoutSeconds) * 1000L;
            while (System.currentTimeMillis() < deadline) {
                if (!isJarvisAlive()) {
                    System.out.println("Ciel Debug: OpenJarvis shutdown confirmed; port 8000 is closed.");
                    return true;
                }
                Thread.sleep(250);
            }
            System.err.println("Ciel Warning: OpenJarvis did not stop within " + timeoutSeconds + " seconds.");
            return false;
        } catch (Exception e) {
            boolean stopped = !isJarvisAlive();
            System.out.println("Ciel " + (stopped ? "Debug" : "Warning") + ": OpenJarvis shutdown request ended with " + e.getMessage());
            return stopped;
        }
    }

    /** Request a hidden Windows shutdown for a confirmed power-failover guard. */
    public static boolean forcePowerShutdown() {
        try {
            List<String> command = ProjectPaths.windowlessCommand(
                    List.of("shutdown.exe", "/s", "/f", "/t", "0"));
            Process process = new ProcessBuilder(command).start();
            System.err.println("Ciel UPS: forced Windows shutdown requested after grace period.");
            if (process.waitFor(3, TimeUnit.SECONDS) && process.exitValue() != 0) {
                System.err.println("Ciel UPS Error: shutdown.exe exited with code " + process.exitValue());
                return false;
            }
            return true;
        } catch (Exception e) {
            System.err.println("Ciel UPS Error: could not request forced Windows shutdown: " + e.getMessage());
            return false;
        }
    }

    private static boolean reportUpdaterStatus() {
        Path statusFile = ProjectPaths.ciel().resolve("logs/update_status.txt");
        if (!Files.isRegularFile(statusFile)) return false;
        boolean updateBoot = false;
        try {
            System.out.println("[Ciel Update Status] Previous updater report:");
            List<String> lines = Files.readAllLines(statusFile, StandardCharsets.UTF_8);
            for (String line : lines) {
                System.out.println("[Ciel Update Status] " + line);
                if (line.replace("\uFEFF", "").trim().equalsIgnoreCase("event=paired-update-installed")) updateBoot = true;
            }
            Path reportedFile = statusFile.resolveSibling("update_status.last_reported.txt");
            Files.move(statusFile, reportedFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            System.err.println("Ciel Warning: Could not read/acknowledge updater status: " + e.getMessage());
        }
        return updateBoot;
    }

    private static boolean isJarvisAlive() {
        try {
            java.net.HttpURLConnection connection = LocalRouter.open(new java.net.URL("http://localhost:8000" + LocalRouter.readinessPath()));
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(1000);
            connection.setReadTimeout(1000);
            int responseCode = connection.getResponseCode();
            return (200 <= responseCode && responseCode <= 399);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean waitForInferenceEngines() {
        System.out.println("Ciel Debug: Waiting for Local Inference Engines (Ollama/LM Studio) to initialize...");
        int attempts = 0;
        while (attempts < 18) { 
            boolean ollamaAlive = pingUrl("http://localhost:11434");
            boolean lmStudioAlive = pingUrl("http://localhost:1234/v1/models");
            
            if (ollamaAlive || lmStudioAlive) {
                System.out.println("Ciel Debug: Local Inference Engine detected! Proceeding with AI boot sequence.");
                return true;
            }
            
            System.out.println("Ciel Debug: Inference engines not ready yet. Waiting 10 seconds... (Attempt " + (attempts + 1) + "/18)");
            try { Thread.sleep(10000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            attempts++;
        }
        System.err.println("Ciel Error: Inference engines failed to start after 3 minutes. OpenJarvis may fail to load models.");
        return false;
    }

    private static boolean pingUrl(String urlStr) {
        try {
            java.net.HttpURLConnection connection = (java.net.HttpURLConnection) new java.net.URL(urlStr).openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(2000);
            connection.setReadTimeout(2000);
            int responseCode = connection.getResponseCode();
            return (200 <= responseCode && responseCode <= 399);
        } catch (Exception e) {
            return false;
        }
    }

    private static void startTriggerListener(int port, String passphrase, Runnable action) {
        new Thread(() -> {
            boolean bindSuccess = false;
            long lastBindErrorLog = 0;
            while (!bindSuccess && !Thread.currentThread().isInterrupted()) {
                try (ServerSocket serverSocket = new ServerSocket(port, 50, java.net.InetAddress.getByName("127.0.0.1"))) {
                    System.out.println("Ciel Debug: Trigger listener started on port " + port);
                    bindSuccess = true;
                    
                    while (!Thread.currentThread().isInterrupted()) {
                        try (Socket clientSocket = serverSocket.accept();
                             BufferedReader reader = new BufferedReader(new InputStreamReader(clientSocket.getInputStream(), StandardCharsets.UTF_8))) {
                            
                            char[] buffer = new char[256];
                            int charsRead = reader.read(buffer);
                            
                            if (charsRead > 0) {
                                String receivedPassphrase = new String(buffer, 0, charsRead).trim();
                                if (passphrase.equals(receivedPassphrase)) {
                                    if (action != null) action.run();
                                }
                            }
                        } catch (IOException e) {
                            System.err.println("Ciel Warning: Trigger connection error: " + e.getMessage());
                        }
                    }
                } catch (IOException e) {
                    long now = System.currentTimeMillis();
                    if (now - lastBindErrorLog >= 60_000) {
                        System.err.println("Ciel Error: Could not bind trigger port " + port + " (" + e.getClass().getSimpleName()
                                + ": " + e.getMessage() + "). Retrying in 5 seconds.");
                        lastBindErrorLog = now;
                    }
                    try { Thread.sleep(5000); } catch (InterruptedException ie) { break; }
                }
            }
        }, "Ciel-Trigger-Listener-" + port).start();
    }
}
