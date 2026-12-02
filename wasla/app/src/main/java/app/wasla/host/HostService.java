package app.wasla.host;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.database.Cursor;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.net.wifi.p2p.WifiP2pGroup;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.CallLog;
import android.util.Log;
import android.provider.Telephony;
import android.telecom.TelecomManager;
import android.telephony.SignalStrength;
import android.telephony.SmsManager;
import android.telephony.SmsMessage;
import android.telephony.TelephonyManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.Closeable;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

import app.wasla.Notifs;
import app.wasla.Prefs;
import app.wasla.WifiDirect;
import app.wasla.core.Channel;
import app.wasla.core.Json;
import app.wasla.core.Proto;
import app.wasla.core.WifiDirectIds;

/**
 * Runs on the phone that holds the SIM. Waits for the main phone over Bluetooth and on the local
 * network (hotspot or the same Wi-Fi), forwards
 * incoming SMS and calls to it, and carries out what it asks for: send SMS, dial, answer, hang
 * up, run a USSD code.
 */
public class HostService extends Service {
    public static final String ACTION_STOP = "app.wasla.host.STOP";
    private static final String ACTION_SMS_SENT = "app.wasla.host.SMS_SENT";
    private static final String RINGING = TelephonyManager.EXTRA_STATE_RINGING;
    private static final String OFFHOOK = TelephonyManager.EXTRA_STATE_OFFHOOK;
    private static final String IDLE = TelephonyManager.EXTRA_STATE_IDLE;
    private static final String TAG = "Wasla";

    private static volatile HostService instance;
    private static volatile String peer;
    private static volatile String lastError;
    private static volatile String bluetoothStatus = "";
    private static volatile String wifiDirectStatus = "";
    private static final List<Runnable> WATCHERS = new CopyOnWriteArrayList<>();

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService out = Executors.newSingleThreadExecutor();
    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private final Object activeLock = new Object();
    private volatile boolean running;
    private volatile Channel active;
    private volatile ServerSocket server;
    private volatile DatagramSocket udp;
    private volatile BluetoothServerSocket bluetoothServer;
    private final Object bluetoothWake = new Object();
    private final Object wifiDirectWake = new Object();
    private volatile byte[] pairingKey;
    private PowerManager.WakeLock eventLock;
    private WifiManager.MulticastLock multicastLock;

    private final ArrayDeque<Long> failures = new ArrayDeque<>();
    private long lockedUntil;

    private int battery = -1;
    private boolean charging;

    // Call tracking (main thread only)
    private String callState = IDLE;
    private String ringNumber;
    private long ringSince;
    private boolean ringSent;
    private boolean hungUpRemotely;
    private final Runnable ringWithoutNumber = this::sendRinging;

    private final Map<Integer, int[]> smsInFlight = new HashMap<>();
    private int smsRequest;

    private final Runnable statusTick = new Runnable() {
        @Override
        public void run() {
            sendStatus();
            main.postDelayed(this, 60_000);
        }
    };

    // ---------------------------------------------------------------- public API for the UI

    public static void start(Context c) {
        Prefs.setEnabled(c, true);
        c.startForegroundService(new Intent(c, HostService.class));
    }

    public static void stop(Context c) {
        Prefs.setEnabled(c, false);
        c.stopService(new Intent(c, HostService.class));
    }

    public static boolean isRunning() {
        return instance != null;
    }

    /** How the main phone is connected ("بالبلوتوث", "بالواي فاي"), or null. */
    public static String peer() {
        return peer;
    }

    /** One line about the Bluetooth link, for the screen. */
    public static String bluetoothStatus() {
        return bluetoothStatus;
    }

    /** One line about the Wi-Fi Direct group, or "" when it is switched off. */
    public static String wifiDirectStatus() {
        return wifiDirectStatus;
    }

    /** Applies a change to the Wi-Fi Direct switch right away. */
    public static void wifiDirectChanged() {
        HostService s = instance;
        if (s != null) {
            synchronized (s.wifiDirectWake) {
                s.wifiDirectWake.notifyAll();
            }
        }
    }

