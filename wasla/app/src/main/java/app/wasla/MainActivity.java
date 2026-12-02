package app.wasla;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

import app.wasla.client.ClientActivity;
import app.wasla.host.HostActivity;

/** First screen: which of your two phones is this? */
public class MainActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String role = Prefs.role(this);
        if (Prefs.ROLE_HOST.equals(role)) {
            open(HostActivity.class);
            return;
        }
        if (Prefs.ROLE_CLIENT.equals(role)) {
            open(ClientActivity.class);
            return;
        }
        setContentView(R.layout.activity_main);
        findViewById(R.id.role_host).setOnClickListener(v -> {
            Prefs.setRole(this, Prefs.ROLE_HOST);
            open(HostActivity.class);
        });
        findViewById(R.id.role_client).setOnClickListener(v -> {
            Prefs.setRole(this, Prefs.ROLE_CLIENT);
            open(ClientActivity.class);
        });
    }

    private void open(Class<?> screen) {
        startActivity(new Intent(this, screen));
        finish();
    }
}
