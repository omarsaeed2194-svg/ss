package app.wasla.client;

import android.app.NotificationManager;
import android.os.Bundle;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import app.wasla.WaslaActivity;
import app.wasla.Notifs;
import app.wasla.Phones;
import app.wasla.R;
import app.wasla.core.Json;

/** One SMS conversation, sent and received through the SIM phone. */
public class ConversationActivity extends WaslaActivity implements ClientService.Listener {
    public static final String EXTRA_ADDRESS = "address";

    private final List<JSONObject> messages = new ArrayList<>(); // oldest first
    private final List<JSONObject> pending = new ArrayList<>();  // sent from here, not yet in the SIM phone's list
    private String address;
    private EditText to;
    private EditText input;
    private ListView list;
    private Adapter adapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_conversation);
        to = findViewById(R.id.to);
        input = findViewById(R.id.input);
        list = findViewById(R.id.list);
        adapter = new Adapter();
        list.setAdapter(adapter);
        findViewById(R.id.send).setOnClickListener(v -> send());

        address = getIntent().getStringExtra(EXTRA_ADDRESS);
        if (address == null || address.isEmpty()) {
            address = null;
            to.setVisibility(View.VISIBLE);
            setTitle("رسالة جديدة");
        } else {
            to.setVisibility(View.GONE);
            setTitle(Phones.label(this, address));
            if (Phones.isAlpha(address)) {
                input.setEnabled(false);
                input.setHint("مينفعش ترد على الراسل ده");
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        ClientService.listen(this);
        if (address != null) getSystemService(NotificationManager.class).cancel(Notifs.smsId(address));
        rebuild();
        ClientService.send(Json.of("getSms", "limit", 300));
    }

    @Override
    protected void onPause() {
        ClientService.unlisten(this);
        super.onPause();
    }

    @Override
    public void onWaslaEvent(JSONObject e) {
        switch (e.optString("t")) {
            case "smsList":
            case "sms":
                rebuild();
                break;
            case "smsSent": {
                int id = e.optInt("id");
                for (JSONObject p : pending) {
                    if (p.optInt("id") == id) {
                        Json.put(p, "state", e.optBoolean("ok") ? "sent" : "failed");
                        if (!e.optBoolean("ok")) {
                            Toast.makeText(this, "الرسالة ما اتبعتتش: " + e.optString("error"), Toast.LENGTH_LONG).show();
                        }
                    }
                }
                adapter.notifyDataSetChanged();
                break;
            }
            default:
                break;
        }
    }

    private void send() {
        String body = input.getText().toString();
        if (body.trim().isEmpty()) return;
        String target = address != null ? address : to.getText().toString().trim();
        if (target.isEmpty()) {
            to.setError("اكتب الرقم");
            return;
        }
        int id = ClientService.sendSms(target, body);
        if (id < 0) {
            Toast.makeText(this, "مش متصلة بموبايل الشريحة دلوقتي", Toast.LENGTH_LONG).show();
            return;
        }
        pending.add(Json.obj("id", id, "a", target, "b", body, "d", System.currentTimeMillis(), "o", true,
                "state", "sending"));
        input.setText("");
        if (address == null) {
            address = target;
            to.setVisibility(View.GONE);
            setTitle(Phones.label(this, address));
        }
        rebuild();
    }

    private void rebuild() {
        messages.clear();
        if (address != null) {
            String key = Phones.norm(address);
            List<JSONObject> all = ClientService.smsSnapshot();
            for (int i = all.size() - 1; i >= 0; i--) {
                JSONObject m = all.get(i);
                if (key.equals(Phones.norm(m.optString("a")))) messages.add(m);
            }
            // Drop our pending copies once the SIM phone's own list contains the sent message.
            for (Iterator<JSONObject> it = pending.iterator(); it.hasNext(); ) {
                JSONObject p = it.next();
                for (JSONObject m : messages) {
                    if (m.optBoolean("o") && m.optString("b").equals(p.optString("b"))
                            && m.optLong("d") >= p.optLong("d") - 120_000) {
                        it.remove();
                        break;
                    }
                }
            }
            messages.addAll(pending);
        }
        adapter.notifyDataSetChanged();
        if (!messages.isEmpty()) list.setSelection(messages.size() - 1);
    }

    private final class Adapter extends BaseAdapter {
        @Override
        public int getCount() {
            return messages.size();
        }

        @Override
        public Object getItem(int position) {
            return messages.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View view, ViewGroup parent) {
            if (view == null) {
                view = LayoutInflater.from(ConversationActivity.this).inflate(R.layout.item_message, parent, false);
            }
            JSONObject m = messages.get(position);
            boolean outgoing = m.optBoolean("o");
            ((LinearLayout) view).setGravity(outgoing ? Gravity.END : Gravity.START);
            TextView bubble = view.findViewById(R.id.bubble);
            bubble.setText(m.optString("b"));
            bubble.setBackgroundResource(outgoing ? R.drawable.bubble_out : R.drawable.bubble_in);
            String meta = Phones.when(ConversationActivity.this, m.optLong("d"));
            String state = m.optString("state");
            if ("sending".equals(state)) meta += " · بيتبعت…";
            else if ("sent".equals(state)) meta += " · اتبعت ✓";
            else if ("failed".equals(state) || m.optBoolean("f")) meta += " · ⚠️ ما اتبعتتش";
            ((TextView) view.findViewById(R.id.meta)).setText(meta);
            return view;
        }
    }
}
