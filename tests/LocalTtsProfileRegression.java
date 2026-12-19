import com.cielcompanion.service.LocalTtsProfile;
import java.nio.file.Files;
import java.nio.file.Path;

/** OneDrive Music is supported without embedding a private reference in the release. */
public class LocalTtsProfileRegression {
    public static void main(String[] args) throws Exception {
        Path home = Files.createTempDirectory("ciel-tts-home-");
        String previous = System.getProperty("user.home");
        try {
            System.setProperty("user.home", home.toString());
            Path oneDrive = home.resolve("OneDrive").resolve("Music");
            Files.createDirectories(oneDrive);
            Path reference = oneDrive.resolve("ciel-reference.wav");
            Files.write(reference, new byte[] { 'R', 'I', 'F', 'F' });
            Path resolved = LocalTtsProfile.resolveReferenceFile("ciel-reference.wav");
            if (!resolved.equals(reference)) throw new AssertionError("OneDrive Music was not selected: " + resolved);
            Path ellipsis = oneDrive.resolve("session restored...wav");
            Files.write(ellipsis, new byte[] { 'E', 'L', 'L' });
            Path ellipsisResolved = LocalTtsProfile.resolveReferenceFile("session restored...wav");
            if (!ellipsisResolved.equals(ellipsis)) {
                throw new AssertionError("Literal ellipsis filename was rejected: " + ellipsisResolved);
            }
            Path invalid = LocalTtsProfile.resolveReferenceFile("..\\escape.wav");
            if (!invalid.endsWith("__invalid_reference__.wav")) {
                throw new AssertionError("Traversal filename was accepted: " + invalid);
            }
            System.out.println("Local TTS reference discovery passed for OneDrive Music.");
        } finally {
            if (previous == null) System.clearProperty("user.home");
            else System.setProperty("user.home", previous);
        }
    }
}
