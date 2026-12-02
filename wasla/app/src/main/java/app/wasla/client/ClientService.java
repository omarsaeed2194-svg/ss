package app.wasla.client;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.net.wifi.p2p.WifiP2pInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.Closeable;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import app.wasla.Notifs;
import app.wasla.Phones;
import app.wasla.Prefs;
import app.wasla.WifiDirect;
import app.wasla.core.Channel;
import app.wasla.core.Json;
import app.wasla.core.Proto;
import app.wasla.core.WifiDirectIds;

/**
 * Runs on the main phone. Finds the SIM phone on its hotspot, the same Wi-Fi, over Bluetooth or
 * Wi-Fi Direct,
 * keeps an encrypted connection to it, and turns its SMS and calls into notifications here.
 */
public class ClientService extends Service {
    public static final String ACTION_STOP = "app.wasla.client.STOP";

    public static final int OFF = 0;
    public static final int SEARCHING = 1;
    public static final int CONNECTED = 2;
    public static final int WRONG_CODE = 3;

    /** Screens implement this to hear every message from the SIM phone (on the main thread). */
    public interface Listener {
        void onWaslaEvent(JSONObject event);
    }

    private static volatile ClientService instance;
    private static volatile int state = OFF;
    private static volatile String hostAddress;
    public static final String VIA_WIFI = "wifi";
    public static final String VIA_BLUETOOTH = "bluetooth";
    public static final String VIA_WIFI_DIRECT = "wifi-direct";
    private static volatile String via = VIA_WIFI;
    private static volatile JSONObject hostStatus;
    private static volatile String callState = "idle";
    private static volatile String callNumber = "";
    private static final List<JSONObject> SMS = new ArrayList<>(); // newest first
    private static final List<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static final AtomicInteger SMS_IDS = new AtomicInteger((int) (System.currentTimeMillis() & 0xffff));

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService out = Executors.newSingleThreadExecutor();
    private final Object wake = new Object();
    private volatile boolean running;
    private volatile Channel channel;
    private volatile long lastHeard; // SystemClock.uptimeMillis() of the last message
    private WifiDirect wifiDirect;      // opened on first use, on the connection thread
    private PowerManager.WakeLock eventLock;
    private ConnectivityManager.NetworkCallback networkCallback;
    private final Map<String, Long> seenSms = new LinkedHashMap<>();
    private final Map<String, Long> seenMissed = new HashMap<>();
    private String lastNotificationText = "";

    private final Runnable pinger = new Runnable() {
        @Override
        public void run() {
            send(Json.of("ping"));
            // Bluetooth sockets have no read timeout: drop a link that stayed silent for 80 s of
            // awake time (uptime does not count deep sleep, like a socket timeout).
            Channel c = channel;
            if (c != null && VIA_BLUETOOTH.equals(via) && SystemClock.uptimeMillis() - lastHeard > 80_000) c.close();
            main.postDelayed(this, 25_000);
        }
    };

    // ---------------------------------------------------------------- public API for screens

    public static void start(Context c) {
        Prefs.setEnabled(c, true);
        c.startForegroundService(new Intent(c, ClientService.class));
    }

    public static void stop(Context c) {
        Prefs.setEnabled(c, false);
        c.stopService(new Intent(c, ClientService.class));
    }

    /** Starts the service, or makes a running one drop its connection and search again. */
    public static void reconnect(Context c) {
        ClientService s = instance;
        if (s == null) start(c);
        else s.kick(true);
    }

    public static boolean isRunning() {
        return instance != null;
    }

    public static int state() {
        return state;
    }

    public static String hostAddress() {
        return hostAddress;
    }

    /** How we reach the SIM phone, in words for the screen: "بالبلوتوث" and so on. */
    public static String viaLabel() {
        switch (via) {
            case VIA_BLUETOOTH:
                return "بالبلوتوث";
            case VIA_WIFI_DIRECT:
                return "بالواي فاي المباشر";
            default:
                return "بالواي فاي";
        }
    }

