package com.cielcompanion.service;

import com.cielcompanion.memory.stwm.ShortTermMemoryService;
import com.cielcompanion.util.ProjectPaths;

import java.io.InputStream;
import java.io.BufferedReader;
import java.io.OutputStream;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeoutException;

/**
 * Owns the optional Qwen/Kobold helper lifecycle.  It is deliberately opt-in:
 * an invalid profile, missing model, unknown GPU headroom, non-loopback endpoint
 * or failed readiness probe leaves the normal hosted fallback untouched.
 */
public final class KoboldLocalTtsManager {
    interface ProcessHandleLike {
        boolean isAlive();
        void destroy();
        default void destroyTree() { destroy(); }
    }

    interface ProcessLauncher {
        ProcessHandleLike launch(List<String> command, Path workingDirectory) throws Exception;
    }

    interface ReadinessProbe {
        boolean ready(URI endpoint);
    }

    interface GpuGuard {
        boolean admits();
        default boolean useGpu() { return true; }
    }

    private static final Object LOCK = new Object();
    private static final ExecutorService STARTER = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "ciel-qwen-runner-manager");
        thread.setDaemon(true);
        return thread;
    });
    private static final ScheduledExecutorService SUPERVISOR = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "ciel-qwen-runner-supervisor");
        thread.setDaemon(true);
        return thread;
    });
    private static final long SUPERVISOR_PERIOD_SECONDS = 15L;
    private static final long RETRY_MIN_NANOS = Duration.ofSeconds(5).toNanos();
    private static final long RETRY_MAX_NANOS = Duration.ofMinutes(1).toNanos();
    private static final long READY_TIMEOUT_MILLIS = 30_000L;
    private static final long READY_TTL_NANOS = Duration.ofSeconds(2).toNanos();
    private static final long PRESSURE_RECOVERY_HOLD_MILLIS = 60_000L;
    private static final double PRESSURE_RECOVERY_MAX_PERCENT = 90.0;
    private static final SystemPressureWindow PRESSURE = new SystemPressureWindow();
    /**
     * Windows launches the hidden bootstrap through pythonw so KoboldCpp does
     * not create a console window.  Keep that bootstrap alive as a supervisor
     * instead of detaching immediately: if the JVM disappears, the supervisor
     * verifies the owning JVM PID and process-start identity, then tears down
     * the exact child it started when that owner exits or is replaced.
     * This prevents a normal update/crash from leaving an unowned listener
     * which a later Ciel instance must refuse to adopt.
     */
    private static final String WINDOWS_SUPERVISOR_SCRIPT =
            "import ctypes,ctypes.wintypes as wt,os,subprocess,sys,time\n"
            + "owner=int(sys.argv[2]);owner_start=int(sys.argv[3])\n"
            + "K=ctypes.windll.kernel32;Q=0x1000;CREATE_SUSPENDED=4;CREATE_NO_WINDOW=0x08000000\n"
            + "JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE=0x2000;JobObjectExtendedLimitInformation=9\n"
            + "class SI(ctypes.Structure):\n"
            + " _fields_=[('cb',wt.DWORD),('reserved',wt.LPWSTR),('desktop',wt.LPWSTR),('title',wt.LPWSTR),('x',wt.DWORD),('y',wt.DWORD),('xsize',wt.DWORD),('ysize',wt.DWORD),('xcount',wt.DWORD),('ycount',wt.DWORD),('fill',wt.DWORD),('flags',wt.DWORD),('show',wt.WORD),('reserved2',wt.WORD),('reserved_ptr',ctypes.POINTER(wt.BYTE)),('stdin',wt.HANDLE),('stdout',wt.HANDLE),('stderr',wt.HANDLE)]\n"
            + "class PI(ctypes.Structure):\n"
            + " _fields_=[('process',wt.HANDLE),('thread',wt.HANDLE),('pid',wt.DWORD),('tid',wt.DWORD)]\n"
            + "class BL(ctypes.Structure):\n"
            + " _fields_=[('user',ctypes.c_longlong),('job',ctypes.c_longlong),('flags',wt.DWORD),('min_ws',ctypes.c_size_t),('max_ws',ctypes.c_size_t),('active',wt.DWORD),('affinity',ctypes.c_void_p),('priority',wt.DWORD),('scheduling',wt.DWORD)]\n"
            + "class IO(ctypes.Structure):\n"
            + " _fields_=[('read',ctypes.c_ulonglong),('write',ctypes.c_ulonglong),('other',ctypes.c_ulonglong),('read_ops',ctypes.c_ulonglong),('write_ops',ctypes.c_ulonglong),('other_ops',ctypes.c_ulonglong)]\n"
            + "class JI(ctypes.Structure):\n"
            + " _fields_=[('basic',BL),('io',IO),('process_mem',ctypes.c_size_t),('job_mem',ctypes.c_size_t),('peak_process',ctypes.c_size_t),('peak_job',ctypes.c_size_t)]\n"
            + "K.OpenProcess.argtypes=[wt.DWORD,wt.BOOL,wt.DWORD];K.OpenProcess.restype=wt.HANDLE\n"
            + "K.GetExitCodeProcess.argtypes=[wt.HANDLE,ctypes.POINTER(wt.DWORD)];K.GetExitCodeProcess.restype=wt.BOOL\n"
            + "K.GetProcessTimes.argtypes=[wt.HANDLE,ctypes.POINTER(wt.FILETIME),ctypes.POINTER(wt.FILETIME),ctypes.POINTER(wt.FILETIME),ctypes.POINTER(wt.FILETIME)];K.GetProcessTimes.restype=wt.BOOL\n"
            + "K.CreateJobObjectW.argtypes=[ctypes.c_void_p,wt.LPCWSTR];K.CreateJobObjectW.restype=wt.HANDLE\n"
            + "K.SetInformationJobObject.argtypes=[wt.HANDLE,wt.INT,ctypes.c_void_p,wt.DWORD];K.SetInformationJobObject.restype=wt.BOOL\n"
            + "K.CreateProcessW.argtypes=[wt.LPCWSTR,wt.LPWSTR,ctypes.c_void_p,ctypes.c_void_p,wt.BOOL,wt.DWORD,ctypes.c_void_p,wt.LPCWSTR,ctypes.POINTER(SI),ctypes.POINTER(PI)];K.CreateProcessW.restype=wt.BOOL\n"
            + "K.AssignProcessToJobObject.argtypes=[wt.HANDLE,wt.HANDLE];K.AssignProcessToJobObject.restype=wt.BOOL\n"
            + "K.ResumeThread.argtypes=[wt.HANDLE];K.ResumeThread.restype=wt.DWORD\n"
            + "K.TerminateProcess.argtypes=[wt.HANDLE,wt.UINT];K.TerminateProcess.restype=wt.BOOL\n"
            + "K.CloseHandle.argtypes=[wt.HANDLE];K.CloseHandle.restype=wt.BOOL\n"
            + "def fail(message): raise RuntimeError(message+':'+str(ctypes.get_last_error()))\n"
            + "def process_start(pid):\n"
            + " h=K.OpenProcess(Q,False,pid)\n"
            + " if not h:return -1\n"
            + " c=wt.FILETIME();e=wt.FILETIME();k=wt.FILETIME();u=wt.FILETIME()\n"
            + " code=wt.DWORD();ok=K.GetProcessTimes(h,ctypes.byref(c),ctypes.byref(e),ctypes.byref(k),ctypes.byref(u)) and K.GetExitCodeProcess(h,ctypes.byref(code)) and code.value==259;K.CloseHandle(h)\n"
            + " if not ok:return -1\n"
            + " return ((c.dwHighDateTime<<32)+c.dwLowDateTime)//10000-11644473600000\n"
            + "def owner_alive():\n"
            + " h=K.OpenProcess(Q,False,owner)\n"
            + " if not h:return False\n"
            + " code=wt.DWORD()\n"
            + " if not K.GetExitCodeProcess(h,ctypes.byref(code)) or code.value!=259:K.CloseHandle(h);return False\n"
            + " c=wt.FILETIME();e=wt.FILETIME();k=wt.FILETIME();u=wt.FILETIME()\n"
            + " ok=K.GetProcessTimes(h,ctypes.byref(c),ctypes.byref(e),ctypes.byref(k),ctypes.byref(u));K.CloseHandle(h)\n"
            + " if not ok:return False\n"
            + " ticks=(c.dwHighDateTime<<32)+c.dwLowDateTime\n"
            + " return owner_start>=0 and (ticks//10000)-11644473600000==owner_start\n"
            + "bootstrap=os.getppid();bootstrap_start=process_start(bootstrap)\n"
            + "def bootstrap_alive(): return bootstrap>0 and bootstrap_start>=0 and process_start(bootstrap)==bootstrap_start\n"
            + "if not bootstrap_alive():fail('bootstrap-parent-unavailable')\n"
            + "if not owner_alive():fail('owner-not-alive')\n"
            + "job=K.CreateJobObjectW(None,None)\n"
            + "if not job:fail('job-create')\n"
            + "ji=JI();ji.basic.flags=JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE\n"
            + "if not K.SetInformationJobObject(job,JobObjectExtendedLimitInformation,ctypes.byref(ji),ctypes.sizeof(ji)):K.CloseHandle(job);fail('job-config')\n"
            + "si=SI();si.cb=ctypes.sizeof(si);pi=PI();cmd=ctypes.create_unicode_buffer(subprocess.list2cmdline(sys.argv[4:]))\n"
            + "try:\n"
            + " if not K.CreateProcessW(None,cmd,None,None,False,CREATE_SUSPENDED|CREATE_NO_WINDOW,None,sys.argv[1],ctypes.byref(si),ctypes.byref(pi)):fail('child-create')\n"
            + " try:\n"
            + "  if not K.AssignProcessToJobObject(job,pi.process):fail('job-assign')\n"
            + "  if not bootstrap_alive() or not owner_alive():fail('owner-exited-before-resume')\n"
            + "  if K.ResumeThread(pi.thread)==0xffffffff:fail('child-resume')\n"
            + " except Exception:\n"
            + "  K.TerminateProcess(pi.process,1);K.CloseHandle(pi.thread);K.CloseHandle(pi.process);raise\n"
            + " K.CloseHandle(pi.thread)\n"
            + " print(str(os.getpid())+' '+str(pi.pid),flush=True)\n"
            + " try:\n"
            + "  while True:\n"
            + "   code=wt.DWORD()\n"
            + "   if not K.GetExitCodeProcess(pi.process,ctypes.byref(code)) or code.value!=259:break\n"
            + "   if not bootstrap_alive() or not owner_alive():break\n"
            + "   time.sleep(0.25)\n"
            + " finally:\n"
            + "  if K.GetExitCodeProcess(pi.process,ctypes.byref(code)) and code.value==259:K.TerminateProcess(pi.process,1)\n"
            + "  K.CloseHandle(pi.process);K.CloseHandle(job)\n"
            + "except Exception:\n"
            + " try:K.CloseHandle(job)\n"
            + " except Exception:pass\n"
            + " raise\n";
    private static final Object FILE_CACHE_LOCK = new Object();
    private static ProcessHandleLike managedProcess;
    private static long nextAttemptNanos;
    private static long retryNanos = RETRY_MIN_NANOS;
    private static boolean startInFlight;
    private static long lifecycleGeneration;
    private static String inFlightIdentity;
    private static ReadyState readyState;
    private static ScheduledFuture<?> supervisorTask;
    private static boolean pressureSuspended;
    private static long pressureClearSinceMillis = -1L;
    private static long generationLeases;
    private static boolean pressureReleaseInProgress;
    private static ProcessHandleLike pressureRetiringProcess;
    private static long lastPressureSampleMillis = -1L;
    private static volatile Config testConfig;
    private static final Map<Path, FileStamp> verifiedFiles = new HashMap<>();

    static record FileStamp(long size, long modified, String hash) {}
    private record ReadyState(long generation, String identity, ProcessHandleLike process,
                              long validUntilNanos) {}
    interface HashReader {
        FileStamp read(Path path) throws Exception;
    }
    private static volatile HashReader testHashReader;

    private KoboldLocalTtsManager() {}

    /** Starts or reattaches the configured helper without creating duplicates. */
    public static boolean ensureReady() {
        Config config = loadConfig();
        if (config == null) return false;
        long generation;
        synchronized (LOCK) {
            if (startInFlight) return false;
            startInFlight = true;
            inFlightIdentity = config.identity;
            generation = ++lifecycleGeneration;
        }
        try {
            return ensureReady(config, generation);
        } finally {
            synchronized (LOCK) {
                if (generation == lifecycleGeneration) {
                    startInFlight = false;
                    inFlightIdentity = null;
                }
            }
        }
    }

    private static boolean ensureReady(Config config, long generation) {
        ProcessHandleLike current;
        synchronized (LOCK) {
            if (generation != lifecycleGeneration) return false;
            if (readyState != null && !readyState.identity.equals(config.identity)) readyState = null;
            if (managedProcess != null && !managedProcess.isAlive()) managedProcess = null;
            current = managedProcess;
        }
        // A healthy port is not enough: it may belong to another model,
        // another user's service, or a stale helper.  Only a process this
        // manager started may satisfy readiness.  All probes and GPU checks
        // stay outside LOCK so speech and shutdown remain responsive.
        boolean endpointReady = config.probe.ready(config.endpoint);
        synchronized (LOCK) {
            if (generation != lifecycleGeneration) return false;
            current = managedProcess;
            if (acceptsReady(current != null && current.isAlive(), endpointReady)) {
                readyState = new ReadyState(generation, config.identity, current,
                        System.nanoTime() + READY_TTL_NANOS);
                retryNanos = RETRY_MIN_NANOS;
                return true;
            }
            readyState = null;
            if (endpointReady) return false;
            if (current != null && current.isAlive()) {
                managedProcess = null;
                nextAttemptNanos = System.nanoTime() + retryNanos;
                retryNanos = Math.min(RETRY_MAX_NANOS, retryNanos * 2L);
            } else {
                current = null;
            }
            if (current == null && System.nanoTime() < nextAttemptNanos) return false;
        }
        if (current != null) {
            current.destroyTree();
            return false;
        }
        if (!config.gpu.admits()) {
            synchronized (LOCK) {
                if (generation == lifecycleGeneration) {
                    nextAttemptNanos = System.nanoTime() + retryNanos;
                    retryNanos = Math.min(RETRY_MAX_NANOS, retryNanos * 2L);
                }
            }
            return false;
        }
        ProcessHandleLike launched = null;
        try {
            synchronized (LOCK) {
                if (generation != lifecycleGeneration || managedProcess != null) return false;
            }
            launched = config.launcher.launch(config.command(), config.directory);
            synchronized (LOCK) {
                if (generation != lifecycleGeneration || managedProcess != null) {
                    // shutdown or another admission won while launch was in flight
                } else {
                    managedProcess = launched;
                    launched = null;
                }
            }
        } catch (Exception ignored) {
            // The caller owns provider fallback; never turn a helper fault
            // into a speech failure or a visible retry loop.
        }
        if (launched != null) {
            launched.destroyTree();
            return false;
        }
        synchronized (LOCK) {
            current = managedProcess;
            if (generation != lifecycleGeneration || current == null) return false;
        }
        long deadline = System.currentTimeMillis() + READY_TIMEOUT_MILLIS;
        while (System.currentTimeMillis() < deadline) {
            synchronized (LOCK) {
                if (generation != lifecycleGeneration || managedProcess != current) {
                    current = null;
                }
            }
            if (current == null) return false;
            if (config.probe.ready(config.endpoint)) {
                synchronized (LOCK) {
                    if (generation == lifecycleGeneration && managedProcess == current) {
                        readyState = new ReadyState(generation, config.identity, current,
                                System.nanoTime() + READY_TTL_NANOS);
                        retryNanos = RETRY_MIN_NANOS;
                        nextAttemptNanos = 0L;
                        return true;
                    }
                }
                return false;
            }
            if (!current.isAlive()) break;
            try { Thread.sleep(250L); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        synchronized (LOCK) {
            if (generation != lifecycleGeneration || managedProcess != current) return false;
            readyState = null;
            managedProcess = null;
            nextAttemptNanos = System.nanoTime() + retryNanos;
            retryNanos = Math.min(RETRY_MAX_NANOS, retryNanos * 2L);
        }
        current.destroyTree();
        return false;
    }

    /** Non-blocking speech-path entry point; cold start and crash recovery run off the speech executor. */
    public static boolean requestReady() {
        return requestReady(true);
    }

    static boolean requestReady(boolean interactiveDemand) {
        if (!qwenEnabled()) {
            shutdown();
            return false;
        }
        synchronized (LOCK) {
            clearRetiringIfExitedLocked(System.currentTimeMillis());
            if (pressureReleaseInProgress || (!interactiveDemand && pressureSuspended)) return false;
        }
        String identity = currentIdentity();
        ProcessHandleLike staleToStop = null;
        long generation;
        synchronized (LOCK) {
            // Recheck at the reservation point after identity/configuration
            // work that intentionally runs outside LOCK.
            clearRetiringIfExitedLocked(System.currentTimeMillis());
            if (pressureReleaseInProgress || (!interactiveDemand && pressureSuspended)) return false;
            if (readyState != null) {
                boolean sameOwnedProcess = readyState.identity.equals(identity)
                        && managedProcess == readyState.process
                        && readyState.process.isAlive();
                // A health refresh advances lifecycleGeneration before it
                // probes.  Keep admitting the already-owned, same-identity
                // runner during that probe; a transient probe must not retire
                // or relaunch a healthy process on a concurrent speech call.
                boolean refreshKeepsOwnership = startInFlight
                        && identity.equals(inFlightIdentity);
                if (sameOwnedProcess
                        && (readyState.generation == lifecycleGeneration || refreshKeepsOwnership)) {
                    if (System.nanoTime() < readyState.validUntilNanos) return true;
                    // Expiry is a health-refresh boundary, not permission to
                    // kill a healthy owned runner. Re-probe asynchronously so
                    // the speech path stays non-blocking and the warm process
                    // remains available while the probe runs.
                    if (!startInFlight) {
                        startInFlight = true;
                        inFlightIdentity = identity;
                        generation = ++lifecycleGeneration;
                        final long refreshGeneration = generation;
                        STARTER.execute(() -> {
                            try {
                                Config config = loadConfig();
                                if (config != null) ensureReady(config, refreshGeneration);
                            } finally {
                                synchronized (LOCK) {
                                    if (refreshGeneration == lifecycleGeneration) {
                                        startInFlight = false;
                                        inFlightIdentity = null;
                                    }
                                }
                            }
                        });
                    }
                    return true;
                }
                if (managedProcess == readyState.process) staleToStop = managedProcess;
                readyState = null;
                managedProcess = null;
                lifecycleGeneration++;
                startInFlight = false;
            }
            if (startInFlight && !identity.equals(inFlightIdentity)) {
                lifecycleGeneration++;
                startInFlight = false;
                inFlightIdentity = null;
                staleToStop = managedProcess;
                managedProcess = null;
            }
            if (startInFlight || System.nanoTime() < nextAttemptNanos) return false;
            startInFlight = true;
            inFlightIdentity = identity;
            generation = ++lifecycleGeneration;
        }
        ProcessHandleLike retire = staleToStop;
        STARTER.execute(() -> {
            try {
                if (retire != null && retire.isAlive()) retire.destroyTree();
                Config config = loadConfig();
                if (config != null) ensureReady(config, generation);
            } finally {
                synchronized (LOCK) {
                    if (generation == lifecycleGeneration) {
                        startInFlight = false;
                        inFlightIdentity = null;
                    }
                }
            }
        });
        return false;
    }

    /**
     * Begins the optional runner warm-up without making startup or cached
     * greeting delivery wait for model validation or readiness.  The same
     * admission and generation fences as the speech path guarantee at most
     * one owned worker; callers may invoke this again after a later lifecycle
     * phase without creating a duplicate helper.
     */
    public static boolean warmAsync() {
        return requestReady(false);
    }

    /**
     * Starts the low-frequency post-core watchdog. It never launches a second
     * manager and delegates all ownership, backoff and shutdown fencing to the
     * existing non-blocking request path.
     */
    public static void startSupervisor() {
        synchronized (LOCK) {
            if (!qwenEnabled()) return;
            if (supervisorTask != null && !supervisorTask.isCancelled()
                    && !supervisorTask.isDone()) return;
            supervisorTask = SUPERVISOR.scheduleWithFixedDelay(
                    KoboldLocalTtsManager::superviseOnce,
                    SUPERVISOR_PERIOD_SECONDS, SUPERVISOR_PERIOD_SECONDS, TimeUnit.SECONDS);
        }
    }

    private static void superviseOnce() {
        if (!qwenEnabled()) {
            shutdown();
            return;
        }
        if (!pressureTick()) requestReady(false);
    }

    /**
     * Observes routine pressure through the manager's single lifecycle fence.
     * Only an idle renderer owned by this manager can be released; speech and
     * generation leases fence the release, and explicit speech can still
     * cold-start the runner after the pressure episode.
     */
    public static boolean handleRoutinePressure(boolean gaming, double cpu, double ram, long now) {
        return pressureTick(gaming, cpu, ram, now);
    }

    private static boolean pressureTick() {
        SystemMonitor.SystemMetrics metrics;
        try {
            metrics = SystemMonitor.getSystemMetrics();
        } catch (RuntimeException unavailable) {
            // Unknown telemetry must never trigger a destructive unload. Keep
            // a pressure-suspended runner suspended until a later good sample.
            synchronized (LOCK) { return pressureSuspended; }
        }
        boolean gaming = ShortTermMemoryService.getMemory().isInGamingSession()
                || "Gaming".equalsIgnoreCase(HabitTrackerService.getCurrentCategory());
        return pressureTick(gaming, metrics.cpuLoadPercent(), metrics.memoryUsagePercent(),
                System.currentTimeMillis());
    }

    static boolean pressureTickForTests(boolean gaming, double cpu, double ram, long now) {
        return pressureTick(gaming, cpu, ram, now);
    }

    static boolean supervisorTickForTests(boolean gaming, double cpu, double ram, long now) {
        boolean held = pressureTick(gaming, cpu, ram, now);
        if (!held) requestReady(false);
        return held;
    }

    private static boolean pressureTick(boolean gaming, double cpu, double ram, long now) {
        boolean validSample = Double.isFinite(ram) && ram >= 0 && ram <= 100;
        boolean lowSample = validSample && ram <= PRESSURE_RECOVERY_MAX_PERCENT;
        boolean sustained = PRESSURE.observe(cpu, ram, now);
        ProcessHandleLike released = null;
        boolean held = false;
        synchronized (LOCK) {
            if (lastPressureSampleMillis >= 0
                    && (now < lastPressureSampleMillis || now - lastPressureSampleMillis > 90_000L)) {
                pressureClearSinceMillis = -1L;
            }
            lastPressureSampleMillis = now;
            clearRetiringIfExitedLocked(now);
            if (pressureReleaseInProgress) return true;
            if (pressureSuspended && lowSample) {
                if (pressureClearSinceMillis < 0) pressureClearSinceMillis = now;
                if (!pressureRecoveryReady(gaming, lowSample, now, pressureClearSinceMillis)) return true;
                pressureSuspended = false;
                pressureClearSinceMillis = -1L;
            } else if (pressureSuspended) {
                pressureClearSinceMillis = -1L;
            }
            boolean speechPending = SpeechService.hasPendingSpeechWork();
            boolean generationActive = generationLeases > 0;
            boolean ownedAlive = managedProcess != null && managedProcess.isAlive();
            if (shouldHoldWarmupForPressure(gaming, sustained, speechPending, generationActive)) {
                pressureSuspended = true;
                pressureClearSinceMillis = -1L;
                held = true;
                if (shouldReleaseForPressure(gaming, sustained, speechPending,
                        generationActive, ownedAlive)) {
                    released = preparePressureReleaseLocked();
                }
            } else if (pressureSuspended) {
                return true;
            }
        }
        if (released != null) finishPressureRelease(released);
        return released != null || held;
    }

    /** Pure policy boundary kept small enough for hardware-free regression tests. */
    static boolean shouldReleaseForPressure(boolean gaming, boolean sustainedPressure,
                                            boolean speechPending, boolean generationActive,
                                            boolean ownedProcessAlive) {
        return sustainedPressure && !speechPending && !generationActive && ownedProcessAlive;
    }

    static boolean shouldHoldWarmupForPressure(boolean gaming, boolean sustainedPressure,
                                               boolean speechPending, boolean generationActive) {
        return sustainedPressure && !speechPending && !generationActive;
    }

    static boolean pressureRecoveryReady(boolean gaming, boolean lowSample, long nowMillis,
                                         long clearSinceMillis) {
        if (!lowSample || clearSinceMillis < 0 || nowMillis < clearSinceMillis) return false;
        return nowMillis - clearSinceMillis >= PRESSURE_RECOVERY_HOLD_MILLIS;
    }

    static boolean beginGeneration(boolean interactiveDemand) {
        synchronized (LOCK) {
            clearRetiringIfExitedLocked(System.currentTimeMillis());
            if (pressureReleaseInProgress || (!interactiveDemand && pressureSuspended)) return false;
            generationLeases++;
            return true;
        }
    }

    static void endGeneration() {
        synchronized (LOCK) {
            if (generationLeases > 0) generationLeases--;
        }
    }

    private static void clearRetiringIfExitedLocked(long now) {
        if (pressureReleaseInProgress && pressureRetiringProcess != null
                && !pressureRetiringProcess.isAlive()) {
            pressureRetiringProcess = null;
            pressureReleaseInProgress = false;
            pressureClearSinceMillis = -1L;
            PRESSURE.observe(0, 0, now);
        }
    }

    /** Must run under LOCK; marks the fence before any slow process operation. */
    private static ProcessHandleLike preparePressureReleaseLocked() {
        if (pressureReleaseInProgress || startInFlight || generationLeases > 0
                || managedProcess == null || !managedProcess.isAlive()) return null;
        lifecycleGeneration++;
        ProcessHandleLike owned = managedProcess;
        managedProcess = null;
        readyState = null;
        nextAttemptNanos = 0L;
        retryNanos = RETRY_MIN_NANOS;
        pressureReleaseInProgress = true;
        pressureRetiringProcess = owned;
        return owned;
    }

    private static void finishPressureRelease(ProcessHandleLike owned) {
        System.out.println("[Local Qwen TTS] renderer released reason=sustained-memory-pressure");
        try {
            owned.destroyTree();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (owned.isAlive() && System.nanoTime() < deadline) {
                try { Thread.sleep(25L); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } catch (RuntimeException failure) {
            System.err.println("[Local Qwen TTS] renderer release incomplete reason="
                    + failure.getClass().getSimpleName());
        } finally {
            synchronized (LOCK) {
                if (!owned.isAlive()) {
                    pressureRetiringProcess = null;
                    pressureReleaseInProgress = false;
                    pressureClearSinceMillis = -1L;
                    PRESSURE.observe(0, 0, System.currentTimeMillis());
                }
            }
        }
    }

    static void supervisorTickForTests() {
        // Keep the existing hardware-free lifecycle hook non-blocking. The
        // production scheduled supervisor performs the telemetry sample on
        // its own daemon thread; focused lifecycle tests exercise readiness
        // without requiring OSHI/WMI access.
        requestReady(false);
    }

    /** Stops only a process this manager launched; never touches an unowned listener. */
    public static void shutdown() {
        ProcessHandleLike owned;
        ProcessHandleLike retiring;
        ScheduledFuture<?> supervisor;
        synchronized (LOCK) {
            lifecycleGeneration++;
            owned = managedProcess;
            retiring = pressureRetiringProcess;
            supervisor = supervisorTask;
            supervisorTask = null;
            managedProcess = null;
            readyState = null;
            startInFlight = false;
            inFlightIdentity = null;
            pressureSuspended = false;
            pressureClearSinceMillis = -1L;
            generationLeases = 0L;
            pressureReleaseInProgress = false;
            pressureRetiringProcess = null;
            lastPressureSampleMillis = -1L;
        }
        if (supervisor != null) supervisor.cancel(false);
        if (owned != null && owned.isAlive()) owned.destroyTree();
        if (retiring != null && retiring != owned && retiring.isAlive()) retiring.destroyTree();
    }

    private static boolean qwenEnabled() {
        Config override = testConfig;
        return override != null || (Settings.isLocalTtsKoboldEnabled()
                && "qwen-local".equalsIgnoreCase(Settings.getTtsPrimaryProvider()));
    }

    private static Config loadConfig() {
        Config override = testConfig;
        return override != null ? override : Config.fromSettings();
    }

    private static String currentIdentity() {
        Config override = testConfig;
        if (override != null) return override.identity;
        return String.join("\u001f",
                Settings.getLocalTtsKoboldEndpoint(),
                Settings.getLocalTtsKoboldRunner(),
                Settings.getLocalTtsKoboldModel(),
                Settings.getLocalTtsKoboldDirectory(),
                Settings.getLocalTtsKoboldRunnerSha256(),
                Settings.getLocalTtsKoboldModelSha256(),
                Settings.getLocalTtsReferenceDirectory(),
                Settings.getLocalTtsReferenceFileName(),
                Settings.getLocalTtsReferenceSha256());
    }

    static boolean validLoopbackEndpoint(URI endpoint) {
        if (endpoint == null || !"http".equalsIgnoreCase(endpoint.getScheme())) return false;
        String host = endpoint.getHost();
        return ("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host)
                || "::1".equals(host)) && endpoint.getPort() >= 1 && endpoint.getPort() <= 65535;
    }

    /** Readiness is trusted only for a live process owned by this manager. */
    static boolean acceptsReady(boolean ownedProcessAlive, boolean endpointReady) {
        return ownedProcessAlive && endpointReady;
    }

    static String windowsSupervisorScriptForTests() { return WINDOWS_SUPERVISOR_SCRIPT; }

    static List<String> commandFor(Path runner, Path model, URI endpoint) {
        return commandFor(runner, model, model.getParent(), endpoint);
    }

    static List<String> commandFor(Path runner, Path model, Path directory, URI endpoint) {
        return commandFor(runner, model, directory, endpoint, true);
    }

    static List<String> commandFor(Path runner, Path model, Path directory, URI endpoint, boolean useGpu) {
        List<String> command = new ArrayList<>(List.of(runner.toString(), "--cli", "--skiplauncher",
                "--host", endpoint.getHost(), "--port", Integer.toString(endpoint.getPort()),
                "--ttsmodel", model.toString(), "--ttsdir", directory.toString()));
        if (useGpu) command.add("--ttsgpu");
        return List.copyOf(command);
    }

    static boolean probeForTests(URI endpoint) {
        return new HttpProbe().ready(endpoint);
    }

    static void setHashReaderForTests(HashReader reader) {
        testHashReader = reader;
        synchronized (FILE_CACHE_LOCK) { verifiedFiles.clear(); }
    }

    static void clearHashReaderForTests() {
        testHashReader = null;
        synchronized (FILE_CACHE_LOCK) { verifiedFiles.clear(); }
    }

    static void resetForTests() {
        synchronized (LOCK) {
            managedProcess = null;
            nextAttemptNanos = 0L;
            retryNanos = RETRY_MIN_NANOS;
            startInFlight = false;
            lifecycleGeneration++;
            inFlightIdentity = null;
            readyState = null;
            pressureSuspended = false;
            pressureClearSinceMillis = -1L;
            generationLeases = 0L;
            pressureReleaseInProgress = false;
            pressureRetiringProcess = null;
            lastPressureSampleMillis = -1L;
        }
        PRESSURE.observe(0, 0, System.currentTimeMillis());
        synchronized (FILE_CACHE_LOCK) { verifiedFiles.clear(); }
        testHashReader = null;
    }

    static void setTestConfigForTests(Config config) {
        synchronized (LOCK) {
            testConfig = config;
            lifecycleGeneration++;
            managedProcess = null;
            startInFlight = false;
            inFlightIdentity = null;
            readyState = null;
            pressureSuspended = false;
            pressureClearSinceMillis = -1L;
            generationLeases = 0L;
            pressureReleaseInProgress = false;
            pressureRetiringProcess = null;
            lastPressureSampleMillis = -1L;
            nextAttemptNanos = 0L;
            retryNanos = RETRY_MIN_NANOS;
        }
        PRESSURE.observe(0, 0, System.currentTimeMillis());
    }

    static void clearTestConfigForTests() {
        synchronized (LOCK) {
            testConfig = null;
            lifecycleGeneration++;
            managedProcess = null;
            startInFlight = false;
            inFlightIdentity = null;
            readyState = null;
            pressureSuspended = false;
            pressureClearSinceMillis = -1L;
            generationLeases = 0L;
            pressureReleaseInProgress = false;
            pressureRetiringProcess = null;
            lastPressureSampleMillis = -1L;
        }
        PRESSURE.observe(0, 0, System.currentTimeMillis());
    }

    static final class Config {
        final URI endpoint;
        final Path runner;
        final Path model;
        final Path directory;
        final ProcessLauncher launcher;
        final ReadinessProbe probe;
        final GpuGuard gpu;
        final String identity;

        Config(URI endpoint, Path runner, Path model, Path directory,
               ProcessLauncher launcher, ReadinessProbe probe, GpuGuard gpu) {
            this(endpoint, runner, model, directory, launcher, probe, gpu,
                    endpoint + "\u001f" + runner + "\u001f" + model + "\u001f" + directory);
        }

        Config(URI endpoint, Path runner, Path model, Path directory,
               ProcessLauncher launcher, ReadinessProbe probe, GpuGuard gpu,
               String identity) {
            this.endpoint = endpoint;
            this.runner = runner;
            this.model = model;
            this.directory = directory;
            this.launcher = launcher;
            this.probe = probe;
            this.gpu = gpu;
            this.identity = identity;
        }

        static Config fromSettings() {
            if (!Settings.isLocalTtsKoboldEnabled()
                    || !"qwen-local".equalsIgnoreCase(Settings.getTtsPrimaryProvider())) return null;
            try {
                URI endpoint = URI.create(Settings.getLocalTtsKoboldEndpoint());
                if (!validLoopbackEndpoint(endpoint)) return null;
                Path root = ProjectPaths.root();
                if (Settings.getLocalTtsKoboldRunner().isBlank()
                        || Settings.getLocalTtsKoboldModel().isBlank()
                        || Settings.getLocalTtsKoboldDirectory().isBlank()
                        || Settings.getLocalTtsKoboldRunnerSha256().isBlank()
                        || Settings.getLocalTtsKoboldModelSha256().isBlank()
                        || Settings.getLocalTtsReferenceSha256().isBlank()) return null;
                Path runner = configuredPath(Settings.getLocalTtsKoboldRunner(), root);
                Path model = configuredPath(Settings.getLocalTtsKoboldModel(), root);
                Path directory = configuredPath(Settings.getLocalTtsKoboldDirectory(), root);
                if (!Files.isRegularFile(runner) || !Files.isRegularFile(model)
                        || directory == null || !Files.isDirectory(directory)
                        || !hashMatches(runner, Settings.getLocalTtsKoboldRunnerSha256())
                        || !hashMatches(model, Settings.getLocalTtsKoboldModelSha256())) return null;
                Path reference = referenceFile();
                if (!Files.isRegularFile(reference) || !hashMatches(reference, Settings.getLocalTtsReferenceSha256())) return null;
                return new Config(endpoint, runner, model, directory, new DefaultLauncher(),
                        new HttpProbe(), new NvidiaGuard(),
                        String.join("\u001f",
                                Settings.getLocalTtsKoboldEndpoint(),
                                Settings.getLocalTtsKoboldRunner(),
                                Settings.getLocalTtsKoboldModel(),
                                Settings.getLocalTtsKoboldDirectory(),
                                Settings.getLocalTtsKoboldRunnerSha256(),
                                Settings.getLocalTtsKoboldModelSha256(),
                                Settings.getLocalTtsReferenceDirectory(),
                                Settings.getLocalTtsReferenceFileName(),
                                Settings.getLocalTtsReferenceSha256()));
            } catch (Exception ignored) {
                return null;
            }
        }

        List<String> command() { return commandFor(runner, model, directory, endpoint, gpu.useGpu()); }

        private static Path referenceFile() {
            return LocalTtsProfile.resolveReferenceFile(Settings.getLocalTtsReferenceFileName());
        }

        private static boolean hashMatches(Path path, String expected) {
            try {
                long size = Files.size(path);
                long modified = Files.getLastModifiedTime(path).toMillis();
                FileStamp cached;
                synchronized (FILE_CACHE_LOCK) {
                    cached = verifiedFiles.get(path);
                }
                if (cached == null || cached.size != size || cached.modified != modified) {
                    // Model hashing may read gigabytes. Never hold the
                    // lifecycle lock while doing I/O; shutdown and speech
                    // admission must remain responsive.
                    cached = readFileStamp(path, size, modified);
                    if (cached == null) return false;
                    long afterSize = Files.size(path);
                    long afterModified = Files.getLastModifiedTime(path).toMillis();
                    if (afterSize != size || afterModified != modified) return false;
                    synchronized (FILE_CACHE_LOCK) {
                        verifiedFiles.put(path, cached);
                    }
                }
                return cached.hash.equalsIgnoreCase(expected.trim());
            } catch (Exception ignored) { return false; }
        }

        private static FileStamp readFileStamp(Path path, long size, long modified) throws Exception {
            HashReader reader = testHashReader;
            if (reader != null) return reader.read(path);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream input = Files.newInputStream(path)) {
                byte[] buffer = new byte[1024 * 1024];
                int count;
                while ((count = input.read(buffer)) >= 0) {
                    if (count > 0) digest.update(buffer, 0, count);
                }
            }
            byte[] bytes = digest.digest();
            StringBuilder actual = new StringBuilder();
            for (byte value : bytes) actual.append(String.format(Locale.ROOT, "%02x", value));
            return new FileStamp(size, modified, actual.toString());
        }

        static boolean hashMatchesForTests(Path path, String expected) {
            return hashMatches(path, expected);
        }


        private static Path configuredPath(String value, Path fallback) {
            if (value == null || value.isBlank()) return fallback;
            Path path = Path.of(value);
            return path.isAbsolute() ? path.normalize() : ProjectPaths.root().resolve(path).normalize();
        }
    }

    private static final class HttpProbe implements ReadinessProbe {
        @Override public boolean ready(URI endpoint) {
            if (!validLoopbackEndpoint(endpoint)) return false;
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(endpoint.getHost(), endpoint.getPort()), 700);
                socket.setSoTimeout(1_200);
                OutputStream output = socket.getOutputStream();
                output.write(("GET /api/extra/version HTTP/1.1\r\nHost: "
                        + endpoint.getHost() + "\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                output.flush();
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                String statusLine = reader.readLine();
                if (statusLine == null || !statusLine.startsWith("HTTP/")) return false;
                String[] fields = statusLine.split("\\s+", 3);
                if (fields.length < 2) return false;
                int status = Integer.parseInt(fields[1]);
                return status >= 200 && status < 300;
            } catch (Exception ignored) {
                return false;
            }
        }
    }

    private static final class NvidiaGuard implements GpuGuard {
        private volatile boolean lastUseGpu;

        @Override public boolean admits() {
            try {
                Process p = new ProcessBuilder("nvidia-smi", "--query-gpu=memory.used,memory.total",
                        "--format=csv,noheader,nounits").redirectErrorStream(true).start();
                if (!p.waitFor(3, TimeUnit.SECONDS)) { p.destroyForcibly(); lastUseGpu = false; return true; }
                if (p.exitValue() != 0) { lastUseGpu = false; return true; }
                String line = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
                        .lines().findFirst().orElse("");
                String[] values = line.split(",");
                if (values.length < 2) { lastUseGpu = false; return true; }
                double used = Double.parseDouble(values[0].trim());
                double total = Double.parseDouble(values[1].trim());
                lastUseGpu = total > 0 && used / total < 0.95;
                return true;
            } catch (Exception ignored) {
                // Explicit qwen-local may run CPU-only on machines without
                // NVIDIA tooling; KoboldCpp then uses its normal CPU path.
                lastUseGpu = false;
                return true;
            }
        }

        @Override public boolean useGpu() { return lastUseGpu; }
    }

    private static final class DefaultLauncher implements ProcessLauncher {
        static String readHandshakeLine(Process bootstrap, BufferedReader output, long timeoutMillis)
                throws Exception {
            CompletableFuture<String> firstLine = new CompletableFuture<>();
            Thread reader = new Thread(() -> {
                try { firstLine.complete(output.readLine()); }
                catch (Exception failure) { firstLine.completeExceptionally(failure); }
            }, "ciel-qwen-runner-handshake");
            reader.setDaemon(true);
            reader.start();
            try {
                return firstLine.get(timeoutMillis, TimeUnit.MILLISECONDS);
            } catch (TimeoutException timeout) {
                if (bootstrap.isAlive()) bootstrap.destroyForcibly();
                throw new IllegalStateException("hidden-launch-timeout", timeout);
            } catch (ExecutionException failure) {
                throw new IllegalStateException("hidden-launch-handshake-failed", failure.getCause());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("hidden-launch-interrupted", interrupted);
            }
        }

        @Override public ProcessHandleLike launch(List<String> command, Path workingDirectory) throws Exception {
            if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
                String pythonw = ProjectPaths.pythonBackgroundExecutable();
                if (!pythonw.toLowerCase(Locale.ROOT).endsWith("pythonw.exe")) {
                    throw new IllegalStateException("windowless-pythonw-unavailable");
                }
                String script = WINDOWS_SUPERVISOR_SCRIPT;
                List<String> wrapped = new ArrayList<>();
                wrapped.add(pythonw); wrapped.add("-c"); wrapped.add(script);
                wrapped.add(workingDirectory.toString());
                wrapped.add(Long.toString(ProcessHandle.current().pid()));
                wrapped.add(Long.toString(ProcessHandle.current().info().startInstant()
                        .map(java.time.Instant::toEpochMilli).orElse(-1L)));
                wrapped.addAll(command);
                Process bootstrap = new ProcessBuilder(wrapped).redirectError(ProcessBuilder.Redirect.DISCARD).start();
                BufferedReader output = new BufferedReader(new InputStreamReader(
                        bootstrap.getInputStream(), StandardCharsets.UTF_8));
                try {
                    String line = readHandshakeLine(bootstrap, output, 5_000L);
                    if (line == null || line.isBlank())
                        throw new IllegalStateException("hidden-launch-no-pid");
                    String[] pids = line.trim().split("\\s+");
                    if (pids.length != 2) throw new IllegalStateException("hidden-launch-invalid-ownership");
                    long supervisorPid;
                    long childPid;
                    try {
                        supervisorPid = Long.parseLong(pids[0]);
                        childPid = Long.parseLong(pids[1]);
                    } catch (NumberFormatException malformed) {
                        throw new IllegalStateException("hidden-launch-invalid-ownership", malformed);
                    }
                    ProcessHandle bootstrapHandle = bootstrap.toHandle();
                    ProcessHandle supervisor = ProcessHandle.of(supervisorPid).orElseThrow(
                            () -> new IllegalStateException("hidden-launch-supervisor-missing"));
                    Path bootstrapPath = Path.of(pythonw).toAbsolutePath().normalize();
                    Path supervisorPath = supervisor.info().command().map(Path::of)
                            .map(Path::toAbsolutePath).map(Path::normalize).orElse(null);
                    boolean directSupervisor = supervisorPid == bootstrap.pid();
                    String supervisorName = supervisorPath == null ? ""
                            : supervisorPath.getFileName().toString();
                    boolean pythonSupervisor = supervisorName.equalsIgnoreCase("python.exe")
                            || supervisorName.equalsIgnoreCase("pythonw.exe");
                    boolean wrappedSupervisor = !directSupervisor
                            && supervisor.parent().map(ProcessHandle::pid).orElse(-1L) == bootstrap.pid()
                            && supervisorPath != null && pythonSupervisor
                            && (bootstrapPath.getFileName().toString().equalsIgnoreCase(supervisorName)
                                    || bootstrapPath.getFileName().toString().equalsIgnoreCase("pythonw.exe"));
                    if (!directSupervisor && !wrappedSupervisor)
                        throw new IllegalStateException("hidden-launch-supervisor-unrelated");
                    ProcessHandle child = ProcessHandle.of(childPid).orElseThrow(
                            () -> new IllegalStateException("hidden-launch-child-missing"));
                    String expectedExecutable = Path.of(command.get(0)).getFileName().toString();
                    String actualExecutable = child.info().command()
                            .map(Path::of).map(Path::getFileName).map(Path::toString).orElse("");
                    long parentPid = child.parent().map(ProcessHandle::pid).orElse(-1L);
                    if (!supervisor.isAlive() || !child.isAlive()
                            || parentPid != supervisor.pid()
                            || !actualExecutable.equalsIgnoreCase(expectedExecutable)
                            || childPid != child.pid()) {
                        throw new IllegalStateException("hidden-launch-child-not-owned:" + parentPid
                                + ":" + supervisor.pid() + ":" + actualExecutable + ":" + expectedExecutable);
                    }
                    return new SupervisorHandle(bootstrapHandle, supervisor, child);
                } catch (Exception failure) {
                    if (bootstrap.isAlive()) bootstrap.destroyForcibly();
                    // The reader owns the blocking pipe read. Do not close its
                    // BufferedReader from this thread while it may hold the
                    // read lock; process termination releases the pipe.
                    throw failure;
                }
            }
            Process process = new ProcessBuilder(command).directory(workingDirectory.toFile())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            return new Handle(process.toHandle());
        }
    }

    private record Handle(ProcessHandle process) implements ProcessHandleLike {
        @Override public boolean isAlive() { return process.isAlive(); }
        @Override public void destroy() { process.destroy(); }
        @Override public void destroyTree() {
            List<ProcessHandle> descendants = process.descendants().toList();
            descendants.forEach(ProcessHandle::destroy);
            process.destroy();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (System.nanoTime() < deadline && process.isAlive()) {
                try { Thread.sleep(50L); } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (process.isAlive()) process.destroyForcibly();
            for (ProcessHandle child : descendants) {
                if (child.isAlive()) child.destroyForcibly();
            }
        }
    }

    /** Exact supervisor/child pair returned by the Windows bootstrap. */
    private static final class SupervisorHandle implements ProcessHandleLike {
        private final ProcessHandle bootstrap;
        private final ProcessHandle supervisor;
        private final ProcessHandle child;

        private SupervisorHandle(ProcessHandle bootstrap, ProcessHandle supervisor, ProcessHandle child) {
            this.bootstrap = bootstrap;
            this.supervisor = supervisor;
            this.child = child;
        }

        @Override public boolean isAlive() {
            return supervisor.isAlive() && child.isAlive()
                    && (bootstrap.pid() == supervisor.pid() || bootstrap.isAlive());
        }

        @Override public void destroy() { destroyTree(); }

        @Override public void destroyTree() {
            // The child PID was emitted by the supervisor that created it and
            // is never discovered by name or adopted from a listener.  Stop
            // that exact child first, then the supervisor. The supervisor's
            // cooperative cleanup handles owner loss; hard supervisor loss is
            // deliberately left to the host-specific acceptance gate.
            if (child.isAlive()) child.destroy();
            waitFor(child);
            if (child.isAlive()) child.destroyForcibly();
            if (supervisor.isAlive()) supervisor.destroy();
            waitFor(supervisor);
            if (supervisor.isAlive()) supervisor.destroyForcibly();
            if (child.isAlive()) child.destroyForcibly();
            if (bootstrap.pid() != supervisor.pid() && bootstrap.isAlive()) bootstrap.destroy();
            waitFor(bootstrap);
            if (bootstrap.pid() != supervisor.pid() && bootstrap.isAlive()) bootstrap.destroyForcibly();
        }

        private static void waitFor(ProcessHandle process) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (process.isAlive() && System.nanoTime() < deadline) {
                try { Thread.sleep(50L); } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }
}
