package com.lead.amoo;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;

import org.json.JSONObject;

public final class CfgClient {

    private CfgClient() { }

    public static JSONObject get(Context c) {
        if (c == null) return Store.defaultsJson();
        try {
            Bundle b = c.getContentResolver().call(Uri.parse(Store.URI), "get", null, null);
            if (b != null) {
                String j = b.getString("json");
                if (j != null) return new JSONObject(j);
            }
        } catch (Throwable ignore) { }
        return Store.defaultsJson();
    }

    public static boolean set(Context c, String key, String value) {
        if (c == null) return false;
        try {
            Bundle e = new Bundle();
            e.putString("key", key);
            e.putString("value", value);
            Bundle r = c.getContentResolver().call(Uri.parse(Store.URI), "set", null, e);
            return r != null && r.getBoolean("ok", false);
        } catch (Throwable t) {
            return false;
        }
    }
}
