package com.cielcompanion.service;

import com.cielcompanion.service.AppProfilerService.AppProfile;
import com.cielcompanion.service.SystemMonitor.SystemMetrics;

import java.util.Locale;
import java.util.Optional;

/** Identifies the game owning the foreground window, never a background storefront. */
final class GameWindowClassifier {
    record Game(int pid, String process, String displayName, String command) {}
    record LeagueLobby(int pid, String process, String title, String command, String instanceId) {
        LeagueLobby(int pid, String process, String title, String command) {
            this(pid, process, title, command, "injected:" + pid);
        }
    }

    private GameWindowClassifier() {}

    static Optional<Game> identify(SystemMetrics metrics) {
        String process = metrics.activeProcessName() == null ? "" : metrics.activeProcessName().toLowerCase(Locale.ROOT);
        String title = metrics.activeWindowTitle() == null ? "" : metrics.activeWindowTitle().trim();
        int pid;
        try { pid = Integer.parseInt(metrics.activeWindowProcessId()); }
        catch (RuntimeException error) { return Optional.empty(); }
        if (pid <= 0 || excluded(process) || title.equalsIgnoreCase("Program Manager")) return Optional.empty();

        String command = ProcessHandle.of(pid).flatMap(handle -> handle.info().command()).orElse("");
        return identify(metrics, command);
    }

    static Optional<Game> identify(SystemMetrics metrics, String command) {
        String process = metrics.activeProcessName() == null ? "" : metrics.activeProcessName().toLowerCase(Locale.ROOT);
        String title = metrics.activeWindowTitle() == null ? "" : metrics.activeWindowTitle().trim();
        int pid;
        try { pid = Integer.parseInt(metrics.activeWindowProcessId()); }
        catch (RuntimeException error) { return Optional.empty(); }
        if (pid <= 0 || excluded(process) || title.equalsIgnoreCase("Program Manager")) return Optional.empty();

        String lowerCommand = command.toLowerCase(Locale.ROOT).replace('/', '\\');
        String lowerTitle = title.toLowerCase(Locale.ROOT);
        String verifiedNamedGame = verifiedNamedGame(process, lowerCommand);
        String emulatorGameTitle = emulatorGameTitle(process, title);
        if (emulatorGameTitle != null && emulatorGameTitle.isBlank()) return Optional.empty();
        String kingdomHeartsGame = kingdomHeartsGame(process);
        // The 1.5+2.5 ReMIX collection window is a launcher/menu, not a
        // playable title. Wait for the actual game executable (for example
        // khfm.exe) before entering Gaming Mode or speaking launch commentary.
        if (isKingdomHeartsCollectionLauncher(process, lowerTitle, kingdomHeartsGame)) {
            System.out.println("[Game Classifier] Ignoring Kingdom Hearts 1.5+2.5 collection launcher; waiting for the game process.");
            return Optional.empty();
        }

        boolean gamePath = lowerCommand.contains("\\steamapps\\common\\")
                || lowerCommand.contains("\\epic games\\") || lowerCommand.contains("\\xboxgames\\");
        boolean knownExecutable = kingdomHeartsGame != null || emulatorGameTitle != null || process.matches("(?i).*(-win64-shipping|kingdom.?hearts|khfm|eldenring|helldivers2|r5apex|rocketleague|retroarch|xemu|pcsx2(-qt)?|rpcs3|ryujinx|yuzu|cemu|citra-qt|project64|desmume|duckstation-qt|dolphin|minecraft.windows)\\.exe");
        AppProfile profile = AppProfilerService.identifyActiveApp(process, title);
        boolean profiled = profile != null && "Game".equalsIgnoreCase(profile.category()) && !profile.isLauncher()
                && (process.equalsIgnoreCase(profile.processName()) || gamePath || knownExecutable);
        boolean kingdomHearts = lowerTitle.contains("kingdom hearts") && lowerTitle.contains("final mix")
                && (process.contains("kingdom") || process.contains("khfm") || gamePath);
        boolean minecraft = lowerTitle.contains("minecraft")
                && (process.equals("javaw.exe") || process.contains("minecraft"));
        if (!profiled && !kingdomHearts && !minecraft && !gamePath && !knownExecutable
                && verifiedNamedGame == null) return Optional.empty();

        String name = verifiedNamedGame != null ? verifiedNamedGame
                : kingdomHeartsGame != null ? kingdomHeartsGame
                : kingdomHearts ? "Kingdom Hearts Final Mix"
                : emulatorGameTitle != null ? emulatorGameTitle
                : minecraft ? "Minecraft"
                : profiled ? profile.displayName()
                : gamePath ? gameFolder(command)
                : title.isBlank() ? process.replaceFirst("(?i)\\.exe$", "") : title;
        return Optional.of(new Game(pid, process, name, command));
    }

