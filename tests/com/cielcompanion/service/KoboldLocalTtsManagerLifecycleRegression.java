package com.cielcompanion.service;

import com.cielcompanion.util.ProjectPaths;
import java.io.BufferedReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.net.URI;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Hardware-free lifecycle check using a harmless owned Windows child. */
public final class KoboldLocalTtsManagerLifecycleRegression {
    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        String script = KoboldLocalTtsManager.windowsSupervisorScriptForTests();
        require(script.contains("GetProcessTimes") && script.contains("owner_alive"),
                "supervisor must verify the exact owner process, not a detached parent relationship");
        require(script.contains("OpenProcess") && script.contains("owner_start"),
                "supervisor must reject a reused owner PID");
        require(KoboldLocalTtsManager.validLoopbackEndpoint(URI.create("http://127.0.0.1:5119")),
                "approved loopback endpoint must remain valid");
        require(!KoboldLocalTtsManager.validLoopbackEndpoint(URI.create("http://0.0.0.0:5119")),
                "wildcard listener must not be treated as an owned endpoint");
        require(script.contains("CreateJobObjectW") && script.contains("KILL_ON_JOB_CLOSE"),
                "supervisor must own the child with a kill-on-close job");
        require(script.contains("CREATE_SUSPENDED") && script.contains("AssignProcessToJobObject")
                        && script.contains("ResumeThread"),
                "supervisor must assign before resume and fail closed on launch errors");
        require(script.contains("ResumeThread.restype=wt.DWORD"),
                "ResumeThread failure sentinel must be interpreted as an unsigned Win32 DWORD");
        require(script.contains("bootstrap_alive") && script.contains("process_start"),
                "wrapped pythonw supervisor must fence its exact parent start identity");
        require(script.contains("TerminateProcess(pi.process,1)") && script.contains("CloseHandle(job)"),
                "supervisor must clean exact child/job handles on failure and exit");
        require((script.contains("owner_start >= 0") || script.contains("owner_start>=0"))
                        && script.contains("==owner_start"),
                "unknown or reused owner timestamps must fail closed");
        require(!script.contains("<=2000") && !script.contains("owner_start < 0"),
                "owner identity must not use a tolerance or accept unknown start time");
        require(script.contains("str(os.getpid())+' '+str(pi.pid)"),
                "launcher must return both exact supervisor and child identities");

        Class<?> launcherType = Class.forName(
                "com.cielcompanion.service.KoboldLocalTtsManager$DefaultLauncher");
        Constructor<?> constructor = launcherType.getDeclaredConstructor();
        constructor.setAccessible(true);
        Object launcher = constructor.newInstance();
        System.setProperty("ciel.python", "C:\\Ciel Companion\\.venv\\Scripts\\python.exe");
        Method launch = launcherType.getDeclaredMethod("launch", List.class, Path.class);
        launch.setAccessible(true);
        Method readHandshake = launcherType.getDeclaredMethod("readHandshakeLine",
                Process.class, BufferedReader.class, long.class);
        readHandshake.setAccessible(true);
        KoboldLocalTtsManager.ProcessHandleLike handle =
                (KoboldLocalTtsManager.ProcessHandleLike) launch.invoke(
                        launcher,
                        List.of("cmd.exe", "/c", "powershell.exe", "-NoProfile", "-Command", "Start-Sleep -Seconds 30"),
                        Path.of("."));
        try {
            require(handle.isAlive(), "owned supervisor should remain alive while child runs");
        } finally {
            handle.destroyTree();
        }
        long deadline = System.nanoTime() + 3_000_000_000L;
        while (handle.isAlive() && System.nanoTime() < deadline) Thread.sleep(50L);
        require(!handle.isAlive(), "owned supervisor must stop on normal Ciel cleanup");
        KoboldLocalTtsManager.ProcessHandleLike restarted = (KoboldLocalTtsManager.ProcessHandleLike) launch.invoke(
                launcher,
                List.of("cmd.exe", "/c", "powershell.exe", "-NoProfile", "-Command", "Start-Sleep -Seconds 30"),
                Path.of("."));
        try {
            require(restarted.isAlive(), "normal restart must create a fresh owned supervisor");
        } finally {
            restarted.destroyTree();
        }