    public static String lastError() {
        return lastError;
    }

    public static void watch(Runnable r) {
        WATCHERS.add(r);
    }

    public static void unwatch(Runnable r) {
        WATCHERS.remove(r);
    }

    public static List<String> requiredPermissions() {
        List<String> p = new ArrayList<>(Arrays.asList(
                Manifest.permission.RECEIVE_SMS,
                Manifest.permission.READ_SMS,
                Manifest.permission.SEND_SMS,
                Manifest.permission.READ_PHONE_STATE,
                Manifest.permission.READ_CALL_LOG,
                Manifest.permission.CALL_PHONE,
                Manifest.permission.ANSWER_PHONE_CALLS));
        if (Build.VERSION.SDK_INT >= 31) p.add(Manifest.permission.BLUETOOTH_CONNECT);
        if (Build.VERSION.SDK_INT >= 33) p.add(Manifest.permission.POST_NOTIFICATIONS);
        return p;
    }

    public static List<String> missingPermissions(Context c) {
        List<String> missing = new ArrayList<>();
        for (String p : requiredPermissions()) {
            if (c.checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) missing.add(p);
        }
        return missing;
    }

    // ---------------------------------------------------------------- lifecycle

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        running = true;
        lastError = null;
        startInForeground();

        PowerManager pm = getSystemService(PowerManager.class);
        eventLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wasla:host-event");
        eventLock.setReferenceCounted(false);
        WifiManager wifi = getApplicationContext().getSystemService(WifiManager.class);
        if (wifi != null) {
            multicastLock = wifi.createMulticastLock("wasla");
            multicastLock.setReferenceCounted(false);
            multicastLock.acquire();
        }