    static Optional<LeagueLobby> identifyLeagueLobby(SystemMetrics metrics) {
        int pid;
        try { pid = Integer.parseInt(metrics.activeWindowProcessId()); }
        catch (RuntimeException error) { return Optional.empty(); }
        if (pid <= 0) return Optional.empty();
        Optional<ProcessHandle> handle = ProcessHandle.of(pid);
        if (handle.isEmpty()) return Optional.empty();
        Optional<String> command = handle.get().info().command();
        Optional<String> start = handle.get().info().startInstant().map(Object::toString);
        if (command.isEmpty() || start.isEmpty()) return Optional.empty();
        return identifyLeagueLobby(metrics, command.get(), start.get());
    }

    static Optional<LeagueLobby> identifyLeagueLobby(SystemMetrics metrics, String command) {
        int pid;
        try { pid = Integer.parseInt(metrics.activeWindowProcessId()); }
        catch (RuntimeException error) { return Optional.empty(); }
        return identifyLeagueLobby(metrics, command, "injected:" + pid);
    }

    private static Optional<LeagueLobby> identifyLeagueLobby(SystemMetrics metrics, String command,
                                                              String instanceId) {
        String process = metrics.activeProcessName() == null ? ""
                : metrics.activeProcessName().trim().toLowerCase(Locale.ROOT);
        String title = metrics.activeWindowTitle() == null ? "" : metrics.activeWindowTitle().trim();
        int pid;
        try { pid = Integer.parseInt(metrics.activeWindowProcessId()); }
        catch (RuntimeException error) { return Optional.empty(); }
        if (pid <= 0 || !process.equals("leagueclientux.exe")
                || !title.equalsIgnoreCase("League of Legends")) return Optional.empty();
        String normalizedCommand = normalizeCommand(command);
        if (!normalizedCommand.endsWith("\\riot games\\league of legends\\leagueclientux.exe")) {
            return Optional.empty();
        }
        return Optional.of(new LeagueLobby(pid, process, title, command, instanceId));
    }

    static boolean sameLeagueLobbyInstance(LeagueLobby left, LeagueLobby right) {
        return left != null && right != null && left.pid() == right.pid()
                && left.command().equalsIgnoreCase(right.command())
                && left.instanceId().equals(right.instanceId());
    }

