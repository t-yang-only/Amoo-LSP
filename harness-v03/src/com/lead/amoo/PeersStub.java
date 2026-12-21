package com.lead.amoo;

import android.content.Context;
import org.json.JSONObject;

final class CfgClient {
    static JSONObject stubCfg = Store.defaultsJson();
    static JSONObject get(Context ctx) { return stubCfg; }
}

final class Hook {
    static JSONObject cfg() { return CfgClient.stubCfg; }
    static void log(String w, Throwable t) { }
    static void event(String m) { }
}

final class VsScreen {
    static final class Slot {
        int slot = 1;
        String lastPkg = "com.example.app";
        int activeDisplay() { return 11; }
    }
    static Slot getSlot(int slot) { return new Slot(); }
    static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
    }
    static String listJson() { return "{\"ok\":true,\"displays\":[]}"; }
    static String switchSlot(int slot, int did) { return "{\"ok\":true}"; }
    static int screenW(int slot) { return 1200; }
    static int screenH(int slot) { return 2670; }
    static int activeDisplay(int slot) { return 11; }
    static String inputSlot(int slot, String... args) { return "{\"ok\":true}"; }
    static String type(Context ctx, int slot, String text) { return "{\"ok\":true}"; }
    static String see(Context ctx, int slot) { return "{\"ok\":true,\"path\":\"\"}"; }
    static String closeSlot(int slot, boolean all) { return "{\"ok\":true}"; }
    static void settleRefresh(int slot) { }
}

final class VsUi {
    static String dump(int displayId) { return "{\"ok\":true,\"nodes\":[]}"; }
}

final class VsCmd {
    static String openByLabelOnSlot(Context ctx, int slot, String app) { return "{\"ok\":true}"; }
    static String tapOnSlot(Context ctx, int slot, String text) { return "{\"ok\":true}"; }
    static String runOnSlot(Context ctx, int slot, String cmd) { return "{\"ok\":true}"; }
}
