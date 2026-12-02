package app.wasla.client;

import android.app.NotificationManager;
import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.widget.Toast;

import app.wasla.core.Json;

/** Handles the buttons on the main phone's notifications. */
public class ActionReceiver extends BroadcastReceiver {
    public static final String ANSWER = "app.wasla.ANSWER";
    public static final String HANGUP = "app.wasla.HANGUP";
    public static final String REPLY = "app.wasla.REPLY";
    public static final String COPY = "app.wasla.COPY";
    public static final String CALL_BACK = "app.wasla.CALL_BACK";

    public static final String KEY_REPLY = "reply";
    public static final String EXTRA_NUMBER = "number";
    public static final String EXTRA_CODE = "code";
    public static final String EXTRA_NOTIF = "notif";

    @Override
    public void onReceive(Context c, Intent i) {
        String action = i.getAction();
        if (action == null) return;
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        boolean ok;
        switch (action) {
            case ANSWER:
                ok = ClientService.send(Json.of("answer"));
                break;
            case HANGUP:
                ok = ClientService.send(Json.of("hangup"));
                break;
            case REPLY: {
                Bundle results = RemoteInput.getResultsFromIntent(i);
                CharSequence text = results == null ? null : results.getCharSequence(KEY_REPLY);
                String to = i.getStringExtra(EXTRA_NUMBER);
                ok = text == null || text.length() == 0 || to == null
                        || ClientService.sendSms(to, text.toString()) >= 0;
                nm.cancel(i.getIntExtra(EXTRA_NOTIF, 0));
                if (ok && text != null && text.length() > 0) {
                    Toast.makeText(c, "بعتّ الرد من موبايل الشريحة", Toast.LENGTH_SHORT).show();
                }
                break;
            }
            case COPY: {
                String code = i.getStringExtra(EXTRA_CODE);
                ClipboardManager cm = c.getSystemService(ClipboardManager.class);
                cm.setPrimaryClip(ClipData.newPlainText("code", code));
                if (Build.VERSION.SDK_INT < 33) Toast.makeText(c, "اتنسخ الكود " + code, Toast.LENGTH_SHORT).show();
                nm.cancel(i.getIntExtra(EXTRA_NOTIF, 0));
                ok = true;
                break;
            }
            case CALL_BACK:
                ok = ClientService.send(Json.of("dial", "number", i.getStringExtra(EXTRA_NUMBER)));
                if (ok) nm.cancel(i.getIntExtra(EXTRA_NOTIF, 0));
                break;
            default:
                return;
        }
        if (!ok) {
            Toast.makeText(c, "مش متصلة بموبايل الشريحة دلوقتي", Toast.LENGTH_LONG).show();
        }
    }
}