    static boolean isLeagueLobbyProcessAlive(LeagueLobby lobby) {
        if (lobby == null || lobby.instanceId().startsWith("injected:")) return false;
        try {
            return ProcessHandle.of(lobby.pid()).map(handle -> handle.isAlive()
                    && handle.info().startInstant().map(Object::toString)
                    .map(lobby.instanceId()::equals).orElse(false)).orElse(false);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    static boolean isVerifiedLeagueMatchCommand(String process, String command) {
        return "league of legends.exe".equalsIgnoreCase(process == null ? "" : process.trim())
                && normalizeCommand(command).endsWith("\\riot games\\league of legends\\game\\league of legends.exe");
    }

    /** A failure to inspect the process table blocks lobby speech conservatively. */
    static boolean verifiedLeagueMatchProcessPresent() {
        try {
            return ProcessHandle.allProcesses().anyMatch(handle -> {
                String command = handle.info().command().orElse("");
                if (command.isBlank()) return false;
                String normalized = normalizeCommand(command);
                int slash = normalized.lastIndexOf('\\');
                String process = slash >= 0 ? normalized.substring(slash + 1) : normalized;
                return handle.isAlive() && isVerifiedLeagueMatchCommand(process, command);
            });
        } catch (RuntimeException unavailable) {
            return true;
        }
    }

    private static String verifiedNamedGame(String process, String command) {
        if (isVerifiedLeagueMatchCommand(process, command)) {
            return "League of Legends";
        }
        if ("heroesofnewerth.exe".equals(process)
                && normalizeCommand(command).endsWith("\\juvio\\bin\\heroesofnewerth.exe")) {
            return "Heroes of Newerth";
        }
        return null;
    }

    private static String normalizeCommand(String command) {
        return command == null ? "" : command.trim().toLowerCase(Locale.ROOT).replace('/', '\\');
    }

    static boolean excluded(String process) {
        if (process.isBlank() || process.equals("unknown")) return true;
        return process.contains("launcher") || process.contains("overlay") || process.contains("webhelper")
                || process.equals("waittitleproject.exe")
                || process.contains("cefsubprocess") || process.contains("crashreporter")
                || process.contains("setup") || process.contains("installer")
                || process.matches("(?i)(chrome|msedge|firefox|brave|opera|steam|discord|dwm|explorer|searchhost|applicationframehost|nvidia app|obs64|vortex|bg3modmanager|voiceattack|notepad|code|obsidian|chatgpt|handbrake)\\.exe");
    }

    private static String kingdomHeartsGame(String process) {
        if (process.equals("khfm.exe") || process.contains("kingdom hearts final mix"))
            return "Kingdom Hearts Final Mix";
        if (process.contains("kingdom hearts ii final mix") || process.contains("kingdom hearts 2 final mix"))
            return "Kingdom Hearts II Final Mix";
        if (process.contains("kingdom hearts re chain of memories") || process.contains("kingdom hearts re:chain of memories"))
            return "Kingdom Hearts Re:Chain of Memories";
        if (process.contains("kingdom hearts birth by sleep final mix"))
            return "Kingdom Hearts Birth by Sleep Final Mix";
        if (process.contains("kingdom hearts 358") && process.contains("days"))
            return "Kingdom Hearts 358/2 Days";
        return null;
    }

    private static boolean isKingdomHeartsCollectionLauncher(String process, String title, String identifiedGame) {
        if (identifiedGame != null) return false;
        String identity = (process + " " + title).toLowerCase(Locale.ROOT);
        if (!identity.contains("kingdom hearts")) return false;
        boolean collectionTitle = (identity.contains("1.5") || identity.contains("2.5")
                || identity.contains("1.5+2.5") || identity.contains("1.5 + 2.5"))
                && identity.contains("remix");
        return collectionTitle && !process.equals("khfm.exe");
    }

    private static String emulatorGameTitle(String process, String title) {
        if (!process.matches("(?i)(pcsx2(-qt)?|rpcs3|ryujinx|yuzu|dolphin|xemu|retroarch|cemu|citra-qt|project64|desmume|duckstation-qt)\\.exe")) {
            return null;
        }
        String host = process.replaceFirst("(?i)(?:-qt)?\\.exe$", "");
        String versionedHost = "(?i)" + host + "(?:\\s+v?\\d[\\w.+-]*)?(?:\\s+\\([^)]*\\))?";
        if (title.trim().matches(versionedHost)) return "";
        String game = title.replaceFirst("^" + versionedHost + "\\s*[|:–—-]\\s+", "").trim();
        if (game.matches("(?i)^(settings|configuration|game list|library|main menu)(?:\\s*[|:–—-].*)?$")) return "";
        return game;
    }

    private static String gameFolder(String command) {
        String normalized = command.replace('\\', '/');
        String lower = normalized.toLowerCase(Locale.ROOT);
        for (String marker : new String[]{"/steamapps/common/", "/epic games/", "/xboxgames/"}) {
            int at = lower.indexOf(marker);
            if (at >= 0) {
                String tail = normalized.substring(at + marker.length());
                String folder = tail.split("/", 2)[0].replace('_', ' ').trim();
                if (!folder.isBlank()) return folder;
            }
        }
        String[] parts = normalized.split("/");
        return parts[parts.length - 1].replaceFirst("(?i)\\.exe$", "");
    }
}
