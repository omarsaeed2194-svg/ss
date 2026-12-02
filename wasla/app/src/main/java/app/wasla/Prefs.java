package app.wasla;

import android.content.Context;
import android.content.SharedPreferences;

import app.wasla.core.Channel;

/** Everything Wasla remembers between runs. */
public final class Prefs {
    public static final String ROLE_HOST = "host";     // the phone with the SIM
    public static final String ROLE_CLIENT = "client"; // the phone you hold

    private static String cachedCode;
    private static byte[] cachedKey;

    private Prefs() {
    }

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences("wasla", Context.MODE_PRIVATE);
    }

    public static String role(Context c) {
        return sp(c).getString("role", "");
    }

    public static void setRole(Context c, String role) {
        sp(c).edit().putString("role", role).apply();
    }

    /** Forgets the role, code and everything else, as on a fresh install. */
    public static void reset(Context c) {
        sp(c).edit().clear().apply();
    }

    /** The SIM phone's pairing code, created the first time it is needed. */
    public static synchronized String hostCode(Context c) {
        String code = sp(c).getString("code", "");
        if (code.isEmpty()) {
            code = Channel.newPairingCode();
            sp(c).edit().putString("code", code).apply();
        }
        return code;
    }

    public static String newHostCode(Context c) {
        String code = Channel.newPairingCode();
        sp(c).edit().putString("code", code).apply();
        return code;
    }

    /** The code the user typed on the main phone, or "" before pairing. */
    public static String clientCode(Context c) {
        return sp(c).getString("code", "");
    }

    public static void setClientCode(Context c, String code) {
        sp(c).edit().putString("code", Channel.normalizeCode(code)).apply();
    }

    public static synchronized byte[] pairingKey(String code) {
        if (!code.equals(cachedCode)) {
            cachedKey = Channel.pairingKey(code);
            cachedCode = code;
        }
        return cachedKey;
    }

    /** Address typed by hand on the main phone; empty means "find it automatically". */
    public static String manualHost(Context c) {
        return sp(c).getString("manual_host", "");
    }

    public static void setManualHost(Context c, String host) {
        sp(c).edit().putString("manual_host", host == null ? "" : host.trim()).apply();
    }

    public static String lastHost(Context c) {
        return sp(c).getString("last_host", "");
    }

    public static void setLastHost(Context c, String host) {
        sp(c).edit().putString("last_host", host).apply();
    }

    /** Bluetooth address of the SIM phone the last time it was reached over Bluetooth. */
    public static String lastBluetooth(Context c) {
        return sp(c).getString("last_bt", "");
    }

    public static void setLastBluetooth(Context c, String address) {
        sp(c).edit().putString("last_bt", address).apply();
    }

    /** Whether this phone should use Wi-Fi Direct (switched on by hand on both phones). */
    public static boolean wifiDirect(Context c) {
        return sp(c).getBoolean("wifi_direct", false);
    }

    public static void setWifiDirect(Context c, boolean on) {
        sp(c).edit().putBoolean("wifi_direct", on).apply();
    }

    /** Whether the background service should be running (restored after reboot). */
    public static boolean enabled(Context c) {
        return sp(c).getBoolean("enabled", false);
    }

    public static void setEnabled(Context c, boolean on) {
        sp(c).edit().putBoolean("enabled", on).apply();
    }

    /** SIM-phone clock time up to which the main phone has seen every SMS and missed call. */
    public static long lastSync(Context c) {
        return sp(c).getLong("last_sync", 0);
    }

    public static void setLastSync(Context c, long t) {
        sp(c).edit().putLong("last_sync", t).apply();
    }
}
