package app.wasla;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.provider.ContactsContract;
import android.text.format.DateUtils;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Phone-number helpers: matching, contact names, one-time codes. */
public final class Phones {
    private static final Map<String, String> NAMES = new HashMap<>();
    private static final Pattern OTP = Pattern.compile("(?<!\\d)(\\d{4,8})(?!\\d)");

    private Phones() {
    }

    /** True for senders like "Vodafone" or "CIB" that you cannot reply to. */
    public static boolean isAlpha(String address) {
        if (address == null) return false;
        for (int i = 0; i < address.length(); i++) {
            if (Character.isLetter(address.charAt(i))) return true;
        }
        return false;
    }

    /** A key that is the same for "+20 100 123 4567", "00201001234567" and "01001234567". */
    public static String norm(String address) {
        if (address == null) return "";
        if (isAlpha(address)) return address.trim().toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < address.length(); i++) {
            int d = Character.digit(address.charAt(i), 10);
            if (d >= 0) sb.append((char) ('0' + d));
        }
        String s = sb.toString();
        if (s.startsWith("0020")) s = "0" + s.substring(4);
        else if (s.startsWith("20") && s.length() == 12) s = "0" + s.substring(2);
        return s;
    }

    /** The contact name saved on this phone, or null. */
    public static String name(Context c, String number) {
        if (number == null || number.isEmpty() || isAlpha(number)) return null;
        if (c.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return null;
        }
        synchronized (NAMES) {
            if (NAMES.containsKey(number)) return NAMES.get(number);
        }
        String name = null;
        Uri uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number));
        try (Cursor cur = c.getContentResolver().query(uri,
                new String[]{ContactsContract.PhoneLookup.DISPLAY_NAME}, null, null, null)) {
            if (cur != null && cur.moveToFirst()) name = cur.getString(0);
        } catch (RuntimeException ignored) {
            // contacts provider unavailable
        }
        synchronized (NAMES) {
            NAMES.put(number, name);
        }
        return name;
    }

    /** Contact name if known, otherwise the number itself. */
    public static String label(Context c, String number) {
        if (number == null || number.isEmpty()) return "رقم مخفي";
        String n = name(c, number);
        return n != null ? n : number;
    }

    /** The first 4–8 digit number in an SMS, which is usually a verification code. */
    public static String oneTimeCode(String body) {
        if (body == null || body.length() > 400) return null;
        StringBuilder ascii = new StringBuilder(body.length());
        for (int i = 0; i < body.length(); i++) {
            char ch = body.charAt(i);
            int d = Character.digit(ch, 10);
            ascii.append(d >= 0 ? (char) ('0' + d) : ch);
        }
        Matcher m = OTP.matcher(ascii);
        return m.find() ? m.group(1) : null;
    }

    public static String when(Context c, long t) {
        int flags = DateUtils.isToday(t)
                ? DateUtils.FORMAT_SHOW_TIME
                : DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_SHOW_TIME | DateUtils.FORMAT_ABBREV_ALL;
        return DateUtils.formatDateTime(c, t, flags);
    }
}
