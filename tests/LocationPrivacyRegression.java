import com.cielcompanion.service.Settings;

/** Regression checks for the safe location policy defaults and profile parser. */
public final class LocationPrivacyRegression {
    public static void main(String[] args) {
        Settings.initialize();
        String expectedMode = args.length == 0 ? "configured" : args[0];
        if (!expectedMode.equals(Settings.getLocationMode())) {
            throw new AssertionError("location mode expected " + expectedMode + " but was " + Settings.getLocationMode());
        }
        boolean expectedVpn = args.length > 1 && Boolean.parseBoolean(args[1]);
        if (expectedVpn != Settings.isLocationVpnEgressAllowed()) {
            throw new AssertionError("VPN egress policy mismatch");
        }
        if (args.length == 0 && (Settings.isLocationSpeakAreaEnabled()
                || Settings.isLocationCoordinateSharingEnabled())) {
            throw new AssertionError("location sharing/speech is not private by default");
        }
        System.out.println("Location privacy regression passed: mode=" + Settings.getLocationMode()
                + ", vpnEgress=" + Settings.isLocationVpnEgressAllowed());
        System.exit(0);
    }
}