        register(smsReceiver, new IntentFilter(Telephony.Sms.Intents.SMS_RECEIVED_ACTION),
                Manifest.permission.BROADCAST_SMS, true);
        register(phoneReceiver, new IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED), null, true);
        register(batteryReceiver, new IntentFilter(Intent.ACTION_BATTERY_CHANGED), null, true);
        register(sentReceiver, new IntentFilter(ACTION_SMS_SENT), null, false);

        new Thread(this::serverLoop, "wasla-server").start();
        new Thread(this::discoveryLoop, "wasla-discovery").start();
        new Thread(this::bluetoothLoop, "wasla-bluetooth").start();
        new Thread(this::wifiDirectLoop, "wasla-wifi-direct").start();
        main.postDelayed(statusTick, 60_000);
        changed();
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
        peer = null;
        main.removeCallbacksAndMessages(null);
        for (BroadcastReceiver r : new BroadcastReceiver[]{smsReceiver, phoneReceiver, batteryReceiver, sentReceiver}) {
            try {
                unregisterReceiver(r);
            } catch (IllegalArgumentException ignored) {
                // was not registered
            }
        }
        closeQuietly(server);
        closeQuietly(udp);
        closeQuietly(bluetoothServer);
        synchronized (bluetoothWake) {
            bluetoothWake.notifyAll();
        }
        synchronized (wifiDirectWake) {
            wifiDirectWake.notifyAll(); // the loop closes our Wi-Fi Direct group on its way out
        }
        Channel c = active;
        if (c != null) c.close();
        active = null;
        out.shutdownNow();
        work.shutdownNow();
        if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        for (Runnable r : WATCHERS) main.post(r);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void register(BroadcastReceiver r, IntentFilter f, String permission, boolean fromSystem) {
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(r, f, permission, null, fromSystem ? RECEIVER_EXPORTED : RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(r, f, permission, null);
        }
    }

    private Notification buildNotification() {
        String text = peer != null ? "متصلة بموبايلك الأساسي " + peer + " ✓" : "مستنية موبايلك الأساسي يتوصل…";
        return Notifs.service(this, HostActivity.class, HostService.class, ACTION_STOP,
                "وصلة — موبايل الشريحة", text);
    }

    private void startInForeground() {
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(Notifs.ID_SERVICE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING);
        } else {
            startForeground(Notifs.ID_SERVICE, n);
        }
    }

    /** Refreshes the ongoing notification and any open screen. */
    private void changed() {
        main.post(() -> {
            if (instance == this) {
                getSystemService(NotificationManager.class).notify(Notifs.ID_SERVICE, buildNotification());
            }
            for (Runnable r : WATCHERS) r.run();
        });
    }

    // ---------------------------------------------------------------- network

    private void serverLoop() {
        pairingKey = Prefs.pairingKey(Prefs.hostCode(this));
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(Proto.TCP_PORT));
            server = ss;
            if (!running) {
                ss.close();
                return;
            }
        } catch (IOException e) {
            lastError = "مش قادرة أفتح البورت " + Proto.TCP_PORT + ": " + e.getMessage();
            changed();
            return;
        }
        while (running) {
            try {
                Socket s = server.accept();
                new Thread(() -> serve(s), "wasla-peer").start();
            } catch (IOException e) {
                if (!running) break;
            }
        }
    }

    private void serve(Socket s) {
        if (lockedOut()) {
            closeQuietly(s);
            return;
        }
        Channel c;
        try {
            s.setTcpNoDelay(true);
            s.setKeepAlive(true);
            c = Channel.serverHandshake(s, pairingKey);
            // The main phone pings every 25 s while it is awake. When it sleeps we keep the
            // connection: any event we push wakes it up. Dead links are cleaned up after 30 min.
            s.setSoTimeout(30 * 60_000);
        } catch (Channel.AuthException e) {
            recordFailure();
            closeQuietly(s);
            return;
        } catch (IOException e) {
            closeQuietly(s);
            return;
        }
        runSession(c, viaWifiDirect(s) ? "بالواي فاي المباشر" : "بالواي فاي");
    }

    /** True when the main phone reached us inside our Wi-Fi Direct group (a p2p interface). */
    private static boolean viaWifiDirect(Socket s) {
        try {
            NetworkInterface ni = NetworkInterface.getByInetAddress(s.getLocalAddress());
            return ni != null && ni.getName().startsWith("p2p");
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private void serveBluetooth(BluetoothSocket s) {
        if (lockedOut()) {
            closeQuietly(s);
            return;
        }
        // Bluetooth sockets have no read timeout, so a stalled handshake is cut off by hand.
        Runnable stalled = () -> closeQuietly(s);
        main.postDelayed(stalled, 15_000);
        Channel c;
        try {
            c = Channel.serverHandshake(s.getInputStream(), s.getOutputStream(), s, pairingKey);
        } catch (Channel.AuthException e) {
            recordFailure();
            closeQuietly(s);
            return;
        } catch (IOException e) {
            closeQuietly(s);
            return;
        } finally {
            main.removeCallbacks(stalled);
        }
        // A Bluetooth link that drops (phones too far apart) ends receive() with an error.
        runSession(c, "بالبلوتوث");
    }

    /** Makes {@code c} the main phone's connection and serves it until it ends. */
    private void runSession(Channel c, String via) {
        Channel previous;
        synchronized (activeLock) {
            previous = active;
            active = c;
        }
        if (previous != null) previous.close();
        peer = via;
        lastError = null;
        changed();
        main.post(this::sendStatus);

        try {
            JSONObject m;
            while (running && (m = c.receive()) != null) handle(c, m);
        } catch (IOException ignored) {
            // connection ended
        } finally {
            c.close();
            boolean wasActive;
            synchronized (activeLock) {
                wasActive = active == c;
                if (wasActive) active = null;
            }
            if (wasActive) {
                peer = null;
                changed();
            }
        }
    }

    // ---------------------------------------------------------------- Bluetooth

    // ---------------------------------------------------------------- Wi-Fi Direct

    /**
     * Keeps a private Wi-Fi Direct group up while the switch is on, so the main phone can reach
     * us with no hotspot, no Bluetooth and no internet. The main phone then connects over TCP to
     * our address in that group, exactly as on a hotspot.
     */
    private void wifiDirectLoop() {
        WifiDirect wd = WifiDirect.open(this);
        boolean ours = false;
        while (running) {
            String status;
            if (!Prefs.wifiDirect(this)) {
                if (ours) wd.leave();
                ours = false;
                status = "";
            } else if (wd == null) {
                status = "الموبايل ده ما بيدعمش الواي فاي المباشر (محتاج أندرويد ١٠ أو أحدث)";
            } else if (!WifiDirect.permitted(this)) {
                status = "⚠️ محتاجة إذن «الأجهزة القريبة» عشان الواي فاي المباشر";
            } else if (!WifiDirect.wifiOn(this)) {
                status = "افتح الواي فاي (مش لازم تتوصل بأي شبكة) عشان الواي فاي المباشر يشتغل";
            } else {
                byte[] key = Prefs.pairingKey(Prefs.hostCode(this));
                String name = WifiDirectIds.networkName(key);
                WifiP2pGroup group = wd.groupInfo();
                if (group != null && group.isGroupOwner() && name.equals(group.getNetworkName())) {
                    ours = true;
                } else {
                    int r = wd.createGroup(name, WifiDirectIds.passphrase(key));
                    ours = r == WifiDirect.OK;
                    if (!ours) Log.w(TAG, "Wi-Fi Direct group failed: " + r);
                }
                status = ours ? "الواي فاي المباشر شغال ✓"
                        : "⚠️ الواي فاي المباشر ما اشتغلش — لو الهوت سبوت شغال اقفله. هحاول تاني.";
            }
            if (!status.equals(wifiDirectStatus)) {
                wifiDirectStatus = status;
                changed();
            }
            synchronized (wifiDirectWake) {
                try {
                    if (running) wifiDirectWake.wait(30_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        if (wd != null) {
            if (ours) wd.leave();
            wd.close();
        }
        wifiDirectStatus = "";
    }

    private void setBluetoothStatus(String status) {
        if (!status.equals(bluetoothStatus)) {
            bluetoothStatus = status;
            changed();
        }
    }

    private void bluetoothIdle(long ms) {
        synchronized (bluetoothWake) {
            try {
                bluetoothWake.wait(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Waits for the main phone over Bluetooth, so the two phones work with no hotspot at all. */
    private void bluetoothLoop() {
        BluetoothManager bm = getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = bm == null ? null : bm.getAdapter();
        if (adapter == null) {
            setBluetoothStatus("الموبايل ده ما فيهوش بلوتوث");
            return;
        }
        while (running) {
            if (Build.VERSION.SDK_INT >= 31 && !has(Manifest.permission.BLUETOOTH_CONNECT)) {
                setBluetoothStatus("⚠️ محتاجة إذن «الأجهزة القريبة» عشان البلوتوث");
                bluetoothIdle(10_000);
                continue;
            }
            try {
                if (!adapter.isEnabled()) {
                    setBluetoothStatus("البلوتوث مقفول — افتحه لو عايز تتوصل من غير هوت سبوت");
                    bluetoothIdle(10_000);
                    continue;
                }
                BluetoothServerSocket ss = adapter.listenUsingInsecureRfcommWithServiceRecord(
                        Proto.BT_NAME, Proto.BT_UUID);
                bluetoothServer = ss;
                setBluetoothStatus("البلوتوث شغال ✓");
                while (running) {
                    BluetoothSocket s = ss.accept();
                    new Thread(() -> serveBluetooth(s), "wasla-bt-peer").start();
                }
            } catch (IOException | SecurityException e) {
                // Bluetooth was turned off or the permission was taken away; try again shortly
                closeQuietly(bluetoothServer);
                bluetoothServer = null;
                if (running) bluetoothIdle(5_000);
            }
        }
    }

    private boolean lockedOut() {
        synchronized (failures) {
            return System.currentTimeMillis() < lockedUntil;
        }
    }

    private void recordFailure() {
        synchronized (failures) {
            long now = System.currentTimeMillis();
            failures.addLast(now);
            while (!failures.isEmpty() && now - failures.peekFirst() > 5 * 60_000) failures.removeFirst();
            if (failures.size() >= 5) {
                failures.clear();
                lockedUntil = now + 5 * 60_000;
                lastError = "فيه حد حاول يتوصل بكود غلط ٥ مرات — قفلت الاتصال ٥ دقايق.";
                changed();
            }
        }
    }

    /** Answers "where are you?" broadcasts from the main phone. */
    private void discoveryLoop() {
        try (DatagramSocket ds = new DatagramSocket(null)) {
            ds.setReuseAddress(true);
            ds.setBroadcast(true);
            ds.bind(new InetSocketAddress(Proto.UDP_PORT));
            udp = ds;
            byte[] buf = new byte[256];
            byte[] answer = Proto.HERE.getBytes(StandardCharsets.UTF_8);
            while (running) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                ds.receive(p);
                String msg = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8).trim();
                if (Proto.DISCOVER.equals(msg)) {
                    ds.send(new DatagramPacket(answer, answer.length, p.getAddress(), p.getPort()));
                }
            }
        } catch (IOException ignored) {
            // socket closed on shutdown; manual address and hotspot gateway still work
        }
    }

    /** Sends an event to the main phone, if it is connected. */
    private void push(JSONObject event) {
        Channel c = active;
        if (c == null) return;
        eventLock.acquire(10_000);
        send(c, event);
    }

    private void send(Channel c, JSONObject msg) {
        if (!msg.has("now")) Json.put(msg, "now", System.currentTimeMillis());
        try {
            out.execute(() -> {
                try {
                    c.send(msg);
                } catch (IOException e) {
                    c.close();
                }
            });
        } catch (RejectedExecutionException ignored) {
            // shutting down
        }
    }

    private void background(Runnable r) {
        try {
            work.execute(r);
        } catch (RejectedExecutionException ignored) {
            // shutting down
        }
    }

    private void handle(Channel c, JSONObject m) {
        switch (m.optString("t")) {
            case "ping":
                send(c, Json.of("pong"));
                break;
            case "status":
                main.post(this::sendStatus);
                break;
            case "sync": {
                long since = m.optLong("since");
                background(() -> send(c, syncMessage(since)));
                break;
            }
            case "getSms": {
                int limit = Math.max(1, Math.min(m.optInt("limit", 300), 1000));
                background(() -> send(c, smsList(limit)));
                break;
            }
            case "sendSms": {
                int id = m.optInt("id");
                String to = m.optString("to");
                String body = m.optString("body");
                main.post(() -> sendSms(id, to, body));
                break;
            }
            case "dial": {
                String number = m.optString("number");
                main.post(() -> dial(number));
                break;
            }
            case "answer":
                main.post(this::answer);
                break;
            case "hangup":
                main.post(this::hangUp);
                break;
            case "ussd": {
                String code = m.optString("code");
                main.post(() -> ussd(code));
                break;
            }
            default:
                break;
        }
    }

    // ---------------------------------------------------------------- incoming events

    private final BroadcastReceiver smsReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            SmsMessage[] parts = Telephony.Sms.Intents.getMessagesFromIntent(i);
            if (parts == null) return;
            Map<String, StringBuilder> bySender = new LinkedHashMap<>();
            for (SmsMessage p : parts) {
                if (p == null) continue;
                String from = p.getDisplayOriginatingAddress();
                if (from == null) from = "";
                StringBuilder sb = bySender.get(from);
                if (sb == null) {
                    sb = new StringBuilder();
                    bySender.put(from, sb);
                }
                String body = p.getDisplayMessageBody();
                if (body != null) sb.append(body);
            }
            long now = System.currentTimeMillis();
            for (Map.Entry<String, StringBuilder> e : bySender.entrySet()) {
                push(Json.of("sms", "from", e.getKey(), "body", e.getValue().toString(), "ts", now));
            }
        }
    };

    private final BroadcastReceiver phoneReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            String state = i.getStringExtra(TelephonyManager.EXTRA_STATE);
            @SuppressWarnings("deprecation")
            String number = i.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER);
            if (state != null) onCallState(state, number);
        }
    };

    /**
     * Android sends the phone-state broadcast twice when we may read the caller's number: once
     * without it and once with it. We wait briefly for the number so the main phone rings once.
     */
    private void onCallState(String state, String number) {
        String prev = callState;
        if (RINGING.equals(state)) {
            if (!RINGING.equals(prev)) {
                ringNumber = null;
                ringSince = System.currentTimeMillis();
                ringSent = false;
                hungUpRemotely = false;
            }
            callState = state;
            if (number != null && !number.isEmpty()) ringNumber = number;
            if (ringSent) return;
            main.removeCallbacks(ringWithoutNumber);
            if (ringNumber != null) sendRinging();
            else main.postDelayed(ringWithoutNumber, 800);
        } else if (OFFHOOK.equals(state)) {
            main.removeCallbacks(ringWithoutNumber);
            if (OFFHOOK.equals(prev)) return;
            boolean incoming = RINGING.equals(prev);
            callState = state;
            if (!incoming) ringNumber = null; // outgoing call: forget the last caller
            push(Json.of("call", "state", "offhook", "number", incoming ? nz(ringNumber) : "", "incoming", incoming));
        } else if (IDLE.equals(state)) {
            main.removeCallbacks(ringWithoutNumber);
            if (IDLE.equals(prev)) return;
            callState = state;
            push(Json.of("call", "state", "idle"));
            if (RINGING.equals(prev) && !hungUpRemotely) {
                push(Json.of("missed", "number", nz(ringNumber), "ts", ringSince));
            }
        }
    }

    private void sendRinging() {
        if (ringSent || !RINGING.equals(callState)) return;
        ringSent = true;
        push(Json.of("call", "state", "ringing", "number", nz(ringNumber)));
    }

    private final BroadcastReceiver batteryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            int level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int pct = level >= 0 && scale > 0 ? level * 100 / scale : -1;
            int status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            boolean ch = status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL;
            if (pct != battery || ch != charging) {
                battery = pct;
                charging = ch;
                sendStatus();
            }
        }
    };

    private final BroadcastReceiver sentReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            int id = i.getIntExtra("id", -1);
            boolean ok = getResultCode() == Activity.RESULT_OK;
            int[] st;
            synchronized (smsInFlight) {
                st = smsInFlight.get(id);
                if (st == null) return;
                st[0]--;
                if (!ok) st[1]++;
                if (st[0] > 0) return;
                smsInFlight.remove(id);
            }
            push(Json.of("smsSent", "id", id, "ok", st[1] == 0,
                    "error", st[1] == 0 ? null : "الشبكة رفضت الرسالة — اتأكد من الرصيد والإشارة"));
        }
    };

    private void sendStatus() {
        Channel c = active;
        if (c == null) return;
        TelephonyManager tm = getSystemService(TelephonyManager.class);
        String operator = "";
        int signal = -1;
        boolean sim = false;
        if (tm != null) {
            operator = nz(tm.getNetworkOperatorName());
            sim = tm.getSimState() == TelephonyManager.SIM_STATE_READY;
            if (Build.VERSION.SDK_INT >= 28) {
                SignalStrength ss = tm.getSignalStrength();
                if (ss != null) signal = ss.getLevel();
            }
        }
        String call = RINGING.equals(callState) ? "ringing" : OFFHOOK.equals(callState) ? "offhook" : "idle";
        send(c, Json.of("status",
                "battery", battery,
                "charging", charging,
                "operator", operator,
                "signal", signal,
                "sim", sim,
                "call", call,
                "callNumber", nz(ringNumber),
                "missingPerms", missingPermissions(this).size(),
                "canHangUp", Build.VERSION.SDK_INT >= 28));
    }

    // ---------------------------------------------------------------- commands

    private boolean has(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private void error(String message) {
        push(Json.of("error", "message", message));
    }

    @SuppressWarnings("deprecation")
    private void sendSms(int id, String to, String body) {
        if (to.trim().isEmpty() || body.isEmpty()) {
            push(Json.of("smsSent", "id", id, "ok", false, "error", "الرقم أو الرسالة فاضية"));
            return;
        }
        if (!has(Manifest.permission.SEND_SMS)) {
            push(Json.of("smsSent", "id", id, "ok", false,
                    "error", "موبايل الشريحة مش مدّي «وصلة» إذن إرسال الرسايل"));
            return;
        }
        try {
            SmsManager sm = Build.VERSION.SDK_INT >= 31 ? getSystemService(SmsManager.class) : SmsManager.getDefault();
            ArrayList<String> parts = sm.divideMessage(body);
            ArrayList<PendingIntent> sent = new ArrayList<>();
            for (int k = 0; k < parts.size(); k++) {
                Intent it = new Intent(ACTION_SMS_SENT).setPackage(getPackageName()).putExtra("id", id);
                smsRequest = (smsRequest + 1) & 0x7fffffff;
                sent.add(PendingIntent.getBroadcast(this, smsRequest, it,
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_ONE_SHOT));
            }
            synchronized (smsInFlight) {
                smsInFlight.put(id, new int[]{parts.size(), 0});
            }
            if (parts.size() == 1) {
                sm.sendTextMessage(to.trim(), null, parts.get(0), sent.get(0), null);
            } else {
                sm.sendMultipartTextMessage(to.trim(), null, parts, sent, null);
            }
        } catch (RuntimeException e) {
            synchronized (smsInFlight) {
                smsInFlight.remove(id);
            }
            push(Json.of("smsSent", "id", id, "ok", false, "error", String.valueOf(e.getMessage())));
        }
    }

    private void dial(String number) {
        if (number.trim().isEmpty()) return;
        if (!has(Manifest.permission.CALL_PHONE)) {
            error("موبايل الشريحة مش مدّي «وصلة» إذن الاتصال");
            return;
        }
        try {
            getSystemService(TelecomManager.class).placeCall(Uri.fromParts("tel", number.trim(), null), new Bundle());
        } catch (SecurityException e) {
            error("موبايل الشريحة مش مدّي «وصلة» إذن الاتصال");
        } catch (RuntimeException e) {
            error("ماقدرتش أتصل: " + e.getMessage());
        }
    }

    @SuppressWarnings("deprecation")
    private void answer() {
        if (!has(Manifest.permission.ANSWER_PHONE_CALLS)) {
            error("موبايل الشريحة مش مدّي «وصلة» إذن الرد على المكالمات");
            return;
        }
        try {
            getSystemService(TelecomManager.class).acceptRingingCall();
        } catch (SecurityException e) {
            error("موبايل الشريحة مش مدّي «وصلة» إذن الرد على المكالمات");
        } catch (RuntimeException e) {
            error("ماقدرتش أرد: " + e.getMessage());
        }
    }

    @SuppressWarnings("deprecation")
    private void hangUp() {
        if (Build.VERSION.SDK_INT < 28) {
            error("قفل المكالمة من بعيد محتاج أندرويد ٩ أو أحدث على موبايل الشريحة");
            return;
        }
        if (!has(Manifest.permission.ANSWER_PHONE_CALLS)) {
            error("موبايل الشريحة مش مدّي «وصلة» إذن التحكم في المكالمات");
            return;
        }
        if (RINGING.equals(callState)) hungUpRemotely = true;
        try {
            if (!getSystemService(TelecomManager.class).endCall()) error("مفيش مكالمة أقفلها");
        } catch (SecurityException e) {
            error("موبايل الشريحة مش مدّي «وصلة» إذن التحكم في المكالمات");
        } catch (RuntimeException e) {
            error("ماقدرتش أقفل المكالمة: " + e.getMessage());
        }
    }

    private void ussd(String code) {
        if (code.trim().isEmpty()) return;
        if (!has(Manifest.permission.CALL_PHONE)) {
            push(Json.of("ussd", "ok", false, "code", code, "error", "موبايل الشريحة مش مدّي «وصلة» إذن الاتصال"));
            return;
        }
        try {
            getSystemService(TelephonyManager.class).sendUssdRequest(code.trim(),
                    new TelephonyManager.UssdResponseCallback() {
                        @Override
                        public void onReceiveUssdResponse(TelephonyManager t, String request, CharSequence response) {
                            push(Json.of("ussd", "ok", true, "code", request, "text", String.valueOf(response)));
                        }

                        @Override
                        public void onReceiveUssdResponseFailed(TelephonyManager t, String request, int failureCode) {
                            push(Json.of("ussd", "ok", false, "code", request,
                                    "error", "الشبكة مارجّعتش رد (" + failureCode + ")"));
                        }
                    }, main);
        } catch (SecurityException e) {
            push(Json.of("ussd", "ok", false, "code", code, "error", "موبايل الشريحة مش مدّي «وصلة» إذن الاتصال"));
        } catch (RuntimeException e) {
            push(Json.of("ussd", "ok", false, "code", code, "error", String.valueOf(e.getMessage())));
        }
    }

    /** SMS and missed calls that arrived after {@code since}, for a main phone that was away. */
    private JSONObject syncMessage(long since) {
        JSONObject r = Json.of("sync", "now", System.currentTimeMillis());
        JSONArray sms = new JSONArray();
        JSONArray missed = new JSONArray();
        if (since > 0 && has(Manifest.permission.READ_SMS)) {
            try (Cursor c = getContentResolver().query(Telephony.Sms.Inbox.CONTENT_URI,
                    new String[]{Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE},
                    Telephony.Sms.DATE + " > ?", new String[]{String.valueOf(since)},
                    Telephony.Sms.DATE + " ASC")) {
                while (c != null && c.moveToNext() && sms.length() < 50) {
                    sms.put(Json.obj("a", nz(c.getString(0)), "b", nz(c.getString(1)), "d", c.getLong(2)));
                }
            } catch (RuntimeException ignored) {
                // provider unavailable
            }
        }
        if (since > 0 && has(Manifest.permission.READ_CALL_LOG)) {
            try (Cursor c = getContentResolver().query(CallLog.Calls.CONTENT_URI,
                    new String[]{CallLog.Calls.NUMBER, CallLog.Calls.DATE},
                    CallLog.Calls.TYPE + " = ? AND " + CallLog.Calls.DATE + " > ?",
                    new String[]{String.valueOf(CallLog.Calls.MISSED_TYPE), String.valueOf(since)},
                    CallLog.Calls.DATE + " ASC")) {
                while (c != null && c.moveToNext() && missed.length() < 50) {
                    missed.put(Json.obj("n", nz(c.getString(0)), "d", c.getLong(1)));
                }
            } catch (RuntimeException ignored) {
                // provider unavailable
            }
        }
        Json.put(r, "sms", sms);
        Json.put(r, "missed", missed);
        return r;
    }

    private JSONObject smsList(int limit) {
        JSONArray items = new JSONArray();
        if (!has(Manifest.permission.READ_SMS)) {
            return Json.of("smsList", "items", items,
                    "error", "موبايل الشريحة مش مدّي «وصلة» إذن قراءة الرسايل");
        }
        try (Cursor c = getContentResolver().query(Telephony.Sms.CONTENT_URI,
                new String[]{Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE},
                null, null, Telephony.Sms.DATE + " DESC")) {
            while (c != null && c.moveToNext() && items.length() < limit) {
                int type = c.getInt(3);
                String address = c.getString(0);
                if (type == Telephony.Sms.MESSAGE_TYPE_DRAFT || address == null) continue;
                items.put(Json.obj("a", address, "b", nz(c.getString(1)), "d", c.getLong(2),
                        "o", type != Telephony.Sms.MESSAGE_TYPE_INBOX,
                        "f", type == Telephony.Sms.MESSAGE_TYPE_FAILED));
            }
        } catch (RuntimeException ignored) {
            // provider unavailable
        }
        return Json.of("smsList", "items", items);
    }

    // ---------------------------------------------------------------- utils

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static void closeQuietly(Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (IOException ignored) {
            // nothing to do
        }
    }
}
