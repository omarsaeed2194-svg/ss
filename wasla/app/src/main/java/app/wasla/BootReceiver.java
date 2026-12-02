package app.wasla;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import app.wasla.client.ClientService;
import app.wasla.host.HostService;

/** Brings Wasla back after the phone restarts or the app is updated. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent intent) {
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action) && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }
        if (!Prefs.enabled(c)) return;
        try {
            String role = Prefs.role(c);
            if (Prefs.ROLE_HOST.equals(role)) {
                c.startForegroundService(new Intent(c, HostService.class));
            } else if (Prefs.ROLE_CLIENT.equals(role) && !Prefs.clientCode(c).isEmpty()) {
                c.startForegroundService(new Intent(c, ClientService.class));
            }
        } catch (RuntimeException ignored) {
            // the system refused to start us now; the user can open the app
        }
    }
}