    /** Look for the SIM phone again right now (e.g. after a setting changed). */
    public static void lookNow() {
        ClientService s = instance;
        if (s != null) s.kick(false);
    }

    public static JSONObject hostStatus() {
        return hostStatus;
    }

    public static String callState() {
        return callState;
    }

    public static String callNumber() {
        return callNumber;
    }

    public static List<JSONObject> smsSnapshot() {
        synchronized (SMS) {
            return new ArrayList<>(SMS);
        }
    }

    public static void listen(Listener l) {
        LISTENERS.add(l);
    }

    public static void unlisten(Listener l) {
        LISTENERS.remove(l);
    }

    /** Sends a command to the SIM phone. Returns false when not connected. */
    public static boolean send(JSONObject message) {
        ClientService s = instance;
        if (s == null) return false;
        Channel c = s.channel;
        if (c == null) return false;
        try {
            s.out.execute(() -> {
                try {
                    c.send(message);
                } catch (IOException e) {
                    c.close();
                }
            });
            return true;
        } catch (RejectedExecutionException e) {
            return false;
        }
    }

    /** Asks the SIM phone to send an SMS. Returns the request id, or -1 when not connected. */
    public static int sendSms(String to, String body) {
        int id = SMS_IDS.incrementAndGet();
        return send(Json.of("sendSms", "id", id, "to", to, "body", body)) ? id : -1;
    }

    // ---------------------------------------------------------------- lifecycle

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        running = true;
        startInForeground();

