import java.nio.file.Files;
import java.nio.file.Path;

public final class MediaSpeechOrderingRegression {
    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args.length == 0 ? "." : args[0]);
        String speech = Files.readString(root.resolve(
                "src/main/java/com/cielcompanion/service/SpeechService.java"));
        String gui = Files.readString(root.resolve(
                "src/main/java/com/cielcompanion/ui/CielGui.java"));
        int hide = speech.indexOf("gui.hideBeforeMediaResume()");
        int resume = speech.indexOf("HabitTrackerService.resumeMediaAfterSpeech()");
        require(hide >= 0 && resume > hide,
                "media resume must follow the synchronous orb hide");
        require(speech.contains("Orb hide did not complete; leaving owned media paused."),
                "failed orb hide must fail closed without resuming media");
        require(speech.contains("finally {")
                        && speech.indexOf("finally {") < speech.indexOf("CielState.getCielGui().ifPresent(gui -> gui.setState(CielGui.GuiState.IDLE))"),
                "GUI idle cleanup must remain on the failure path");
        require(gui.contains("completed.await(250, TimeUnit.MILLISECONDS)"),
                "EDT handoff must be bounded");
        require(gui.contains("frame.setVisible(false);") && gui.contains("frame.setAlwaysOnTop(false);"),
                "orb hide must remove visibility and topmost state");
        System.out.println("Media speech ordering regression passed: orb hide precedes owned resume and failure stays paused.");
    }
}
