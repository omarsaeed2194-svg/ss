package app.wasla;

import android.Manifest;
import android.annotation.TargetApi;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.wifi.WifiManager;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pInfo;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Wi-Fi Direct: the two phones talk over Wi-Fi with no router, hotspot, Bluetooth or internet.
 * The SIM phone owns a private group; the main phone joins it with the name and password both
 * derive from the pairing code. Calls block, so never use this from the main thread.
 * Instances exist only on Android 10+ ({@link #open} checks), hence the API level below.
 */
@TargetApi(29)
public final class WifiDirect {
    public static final int OK = 0;
    private static final int TIMEOUT = -1;

    private final Context context;
    private final WifiP2pManager manager;
    private final WifiP2pManager.Channel channel;

    private WifiDirect(Context c, WifiP2pManager manager) {
        this.context = c.getApplicationContext();
        this.manager = manager;
        this.channel = manager.initialize(context, Looper.getMainLooper(), null);
    }

    /** Null when this phone cannot do Wi-Fi Direct the way Wasla needs (Android 10 or newer). */
    public static WifiDirect open(Context c) {
        if (Build.VERSION.SDK_INT < 29) return null;
        if (!c.getPackageManager().hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)) return null;
        WifiP2pManager m = c.getSystemService(WifiP2pManager.class);
        return m == null ? null : new WifiDirect(c, m);
    }

    public static boolean supported(Context c) {
        return Build.VERSION.SDK_INT >= 29
                && c.getPackageManager().hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT);
    }

    /** "Nearby devices" on Android 13+, location before that. */
    public static String permission() {
        return Build.VERSION.SDK_INT >= 33
                ? Manifest.permission.NEARBY_WIFI_DEVICES
                : Manifest.permission.ACCESS_FINE_LOCATION;
    }

    public static boolean permitted(Context c) {
        return c.checkSelfPermission(permission()) == PackageManager.PERMISSION_GRANTED;
    }

    /** Wi-Fi Direct needs Wi-Fi switched on, but not connected to any network. */
    public static boolean wifiOn(Context c) {
        WifiManager wm = c.getApplicationContext().getSystemService(WifiManager.class);
        return wm != null && wm.isWifiEnabled();
    }

    private WifiP2pConfig config(String name, String passphrase) {
        return new WifiP2pConfig.Builder()
                .setNetworkName(name)
                .setPassphrase(passphrase)
                .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ)
                .enablePersistentMode(false)
                .build();
    }

    /** SIM phone: (re)creates the private group. Returns OK or an Android error code. */
    public int createGroup(String name, String passphrase) {
        awaitAction(l -> manager.removeGroup(channel, l));
        return awaitAction(l -> {
            try {
                manager.createGroup(channel, config(name, passphrase), l);
            } catch (SecurityException e) {
                l.onFailure(WifiP2pManager.ERROR);
            }
        });
    }

    /** Main phone: asks to join the group, then waits until it is a member (up to 25 s). */
    public WifiP2pInfo join(String name, String passphrase) {
        int r = awaitAction(l -> {
            try {
                manager.connect(channel, config(name, passphrase), l);
            } catch (SecurityException e) {
                l.onFailure(WifiP2pManager.ERROR);
            }
        });
        if (r != OK) return null;
        long end = SystemClock.uptimeMillis() + 25_000;
        while (SystemClock.uptimeMillis() < end) {
            WifiP2pInfo info = connectionInfo();
            if (info != null && info.groupFormed && !info.isGroupOwner && info.groupOwnerAddress != null) return info;
            SystemClock.sleep(1_000);
        }
        awaitAction(l -> manager.cancelConnect(channel, l));
        return null;
    }

    public WifiP2pInfo connectionInfo() {
        AtomicReference<WifiP2pInfo> out = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        manager.requestConnectionInfo(channel, info -> {
            out.set(info);
            done.countDown();
        });
        await(done);
        return out.get();
    }

    public WifiP2pGroup groupInfo() {
        AtomicReference<WifiP2pGroup> out = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        try {
            manager.requestGroupInfo(channel, group -> {
                out.set(group);
                done.countDown();
            });
        } catch (SecurityException e) {
            return null;
        }
        await(done);
        return out.get();
    }

    /** Leaves (or, on the SIM phone, closes) the group. */
    public void leave() {
        awaitAction(l -> manager.removeGroup(channel, l));
    }

    public void close() {
        channel.close();
    }

    private interface Action {
        void run(WifiP2pManager.ActionListener listener);
    }

    private static int awaitAction(Action action) {
        AtomicReference<Integer> result = new AtomicReference<>(TIMEOUT);
        CountDownLatch done = new CountDownLatch(1);
        action.run(new WifiP2pManager.ActionListener() {
            @Override
            public void onSuccess() {
                result.set(OK);
                done.countDown();
            }

            @Override
            public void onFailure(int reason) {
                result.set(reason);
                done.countDown();
            }
        });
        await(done);
        return result.get();
    }

    private static void await(CountDownLatch done) {
        try {
            done.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
