package app.wasla.client;

import android.content.Intent;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import app.wasla.WaslaActivity;
import app.wasla.Phones;
import app.wasla.R;
import app.wasla.core.Json;

/** The SIM phone's SMS, grouped into conversations, newest first. */
public class ThreadsActivity extends WaslaActivity implements ClientService.Listener {
    private final List<JSONObject> threads = new ArrayList<>();
    private TextView empty;
    private Adapter adapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_threads);
        empty = findViewById(R.id.empty);
        ListView list = findViewById(R.id.list);
        adapter = new Adapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> startActivity(
                new Intent(this, ConversationActivity.class)
                        .putExtra(ConversationActivity.EXTRA_ADDRESS, threads.get(position).optString("a"))));
        findViewById(R.id.compose).setOnClickListener(v ->
                startActivity(new Intent(this, ConversationActivity.class)));
    }

    @Override
    protected void onResume() {
        super.onResume();
        ClientService.listen(this);
        rebuild();
        if (!ClientService.send(Json.of("getSms", "limit", 300)) && threads.isEmpty()) {
            empty.setText("مش متصلة بموبايل الشريحة دلوقتي.");
        }
    }

    @Override
    protected void onPause() {
        ClientService.unlisten(this);
        super.onPause();
    }

    @Override
    public void onWaslaEvent(JSONObject e) {
        String t = e.optString("t");
        if ("smsList".equals(t) || "sms".equals(t)) {
            rebuild();
            if ("smsList".equals(t) && threads.isEmpty()) {
                String error = e.optString("error");
                empty.setText(error.isEmpty() ? "مفيش رسايل." : "⚠️ " + error);
            }
        }
    }

    private void rebuild() {
        Map<String, JSONObject> latest = new LinkedHashMap<>();
        for (JSONObject m : ClientService.smsSnapshot()) {
            String key = Phones.norm(m.optString("a"));
            if (!latest.containsKey(key)) latest.put(key, m);
        }
        threads.clear();
        threads.addAll(latest.values());
        adapter.notifyDataSetChanged();
        empty.setVisibility(threads.isEmpty() ? View.VISIBLE : View.GONE);
        if (threads.isEmpty() && ClientService.state() == ClientService.CONNECTED) empty.setText("⏳ بجيب الرسايل…");
    }

    private final class Adapter extends BaseAdapter {
        @Override
        public int getCount() {
            return threads.size();
        }

        @Override
        public Object getItem(int position) {
            return threads.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View view, ViewGroup parent) {
            if (view == null) {
                view = LayoutInflater.from(ThreadsActivity.this).inflate(R.layout.item_thread, parent, false);
            }
            JSONObject m = threads.get(position);
            ((TextView) view.findViewById(R.id.name)).setText(Phones.label(ThreadsActivity.this, m.optString("a")));
            ((TextView) view.findViewById(R.id.time)).setText(Phones.when(ThreadsActivity.this, m.optLong("d")));
            String body = m.optString("b");
            ((TextView) view.findViewById(R.id.snippet)).setText(m.optBoolean("o") ? "أنت: " + body : body);
            return view;
        }
    }
}
