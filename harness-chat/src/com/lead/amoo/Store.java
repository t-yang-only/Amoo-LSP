package com.lead.amoo;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

/**
 * harness 替身：只保留 ChatGate 用到的常量与 bool/str。
 * 常量值必须与 modules/amoo-lsp/src/com/lead/amoo/Store.java 一致——由 run-chat-harness.ps1
 * 逐键从真实源码抽取并比对（漂移即判据变红）。
 */
public final class Store {

    public static final String K_CHAT_ROUTE = "chat_route";
    public static final String K_AGENT_TYPE = "agent_type";
    public static final String K_COZE_BASE = "coze_base";

    public static SharedPreferences prefs(Context c) { return null; }

    public static boolean bool(JSONObject o, String k, boolean def) {
        if (o == null) return def;
        String v = o.optString(k, def ? "true" : "false");
        return "true".equalsIgnoreCase(v) || "1".equals(v);
    }

    public static String str(JSONObject o, String k, String def) {
        if (o == null) return def;
        String v = o.optString(k, def);
        return v == null ? def : v;
    }
}
