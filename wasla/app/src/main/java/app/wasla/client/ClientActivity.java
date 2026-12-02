package app.wasla.client;

import android.Manifest;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.ContactsContract;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

import app.wasla.WaslaActivity;
import app.wasla.MainActivity;
import app.wasla.Phones;
import app.wasla.Prefs;
import app.wasla.R;
import app.wasla.WifiDirect;
import app.wasla.core.Channel;
import app.wasla.core.Json;

/** The main phone's home screen: connection status, calls, messages, USSD. */
public class ClientActivity extends WaslaActivity implements ClientService.Listener {
    private static final int REQ_PERMISSIONS = 1;
    private static final int REQ_CONTACT = 2;
    private static final int REQ_WIFI_DIRECT = 3;

    private View setup;
    private View dashboard;
    private EditText codeInput;
    private EditText ipInput;
    private TextView connState;
    private TextView hostInfo;
    private View callBar;
    private TextView callText;
    private Button callAnswer;
    private EditText dialNumber;
    private EditText ussdCode;
    private TextView ussdResult;
    private Button permissions;
    private Button battery;
    private Button toggle;
    private View btSettings;
    private Button wifiDirect;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_client);
        setup = findViewById(R.id.setup);
        dashboard = findViewById(R.id.dashboard);
        codeInput = findViewById(R.id.code_input);
        ipInput = findViewById(R.id.ip_input);
        connState = findViewById(R.id.conn_state);
        hostInfo = findViewById(R.id.host_info);
        callBar = findViewById(R.id.call_bar);
        callText = findViewById(R.id.call_text);
        callAnswer = findViewById(R.id.call_answer);
        dialNumber = findViewById(R.id.dial_number);
        ussdCode = findViewById(R.id.ussd_code);
        ussdResult = findViewById(R.id.ussd_result);
        permissions = findViewById(R.id.permissions);
        battery = findViewById(R.id.battery);
        toggle = findViewById(R.id.toggle);
        btSettings = findViewById(R.id.bt_settings);
        wifiDirect = findViewById(R.id.wifi_direct);
        wifiDirect.setVisibility(WifiDirect.supported(this) ? View.VISIBLE : View.GONE);
        wifiDirect.setOnClickListener(v -> {
            boolean on = !Prefs.wifiDirect(this);
            Prefs.setWifiDirect(this, on);
            if (on && !WifiDirect.permitted(this)) {
                requestPermissions(new String[]{WifiDirect.permission()}, REQ_WIFI_DIRECT);
            }
            ClientService.lookNow();
            refresh();
        });
        btSettings.setOnClickListener(v -> openBluetoothSettings());
        findViewById(R.id.setup_bt).setOnClickListener(v -> openBluetoothSettings());

        findViewById(R.id.connect).setOnClickListener(v -> savePairing());
        findViewById(R.id.setup_cancel).setOnClickListener(v -> showSetup(false));
        findViewById(R.id.edit_pairing).setOnClickListener(v -> showSetup(true));
        findViewById(R.id.open_messages).setOnClickListener(v ->
                startActivity(new Intent(this, ThreadsActivity.class)));
        findViewById(R.id.pick_contact).setOnClickListener(v -> pickContact());
        findViewById(R.id.dial).setOnClickListener(v -> dial());
        findViewById(R.id.ussd_send).setOnClickListener(v -> sendUssd());
        callAnswer.setOnClickListener(v -> command(Json.of("answer")));
        findViewById(R.id.call_end).setOnClickListener(v -> command(Json.of("hangup")));
        permissions.setOnClickListener(v -> askPermissions());
        battery.setOnClickListener(v -> askBatteryExemption());
        toggle.setOnClickListener(v -> {
            if (ClientService.isRunning()) ClientService.stop(this);
            else ClientService.start(this);
            refresh();
        });
        findViewById(R.id.switch_role).setOnClickListener(v -> new AlertDialog.Builder(this)
                .setMessage("الموبايل ده هيبطّل يستقبل رسايل ومكالمات موبايل الشريحة. متأكد؟")
                .setPositiveButton("أيوه", (d, w) -> {
                    ClientService.stop(this);
                    Prefs.reset(this);
                    startActivity(new Intent(this, MainActivity.class));
                    finish();
                })
                .setNegativeButton("لأ", null)
                .show());

        boolean paired = !Prefs.clientCode(this).isEmpty();
        showSetup(!paired);
        if (paired && savedInstanceState == null) {
            if (!ClientService.isRunning()) ClientService.start(this);
            if (!missingPermissions().isEmpty()) askPermissions();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        ClientService.listen(this);
        refresh();
    }

    @Override
    protected void onPause() {
        ClientService.unlisten(this);
        super.onPause();
    }

    @Override
    public void onWaslaEvent(JSONObject e) {
        switch (e.optString("t")) {
            case "ussd":
                ussdResult.setText(e.optBoolean("ok") ? e.optString("text") : "⚠️ " + e.optString("error"));
                break;
            case "error":
                Toast.makeText(this, e.optString("message"), Toast.LENGTH_LONG).show();
                break;
            case "smsSent":
                if (!e.optBoolean("ok")) Toast.makeText(this, "الرسالة ما اتبعتتش: " + e.optString("error"), Toast.LENGTH_LONG).show();
                break;
            default:
                break;
        }
        refresh();
    }

    // ---------------------------------------------------------------- pairing

    private void showSetup(boolean show) {
        setup.setVisibility(show ? View.VISIBLE : View.GONE);
        dashboard.setVisibility(show ? View.GONE : View.VISIBLE);
        findViewById(R.id.setup_cancel).setVisibility(Prefs.clientCode(this).isEmpty() ? View.GONE : View.VISIBLE);
        if (show) {
            codeInput.setText(Prefs.clientCode(this));
            ipInput.setText(Prefs.manualHost(this));
        }
    }

    private void savePairing() {
        String code = Channel.normalizeCode(codeInput.getText().toString());
        if (code.length() != 8) {
            codeInput.setError("الكود ٨ أرقام");
            return;
        }
        Prefs.setClientCode(this, code);
        Prefs.setManualHost(this, ipInput.getText().toString());
        showSetup(false);
        ClientService.reconnect(this);
        if (!missingPermissions().isEmpty()) askPermissions();
        refresh();
    }

    // ---------------------------------------------------------------- actions

    private void command(JSONObject m) {
        if (!ClientService.send(m)) {
            Toast.makeText(this, "مش متصلة بموبايل الشريحة دلوقتي", Toast.LENGTH_LONG).show();
        }
    }

    private void dial() {
        String number = dialNumber.getText().toString().trim();
        if (number.isEmpty()) {
            dialNumber.setError("اكتب الرقم");
            return;
        }
        command(Json.of("dial", "number", number));
    }

    private void sendUssd() {
        String code = ussdCode.getText().toString().trim();
        if (code.isEmpty()) return;
        if (ClientService.send(Json.of("ussd", "code", code))) ussdResult.setText("⏳ مستني رد الشبكة…");
        else Toast.makeText(this, "مش متصلة بموبايل الشريحة دلوقتي", Toast.LENGTH_LONG).show();
    }

    @SuppressWarnings("deprecation")
    private void pickContact() {
        try {
            startActivityForResult(new Intent(Intent.ACTION_PICK, ContactsContract.CommonDataKinds.Phone.CONTENT_URI),
                    REQ_CONTACT);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "مفيش تطبيق أسماء", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_CONTACT || resultCode != RESULT_OK || data == null || data.getData() == null) return;
        try (Cursor c = getContentResolver().query(data.getData(),
                new String[]{ContactsContract.CommonDataKinds.Phone.NUMBER}, null, null, null)) {
            if (c != null && c.moveToFirst()) dialNumber.setText(c.getString(0));
        } catch (RuntimeException ignored) {
            // contact went away
        }
    }

    // ---------------------------------------------------------------- permissions

    private List<String> missingPermissions() {
        List<String> wanted = new ArrayList<>();
        wanted.add(Manifest.permission.READ_CONTACTS);
        if (Build.VERSION.SDK_INT >= 31) wanted.add(Manifest.permission.BLUETOOTH_CONNECT);
        if (Build.VERSION.SDK_INT >= 33) wanted.add(Manifest.permission.POST_NOTIFICATIONS);
        List<String> missing = new ArrayList<>();
        for (String p : wanted) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) missing.add(p);
        }
        return missing;
    }

    private void askPermissions() {
        List<String> missing = missingPermissions();
        if (!missing.isEmpty()) requestPermissions(missing.toArray(new String[0]), REQ_PERMISSIONS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] perms, int[] results) {
        super.onRequestPermissionsResult(requestCode, perms, results);
        if (requestCode == REQ_WIFI_DIRECT) ClientService.lookNow();
        refresh();
    }

    private void openBluetoothSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "مفيش بلوتوث على الموبايل ده", Toast.LENGTH_SHORT).show();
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

    // ---------------------------------------------------------------- display

    private void refresh() {
        boolean running = ClientService.isRunning();
        toggle.setText(running ? "إيقاف" : "تشغيل");

        JSONObject st = ClientService.hostStatus();
        switch (running ? ClientService.state() : ClientService.OFF) {
            case ClientService.CONNECTED:
                connState.setText("✅ متصلة بموبايل الشريحة " + ClientService.viaLabel());
                hostInfo.setText(describe(st));
                break;
            case ClientService.WRONG_CODE:
                connState.setText("❌ كود الربط غلط");
                hostInfo.setText("اضغط «تعديل الربط» واكتب الكود اللي ظاهر على موبايل الشريحة.");
                break;
            case ClientService.SEARCHING:
                connState.setText("🔎 بدوّر على موبايل الشريحة…");
                hostInfo.setText("اتأكد إن «وصلة» شغالة عليه، وإن الموبايلين متوصلين بطريقة من دول: بلوتوث مفتوح في الاتنين ومتعملهم اقتران، أو واي فاي مباشر شغال في الاتنين، أو الموبايل ده على الهوت سبوت بتاعه.");
                break;
            default:
                connState.setText("⏸ وصلة متوقفة");
                hostInfo.setText("اضغط «تشغيل» تحت.");
                break;
        }

        String call = ClientService.callState();
        if ("idle".equals(call) || ClientService.state() != ClientService.CONNECTED) {
            callBar.setVisibility(View.GONE);
        } else {
            callBar.setVisibility(View.VISIBLE);
            String who = Phones.label(this, ClientService.callNumber());
            boolean ringing = "ringing".equals(call);
            callText.setText(ringing ? "📞 بيرن: " + who : "📞 مكالمة شغالة" + (ClientService.callNumber().isEmpty() ? "" : ": " + who));
            callAnswer.setVisibility(ringing ? View.VISIBLE : View.GONE);
        }

        btSettings.setVisibility(ClientService.state() == ClientService.CONNECTED ? View.GONE : View.VISIBLE);
        wifiDirect.setText(Prefs.wifiDirect(this)
                ? "📡 الواي فاي المباشر شغال — اضغط عشان تقفله"
                : "📡 شغّل الواي فاي المباشر (من غير هوت سبوت ولا بلوتوث)");
        permissions.setVisibility(missingPermissions().isEmpty() ? View.GONE : View.VISIBLE);
        PowerManager pm = getSystemService(PowerManager.class);
        battery.setVisibility(pm.isIgnoringBatteryOptimizations(getPackageName()) ? View.GONE : View.VISIBLE);
    }

    private static String describe(JSONObject st) {
        if (st == null) return "";
        StringBuilder sb = new StringBuilder();
        int battery = st.optInt("battery", -1);
        if (battery >= 0) {
            sb.append("🔋 ").append(battery).append('%');
            if (st.optBoolean("charging")) sb.append(" (بيشحن)");
        }
        if (!st.optBoolean("sim", true)) {
            sb.append("\n⚠️ موبايل الشريحة مش شايف الشريحة");
        } else {
            String operator = st.optString("operator");
            int signal = st.optInt("signal", -1);
            if (!operator.isEmpty() || signal >= 0) {
                sb.append("\n📶 ").append(operator);
                if (signal >= 0) sb.append("  ").append(bars(signal));
            }
        }
        int missing = st.optInt("missingPerms");
        if (missing > 0) sb.append("\n⚠️ موبايل الشريحة ناقصه ").append(missing).append(" إذن — افتح وصلة عليه");
        return sb.toString().trim();
    }

    private static String bars(int level) {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 4; i++) sb.append(i <= level ? '●' : '○');
        return sb.toString();
    }
}
