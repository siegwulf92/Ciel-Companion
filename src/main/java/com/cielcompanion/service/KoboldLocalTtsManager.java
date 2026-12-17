package com.cielcompanion.service;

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
    private static final long RETRY_MIN_NANOS = Duration.ofSeconds(5).toNanos();
    private static final long RETRY_MAX_NANOS = Duration.ofMinutes(1).toNanos();
    private static final long READY_TIMEOUT_MILLIS = 30_000L;
    private static ProcessHandleLike managedProcess;
    private static long nextAttemptNanos;
    private static long retryNanos = RETRY_MIN_NANOS;
    private static boolean startInFlight;
    private static final Map<Path, FileStamp> verifiedFiles = new HashMap<>();

    private record FileStamp(long size, long modified, String hash) {}

    private KoboldLocalTtsManager() {}

    /** Starts or reattaches the configured helper without creating duplicates. */
    public static boolean ensureReady() {
        Config config = Config.fromSettings();
        if (config == null) return false;
        synchronized (LOCK) {
            if (managedProcess != null && !managedProcess.isAlive()) managedProcess = null;
            // A healthy port is not enough: it may belong to another model,
            // another user's service, or a stale helper.  Only a process this
            // manager started may satisfy readiness.  The requestReady path
            // deliberately refuses an unowned listener and falls back.
            boolean endpointReady = config.probe.ready(config.endpoint);
            if (acceptsReady(managedProcess != null && managedProcess.isAlive(), endpointReady)) {
                retryNanos = RETRY_MIN_NANOS;
                return true;
            }
            if (endpointReady) return false;
            long now = System.nanoTime();
            if (now < nextAttemptNanos || !config.gpu.admits()) return false;
            if (managedProcess != null && managedProcess.isAlive()) return false;
            try {
                managedProcess = config.launcher.launch(config.command(), config.directory);
                long deadline = System.currentTimeMillis() + READY_TIMEOUT_MILLIS;
                while (System.currentTimeMillis() < deadline) {
                    if (config.probe.ready(config.endpoint)) {
                        retryNanos = RETRY_MIN_NANOS;
                        nextAttemptNanos = 0L;
                        return true;
                    }
                    if (managedProcess == null || !managedProcess.isAlive()) break;
                    Thread.sleep(250L);
                }
            } catch (Exception ignored) {
                // The caller owns provider fallback; never turn a helper fault
                // into a speech failure or a visible retry loop.
            }
            if (managedProcess != null && managedProcess.isAlive()) managedProcess.destroyTree();
            managedProcess = null;
            nextAttemptNanos = System.nanoTime() + retryNanos;
            retryNanos = Math.min(RETRY_MAX_NANOS, retryNanos * 2L);
            return false;
        }
    }

    /** Non-blocking speech-path entry point; cold start and crash recovery run off the speech executor. */
    public static boolean requestReady() {
        Config config = Config.fromSettings();
        if (config == null) {
            shutdown();
            return false;
        }
        synchronized (LOCK) {
            if (managedProcess != null && managedProcess.isAlive() && config.probe.ready(config.endpoint)) return true;
            // A healthy endpoint that we did not launch is never trusted: it
            // may be another model or another user's service on this port.
            if (config.probe.ready(config.endpoint) || startInFlight || System.nanoTime() < nextAttemptNanos) return false;
            startInFlight = true;
        }
        STARTER.execute(() -> {
            try { ensureReady(); }
            finally { synchronized (LOCK) { startInFlight = false; } }
        });
        return false;
    }

    /** Stops only a process this manager launched; never touches an unowned listener. */
    public static void shutdown() {
        synchronized (LOCK) {
            if (managedProcess != null && managedProcess.isAlive()) managedProcess.destroyTree();
            managedProcess = null;
            startInFlight = false;
        }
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

    static void resetForTests() {
        synchronized (LOCK) {
            managedProcess = null;
            nextAttemptNanos = 0L;
            retryNanos = RETRY_MIN_NANOS;
            startInFlight = false;
            verifiedFiles.clear();
        }
    }

    private static final class Config {
        final URI endpoint;
        final Path runner;
        final Path model;
        final Path directory;
        final ProcessLauncher launcher;
        final ReadinessProbe probe;
        final GpuGuard gpu;

        Config(URI endpoint, Path runner, Path model, Path directory,
               ProcessLauncher launcher, ReadinessProbe probe, GpuGuard gpu) {
            this.endpoint = endpoint;
            this.runner = runner;
            this.model = model;
            this.directory = directory;
            this.launcher = launcher;
            this.probe = probe;
            this.gpu = gpu;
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
                        new HttpProbe(), new NvidiaGuard());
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
                synchronized (LOCK) {
                    FileStamp cached = verifiedFiles.get(path);
                    if (cached == null || cached.size != size || cached.modified != modified) {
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
                        cached = new FileStamp(size, modified, actual.toString());
                        verifiedFiles.put(path, cached);
                    }
                    return cached.hash.equalsIgnoreCase(expected.trim());
                }
            } catch (Exception ignored) { return false; }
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
        @Override public ProcessHandleLike launch(List<String> command, Path workingDirectory) throws Exception {
            if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
                String pythonw = ProjectPaths.pythonBackgroundExecutable();
                if (!pythonw.toLowerCase(Locale.ROOT).endsWith("pythonw.exe")) {
                    throw new IllegalStateException("windowless-pythonw-unavailable");
                }
                String script = "import subprocess,sys; p=subprocess.Popen(sys.argv[2:],cwd=sys.argv[1]," 
                        + "creationflags=0x08000000,stdin=subprocess.DEVNULL,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL); print(p.pid,flush=True)";
                List<String> wrapped = new ArrayList<>();
                wrapped.add(pythonw); wrapped.add("-c"); wrapped.add(script);
                wrapped.add(workingDirectory.toString()); wrapped.addAll(command);
                Process bootstrap = new ProcessBuilder(wrapped).redirectError(ProcessBuilder.Redirect.DISCARD).start();
                if (!bootstrap.waitFor(5, TimeUnit.SECONDS)) { bootstrap.destroyForcibly(); throw new IllegalStateException("hidden-launch-timeout"); }
                String output = new String(bootstrap.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
                if (output.isBlank()) throw new IllegalStateException("hidden-launch-no-pid");
                long pid = Long.parseLong(output.lines().findFirst().orElseThrow());
                return new Handle(ProcessHandle.of(pid).orElseThrow());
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
}
