package com.lead.amoo;

import android.content.Context;
import org.json.JSONObject;

final class CfgClient {
    static JSONObject stubCfg = Store.defaultsJson();
    static JSONObject get(Context ctx) { return stubCfg; }
}

final class Hook {
    static Context app() { return null; }
    static JSONObject cfg() { return CfgClient.stubCfg; }
    static void log(String w, Throwable t) { }
    static void event(String m) { }
}

final class VsBridge {
    static boolean ensureReady(Context ctx) { return true; }
    static void postAsync(Context ctx, String path, String jsonBody) { }
    static String get(Context ctx, String path) { return "{\"ok\":false}"; }
}

final class PermissionDialog {
    static int stubDecision = 0;
    static int promptUserOverlay(Context ctx, String mode, String toolName, String argsJson, PermissionGate.PolicyResult pr) {
        return stubDecision;
    }
}

final class FloatWin {
    static boolean hasAttention() { return false; }
    static void setAttention(Context c, String kind, String title, String msg, boolean canPull, Runnable onDone, Runnable onCancel) { }
    static void clearAttention() { }
}

final class AskUserOverlay {
    static final class Handle { void dismiss() { } }
    static Handle show(Context c, AskUserGate.PendingAsk pa) { return new Handle(); }
}

final class VsUiDaemon {
    static final long DEFAULT_IDLE_MS = 45000L;
}

final class VsServer {
    static int portNo() { return 0; }
    static String tokenValue() { return ""; }
}

final class BotNotifier {
    static final String CHANNEL_ID = "amoo_bot";
    static final int SUMMARY_ID = 0x92FF;
    static void onNewMessages(Context ctx, org.json.JSONObject cfg, org.json.JSONObject store, java.util.List<org.json.JSONObject> added) { }
    static void ensureChannel(Context ctx) { }
    static void cancelChat(Context ctx, String chatId) { }
    static void cancelAll(Context ctx, org.json.JSONObject store) { }
    static boolean hasPermission(Context ctx) { return false; }
}

final class VsScreen {
    static final int MAX_SLOTS = 4;
    static final class ConflictOutcome {
        final boolean ok = true, recovered = false, blocked = false;
        final long waitedMs = 0L;
        final String note = "", errorJson = "";
    }
    static ConflictOutcome resolveVirtualConflict(Context ctx, int slot, int maxWaitMs) { return new ConflictOutcome(); }
    static ConflictOutcome resolveVirtualConflictForPkg(Context ctx, Slot s, String pkg, int maxWaitMs) { return new ConflictOutcome(); }
    static void invalidateStackCache() { }
    static final class Slot {
        int slot = 1;
        int displayId = 11;
        boolean pulled = false;
        boolean seenOnVirtual = false;
        boolean wantFreshFrame = false;
        long launchedAt = 0L;
        long lastActionAt = 0L;
        String lastPkg = "com.example.app";
        int activeDisplay() { return pulled ? 0 : displayId; }
    }
    static Slot getSlot(int slot) { return new Slot(); }
    static Slot getSlotByDisplayId(int did) { return new Slot(); }
    static void ensureOnVirtual(int slot) { }
    static boolean ensureSlotDisplaySynced(int slot) { return false; }
    static String attachRealScreen(Context ctx, int slot, String app) { return "{\"ok\":true,\"mode\":\"real_screen\"}"; }
    static String pullToReal(Context ctx, int slot, boolean releaseSlot) { return "{\"ok\":true,\"displayId\":0,\"slotReleased\":" + releaseSlot + "}"; }
    static boolean shouldMigrateRealSlotToVirtual(boolean isPulled, boolean isRealTakeover, String targetPkg, String topDisplay0Pkg, long elapsedMs) {
        return RealScreenPolicy.shouldMigrateToVirtual(isPulled, isRealTakeover, targetPkg, topDisplay0Pkg, elapsedMs);
    }
    static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
    }
    static String listJson() { return "{\"ok\":true,\"displays\":[]}"; }
    static String switchSlot(int slot, int did) { return "{\"ok\":true}"; }
    static int screenW(int slot) { return 1200; }
    static int screenH(int slot) { return 2670; }
    static int activeDisplay(int slot) { return 11; }
    static int displayId(int slot) { return 11; }
    static int activeSlotId() { return 1; }
    static String inputSlot(int slot, String... args) { return "{\"ok\":true}"; }
    static String inputSlot(int slot, boolean skipChecks, String action, String... args) { return "{\"ok\":true}"; }
    static void markAction(int slot) { }
    static boolean isLikelyBlankGrid(int[] samples, int refColor) { return RealScreenPolicy.isLikelyBlankGrid(samples, refColor); }
    static String launch(Context ctx, int slot, String pkg) { return "{\"ok\":true}"; }
    static String createSlot(Context ctx, int slot, boolean forceNew, int w, int h, int d) { return "{\"ok\":true,\"displayId\":11}"; }
    static String createSlot(Context ctx, int slot, boolean forceNew, int w, int h, int d, boolean updateActive) { return "{\"ok\":true,\"displayId\":11}"; }
    static String moveTask(int fromDid, int toDid) { return "{\"ok\":true}"; }
    static String type(Context ctx, int slot, String text) { return "{\"ok\":true}"; }
    static String type(Context ctx, int slot, String text, boolean clearFirst) { return "{\"ok\":true}"; }
    static String see(Context ctx, int slot) { return "{\"ok\":true,\"path\":\"\"}"; }
    static String closeSlot(int slot, boolean all) { return "{\"ok\":true}"; }
    static String closeSlot(Context ctx, int slot, boolean all, Boolean killApp) { return "{\"ok\":true,\"killApp\":" + (killApp != null && killApp.booleanValue()) + "}"; }
    static void settleRefresh(int slot) { }
}