        for (String fragment : new String[] {"123 ", ""}) {
            Process partial = new ProcessBuilder(System.getProperty("ciel.python"), "-c",
                    "import sys,time;sys.stdout.write(" + quotePython(fragment)
                            + ");sys.stdout.flush();time.sleep(30)").start();
            BufferedReader partialOutput = new BufferedReader(new InputStreamReader(
                    partial.getInputStream(), StandardCharsets.UTF_8));
            long started = System.nanoTime();
            try {
                readHandshake.invoke(null, partial, partialOutput, 300L);
                throw new AssertionError("partial or missing handshake must time out");
            } catch (java.lang.reflect.InvocationTargetException expected) {
                require(expected.getCause() instanceof IllegalStateException,
                        "partial or missing handshake must fail as a bounded launch error");
            } finally {
                if (partial.isAlive()) partial.destroyForcibly();
            }
            require(System.nanoTime() - started < 2_000_000_000L,
                    "partial or missing handshake must not block the caller");
            require(partial.waitFor(2, java.util.concurrent.TimeUnit.SECONDS),
                    "timed-out handshake process must be terminated");
        }
        Process owner = new ProcessBuilder("powershell.exe", "-NoProfile", "-Command",
                "Start-Sleep -Seconds 30").start();
        Process supervisor = new ProcessBuilder(ProjectPaths.pythonBackgroundExecutable(), "-c", script,
                ".", Long.toString(owner.pid()),
                Long.toString(owner.info().startInstant().map(java.time.Instant::toEpochMilli).orElse(-1L)),
                "cmd.exe", "/c", "powershell.exe", "-NoProfile", "-Command", "Start-Sleep -Seconds 30")
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(
                supervisor.getInputStream(), StandardCharsets.UTF_8))) {
            String[] ids = lines.readLine().trim().split("\\s+");
            require(ids.length == 2, "owner-loss fixture supervisor must publish supervisor and child PIDs");
            long childPid = Long.parseLong(ids[1]);
            owner.destroyForcibly();
            require(owner.waitFor(2, java.util.concurrent.TimeUnit.SECONDS),
                    "owner-loss fixture must actually terminate its owner");
            require(supervisor.waitFor(5, java.util.concurrent.TimeUnit.SECONDS),
                    "supervisor must stop and clean its child after exact owner exit");
            Thread.sleep(250L);
            require(!ProcessHandle.of(childPid).map(ProcessHandle::isAlive).orElse(false),
                    "owner-loss supervisor must not orphan the exact child it launched");
        } finally {
            if (owner.isAlive()) owner.destroyForcibly();
            if (supervisor.isAlive()) supervisor.destroyForcibly();
        }

        Process earlyOwner = new ProcessBuilder("powershell.exe", "-NoProfile", "-Command",
                "Start-Sleep -Seconds 30").start();
        long earlyPid = earlyOwner.pid();
        long earlyStart = earlyOwner.info().startInstant()
                .map(java.time.Instant::toEpochMilli).orElse(-1L);
        earlyOwner.destroyForcibly();
        require(earlyOwner.waitFor(2, java.util.concurrent.TimeUnit.SECONDS),
                "early-owner fixture must terminate before bootstrap launch");
        Process earlySupervisor = new ProcessBuilder(ProjectPaths.pythonBackgroundExecutable(), "-c", script,
                ".", Long.toString(earlyPid), Long.toString(earlyStart),
                "cmd.exe", "/c", "powershell.exe", "-NoProfile", "-Command", "Start-Sleep -Seconds 30")
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            require(earlySupervisor.waitFor(3, java.util.concurrent.TimeUnit.SECONDS),
                    "dead owner must fail before creating a child");
            require(earlySupervisor.getInputStream().readAllBytes().length == 0,
                    "dead-owner bootstrap must not publish a child identity");
        } finally {
            if (earlySupervisor.isAlive()) earlySupervisor.destroyForcibly();
        }

        int port;
        try (ServerSocket reserved = new ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())) {
            port = reserved.getLocalPort();
        }
        Process portOwner = new ProcessBuilder("powershell.exe", "-NoProfile", "-Command",
                "Start-Sleep -Seconds 30").start();
        String listener = "import socket,time;s=socket.socket();s.setsockopt(socket.SOL_SOCKET,socket.SO_REUSEADDR,1);s.bind(('127.0.0.1',"
                + port + "));s.listen(1);time.sleep(30)";
        Process portSupervisor = new ProcessBuilder(ProjectPaths.pythonBackgroundExecutable(), "-c", script,
                ".", Long.toString(portOwner.pid()),
                Long.toString(portOwner.info().startInstant().map(java.time.Instant::toEpochMilli).orElse(-1L)),
                ProjectPaths.pythonBackgroundExecutable(), "-c", listener)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(
                portSupervisor.getInputStream(), StandardCharsets.UTF_8))) {
            String[] ids = lines.readLine().trim().split("\\s+");
            require(ids.length == 2, "port fixture supervisor must publish exact identities");
            long supervisorPid = Long.parseLong(ids[0]);
            long childPid = Long.parseLong(ids[1]);
            boolean listening = false;
            long listenDeadline = System.nanoTime() + 3_000_000_000L;
            while (!listening && System.nanoTime() < listenDeadline) {
                try (Socket socket = new Socket()) {
                    socket.connect(new InetSocketAddress("127.0.0.1", port), 100);
                    listening = true;
                } catch (java.io.IOException ignored) {
                    Thread.sleep(50L);
                }
            }
            require(listening, "owned child must bind the requested loopback port before owner loss");
            Process foreign = new ProcessBuilder("powershell.exe", "-NoProfile", "-Command",
                    "Start-Sleep -Seconds 30").start();
            try {
                require(ProcessHandle.of(supervisorPid).map(ProcessHandle::isAlive).orElse(false),
                        "direct supervisor-death fixture must expose a live supervisor");
                ProcessHandle.of(supervisorPid).orElseThrow().destroyForcibly();
                require(!ProcessHandle.of(supervisorPid).map(ProcessHandle::isAlive).orElse(false),
                        "direct supervisor-death fixture must terminate the exact supervisor");
                require(portSupervisor.waitFor(5, java.util.concurrent.TimeUnit.SECONDS),
                        "bootstrap wrapper must exit after its supervisor child dies");
                Thread.sleep(250L);
                require(!ProcessHandle.of(childPid).map(ProcessHandle::isAlive).orElse(false),
                        "job close on direct supervisor death must reap the exact child");
                require(foreign.isAlive(),
                        "direct supervisor cleanup must leave an unrelated process alive");
            } finally {
                if (foreign.isAlive()) foreign.destroyForcibly();
            }
            boolean rebound = false;
            long rebindDeadline = System.nanoTime() + 5_000_000_000L;
            while (!rebound && System.nanoTime() < rebindDeadline) {
                try (ServerSocket socket = new ServerSocket()) {
                    socket.bind(new InetSocketAddress("127.0.0.1", port));
                    rebound = true;
                } catch (java.net.BindException stillBound) {
                    Thread.sleep(50L);
                }
            }
            require(rebound, "exact child port must be released before a fresh owner can bind");
        } finally {
            if (portOwner.isAlive()) portOwner.destroyForcibly();
            if (portSupervisor.isAlive()) portSupervisor.destroyForcibly();
        }

        runWrappedBootstrapDeathFixture(script);
        System.out.println("Kobold lifecycle regression passed: supervisor identity, PID-reuse fence, job-owned cleanup, restart and post-owner-loss port release.");
    }

    private static String quotePython(String value) {
        return "'" + value.replace("'", "\\'") + "'";
    }

    private static void runWrappedBootstrapDeathFixture(String script) throws Exception {
        int port;
        try (ServerSocket reserved = new ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())) {
            port = reserved.getLocalPort();
        }
        Process owner = new ProcessBuilder("powershell.exe", "-NoProfile", "-Command",
                "Start-Sleep -Seconds 30").start();
        Process foreign = new ProcessBuilder("powershell.exe", "-NoProfile", "-Command",
                "Start-Sleep -Seconds 30").start();
        String listener = "import socket,time;s=socket.socket();s.setsockopt(socket.SOL_SOCKET,socket.SO_REUSEADDR,1);s.bind(('127.0.0.1',"
                + port + "));s.listen(1);time.sleep(30)";
        Process wrapper = new ProcessBuilder(ProjectPaths.pythonBackgroundExecutable(), "-c", script,
                ".", Long.toString(owner.pid()),
                Long.toString(owner.info().startInstant().map(java.time.Instant::toEpochMilli).orElse(-1L)),
                ProjectPaths.pythonBackgroundExecutable(), "-c", listener)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(
                wrapper.getInputStream(), StandardCharsets.UTF_8))) {
            String[] ids = lines.readLine().trim().split("\\s+");
            require(ids.length == 2, "wrapped-death fixture must publish exact identities");
            long supervisorPid = Long.parseLong(ids[0]);
            long childPid = Long.parseLong(ids[1]);
            boolean listening = false;
            long deadline = System.nanoTime() + 3_000_000_000L;
            while (!listening && System.nanoTime() < deadline) {
                try (Socket socket = new Socket()) {
                    socket.connect(new InetSocketAddress("127.0.0.1", port), 100);
                    listening = true;
                } catch (java.io.IOException ignored) { Thread.sleep(50L); }
            }
            require(listening, "wrapped-death fixture child must bind before wrapper death");
            wrapper.destroyForcibly();
            require(wrapper.waitFor(2, java.util.concurrent.TimeUnit.SECONDS),
                    "wrapped bootstrap must terminate when explicitly killed");
            require(ProcessHandle.of(supervisorPid).map(p -> p.onExit()).orElseThrow()
                    .get(5, java.util.concurrent.TimeUnit.SECONDS) != null,
                    "wrapped supervisor must exit after its bootstrap parent dies");
            Thread.sleep(250L);
            require(!ProcessHandle.of(childPid).map(ProcessHandle::isAlive).orElse(false),
                    "wrapped bootstrap death must close the supervisor job and reap its child");
            require(foreign.isAlive(), "wrapped bootstrap cleanup must leave foreign process alive");
            try (ServerSocket rebound = new ServerSocket()) {
                rebound.bind(new InetSocketAddress("127.0.0.1", port));
            }
        } finally {
            if (owner.isAlive()) owner.destroyForcibly();
            if (foreign.isAlive()) foreign.destroyForcibly();
            if (wrapper.isAlive()) wrapper.destroyForcibly();
        }
    }
}
