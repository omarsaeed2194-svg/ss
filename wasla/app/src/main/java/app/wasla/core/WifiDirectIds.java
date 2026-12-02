package app.wasla.core;

/**
 * Name and password of the private Wi-Fi Direct network the SIM phone creates. Both come from
 * the pairing code, so the main phone can join with nothing more than the code, and nobody
 * without the code can.
 */
public final class WifiDirectIds {
    private WifiDirectIds() {
    }

    /** Android requires Wi-Fi Direct names to start with "DIRECT-" and two letters or digits. */
    public static String networkName(byte[] pairingKey) {
        return "DIRECT-wa-Wasla-" + hex(Channel.derive(pairingKey, "wifi-direct-name"), 3);
    }

    public static String passphrase(byte[] pairingKey) {
        return hex(Channel.derive(pairingKey, "wifi-direct-pass"), 12);
    }

    private static String hex(byte[] b, int bytes) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < bytes; i++) sb.append(String.format("%02x", b[i] & 0xff));
        return sb.toString();
    }
}
