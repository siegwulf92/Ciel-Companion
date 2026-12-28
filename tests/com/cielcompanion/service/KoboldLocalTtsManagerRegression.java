package com.cielcompanion.service;

import com.sun.net.httpserver.HttpServer;

import java.net.InetSocketAddress;
import java.net.URI;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Focused policy/readiness checks for the opt-in local Qwen lifecycle. */
public final class KoboldLocalTtsManagerRegression {
    public static void main(String[] args) throws Exception {
        if (!KoboldLocalTtsManager.validLoopbackEndpoint(URI.create("http://127.0.0.1:5119"))) {
            throw new AssertionError("loopback endpoint rejected");
        }
        if (KoboldLocalTtsManager.acceptsReady(false, true)
                || !KoboldLocalTtsManager.acceptsReady(true, true)
                || KoboldLocalTtsManager.acceptsReady(true, false)) {
            throw new AssertionError("unowned or dead listener was trusted as ready");
        }
        for (String value : new String[]{"http://0.0.0.0:5119", "http://192.0.2.10:5119", "https://127.0.0.1:5119"}) {
            if (KoboldLocalTtsManager.validLoopbackEndpoint(URI.create(value))) {
                throw new AssertionError("unsafe endpoint accepted: " + value);
            }
        }

        Path runner = Path.of("C:\\qwen\\koboldcpp.exe");
        Path model = Path.of("C:\\qwen\\model.gguf");
        List<String> command = KoboldLocalTtsManager.commandFor(runner, model,
                URI.create("http://127.0.0.1:5119"));
        String joined = String.join(" ", command);
        if (!joined.contains("--host 127.0.0.1") || !joined.contains("--port 5119")
                || joined.contains("0.0.0.0")) {
            throw new AssertionError("runner command was not loopback pinned: " + joined);
        }
        List<String> cpuCommand = KoboldLocalTtsManager.commandFor(runner, model, model.getParent(),
                URI.create("http://127.0.0.1:5119"), false);
        if (cpuCommand.contains("--ttsgpu")) throw new AssertionError("CPU mode still requested GPU");

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/extra/version", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().close();
        });
        server.start();
        URI ready = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        if (!KoboldLocalTtsManager.probeForTests(ready)) throw new AssertionError("healthy helper not detected");
        server.stop(0);
        if (KoboldLocalTtsManager.probeForTests(ready)) throw new AssertionError("dead helper still reported ready");

        // The old Breeze cache remains on disk, but a Qwen-primary route is
        // decided before the cache layer; this source-level guard is intentional.
        String speech = Files.readString(Path.of("src/main/java/com/cielcompanion/service/SpeechService.java"));
        String manager = Files.readString(Path.of("src/main/java/com/cielcompanion/service/KoboldLocalTtsManager.java"));
        if (manager.contains("Files.readAllBytes(path)") || !manager.contains("new byte[1024 * 1024]")) {
            throw new AssertionError("model hashing is not bounded-memory");
        }
        if (!speech.contains("!qwenLocalPrimary && !localSuccess && BreezeSpeechService.isAvailable()")) {
            throw new AssertionError("Qwen primary can still enter Breeze cache path");
        }
        if (!speech.contains("!qwenLocalPrimary && !localSuccess && !breezeSuccess && Settings.isLocalTtsFallbackBeforeAzure()")) {
            throw new AssertionError("Qwen primary can still select SAPI before Azure");
        }
        if (!speech.contains("!qwenLocalPrimary && !breezeSuccess && !azureSuccess")) {
            throw new AssertionError("Qwen primary can still enter generated Breeze fallback");
        }
        if (!speech.contains("KoboldLocalTtsManager.warmAsync()")) {
            throw new AssertionError("startup does not schedule non-blocking Qwen warm-up");
        }
        asyncPositivePathRegression();
        hashDoesNotHoldLifecycleLock();
        staleReadyRecoveryRegression();
        healthyExpiryKeepsOwnedRunnerWarm();
        concurrentRefreshKeepsOwnedRunnerWarm();
        supervisorRecoversWithoutSpeech();
        concurrencyRegression();
        prewarmYieldsToActiveCommentary();
        pressurePolicyRegression();
        pressureLeaseConcurrencyRegression();
        pressureRetiringProcessRegression();
        long prewarmBudget = KoboldLocalTtsService.backgroundReadTimeoutMillisForTests("ア".repeat(72));
        if (prewarmBudget < 120_000L || prewarmBudget > 180_000L) {
            throw new AssertionError("slow fixed-line prewarm budget is not bounded: " + prewarmBudget);
        }
        String localTts = Files.readString(Path.of("src/main/java/com/cielcompanion/service/KoboldLocalTtsService.java"));
        String speechService = Files.readString(Path.of("src/main/java/com/cielcompanion/service/SpeechService.java"));
        if (!localTts.contains("prewarm yielded reason=speech-active")
                || !localTts.contains("renderer-cancellation-unconfirmed cooldown_s=30")
                || !localTts.contains("Math.min(remainingNanos, TimeUnit.MILLISECONDS.toNanos(250))")
                || !speechService.contains("public static boolean hasPendingSpeechWork()")) {
            throw new AssertionError("prewarm does not yield promptly to active commentary");
        }
        System.out.println("Kobold local TTS manager regression passed");
    }

    private static void pressurePolicyRegression() {
        if (!KoboldLocalTtsManager.shouldHoldWarmupForPressure(true, true, false, false)
                || KoboldLocalTtsManager.shouldHoldWarmupForPressure(true, true, true, false)
                || KoboldLocalTtsManager.shouldHoldWarmupForPressure(true, true, false, true)
                || !KoboldLocalTtsManager.shouldHoldWarmupForPressure(false, true, false, false)) {
            throw new AssertionError("pressure warm-up gate ignored lifecycle or synthesis fences");
        }
        long clearSince = 1_000_000L;
        if (KoboldLocalTtsManager.pressureRecoveryReady(true, true, clearSince + 59_999L, clearSince)
                || !KoboldLocalTtsManager.pressureRecoveryReady(true, true, clearSince + 60_000L, clearSince)
                || KoboldLocalTtsManager.pressureRecoveryReady(false, true, clearSince, clearSince)
                || KoboldLocalTtsManager.pressureRecoveryReady(true, false, clearSince + 60_000L, clearSince)) {
            throw new AssertionError("pressure recovery hysteresis is not bounded and fail-closed");
        }
        if (!KoboldLocalTtsManager.shouldReleaseForPressure(true, true, false, false, true)
                || !KoboldLocalTtsManager.shouldReleaseForPressure(false, true, false, false, true)) {
            throw new AssertionError("sustained pressure did not release an idle owned renderer");
        }
        if (KoboldLocalTtsManager.shouldReleaseForPressure(true, false, false, false, true)
                || KoboldLocalTtsManager.shouldReleaseForPressure(true, true, true, false, true)
                || KoboldLocalTtsManager.shouldReleaseForPressure(true, true, false, true, true)
                || KoboldLocalTtsManager.shouldReleaseForPressure(true, true, false, false, false)) {
            throw new AssertionError("pressure policy unloaded outside its ownership or speech fence");
        }
    }

    private static void pressureLeaseConcurrencyRegression() throws Exception {
        AtomicInteger launches = new AtomicInteger();
        AtomicReference<FakeProcess> processRef = new AtomicReference<>();
        AtomicBoolean endpointUp = new AtomicBoolean();
        KoboldLocalTtsManager.Config config = new KoboldLocalTtsManager.Config(
                URI.create("http://127.0.0.1:5119"),
                Path.of("C:\\qwen\\koboldcpp.exe"), Path.of("C:\\qwen\\model.gguf"),
                Path.of("C:\\qwen"),
                (command, directory) -> {
                    launches.incrementAndGet();
                    FakeProcess process = new FakeProcess();
                    processRef.set(process);
                    endpointUp.set(true);
                    return process;
                }, endpoint -> endpointUp.get(), () -> true, "pressure-lease");
        KoboldLocalTtsManager.setTestConfigForTests(config);
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (!KoboldLocalTtsManager.requestReady() && System.nanoTime() < deadline) Thread.sleep(10);
            if (launches.get() != 1) throw new AssertionError("pressure fixture did not start once");
            FakeProcess process = processRef.get();
            long now = System.currentTimeMillis();
            if (!KoboldLocalTtsManager.beginGeneration(true)) throw new AssertionError("generation lease denied");
            KoboldLocalTtsManager.pressureTickForTests(true, 0, 96, now);
            KoboldLocalTtsManager.pressureTickForTests(true, 0, 96, now + 15_000);
            KoboldLocalTtsManager.pressureTickForTests(true, 0, 96, now + 45_000);
            if (process.destroyCount.get() != 0 || !process.isAlive()) {
                throw new AssertionError("active generation was released under pressure");
            }
            KoboldLocalTtsManager.endGeneration();

            if (!KoboldLocalTtsManager.supervisorTickForTests(true, 0, 96, now + 60_000)
                    || process.destroyCount.get() != 1) {
                throw new AssertionError("idle owned renderer was not released after sustained pressure");
            }
            KoboldLocalTtsManager.supervisorTickForTests(true, 0, 96, now + 75_000);
            if (launches.get() != 1) throw new AssertionError("supervisor relaunched during pressure hold");
            KoboldLocalTtsManager.supervisorTickForTests(true, 0, Double.NaN, now + 90_000);
            if (launches.get() != 1) throw new AssertionError("invalid telemetry escaped pressure hold");
            KoboldLocalTtsManager.supervisorTickForTests(true, 0, 89, now + 100_000);
            if (launches.get() != 1) throw new AssertionError("recovery reloaded before low-pressure hold");
            KoboldLocalTtsManager.supervisorTickForTests(true, 0, 89, now + 220_000);
            if (launches.get() != 1) throw new AssertionError("stale low sample bridged an observation gap");
            KoboldLocalTtsManager.supervisorTickForTests(true, 0, 89, now + 280_000);
            if (launches.get() != 1) throw new AssertionError("foreign listener was adopted during recovery");
            endpointUp.set(false);
            KoboldLocalTtsManager.supervisorTickForTests(true, 0, 89, now + 281_000);
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (launches.get() < 2 && System.nanoTime() < deadline) Thread.sleep(10);
            if (launches.get() != 2) throw new AssertionError("low-pressure recovery did not reload once");
        } finally {
            KoboldLocalTtsManager.shutdown();
            KoboldLocalTtsManager.clearTestConfigForTests();
        }
    }

    private static void pressureRetiringProcessRegression() throws Exception {
        AtomicBoolean endpointUp = new AtomicBoolean();
        AtomicReference<DelayedFakeProcess> processRef = new AtomicReference<>();
        KoboldLocalTtsManager.Config config = new KoboldLocalTtsManager.Config(
                URI.create("http://127.0.0.1:5119"),
                Path.of("C:\\qwen\\koboldcpp.exe"), Path.of("C:\\qwen\\model.gguf"),
                Path.of("C:\\qwen"),
                (command, directory) -> {
                    DelayedFakeProcess process = new DelayedFakeProcess();
                    processRef.set(process);
                    endpointUp.set(true);
                    return process;
                }, endpoint -> endpointUp.get(), () -> true, "pressure-delayed-retire");
        KoboldLocalTtsManager.setTestConfigForTests(config);
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (!KoboldLocalTtsManager.requestReady() && System.nanoTime() < deadline) Thread.sleep(10);
            DelayedFakeProcess process = processRef.get();
            long now = System.currentTimeMillis();
            KoboldLocalTtsManager.pressureTickForTests(true, 0, 96, now);
            KoboldLocalTtsManager.pressureTickForTests(true, 0, 96, now + 15_000);
            KoboldLocalTtsManager.pressureTickForTests(true, 0, 96, now + 45_000);
            if (process.destroyCount.get() != 1 || !process.isAlive()) {
                throw new AssertionError("delayed retirement fixture did not retain the retiring owner");
            }
            if (KoboldLocalTtsManager.beginGeneration(false)) {
                throw new AssertionError("background generation crossed delayed retirement fence");
            }
            process.die();
            KoboldLocalTtsManager.pressureTickForTests(true, 0, 96, now + 60_000);
            if (!KoboldLocalTtsManager.beginGeneration(true)) {
                throw new AssertionError("retirement fence did not clear after verified owner exit");
            }
            KoboldLocalTtsManager.endGeneration();
        } finally {
            KoboldLocalTtsManager.shutdown();
            KoboldLocalTtsManager.clearTestConfigForTests();
        }
    }

    private static void hashDoesNotHoldLifecycleLock() throws Exception {
        Path file = Files.createTempFile("qwen-hash-lock", ".bin");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            KoboldLocalTtsManager.setHashReaderForTests(path -> {
                entered.countDown();
                if (!release.await(2, TimeUnit.SECONDS)) throw new AssertionError("hash release timed out");
                return new KoboldLocalTtsManager.FileStamp(Files.size(path),
                        Files.getLastModifiedTime(path).toMillis(), "expected");
            });
            Future<Boolean> hashing = executor.submit(() ->
                    KoboldLocalTtsManager.Config.hashMatchesForTests(file, "expected"));
            if (!entered.await(2, TimeUnit.SECONDS)) throw new AssertionError("hash reader was not entered");
            long begin = System.nanoTime();
            KoboldLocalTtsManager.shutdown();
            if (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin) > 200) {
                throw new AssertionError("shutdown blocked behind file hashing");
            }
            release.countDown();
            if (!hashing.get(2, TimeUnit.SECONDS)) throw new AssertionError("hash did not validate");
        } finally {
            release.countDown();
            KoboldLocalTtsManager.clearHashReaderForTests();
            executor.shutdownNow();
            Files.deleteIfExists(file);
        }
    }

    private static void prewarmYieldsToActiveCommentary() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        CountDownLatch received = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/v1/audio/speech", exchange -> {
            requests.incrementAndGet();
            received.countDown();
            try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            try {
                exchange.sendResponseHeaders(200, 64);
                exchange.getResponseBody().write(new byte[64]);
                exchange.getResponseBody().close();
            } catch (Exception ignored) { }
        });
        server.start();
        Path root = Files.createTempDirectory("ciel-qwen-yield-");
        Path referenceDir = root.resolve("reference");
        Files.createDirectories(referenceDir);
        Files.write(referenceDir.resolve("fixture.wav"), new byte[]{0});
        URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        java.util.Map<String, Object> prior = new java.util.HashMap<>();
        AtomicBoolean active = null;
            AtomicBoolean launched = new AtomicBoolean();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            for (String name : List.of("LOCAL_TTS_KOBOLD_ENABLED", "LOCAL_TTS_KOBOLD_ENDPOINT",
                    "LOCAL_TTS_REFERENCE_FILE_NAME", "LOCAL_TTS_REFERENCE_DIRECTORY")) {
                Field field = Settings.class.getDeclaredField(name);
                field.setAccessible(true);
                prior.put(name, field.get(null));
                Object value = switch (name) {
                    case "LOCAL_TTS_KOBOLD_ENABLED" -> true;
                    case "LOCAL_TTS_KOBOLD_ENDPOINT" -> endpoint.toString();
                    case "LOCAL_TTS_REFERENCE_FILE_NAME" -> "fixture.wav";
                    default -> referenceDir.toString();
                };
                field.set(null, value);
            }
            Field activeField = SpeechService.class.getDeclaredField("isActivelySpeaking");
            activeField.setAccessible(true);
            active = (AtomicBoolean) activeField.get(null);
            boolean wasActive = active.get();
            active.set(false);
            KoboldLocalTtsManager.Config config = new KoboldLocalTtsManager.Config(endpoint,
                    Path.of("C:\\qwen\\koboldcpp.exe"), Path.of("C:\\qwen\\model.gguf"), root,
                    (command, directory) -> { launched.set(true); return new FakeProcess(); },
                    ignored -> launched.get(), () -> true);
            KoboldLocalTtsManager.setTestConfigForTests(config);
            long readyDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            boolean ready = false;
            while (System.nanoTime() < readyDeadline) {
                if (KoboldLocalTtsManager.requestReady()) { ready = true; break; }
                Thread.sleep(10);
            }
            if (!ready) throw new AssertionError("prewarm fixture runner did not become ready");
            Future<byte[]> generation = executor.submit(() -> KoboldLocalTtsService.generateWavForPrewarm("yield fixture"));
            if (!received.await(2, TimeUnit.SECONDS)) throw new AssertionError("prewarm fixture request not received");
            active.set(true);
            if (generation.get(3, TimeUnit.SECONDS) != null) throw new AssertionError("active commentary did not yield");
            if (requests.get() != 1) throw new AssertionError("unexpected duplicate renderer request: " + requests);
            if (KoboldLocalTtsService.generateWavForPrewarm("yield fixture") != null || requests.get() != 1) {
                throw new AssertionError("pending commentary admitted another prewarm request");
            }
            active.set(wasActive);
        } finally {
            release.countDown();
            executor.shutdownNow();
            KoboldLocalTtsManager.shutdown();
            KoboldLocalTtsManager.clearTestConfigForTests();
            if (active != null) active.set(false);
            for (var entry : prior.entrySet()) {
                Field field = Settings.class.getDeclaredField(entry.getKey());
                field.setAccessible(true);
                field.set(null, entry.getValue());
            }
            server.stop(0);
            Files.walk(root).sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); } catch (Exception ignored) { }
            });
        }
    }

    private static void staleReadyRecoveryRegression() throws Exception {
        AtomicInteger launches = new AtomicInteger();
        AtomicReference<FakeProcess> lastProcess = new AtomicReference<>();
        java.util.concurrent.atomic.AtomicBoolean launched = new java.util.concurrent.atomic.AtomicBoolean();
        KoboldLocalTtsManager.Config recovering = new KoboldLocalTtsManager.Config(
                URI.create("http://127.0.0.1:5119"),
                Path.of("C:\\qwen\\koboldcpp.exe"), Path.of("C:\\qwen\\model.gguf"),
                Path.of("C:\\qwen"),
                (command, directory) -> {
                    launches.incrementAndGet();
                    FakeProcess process = new FakeProcess();
                    lastProcess.set(process);
                    launched.set(true);
                    return process;
                },
                endpoint -> launched.get(),
                () -> true, "stale-recovery");
        KoboldLocalTtsManager.setTestConfigForTests(recovering);
        if (KoboldLocalTtsManager.requestReady()) throw new AssertionError("cold recovery request was ready");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        boolean ready = false;
        while (System.nanoTime() < deadline) {
            if (KoboldLocalTtsManager.requestReady()) { ready = true; break; }
            Thread.sleep(10);
        }
        if (!ready || launches.get() != 1) throw new AssertionError("initial helper did not become ready once");
        FakeProcess first = lastProcess.get();
        Thread.sleep(2_100);
        launched.set(false);
        // Expiry must keep the owned process available to the non-blocking
        // speech path while a background probe decides whether it really died.
        if (!KoboldLocalTtsManager.requestReady()) throw new AssertionError("healthy-expiry refresh blocked speech path");
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (first.destroyCount.get() == 0 && System.nanoTime() < deadline) Thread.sleep(10);
        if (first.destroyCount.get() != 1) throw new AssertionError("failed refresh did not retire the dropped helper");
        // The failed refresh applies the normal bounded backoff before a new
        // owned launch. Verify that a later request repairs it without a
        // duplicate launch storm.
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
        ready = false;
        while (System.nanoTime() < deadline) {
            if (KoboldLocalTtsManager.requestReady()) { ready = true; break; }
            Thread.sleep(10);
        }
        if (!ready || launches.get() != 2 || first.destroyCount.get() != 1) {
            throw new AssertionError("unresponsive helper recovery was not single-admission");
        }
        KoboldLocalTtsManager.shutdown();
        KoboldLocalTtsManager.clearTestConfigForTests();
    }

    private static void asyncPositivePathRegression() throws Exception {
        AtomicInteger probes = new AtomicInteger();
        CountDownLatch readyProbe = new CountDownLatch(1);
        FakeProcess process = new FakeProcess();
        KoboldLocalTtsManager.Config same = new KoboldLocalTtsManager.Config(
                URI.create("http://127.0.0.1:5119"),
                Path.of("C:\\qwen\\koboldcpp.exe"), Path.of("C:\\qwen\\model.gguf"),
                Path.of("C:\\qwen"),
                (command, directory) -> process,
                endpoint -> {
                    if (probes.incrementAndGet() > 1) readyProbe.countDown();
                    return probes.get() > 1;
                },
                () -> true, "same-profile");
        KoboldLocalTtsManager.setTestConfigForTests(same);
        long begin = System.nanoTime();
        if (KoboldLocalTtsManager.warmAsync()) throw new AssertionError("startup warm-up was synchronously ready");
        if (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin) > 200) {
            throw new AssertionError("first request blocked on async startup");
        }
        if (!readyProbe.await(2, TimeUnit.SECONDS)) throw new AssertionError("worker never reached ready probe");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        boolean becameReady = false;
        while (System.nanoTime() < deadline) {
            if (KoboldLocalTtsManager.requestReady()) {
                becameReady = true;
                break;
            }
            Thread.sleep(10);
        }
        if (!becameReady) throw new AssertionError("ready owned helper was never returned to speech path");

        KoboldLocalTtsManager.shutdown();
        if (KoboldLocalTtsManager.requestReady()) throw new AssertionError("stopped helper still reported ready");
        KoboldLocalTtsManager.clearTestConfigForTests();
        if (KoboldLocalTtsManager.requestReady()) throw new AssertionError("disabled test profile reported ready");
    }

    private static void healthyExpiryKeepsOwnedRunnerWarm() throws Exception {
        AtomicInteger launches = new AtomicInteger();
        AtomicReference<FakeProcess> processRef = new AtomicReference<>();
        java.util.concurrent.atomic.AtomicBoolean launched = new java.util.concurrent.atomic.AtomicBoolean();
        KoboldLocalTtsManager.Config healthy = new KoboldLocalTtsManager.Config(
                URI.create("http://127.0.0.1:5119"),
                Path.of("C:\\qwen\\koboldcpp.exe"), Path.of("C:\\qwen\\model.gguf"),
                Path.of("C:\\qwen"),
                (command, directory) -> {
                    launches.incrementAndGet();
                    FakeProcess process = new FakeProcess();
                    processRef.set(process);
                    launched.set(true);
                    return process;
                },
                endpoint -> launched.get(),
                () -> true, "healthy-expiry");
        KoboldLocalTtsManager.setTestConfigForTests(healthy);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!KoboldLocalTtsManager.requestReady() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        if (launches.get() != 1) throw new AssertionError("healthy helper did not launch once");
        FakeProcess process = processRef.get();
        Thread.sleep(2_100);
        if (!KoboldLocalTtsManager.requestReady()) {
            throw new AssertionError("expired healthy helper blocked the speech path");
        }
        Thread.sleep(250);
        if (launches.get() != 1 || process.destroyCount.get() != 0) {
            throw new AssertionError("healthy expiry retired or duplicated the owned helper");
        }
        KoboldLocalTtsManager.shutdown();
        KoboldLocalTtsManager.clearTestConfigForTests();
    }

    private static void concurrentRefreshKeepsOwnedRunnerWarm() throws Exception {
        AtomicInteger launches = new AtomicInteger();
        AtomicReference<FakeProcess> processRef = new AtomicReference<>();
        CountDownLatch refreshEntered = new CountDownLatch(1);
        CountDownLatch releaseRefresh = new CountDownLatch(1);
        AtomicInteger probes = new AtomicInteger();
        KoboldLocalTtsManager.Config refreshing = new KoboldLocalTtsManager.Config(
                URI.create("http://127.0.0.1:5119"), Path.of("C:\\qwen\\koboldcpp.exe"),
                Path.of("C:\\qwen\\model.gguf"), Path.of("C:\\qwen"),
                (command, directory) -> {
                    launches.incrementAndGet();
                    FakeProcess process = new FakeProcess();
                    processRef.set(process);
                    return process;
                }, endpoint -> {
                    int probe = probes.incrementAndGet();
                    if (probe > 2) {
                        refreshEntered.countDown();
                        try { releaseRefresh.await(2, TimeUnit.SECONDS); }
                        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                    }
                    return probe > 1;
                }, () -> true, "refresh-same-owner");
        KoboldLocalTtsManager.setTestConfigForTests(refreshing);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!KoboldLocalTtsManager.requestReady() && System.nanoTime() < deadline) Thread.sleep(10);
        if (launches.get() != 1) throw new AssertionError("refresh witness did not cold-start once");
        FakeProcess process = processRef.get();
        Thread.sleep(2_100);
        if (!KoboldLocalTtsManager.requestReady()) throw new AssertionError("refresh did not admit existing owner");
        if (!refreshEntered.await(2, TimeUnit.SECONDS)) throw new AssertionError("refresh probe did not start");
        if (!KoboldLocalTtsManager.requestReady()) throw new AssertionError("concurrent refresh retired healthy owner");
        if (process.destroyCount.get() != 0 || launches.get() != 1) {
            throw new AssertionError("concurrent refresh duplicated or destroyed owner");
        }
        releaseRefresh.countDown();
        Thread.sleep(100);
        if (process.destroyCount.get() != 0 || launches.get() != 1) {
            throw new AssertionError("successful refresh changed owned process");
        }
        KoboldLocalTtsManager.shutdown();
        KoboldLocalTtsManager.clearTestConfigForTests();
    }

    private static void supervisorRecoversWithoutSpeech() throws Exception {
        AtomicInteger launches = new AtomicInteger();
        AtomicReference<FakeProcess> processRef = new AtomicReference<>();
        java.util.concurrent.atomic.AtomicBoolean endpointUp = new java.util.concurrent.atomic.AtomicBoolean();
        KoboldLocalTtsManager.Config supervised = new KoboldLocalTtsManager.Config(
                URI.create("http://127.0.0.1:5119"),
                Path.of("C:\\qwen\\koboldcpp.exe"), Path.of("C:\\qwen\\model.gguf"),
                Path.of("C:\\qwen"),
                (command, directory) -> {
                    launches.incrementAndGet();
                    FakeProcess process = new FakeProcess();
                    processRef.set(process);
                    endpointUp.set(true);
                    return process;
                },
                endpoint -> endpointUp.get(),
                () -> true, "supervised-recovery");
        KoboldLocalTtsManager.setTestConfigForTests(supervised);
        long begin = System.nanoTime();
        KoboldLocalTtsManager.supervisorTickForTests();
        if (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin) > 200) {
            throw new AssertionError("supervisor tick blocked the foreground path");
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (launches.get() == 0 && System.nanoTime() < deadline) Thread.sleep(10);
        if (launches.get() != 1) throw new AssertionError("supervisor did not warm one owned runner");
        FakeProcess first = processRef.get();
        first.die();
        endpointUp.set(false);
        begin = System.nanoTime();
        KoboldLocalTtsManager.supervisorTickForTests();
        if (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin) > 200) {
            throw new AssertionError("supervisor recovery blocked the foreground path");
        }
        endpointUp.set(false);
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (launches.get() < 2 && System.nanoTime() < deadline) {
            KoboldLocalTtsManager.supervisorTickForTests();
            Thread.sleep(10);
        }
        if (launches.get() != 2) throw new AssertionError("supervisor did not recover a dropped runner");
        KoboldLocalTtsManager.shutdown();
        KoboldLocalTtsManager.clearTestConfigForTests();

        String main = Files.readString(Path.of("src/main/java/com/cielcompanion/CielCompanion.java"));
        int core = main.indexOf("ShortTermMemoryService.initialize()");
        int supervisor = main.indexOf("KoboldLocalTtsManager.startSupervisor()");
        int background = main.indexOf("startBackgroundInitialization");
        if (core < 0 || supervisor <= core || background <= supervisor) {
            throw new AssertionError("post-core supervisor ordering is not explicit");
        }
    }

    private static void concurrencyRegression() throws Exception {
        CountDownLatch probeEntered = new CountDownLatch(1);
        CountDownLatch releaseProbe = new CountDownLatch(1);
        AtomicInteger launches = new AtomicInteger();
        KoboldLocalTtsManager.ProcessHandleLike fake = new FakeProcess();
        KoboldLocalTtsManager.Config stalled = new KoboldLocalTtsManager.Config(
                URI.create("http://127.0.0.1:5119"),
                Path.of("C:\\qwen\\koboldcpp.exe"), Path.of("C:\\qwen\\model.gguf"),
                Path.of("C:\\qwen"),
                (command, directory) -> {
                    launches.incrementAndGet();
                    return fake;
                },
                endpoint -> {
                    probeEntered.countDown();
                    try { releaseProbe.await(2, TimeUnit.SECONDS); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                    return false;
                },
                () -> true);
        KoboldLocalTtsManager.setTestConfigForTests(stalled);
        long begin = System.nanoTime();
        if (KoboldLocalTtsManager.requestReady()) throw new AssertionError("cold request unexpectedly ready");
        if (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin) > 200) {
            throw new AssertionError("requestReady blocked while config/probe was pending");
        }
        if (!probeEntered.await(2, TimeUnit.SECONDS)) throw new AssertionError("worker never entered probe");
        begin = System.nanoTime();
        KoboldLocalTtsManager.requestReady();
        if (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin) > 200) {
            throw new AssertionError("second request blocked behind first worker");
        }
        begin = System.nanoTime();
        KoboldLocalTtsManager.shutdown();
        if (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin) > 200) {
            throw new AssertionError("shutdown blocked behind a pending probe");
        }
        releaseProbe.countDown();
        Thread.sleep(100);
        if (launches.get() != 0) throw new AssertionError("cancelled worker launched after shutdown");

        CountDownLatch launchEntered = new CountDownLatch(1);
        CountDownLatch releaseLaunch = new CountDownLatch(1);
        AtomicReference<FakeProcess> launchedDuringShutdown = new AtomicReference<>();
        KoboldLocalTtsManager.Config blockedLaunch = new KoboldLocalTtsManager.Config(
                URI.create("http://127.0.0.1:5119"),
                Path.of("C:\\qwen\\koboldcpp.exe"), Path.of("C:\\qwen\\model.gguf"),
                Path.of("C:\\qwen"),
                (command, directory) -> {
                    launchEntered.countDown();
                    try { releaseLaunch.await(2, TimeUnit.SECONDS); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                    FakeProcess process = new FakeProcess();
                    launchedDuringShutdown.set(process);
                    return process;
                },
                endpoint -> false,
                () -> true);
        KoboldLocalTtsManager.setTestConfigForTests(blockedLaunch);
        KoboldLocalTtsManager.requestReady();
        if (!launchEntered.await(2, TimeUnit.SECONDS)) throw new AssertionError("worker never entered launch");
        begin = System.nanoTime();
        KoboldLocalTtsManager.shutdown();
        if (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin) > 200) {
            throw new AssertionError("shutdown blocked behind an in-flight launch");
        }
        releaseLaunch.countDown();
        long deadline;
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (launchedDuringShutdown.get() == null && System.nanoTime() < deadline) Thread.sleep(10);
        FakeProcess orphan = launchedDuringShutdown.get();
        if (orphan == null || orphan.destroyCount.get() != 1) {
            throw new AssertionError("cancelled in-flight launch was not retired exactly once");
        }

        AtomicInteger readyProbes = new AtomicInteger();
        AtomicInteger admitted = new AtomicInteger();
        KoboldLocalTtsManager.Config singleAdmission = new KoboldLocalTtsManager.Config(
                URI.create("http://127.0.0.1:5119"),
                Path.of("C:\\qwen\\koboldcpp.exe"), Path.of("C:\\qwen\\model.gguf"),
                Path.of("C:\\qwen"),
                (command, directory) -> {
                    admitted.incrementAndGet();
                    return new FakeProcess();
                },
                endpoint -> readyProbes.incrementAndGet() > 1,
                () -> true);
        KoboldLocalTtsManager.setTestConfigForTests(singleAdmission);
        KoboldLocalTtsManager.requestReady();
        KoboldLocalTtsManager.requestReady();
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (admitted.get() == 0 && System.nanoTime() < deadline) Thread.sleep(10);
        if (admitted.get() != 1) throw new AssertionError("worker admission was duplicated: " + admitted.get());
        KoboldLocalTtsManager.shutdown();
        KoboldLocalTtsManager.clearTestConfigForTests();
    }

    private static final class FakeProcess implements KoboldLocalTtsManager.ProcessHandleLike {
        private volatile boolean alive = true;
        private final AtomicInteger destroyCount = new AtomicInteger();
        @Override public boolean isAlive() { return alive; }
        @Override public void destroy() {
            if (alive) destroyCount.incrementAndGet();
            alive = false;
        }
        void die() { alive = false; }
    }

    private static final class DelayedFakeProcess implements KoboldLocalTtsManager.ProcessHandleLike {
        private volatile boolean alive = true;
        private final AtomicInteger destroyCount = new AtomicInteger();
        @Override public boolean isAlive() { return alive; }
        @Override public void destroy() { destroyCount.incrementAndGet(); }
        void die() { alive = false; }
    }
}
