package com.cielcompanion.service;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.*;

/**
 * Discovery and on-demand setup for optional creative/research tools.
 *
 * Startup discovery is deliberately quiet and read-only. Installation is
 * considered only when a task actually needs a tool. Owner profiles may run
 * the bounded, official REA package install at that point; public profiles
 * require consent first. Craft Anything is never guessed at or installed from
 * an arbitrary URL: Ciel prefers an already-installed peer or prepares a
 * reviewable request for its official signed release.
 */
public final class OptionalToolsService {
    private static ScheduledExecutorService scheduler;
    private static Path root;
    private static String lastSetupIssue = "";
    private static final long REQUEST_COOLDOWN_MS = TimeUnit.DAYS.toMillis(7);
    private static final long INSTALL_TIMEOUT_SECONDS = 180;

    private OptionalToolsService() {}

    public static synchronized void initialize(Path companionRoot) {
        if (scheduler != null) return;
        root = companionRoot.toAbsolutePath().normalize();
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "ciel-optional-tools");
            t.setDaemon(true);
            return t;
        });
        scheduler.schedule(OptionalToolsService::check, 20, TimeUnit.SECONDS);
    }

    private static void check() {
        try {
            JsonObject status = discover();
            Path state = root.resolve(".local/optional-tools/status.json");
            writeJson(state, status);
            boolean rea = status.getAsJsonObject("rea").get("available").getAsBoolean();
            boolean craft = status.getAsJsonObject("craft_anything").get("available").getAsBoolean();
            System.out.println("Ciel optional tools: REA=" + rea + ", Craft Anything=" + craft + ".");
            processExplicitRequest();
        } catch (Exception e) {
            System.err.println("Ciel optional-tools discovery deferred: " + e.getClass().getSimpleName());
        }
    }

    /**
     * Ensure a tool for a concrete task. This is intentionally not called by
     * startup discovery. It gives the owner profile an opportunity to install
     * the deterministic REA package, while public builds ask for consent.
     * Craft Anything is routed to a peer when one already has it; otherwise a
     * request is recorded because its signed release/architecture must not be
     * guessed.
     */
    public static synchronized boolean ensureForTask(String tool, String reason) {
        if (root == null || tool == null || tool.isBlank()) return false;
        String requested = normalize(tool);
        lastSetupIssue = "";
        try {
            JsonObject status = discover();
            JsonObject selected = selected(status, requested);
            if (selected != null && selected.get("available").getAsBoolean()) return true;

            boolean owner = "owner".equalsIgnoreCase(Settings.getProductTier());
            if (!owner) {
                writeInstallRequest(status, reason, false);
                if (SpeechService.isInitialized()) {
                    SpeechService.speak("This task needs an optional tool that is not installed. I prepared a setup request for your approval.");
                }
                return false;
            }

            // REA has a stable official npm distribution. Install only when a
            // task explicitly requests it, then rediscover and verify the CLI.
            if (requested.equals("rea")) {
                if (installReaOwner()) {
                    JsonObject after = discover();
                    writeJson(root.resolve(".local/optional-tools/status.json"), after);
                    JsonObject installed = selected(after, requested);
                    if (installed != null && installed.get("available").getAsBoolean()) return true;
                    lastSetupIssue = "REA installer completed but the CLI was not discoverable afterward";
                }
                if (lastSetupIssue.isBlank()) lastSetupIssue = "REA installer did not complete";
                writeInstallRequest(status, reason, true);
                System.out.println("Ciel REA setup deferred: " + lastSetupIssue);
                return false;
            }

            // Craft Anything/ArtCraft needs a signed release selected for the
            // local architecture or a reachable peer. Leave an actionable
            // request without opening a popup or running an unknown installer.
            lastSetupIssue = "no verified local installer or reachable peer capability was available";
            writeInstallRequest(status, reason, true);
            System.out.println("Ciel optional tool deferred until an official install path is available: " + requested);
            return false;
        } catch (Exception e) {
            System.err.println("Ciel optional tool request failed: " + e.getClass().getSimpleName());
            return false;
        }
    }

    /** Process a user/owner-approved request created outside the boot loop. */
    private static void processExplicitRequest() {
        Path request = root.resolve(".local/optional-tools/install-request.json");
        if (!Files.isRegularFile(request)) return;
        Path history = root.resolve(".local/optional-tools/install-history");
        try {
            JsonObject payload = JsonParser.parseString(Files.readString(request, StandardCharsets.UTF_8)).getAsJsonObject();
            if (!payload.has("requested") || !payload.get("requested").getAsBoolean()) return;
            String reason = payload.has("reason") ? payload.get("reason").getAsString() : "explicit optional-tool setup request";
            JsonArray requested = payload.has("tools") && payload.get("tools").isJsonArray()
                    ? payload.getAsJsonArray("tools") : new JsonArray();
            if (requested.size() == 0) { requested.add("rea"); requested.add("craft_anything"); }

            JsonObject outcome = new JsonObject();
            outcome.addProperty("schema_version", 1);
            outcome.addProperty("requested_at", payload.has("requested_at")
                    ? payload.get("requested_at").getAsString() : Instant.now().toString());
            outcome.addProperty("completed_at", Instant.now().toString());
            outcome.addProperty("reason", reason);
            JsonObject results = new JsonObject();
            JsonObject errors = new JsonObject();
            boolean allReady = true;
            for (var item : requested) {
                String tool = item.getAsString();
                boolean ready = ensureForTask(tool, reason);
                results.addProperty(normalize(tool), ready);
                if (!ready) errors.addProperty(normalize(tool), lastSetupIssue.isBlank()
                        ? "setup did not complete; see the per-tool log" : lastSetupIssue);
                allReady &= ready;
            }
            outcome.add("results", results);
            outcome.add("errors", errors);
            outcome.addProperty("status", allReady ? "ready" : "partial_or_deferred");
            Files.createDirectories(history);
            Path completed = history.resolve("optional-tools-" + System.currentTimeMillis() + ".json");
            writeJson(completed, outcome);
            Files.deleteIfExists(request);
            if (SpeechService.isInitialized()) {
                if (allReady) {
                    SpeechService.speak("The requested optional tools are installed and ready.");
                } else {
                    SpeechService.speak("I could not finish every optional tool setup. I saved the exact result and reason in the optional tools report.");
                }
            }
        } catch (Exception e) {
            try {
                Files.createDirectories(history);
                Files.writeString(history.resolve("optional-tools-error-" + System.currentTimeMillis() + ".log"),
                        "Optional tool setup failed: " + e.getClass().getSimpleName() + "\n" + e.getMessage() + "\n",
                        StandardCharsets.UTF_8);
            } catch (Exception ignored) {}
            System.err.println("Ciel optional tool setup report failed: " + e.getClass().getSimpleName());
        }
    }

    private static String normalize(String value) {
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if (normalized.contains("craft") || normalized.contains("artcraft")) return "craft_anything";
        return normalized;
    }

    private static JsonObject selected(JsonObject status, String tool) {
        if ("rea".equals(tool)) return status.getAsJsonObject("rea");
        if ("craft_anything".equals(tool)) return status.getAsJsonObject("craft_anything");
        return null;
    }

    private static boolean installReaOwner() {
        Path setupDir = root.resolve(".local/optional-tools");
        Path output = setupDir.resolve("rea-install.log");
        try {
            Files.createDirectories(setupDir);
            String npm = resolveNpm();
            if (npm.isBlank()) {
                lastSetupIssue = "Node.js/npm was not found on PATH or in the standard Windows install locations";
                Files.writeString(output, lastSetupIssue + "\n",
                        StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                return false;
            }
            Path prefix = setupDir.resolve("rea-runtime").toAbsolutePath().normalize();
            Files.createDirectories(prefix);
            String quotedNpm = "'" + npm.replace("'", "''") + "'";
            String quotedPrefix = "'" + prefix.toString().replace("'", "''") + "'";
            // Use PowerShell's hidden process mode so an on-demand install
            // does not flash a console over a game or media playback.
            ProcessBuilder builder = new ProcessBuilder(
                    "powershell.exe", "-NoLogo", "-NoProfile", "-NonInteractive",
                    "-ExecutionPolicy", "Bypass", "-WindowStyle", "Hidden", "-Command",
                    "& " + quotedNpm + " install --prefix " + quotedPrefix + " --no-fund --no-audit rea-agents");
            builder.redirectErrorStream(true);
            builder.redirectOutput(output.toFile());
            Process process = builder.start();
            if (!process.waitFor(INSTALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                lastSetupIssue = "npm installer timed out after " + INSTALL_TIMEOUT_SECONDS + " seconds";
                Files.writeString(output, "Timed out after " + INSTALL_TIMEOUT_SECONDS + " seconds.\n",
                        StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                return false;
            }
            if (process.exitValue() != 0) {
                lastSetupIssue = "npm installer exited with code " + process.exitValue()
                        + "; see .local/optional-tools/rea-install.log";
                return false;
            }
            return true;
        } catch (Exception e) {
            lastSetupIssue = "npm runtime unavailable or could not be started: " + e.getClass().getSimpleName();
            try {
                Files.writeString(output, "Install exception: " + e.getClass().getSimpleName() + "\n",
                        StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (Exception ignored) {}
            return false;
        }
    }

    private static String resolveNpm() {
        String found = findCommand(List.of("npm.cmd", "npm.exe", "npm"));
        if (!found.isBlank()) return found;
        String programFiles = System.getenv().getOrDefault("ProgramFiles", "");
        String appData = System.getenv().getOrDefault("APPDATA", "");
        List<Path> candidates = new ArrayList<>();
        if (!programFiles.isBlank()) candidates.add(Paths.get(programFiles, "nodejs", "npm.cmd"));
        if (!appData.isBlank()) candidates.add(Paths.get(appData, "npm", "npm.cmd"));
        for (Path candidate : candidates) if (Files.isRegularFile(candidate)) return candidate.toString();
        return "";
    }

    private static JsonObject discover() {
        JsonObject result = new JsonObject();
        result.addProperty("schema_version", 1);
        result.addProperty("checked_at", Instant.now().toString());
        result.add("rea", tool("REA", List.of("rea", "rea.cmd", "rea-agents", "rea-agents.cmd"), reaInstallRoots()));
        result.add("craft_anything", craftTool());
        result.addProperty("policy", "quiet_startup; owner_on_demand; public_consent; peer_preferred");
        return result;
    }

    private static JsonObject tool(String label, List<String> commands, List<Path> roots) {
        JsonObject result = new JsonObject();
        String found = findCommand(commands);
        if (found.isBlank()) {
            for (Path root : roots) {
                if (Files.exists(root)) { found = root.toString(); break; }
            }
        }
        result.addProperty("label", label);
        result.addProperty("available", !found.isBlank());
        result.addProperty("path", found);
        return result;
    }

    private static JsonObject craftTool() {
        JsonObject result = tool("Craft Anything / ArtCraft",
                List.of("craft-anything-cli", "craft-anything-cli.exe", "craft-anything", "artcraft"),
                craftInstallRoots());
        String launcher = craftLauncherPath();
        result.addProperty("launcher_available", !launcher.isBlank());
        result.addProperty("launcher_path", launcher);
        return result;
    }

    private static String findCommand(List<String> names) {
        String path = System.getenv().getOrDefault("PATH", "");
        for (String folder : path.split(java.util.regex.Pattern.quote(System.getProperty("path.separator")))) {
            if (folder.isBlank()) continue;
            for (String name : names) {
                Path candidate = Paths.get(folder, name);
                if (Files.isRegularFile(candidate)) return candidate.toString();
            }
        }
        return "";
    }

    private static List<Path> craftInstallRoots() {
        String local = System.getenv().getOrDefault("LOCALAPPDATA", "");
        String program = System.getenv().getOrDefault("ProgramFiles", "");
        List<Path> roots = new ArrayList<>();
        if (!local.isBlank()) {
            roots.add(Paths.get(local, "Programs", "Craft Anything"));
            roots.add(Paths.get(local, "Craft Anything"));
            roots.add(Paths.get(local, "Programs", "ArtCraft"));
            roots.add(Paths.get(local, "ArtCraft"));
        }
        if (!program.isBlank()) {
            roots.add(Paths.get(program, "Craft Anything"));
            roots.add(Paths.get(program, "ArtCraft"));
        }
        return roots;
    }

    private static String craftLauncherPath() {
        String userProfile = System.getenv().getOrDefault("USERPROFILE", "");
        if (userProfile.isBlank()) return "";
        Path launcher = Paths.get(userProfile, "AppData", "Local", "Programs",
                "ArtCraft Launcher", "artcraft-launcher.exe");
        return Files.isRegularFile(launcher) ? launcher.toString() : "";
    }

    private static List<Path> reaInstallRoots() {
        Path bin = root.resolve(".local/optional-tools/rea-runtime/node_modules/.bin");
        return List.of(bin.resolve("rea"), bin.resolve("rea.cmd"),
                bin.resolve("rea-agents"), bin.resolve("rea-agents.cmd"));
    }

    private static boolean writeInstallRequest(JsonObject status, String reason, boolean ownerDeferred) throws IOException {
        Path request = root.resolve("Ciel/requests/optional-tools/Optional-Tools-Setup.md");
        Path marker = request.resolveSibling("Optional-Tools-Setup.prompted");
        long now = System.currentTimeMillis();
        if (Files.isRegularFile(marker)) {
            try {
                long previous = Long.parseLong(Files.readString(marker).trim());
                if (now - previous < REQUEST_COOLDOWN_MS) return false;
            } catch (Exception ignored) {}
        }
        Files.createDirectories(request.getParent());
        StringBuilder missing = new StringBuilder();
        if (!status.getAsJsonObject("rea").get("available").getAsBoolean()) {
            missing.append("- **REA**: install from the official `morluto/rea` source; review the plan before running `npx rea-agents setup`.\n");
        }
        if (!status.getAsJsonObject("craft_anything").get("available").getAsBoolean()) {
            JsonObject craft = status.getAsJsonObject("craft_anything");
            if (craft.has("launcher_available") && craft.get("launcher_available").getAsBoolean()) {
                missing.append("- **Craft Anything / ArtCraft**: the official ArtCraft Launcher is present, but the requested app is not installed; choose the app in that launcher before retrying.\n");
            } else {
                missing.append("- **Craft Anything / ArtCraft**: install an official signed release; do not run an unreviewed dependency installer.\n");
            }
        }
        Files.writeString(request, "# Optional tool setup request\n\n"
                + "Ciel found an optional tool missing while handling a task. Startup discovery remains silent.\n\n"
                + "Task reason: " + (reason == null || reason.isBlank() ? "not supplied" : reason.trim()) + "\n\n"
                + missing
                + "\nThese tools are limited to lawful work on software and assets you own or are authorized to examine.\n"
                + (ownerDeferred
                    ? "Owner mode deferred installation because no deterministic official installer was available; use an installed peer or select the signed release.\n\n"
                    : "Public mode requires explicit approval before an installer is run.\n\n")
                + "Detected status:\n```json\n" + new GsonBuilder().setPrettyPrinting().create().toJson(status)
                + "\n```\n", StandardCharsets.UTF_8);
        Files.writeString(marker, Long.toString(now), StandardCharsets.UTF_8);
        return true;
    }

    private static void writeJson(Path path, JsonObject value) throws IOException {
        Files.createDirectories(path.getParent());
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        Files.writeString(tmp, new GsonBuilder().setPrettyPrinting().create().toJson(value), StandardCharsets.UTF_8);
        try { Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
        catch (AtomicMoveNotSupportedException e) { Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING); }
    }
}


