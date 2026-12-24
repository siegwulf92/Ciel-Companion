package com.cielcompanion.service;

import com.cielcompanion.util.ProjectPaths;
import java.io.BufferedReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.net.URI;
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
        require(script.contains("child.terminate()") && script.contains("child.kill()"),
                "supervisor must clean its own child without a blanket process kill");
        require(script.contains("print(os.getpid(),flush=True)"),
                "launcher must return the supervisor identity, not an unowned child PID");

        Class<?> launcherType = Class.forName(
                "com.cielcompanion.service.KoboldLocalTtsManager$DefaultLauncher");
        Constructor<?> constructor = launcherType.getDeclaredConstructor();
        constructor.setAccessible(true);
        Object launcher = constructor.newInstance();
        System.setProperty("ciel.python", "C:\\Ciel Companion\\.venv\\Scripts\\python.exe");
        Method launch = launcherType.getDeclaredMethod("launch", List.class, Path.class);
        launch.setAccessible(true);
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
        Process owner = new ProcessBuilder("powershell.exe", "-NoProfile", "-Command",
                "Start-Sleep -Seconds 30").start();
        Process supervisor = new ProcessBuilder(ProjectPaths.pythonBackgroundExecutable(), "-c", script,
                ".", Long.toString(owner.pid()),
                Long.toString(owner.info().startInstant().map(java.time.Instant::toEpochMilli).orElse(-1L)),
                "cmd.exe", "/c", "powershell.exe", "-NoProfile", "-Command", "Start-Sleep -Seconds 30")
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(
                supervisor.getInputStream(), StandardCharsets.UTF_8))) {
            require(lines.readLine() != null, "owner-loss fixture supervisor must publish its PID");
            owner.destroyForcibly();
            require(owner.waitFor(2, java.util.concurrent.TimeUnit.SECONDS),
                    "owner-loss fixture must actually terminate its owner");
            require(supervisor.waitFor(5, java.util.concurrent.TimeUnit.SECONDS),
                    "supervisor must stop and clean its child after exact owner exit");
        } finally {
            if (owner.isAlive()) owner.destroyForcibly();
            if (supervisor.isAlive()) supervisor.destroyForcibly();
        }
        System.out.println("Kobold lifecycle regression passed: supervisor identity, PID-reuse fence, foreign endpoint rejection, cleanup and restart.");
    }
}
