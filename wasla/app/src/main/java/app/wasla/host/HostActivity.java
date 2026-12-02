package app.wasla.host;

import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Collections;
import java.util.List;

import app.wasla.WaslaActivity;
import app.wasla.MainActivity;
import app.wasla.Prefs;
import app.wasla.R;
import app.wasla.WifiDirect;

/** Screen on the SIM phone: shows the pairing code and whether the main phone is connected. */
public class HostActivity extends WaslaActivity {
    private static final int REQ_PERMISSIONS = 1;
    private static final int REQ_WIFI_DIRECT = 2;

    private TextView code;
    private TextView status;
    private TextView details;
    private Button toggle;
    private Button permissions;
    private Button battery;
    private Button wifiDirect;
    private final Runnable refresh = this::refresh;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_host);
        code = findViewById(R.id.code);
        status = findViewById(R.id.status);
        details = findViewById(R.id.details);
        toggle = findViewById(R.id.toggle);
        permissions = findViewById(R.id.permissions);
        battery = findViewById(R.id.battery);
        wifiDirect = findViewById(R.id.wifi_direct);
        wifiDirect.setVisibility(WifiDirect.supported(this) ? View.VISIBLE : View.GONE);
        wifiDirect.setOnClickListener(v -> {
            boolean on = !Prefs.wifiDirect(this);
            Prefs.setWifiDirect(this, on);
            if (on && !WifiDirect.permitted(this)) {
                requestPermissions(new String[]{WifiDirect.permission()}, REQ_WIFI_DIRECT);
            }
            HostService.wifiDirectChanged();
            refresh();
        });

        toggle.setOnClickListener(v -> {
            if (HostService.isRunning()) HostService.stop(this);
            else HostService.start(this);
            refresh();
        });
        permissions.setOnClickListener(v -> askPermissions());
        battery.setOnClickListener(v -> askBatteryExemption());
        findViewById(R.id.hotspot).setOnClickListener(v -> openHotspotSettings());
        findViewById(R.id.bt_settings).setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)));
        findViewById(R.id.new_code).setOnClickListener(v -> new AlertDialog.Builder(this)
                .setMessage("لو عملت كود جديد، لازم تكتبه تاني على موبايلك الأساسي. نكمّل؟")
                .setPositiveButton("أيوه", (d, w) -> {
                    Prefs.newHostCode(this);
                    if (HostService.isRunning()) {
                        HostService.stop(this);
                        HostService.start(this);
                    }
                    refresh();
                })
                .setNegativeButton("لأ", null)
                .show());
        findViewById(R.id.switch_role).setOnClickListener(v -> new AlertDialog.Builder(this)
                .setMessage("الموبايل ده هيبطّل يبعت الرسايل والمكالمات. متأكد؟")
                .setPositiveButton("أيوه", (d, w) -> {
                    HostService.stop(this);
                    Prefs.reset(this);
                    startActivity(new Intent(this, MainActivity.class));
                    finish();
                })
                .setNegativeButton("لأ", null)
                .show());

        if (savedInstanceState == null) {
            if (!HostService.missingPermissions(this).isEmpty()) askPermissions();
            else if (!HostService.isRunning()) HostService.start(this);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        HostService.watch(refresh);
        refresh();
    }

    @Override
    protected void onPause() {
        HostService.unwatch(refresh);
        super.onPause();
    }

    private void askPermissions() {
        List<String> missing = HostService.missingPermissions(this);
        if (!missing.isEmpty()) requestPermissions(missing.toArray(new String[0]), REQ_PERMISSIONS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] perms, int[] results) {
        super.onRequestPermissionsResult(requestCode, perms, results);
        if (requestCode == REQ_WIFI_DIRECT) {
            HostService.wifiDirectChanged();
            refresh();
            return;
        }
        if (!HostService.isRunning()) HostService.start(this);
        refresh();
        if (!HostService.missingPermissions(this).isEmpty()) {
            new AlertDialog.Builder(this)
                    .setTitle("فيه أذونات ناقصة")
                    .setMessage("من غيرها «وصلة» مش هتقدر تبعت الرسايل والمكالمات لموبايلك الأساسي.\n\n"
                            + "افتح «الأذونات» واسمح بـ: الرسائل القصيرة، والهاتف، وسجلّ المكالمات، والإشعارات.\n\n"
                            + "لو لقيت الإذن رمادي ومكتوب «إعداد محظور»: من نفس الصفحة اضغط ⋮ فوق ← «السماح بالإعدادات المحظورة»، وبعدين ارجع اسمح بيه.")
                    .setPositiveButton("افتح الإعدادات", (d, w) -> startActivity(
                            new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.parse("package:" + getPackageName()))))
                    .setNegativeButton("بعدين", null)
                    .show();
        }
    }

    private void askBatteryExemption() {
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (ActivityNotFoundException e) {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        }
    }

    private void openHotspotSettings() {
        Intent tether = new Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings");
        try {
            startActivity(tether);
        } catch (ActivityNotFoundException | SecurityException e) {
            startActivity(new Intent(Settings.ACTION_WIRELESS_SETTINGS));
        }
    }

    private void refresh() {
        String c = Prefs.hostCode(this);
        code.setText(c.length() == 8 ? c.substring(0, 4) + " " + c.substring(4) : c);

        boolean running = HostService.isRunning();
        String peer = HostService.peer();
        if (!running) status.setText("⏸ وصلة متوقفة");
        else if (peer != null) status.setText("✅ موبايلك الأساسي متصل " + peer);
        else status.setText("⏳ شغالة ومستنية موبايلك الأساسي");

        StringBuilder sb = new StringBuilder();
        String error = HostService.lastError();
        if (error != null) sb.append("⚠️ ").append(error).append("\n\n");
        String direct = HostService.wifiDirectStatus();
        if (running && !direct.isEmpty()) sb.append("📡 ").append(direct).append("\n\n");
        String bluetooth = HostService.bluetoothStatus();
        if (running && !bluetooth.isEmpty()) sb.append("🔵 ").append(bluetooth).append("\n\n");
        String ips = localAddresses();
        if (!ips.isEmpty()) {
            sb.append("📶 على الواي فاي: لو موبايلك الأساسي مالقاهاش لوحده، اكتب العنوان ده عنده:\n").append(ips);
        } else {
            sb.append("📶 مفيش واي فاي ولا هوت سبوت — مش مشكلة لو هتستخدم البلوتوث.");
        }
        details.setText(sb.toString().trim());

        toggle.setText(running ? "⏹ وقّف وصلة" : "▶️ شغّل وصلة");
        wifiDirect.setText(Prefs.wifiDirect(this)
                ? "📡 الواي فاي المباشر شغال — اضغط عشان تقفله"
                : "📡 شغّل الواي فاي المباشر (من غير هوت سبوت ولا بلوتوث)");

        int missing = HostService.missingPermissions(this).size();
        permissions.setText(missing == 0 ? "✅ كل الأذونات تمام" : "⚠️ ناقص " + missing + " إذن — اضغط هنا");
        permissions.setEnabled(missing > 0);

        PowerManager pm = getSystemService(PowerManager.class);
        battery.setVisibility(pm.isIgnoringBatteryOptimizations(getPackageName()) ? View.GONE : View.VISIBLE);
    }

    static String localAddresses() {
        StringBuilder sb = new StringBuilder();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName();
                if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("dummy")) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        sb.append(a.getHostAddress()).append('\n');
                    }
                }
            }
        } catch (SocketException | NullPointerException ignored) {
            // no interfaces
        }
        return sb.toString().trim();
    }
}