        PowerManager pm = getSystemService(PowerManager.class);
        eventLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wasla:client-event");
        eventLock.setReferenceCounted(false);

        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                kick(false); // a Wi-Fi network just came up: look for the SIM phone now
            }
        };
        try {
            getSystemService(ConnectivityManager.class).registerNetworkCallback(
                    new NetworkRequest.Builder()
                            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                            // a hotspot with mobile data off still counts
                            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                            .build(),
                    networkCallback);
        } catch (RuntimeException e) {
            networkCallback = null;
        }

        IntentFilter bt = new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(bluetoothChanged, bt, RECEIVER_EXPORTED);
        else registerReceiver(bluetoothChanged, bt);

        new Thread(this::runLoop, "wasla-client").start();
        main.postDelayed(pinger, 25_000);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            Prefs.setEnabled(this, false);
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        instance = null;
        kick(true);
        main.removeCallbacksAndMessages(null);
        if (networkCallback != null) {
            try {
                getSystemService(ConnectivityManager.class).unregisterNetworkCallback(networkCallback);
            } catch (RuntimeException ignored) {
                // already gone
            }
        }
        try {
            unregisterReceiver(bluetoothChanged);
        } catch (IllegalArgumentException ignored) {
            // was not registered
        }
        out.shutdownNow();
        WifiDirect wd = wifiDirect;
        if (wd != null) {
            new Thread(() -> { // leave() waits for callbacks on the main thread
                wd.leave();
                wd.close();
            }, "wasla-wifi-direct-leave").start();
        }
        state = OFF;
        hostStatus = null;
        callState = "idle";
        Notifs.cancelCall(this);
        dispatch(Json.of("local"));
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private String notificationText() {
        switch (state) {
            case CONNECTED: {
                JSONObject st = hostStatus;
                int battery = st == null ? -1 : st.optInt("battery", -1);
                return "متصلة بموبايل الشريحة " + viaLabel() + " ✓"
                        + (battery >= 0 ? "  🔋" + battery + "%" : "");
            }
            case WRONG_CODE:
                return "كود الربط غلط — افتح وصلة واكتبه تاني";
            default:
                return "بتدوّر على موبايل الشريحة… بالبلوتوث أو الواي فاي";
        }
    }

    private Notification buildNotification(String text) {
        return Notifs.service(this, ClientActivity.class, ClientService.class, ACTION_STOP, "وصلة", text);
    }

    private void startInForeground() {
        lastNotificationText = notificationText();
        Notification n = buildNotification(lastNotificationText);
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(Notifs.ID_SERVICE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING);
        } else {
            startForeground(Notifs.ID_SERVICE, n);
        }
    }

    private void updateNotification() {
        if (!running) return;
        String text = notificationText();
        if (text.equals(lastNotificationText)) return;
        lastNotificationText = text;
        getSystemService(NotificationManager.class).notify(Notifs.ID_SERVICE, buildNotification(text));
    }

    private void setState(int s) {
        state = s;
        updateNotification();
        dispatch(Json.of("local"));
    }

    private void dispatch(JSONObject event) {
        main.post(() -> {
            for (Listener l : LISTENERS) l.onWaslaEvent(event);
        });
    }

    // ---------------------------------------------------------------- connection loop

    private void kick(boolean dropConnection) {
        if (dropConnection) {
            Channel c = channel;
            if (c != null) c.close();
        }
        synchronized (wake) {
            wake.notifyAll();
        }
    }

    private void pause(long ms) {
        synchronized (wake) {
            try {
                wake.wait(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private final BroadcastReceiver bluetoothChanged = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            if (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1) == BluetoothAdapter.STATE_ON) kick(false);
        }
    };

    private void runLoop() {
        long backoff = 2_000;
        while (running) {
            String code = Prefs.clientCode(this);
            if (code.isEmpty()) {
                setState(OFF);
                pause(60_000);
                continue;
            }
            byte[] key = Prefs.pairingKey(code);
            if (state != WRONG_CODE) setState(SEARCHING);

            Channel c;
            try {
                c = connect(key);
            } catch (Channel.AuthException e) {
                setState(WRONG_CODE);
                pause(30_000);
                continue;
            }
            if (c == null) {
                pause(backoff);
                backoff = Math.min(backoff * 2, 20_000);
                continue;
            }

            channel = c;
            backoff = 2_000;
            lastHeard = SystemClock.uptimeMillis();
            setState(CONNECTED);
            send(Json.of("sync", "since", Prefs.lastSync(this)));
            send(Json.of("getSms", "limit", 300));
            try {
                JSONObject m;
                while (running && (m = c.receive()) != null) {
                    lastHeard = SystemClock.uptimeMillis();
                    eventLock.acquire(5_000);
                    handle(m);
                }
            } catch (IOException e) {
                // disconnected (or a damaged frame); search again
            } finally {
                channel = null;
                c.close();
            }

            if (!"idle".equals(callState)) {
                callState = "idle";
                Notifs.cancelCall(this);
            }
            if (!running) break;
            setState(SEARCHING);
            pause(1_000);
        }
    }

    /**
     * Finds the SIM phone and runs the handshake: Wi-Fi first (hotspot or the same network),
     * then Bluetooth, then Wi-Fi Direct. Returns null when it is nowhere to be found.
     *
     * @throws Channel.AuthException when the SIM phone answered but the pairing code is wrong
     */
    private Channel connect(byte[] key) throws Channel.AuthException {
        Socket s = findHost();
        if (s != null) {
            try {
                Channel c = Channel.clientHandshake(s, key);
                // We ping every 25 s; silence for 80 s means the SIM phone is gone.
                s.setSoTimeout(80_000);
                hostAddress = s.getInetAddress().getHostAddress();
                via = VIA_WIFI;
                Prefs.setLastHost(this, hostAddress);
                return c;
            } catch (Channel.AuthException e) {
                closeQuietly(s);
                throw e;
            } catch (IOException e) {
                closeQuietly(s);
            }
        }
        Channel c = connectBluetooth(key);
        return c != null ? c : connectWifiDirect(key);
    }

    /**
     * Joins the SIM phone's private Wi-Fi Direct group (name and password come from the pairing
     * code) and connects to it over TCP. Only when the user switched Wi-Fi Direct on here.
     */
    private Channel connectWifiDirect(byte[] key) throws Channel.AuthException {
        if (!Prefs.wifiDirect(this) || !WifiDirect.permitted(this) || !WifiDirect.wifiOn(this)) return null;
        if (wifiDirect == null) wifiDirect = WifiDirect.open(this);
        WifiDirect wd = wifiDirect;
        if (wd == null) return null;

        WifiP2pInfo info = wd.connectionInfo();
        if (info == null || !info.groupFormed || info.isGroupOwner || info.groupOwnerAddress == null) {
            info = wd.join(WifiDirectIds.networkName(key), WifiDirectIds.passphrase(key));
        }
        if (info == null || !running) return null;
        // The group's interface is a local network every app can reach, so no binding here.
        String owner = info.groupOwnerAddress.getHostAddress();
        Socket s = tryConnect(null, owner);
        if (s == null) return null;
        try {
            Channel c = Channel.clientHandshake(s, key);
            s.setSoTimeout(80_000);
            hostAddress = owner;
            via = VIA_WIFI_DIRECT;
            return c;
        } catch (Channel.AuthException e) {
            closeQuietly(s);
            throw e;
        } catch (IOException e) {
            closeQuietly(s);
            return null;
        }
    }

    /**
     * Tries the phones paired with this one over Bluetooth, the last one that worked first.
     * The SIM phone answers on Wasla's Bluetooth service; other phones simply refuse.
     */
    private Channel connectBluetooth(byte[] key) throws Channel.AuthException {
        BluetoothManager bm = getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = bm == null ? null : bm.getAdapter();
        if (adapter == null) return null;
        if (Build.VERSION.SDK_INT >= 31
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            return null;
        }
        List<BluetoothDevice> phones = new ArrayList<>();
        try {
            if (!adapter.isEnabled()) return null;
            String last = Prefs.lastBluetooth(this);
            for (BluetoothDevice d : adapter.getBondedDevices()) {
                BluetoothClass cls = d.getBluetoothClass();
                if (cls != null && cls.getMajorDeviceClass() != BluetoothClass.Device.Major.PHONE) continue;
                if (d.getAddress().equals(last)) phones.add(0, d);
                else phones.add(d);
            }
        } catch (SecurityException e) {
            return null;
        }

        for (BluetoothDevice d : phones) {
            if (!running) return null;
            BluetoothSocket s = null;
            try {
                s = d.createInsecureRfcommSocketToServiceRecord(Proto.BT_UUID);
                s.connect();
                BluetoothSocket link = s;
                Runnable stalled = () -> closeQuietly(link); // no read timeout on Bluetooth
                main.postDelayed(stalled, 15_000);
                Channel c;
                try {
                    c = Channel.clientHandshake(s.getInputStream(), s.getOutputStream(), s, key);
                } finally {
                    main.removeCallbacks(stalled);
                }
                String name = d.getName();
                hostAddress = name == null || name.isEmpty() ? d.getAddress() : name;
                via = VIA_BLUETOOTH;
                Prefs.setLastBluetooth(this, d.getAddress());
                return c;
            } catch (Channel.AuthException e) {
                closeQuietly(s);
                throw e;
            } catch (IOException | SecurityException e) {
                closeQuietly(s); // not running Wasla, out of range, or Bluetooth went off
            }
        }
        return null;
    }

    private static void closeQuietly(Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (IOException ignored) {
            // already closed
        }
    }

    /**
     * The SIM phone is always reached over Wi-Fi (its hotspot, or the home Wi-Fi). Every socket is
     * bound to that Wi-Fi network explicitly, so the link works the same when the hotspot has no
     * internet (mobile data off, no bundle) and Android does not treat it as the default network.
     */
    private Socket findHost() {
        Network wifi = wifiNetwork();
        LinkedHashSet<String> candidates = new LinkedHashSet<>();
        String manual = Prefs.manualHost(this);
        if (!manual.isEmpty()) candidates.add(manual);
        String last = Prefs.lastHost(this);
        if (!last.isEmpty()) candidates.add(last);
        candidates.addAll(wifiGateways()); // on the SIM phone's hotspot, the SIM phone is the gateway
        for (String h : candidates) {
            Socket s = tryConnect(wifi, h);
            if (s != null) return s;
        }
        if (wifi == null) return null; // no Wi-Fi: nothing to broadcast on, Bluetooth is next
        for (String h : discover(wifi)) { // same home Wi-Fi: ask the network
            if (candidates.contains(h)) continue;
            Socket s = tryConnect(wifi, h);
            if (s != null) return s;
        }
        return null;
    }

    @SuppressWarnings("deprecation")
    private Network wifiNetwork() {
        try {
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return n;
            }
        } catch (RuntimeException ignored) {
            // no network info
        }
        return null;
    }

    private static Socket tryConnect(Network wifi, String host) {
        Socket s = new Socket();
        try {
            if (wifi != null) {
                try {
                    wifi.bindSocket(s);
                } catch (IOException | RuntimeException e) {
                    // Wi-Fi went away meanwhile; let the system pick the route
                }
            }
            s.connect(new InetSocketAddress(host, Proto.TCP_PORT), 2_000);
            s.setTcpNoDelay(true);
            s.setKeepAlive(true);
            return s;
        } catch (IOException | IllegalArgumentException | SecurityException e) {
            try {
                s.close();
            } catch (IOException ignored) {
                // nothing to do
            }
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    private List<String> wifiGateways() {
        List<String> result = new ArrayList<>();
        try {
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue;
                LinkProperties lp = cm.getLinkProperties(n);
                if (lp == null) continue;
                for (RouteInfo r : lp.getRoutes()) {
                    InetAddress g = r.getGateway();
                    if (r.isDefaultRoute() && g instanceof Inet4Address && !g.isAnyLocalAddress()) {
                        result.add(g.getHostAddress());
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // no network info
        }
        return result;
    }

    private List<String> discover(Network wifi) {
        List<String> found = new ArrayList<>();
        try (DatagramSocket ds = new DatagramSocket()) {
            if (wifi != null) {
                try {
                    wifi.bindSocket(ds);
                } catch (IOException | RuntimeException e) {
                    // Wi-Fi went away meanwhile; broadcast on whatever is up
                }
            }
            ds.setBroadcast(true);
            ds.setSoTimeout(300);
            byte[] q = Proto.DISCOVER.getBytes(StandardCharsets.UTF_8);
            Set<InetAddress> targets = new LinkedHashSet<>();
            targets.add(InetAddress.getByName("255.255.255.255"));
            Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();
            if (all != null) {
                for (NetworkInterface ni : Collections.list(all)) {
                    if (!ni.isUp() || ni.isLoopback()) continue;
                    for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                        if (ia.getBroadcast() != null) targets.add(ia.getBroadcast());
                    }
                }
            }
            for (InetAddress t : targets) {
                try {
                    ds.send(new DatagramPacket(q, q.length, t, Proto.UDP_PORT));
                } catch (IOException ignored) {
                    // that interface cannot broadcast
                }
            }
            long end = System.currentTimeMillis() + 1_500;
            byte[] buf = new byte[256];
            while (System.currentTimeMillis() < end) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    ds.receive(p);
                } catch (SocketTimeoutException e) {
                    continue;
                }
                String answer = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8).trim();
                String h = p.getAddress().getHostAddress();
                if (Proto.HERE.equals(answer) && !found.contains(h)) found.add(h);
            }
        } catch (IOException ignored) {
            // no network
        }
        return found;
    }

    // ---------------------------------------------------------------- messages from the SIM phone

    private void handle(JSONObject m) {
        long now = m.optLong("now", 0);
        String type = m.optString("t");
        // Everything the SIM phone had up to "now" has reached us. Pongs are skipped only to
        // avoid a disk write every 25 seconds.
        if (now > Prefs.lastSync(this) && !"pong".equals(type)) Prefs.setLastSync(this, now);

        switch (type) {
            case "status": {
                hostStatus = m;
                updateNotification();
                String call = m.optString("call", "idle");
                if (!call.equals(callState)) applyCall(call, m.optString("callNumber"));
                break;
            }
            case "call":
                applyCall(m.optString("state"), m.optString("number"));
                break;
            case "sms": {
                String from = m.optString("from");
                String body = m.optString("body");
                long ts = m.optLong("ts", now);
                addSms(Json.obj("a", from, "b", body, "d", ts, "o", false));
                if (firstTimeSms(from, body)) Notifs.sms(this, from, body, ts);
                break;
            }
            case "missed":
                notifyMissed(m.optString("number"), m.optLong("ts", now));
                break;
            case "sync": {
                JSONArray sms = m.optJSONArray("sms");
                for (int i = 0; sms != null && i < sms.length(); i++) {
                    JSONObject s = sms.optJSONObject(i);
                    if (s == null) continue;
                    String from = s.optString("a");
                    String body = s.optString("b");
                    if (firstTimeSms(from, body)) Notifs.sms(this, from, body, s.optLong("d"));
                }
                JSONArray missed = m.optJSONArray("missed");
                for (int i = 0; missed != null && i < missed.length(); i++) {
                    JSONObject c = missed.optJSONObject(i);
                    if (c != null) notifyMissed(c.optString("n"), c.optLong("d"));
                }
                break;
            }
            case "smsList": {
                JSONArray items = m.optJSONArray("items");
                List<JSONObject> list = new ArrayList<>();
                for (int i = 0; items != null && i < items.length(); i++) {
                    JSONObject s = items.optJSONObject(i);
                    if (s != null) list.add(s);
                }
                synchronized (SMS) {
                    SMS.clear();
                    SMS.addAll(list);
                }
                break;
            }
            case "smsSent":
                if (m.optBoolean("ok")) {
                    send(Json.of("getSms", "limit", 300));
                } else if (LISTENERS.isEmpty()) {
                    Notifs.info(this, "الرسالة ما اتبعتتش", m.optString("error", "حصلت مشكلة في الإرسال"));
                }
                break;
            case "ussd":
                if (LISTENERS.isEmpty()) {
                    Notifs.info(this, "رد الكود " + m.optString("code"),
                            m.optBoolean("ok") ? m.optString("text") : m.optString("error"));
                }
                break;
            case "error":
                if (LISTENERS.isEmpty()) Notifs.info(this, "وصلة", m.optString("message"));
                break;
            default:
                break;
        }
        dispatch(m);
    }

    private void applyCall(String state, String number) {
        switch (state) {
            case "ringing":
                callState = "ringing";
                callNumber = number;
                Notifs.incomingCall(this, number);
                break;
            case "offhook":
                callState = "offhook";
                callNumber = number;
                Notifs.cancelCall(this); // stops the ringtone before the quiet in-call notice
                Notifs.ongoingCall(this, number);
                break;
            default:
                if (!"idle".equals(callState)) {
                    callState = "idle";
                    callNumber = "";
                    Notifs.cancelCall(this);
                }
                break;
        }
    }

    private static void addSms(JSONObject sms) {
        synchronized (SMS) {
            SMS.add(0, sms);
            while (SMS.size() > 1000) SMS.remove(SMS.size() - 1);
        }
    }

    /** False if we already showed this exact message in the last 10 minutes. */
    private boolean firstTimeSms(String from, String body) {
        long now = System.currentTimeMillis();
        String key = Phones.norm(from) + "|" + body.hashCode();
        synchronized (seenSms) {
            Long before = seenSms.get(key);
            seenSms.remove(key);
            seenSms.put(key, now);
            Iterator<Map.Entry<String, Long>> it = seenSms.entrySet().iterator();
            while (seenSms.size() > 300 && it.hasNext()) {
                it.next();
                it.remove();
            }
            return before == null || now - before > 10 * 60_000;
        }
    }

    private void notifyMissed(String number, long when) {
        String key = Phones.norm(number);
        synchronized (seenMissed) {
            Long before = seenMissed.get(key);
            seenMissed.put(key, when);
            if (before != null && Math.abs(when - before) < 90_000) return;
        }
        Notifs.missedCall(this, number, when);
    }
}
