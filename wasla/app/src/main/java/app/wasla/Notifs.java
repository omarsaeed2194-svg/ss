package app.wasla;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.os.Build;

import java.util.Arrays;

import app.wasla.client.ActionReceiver;
import app.wasla.client.ClientActivity;
import app.wasla.client.ConversationActivity;

/** Notification channels and the notifications the main phone shows. */
public final class Notifs {
    public static final String CH_SERVICE = "service";
    public static final String CH_CALLS = "calls";
    public static final String CH_SMS = "sms";
    public static final String CH_MISSED = "missed";
    public static final String CH_INFO = "info";

    public static final int ID_SERVICE = 1;
    public static final int ID_CALL = 2;
    public static final int ID_INFO = 3;

    private Notifs() {
    }

    public static void createChannels(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);

        NotificationChannel service = new NotificationChannel(CH_SERVICE, "تشغيل وصلة",
                NotificationManager.IMPORTANCE_LOW);
        service.setShowBadge(false);

        NotificationChannel calls = new NotificationChannel(CH_CALLS, "المكالمات الواردة",
                NotificationManager.IMPORTANCE_HIGH);
        calls.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build());
        calls.enableVibration(true);
        calls.setVibrationPattern(new long[]{0, 800, 600, 800, 600, 800});
        calls.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);

        NotificationChannel sms = new NotificationChannel(CH_SMS, "الرسايل",
                NotificationManager.IMPORTANCE_HIGH);
        sms.enableVibration(true);

        NotificationChannel missed = new NotificationChannel(CH_MISSED, "مكالمات فايتة",
                NotificationManager.IMPORTANCE_DEFAULT);

        NotificationChannel info = new NotificationChannel(CH_INFO, "ردود وتنبيهات",
                NotificationManager.IMPORTANCE_DEFAULT);

        nm.createNotificationChannels(Arrays.asList(service, calls, sms, missed, info));
    }

    // ---------------------------------------------------------------- pending intents

    private static PendingIntent openActivity(Context c, int request, Intent i) {
        return PendingIntent.getActivity(c, request, i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private static PendingIntent action(Context c, int request, Intent i, boolean mutable) {
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (mutable) {
            if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
        } else {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getBroadcast(c, request, i, flags);
    }

    private static Intent actionIntent(Context c, String action) {
        return new Intent(c, ActionReceiver.class).setAction(action);
    }

    private static Notification.Action button(Context c, int icon, String title, PendingIntent pi) {
        return new Notification.Action.Builder(Icon.createWithResource(c, icon), title, pi).build();
    }

    private static NotificationManager nm(Context c) {
        return c.getSystemService(NotificationManager.class);
    }

    // ---------------------------------------------------------------- calls

    public static void incomingCall(Context c, String number) {
        Notification n = new Notification.Builder(c, CH_CALLS)
                .setSmallIcon(R.drawable.ic_call)
                .setContentTitle("📞 مكالمة واردة على موبايل الشريحة")
                .setContentText(Phones.label(c, number))
                .setCategory(Notification.CATEGORY_CALL)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setAutoCancel(false)
                .setOnlyAlertOnce(true)
                .setContentIntent(openActivity(c, 10, new Intent(c, ClientActivity.class)))
                .addAction(button(c, R.drawable.ic_call_end, "رفض",
                        action(c, 11, actionIntent(c, ActionReceiver.HANGUP), false)))
                .addAction(button(c, R.drawable.ic_call, "رد",
                        action(c, 12, actionIntent(c, ActionReceiver.ANSWER), false)))
                .build();
        n.flags |= Notification.FLAG_INSISTENT; // keep ringing until answered or gone
        nm(c).notify(ID_CALL, n);
    }

    public static void ongoingCall(Context c, String number) {
        String who = number == null || number.isEmpty() ? "" : " — " + Phones.label(c, number);
        Notification n = new Notification.Builder(c, CH_SERVICE)
                .setSmallIcon(R.drawable.ic_call)
                .setContentTitle("📞 مكالمة شغالة على موبايل الشريحة" + who)
                .setContentText("اتكلم من موبايل الشريحة أو من سماعة البلوتوث المتوصلة بيه")
                .setCategory(Notification.CATEGORY_CALL)
                .setOngoing(true)
                .setContentIntent(openActivity(c, 10, new Intent(c, ClientActivity.class)))
                .addAction(button(c, R.drawable.ic_call_end, "إنهاء المكالمة",
                        action(c, 11, actionIntent(c, ActionReceiver.HANGUP), false)))
                .build();
        nm(c).notify(ID_CALL, n);
    }

    public static void cancelCall(Context c) {
        nm(c).cancel(ID_CALL);
    }

    public static int missedId(String number) {
        return 200_000 + (Phones.norm(number).hashCode() & 0xffff);
    }

    public static void missedCall(Context c, String number, long when) {
        int id = missedId(number);
        Notification.Builder b = new Notification.Builder(c, CH_MISSED)
                .setSmallIcon(R.drawable.ic_call)
                .setContentTitle("مكالمة فايتة")
                .setContentText(Phones.label(c, number))
                .setWhen(when)
                .setShowWhen(true)
                .setCategory(Build.VERSION.SDK_INT >= 31 ? Notification.CATEGORY_MISSED_CALL : Notification.CATEGORY_CALL)
                .setAutoCancel(true)
                .setContentIntent(openActivity(c, id, new Intent(c, ClientActivity.class)));
        if (number != null && !number.isEmpty()) {
            Intent call = actionIntent(c, ActionReceiver.CALL_BACK)
                    .putExtra(ActionReceiver.EXTRA_NUMBER, number)
                    .putExtra(ActionReceiver.EXTRA_NOTIF, id);
            b.addAction(button(c, R.drawable.ic_call, "اتصل بيه", action(c, id, call, false)));
        }
        nm(c).notify(id, b.build());
    }

    // ---------------------------------------------------------------- SMS

    public static int smsId(String address) {
        return 100_000 + (Phones.norm(address).hashCode() & 0xffff);
    }

    public static void sms(Context c, String from, String body, long when) {
        int id = smsId(from);
        Intent open = new Intent(c, ConversationActivity.class).putExtra(ConversationActivity.EXTRA_ADDRESS, from);
        Notification.Builder b = new Notification.Builder(c, CH_SMS)
                .setSmallIcon(R.drawable.ic_sms)
                .setContentTitle(Phones.label(c, from))
                .setContentText(body)
                .setStyle(new Notification.BigTextStyle().bigText(body))
                .setWhen(when)
                .setShowWhen(true)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setAutoCancel(true)
                .setContentIntent(openActivity(c, id, open));

        String code = Phones.oneTimeCode(body);
        if (code != null) {
            Intent copy = actionIntent(c, ActionReceiver.COPY)
                    .putExtra(ActionReceiver.EXTRA_CODE, code)
                    .putExtra(ActionReceiver.EXTRA_NOTIF, id);
            b.addAction(button(c, R.drawable.ic_copy, "نسخ الكود " + code, action(c, id * 4 + 1, copy, false)));
        }
        if (!Phones.isAlpha(from)) {
            Intent reply = actionIntent(c, ActionReceiver.REPLY)
                    .putExtra(ActionReceiver.EXTRA_NUMBER, from)
                    .putExtra(ActionReceiver.EXTRA_NOTIF, id);
            RemoteInput input = new RemoteInput.Builder(ActionReceiver.KEY_REPLY).setLabel("اكتب ردك").build();
            b.addAction(new Notification.Action.Builder(Icon.createWithResource(c, R.drawable.ic_reply), "رد",
                    action(c, id * 4 + 2, reply, true)).addRemoteInput(input).build());
        }
        nm(c).notify(id, b.build());
    }

    // ---------------------------------------------------------------- misc

    public static void info(Context c, String title, String text) {
        Notification n = new Notification.Builder(c, CH_INFO)
                .setSmallIcon(R.drawable.ic_notif)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(openActivity(c, 30, new Intent(c, ClientActivity.class)))
                .build();
        nm(c).notify(ID_INFO, n);
    }

    public static Notification service(Context c, Class<?> activity, Class<?> serviceClass, String stopAction,
                                       String title, String text) {
        PendingIntent stop = PendingIntent.getService(c, 1,
                new Intent(c, serviceClass).setAction(stopAction), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(c, CH_SERVICE)
                .setSmallIcon(R.drawable.ic_notif)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setShowWhen(false)
                .setContentIntent(openActivity(c, 0, new Intent(c, activity)))
                .addAction(button(c, R.drawable.ic_notif, "إيقاف", stop))
                .build();
    }
}
