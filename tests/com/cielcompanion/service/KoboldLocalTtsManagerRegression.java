package com.cielcompanion.service;

import com.sun.net.httpserver.HttpServer;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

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
        System.out.println("Kobold local TTS manager regression passed");
    }
}
