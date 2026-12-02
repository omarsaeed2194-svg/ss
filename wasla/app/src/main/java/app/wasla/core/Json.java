package app.wasla.core;

import org.json.JSONException;
import org.json.JSONObject;

/** Small helpers for building the JSON messages the two phones exchange. */
public final class Json {
    private Json() {
    }

    /** A message of the given type: {"t": type, k1: v1, k2: v2, ...}. */
    public static JSONObject of(String type, Object... keyValues) {
        JSONObject o = obj(keyValues);
        put(o, "t", type);
        return o;
    }

    /** A plain object from alternating keys and values. */
    public static JSONObject obj(Object... keyValues) {
        JSONObject o = new JSONObject();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            put(o, (String) keyValues[i], keyValues[i + 1]);
        }
        return o;
    }

    public static void put(JSONObject o, String key, Object value) {
        try {
            o.put(key, value);
        } catch (JSONException e) {
            throw new IllegalArgumentException(e);
        }
    }
}
