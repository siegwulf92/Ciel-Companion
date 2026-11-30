import com.cielcompanion.service.SystemMonitor;

/** Regression checks for CPU-alert attribution and Windows maintenance filtering. */
public final class SystemGuardianProcessRegression {
    public static void main(String[] args) {
        String[] maintenance = {
            "MsMpEng.exe", "MsMpEngCP.exe", "Antimalware Service Executable",
            "System Idle Process", "Idle", "C:\\Windows\\System32\\trustedinstaller.exe"
        };
        for (String process : maintenance) {
            if (!SystemMonitor.isBackgroundMaintenanceProcess(process)) {
                throw new AssertionError("maintenance process was not filtered: " + process);
            }
        }
        String[] actionable = {"chrome.exe", "game.exe", "my-renderer.exe"};
        for (String process : actionable) {
            if (SystemMonitor.isBackgroundMaintenanceProcess(process)) {
                throw new AssertionError("actionable process was filtered: " + process);
            }
        }
        System.out.println("System guardian process regression passed");
    }
}
