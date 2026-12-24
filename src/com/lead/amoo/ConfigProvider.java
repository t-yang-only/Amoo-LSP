package com.lead.amoo;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Process;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

public class ConfigProvider extends ContentProvider {

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Bundle out = new Bundle();
        try {
            // 只放行模块自身、Amoo 家族与 adb shell；其它本机应用一律拒绝。
            // 之前 exported 且无 readPermission 时任何应用都能读到 api_key。
            int uid = Binder.getCallingUid();
            boolean allowed = uid == Process.myUid() || uid == 2000 || uid == 0;   // 2000=shell, 0=root（本机 adb 就是 root）
            if (!allowed) {
                String[] pkgs = getContext().getPackageManager().getPackagesForUid(uid);
                if (pkgs != null) {
                    for (String p : pkgs) {
                        if ("com.stepos.ailauncher".equals(p) || "com.stepos.ability".equals(p)) { allowed = true; break; }
                    }
                }
            }
            if (!allowed) {
                out.putBoolean("ok", false);
                out.putString("error", "caller not allowed: uid=" + uid);
                return out;
            }
            SharedPreferences sp = Store.prefs(getContext());
            if ("flag".equals(method)) {
                out.putString("value", Store.prefs(getContext()).getString(arg == null ? "" : arg, ""));
                return out;
            }
            if ("vs".equals(method)) {
                try { BotConnector.startIfEnabled(getContext().getApplicationContext()); } catch (Throwable ignore) { }
                boolean up = VsServer.isListening();
                if (!up && getContext() != null) {
                    // 打开 Amoo 或重启手机后首次请求时，本机自动静默拉起 127.0.0.1:9100（无需电脑、不挂常驻通知）
                    up = VsServer.ensureRunning(getContext().getApplicationContext(), 1200L);
                }
                int port = VsServer.isListening() ? VsServer.portNo() : 9100;
                if (!up) {
                    try {
                        java.net.Socket so = new java.net.Socket();
                        so.connect(new java.net.InetSocketAddress("127.0.0.1", port), 200);
                        so.close();
                        up = true;
                    } catch (Throwable ignore) { }
                }
                String tok = VsServer.tokenValue();
                if (tok == null || tok.isEmpty()) {
                    tok = getContext().getSharedPreferences("amoo_vs", android.content.Context.MODE_PRIVATE).getString("token", "");
                }
                out.putInt("port", port);
                out.putString("token", tok);
                out.putBoolean("running", up);
                return out;
            }
            if ("bot".equals(method)) {
                try {
                    android.content.Context app = getContext().getApplicationContext();
                    boolean enabled = Store.bool(Store.toJson(sp), Store.K_BOT_ENABLED, false);
                    int unread = 0;
                    int chats = 0;
                    long lastPoll = 0L;
                    String err = "";
                    String lastChatId = "";
                    java.io.File f = new java.io.File(app.getFilesDir(), "bot_store.json");
                    if (f.isFile()) {
                        byte[] buf = new byte[(int) Math.min(f.length(), 2 * 1024 * 1024)];
                        java.io.FileInputStream in = new java.io.FileInputStream(f);
                        int off = 0;
                        while (off < buf.length) {
                            int n = in.read(buf, off, buf.length - off);
                            if (n < 0) break;
                            off += n;
                        }
                        in.close();
                        org.json.JSONObject st = new org.json.JSONObject(new String(buf, 0, off, "UTF-8"));
                        org.json.JSONObject ch = st.optJSONObject("chats");
                        if (ch != null) {
                            chats = ch.length();
                            java.util.Iterator<String> it = ch.keys();
                            long bestTs = 0L;
                            while (it.hasNext()) {
                                String k = it.next();
                                org.json.JSONObject c = ch.optJSONObject(k);
                                if (c == null) continue;
                                int u = c.optInt("unread", 0);
                                unread += u;
                                // prefer most-recent chat with unread, else most-recent chat overall
                                long ts = c.optLong("lastTs", 0L);
                                boolean better = (u > 0 && (lastChatId.isEmpty() || ts > bestTs))
                                        || (lastChatId.isEmpty() && ts > bestTs);
                                if (better) { bestTs = ts; lastChatId = k; }
                            }
                        }
                        lastPoll = st.optLong("lastPollTs", 0L);
                        err = st.optString("lastError", "");
                    }
                    org.json.JSONObject res = new org.json.JSONObject();
                    res.put("ok", true);
                    res.put("enabled", enabled);
                    res.put("unread", unread);
                    res.put("chats", chats);
                    res.put("lastPoll", lastPoll);
                    res.put("error", err);
                    res.put("lastChat", lastChatId);
                    out.putString("json", res.toString());
                } catch (Throwable t) {
                    out.putBoolean("ok", false);
                }
                return out;
            }
            // ---- Native virtual Bot session (Plan A) provider methods, executed in the module process ----
            // Amoo-process hook code cannot read the module's bot_store.json directly, so it queries these.
            if ("bot_view".equals(method)) {
                try {
                    android.content.Context app = getContext().getApplicationContext();
                    try { BotConnector.startIfEnabled(app); } catch (Throwable ignore) { }
                    org.json.JSONObject res;
                    synchronized (BotConnector.STORE_LOCK) {
                        org.json.JSONObject st = BotConnector.loadStore(app);
                        boolean enabled = Store.bool(Store.toJson(sp), Store.K_BOT_ENABLED, false);
                        res = BotStore.viewJson(st, arg, enabled);
                    }
                    out.putString("json", res.toString());
                    out.putBoolean("ok", true);
                } catch (Throwable t) {
                    out.putBoolean("ok", false);
                }
                return out;
            }
            if ("bot_mark_read".equals(method)) {
                try {
                    android.content.Context app = getContext().getApplicationContext();
                    String chatId = arg == null ? "" : arg.trim();
                    if (!chatId.isEmpty()) {
                        org.json.JSONObject st;
                        synchronized (BotConnector.STORE_LOCK) {
                            st = BotConnector.loadStore(app);
                            BotStore.markRead(st, chatId);
                            BotConnector.saveStore(app, st);
                        }
                        try {
                            // Reading the last unread chat must also clear the group summary; cancelling only
                            // the per-chat id left a stale "Amoo Bot · 新消息" summary while the session was open.
                            if (BotStore.totalUnread(st) == 0) BotNotifier.cancelAll(app, st);
                            else BotNotifier.cancelChat(app, chatId);
                        } catch (Throwable ignore) { }
                        try { BotConnector.notifyStoreChanged(app); } catch (Throwable ignore) { }
                    }
                    out.putBoolean("ok", true);
                } catch (Throwable t) {
                    out.putBoolean("ok", false);
                }
                return out;
            }
            if ("bot_send".equals(method)) {
                try {
                    android.content.Context app = getContext().getApplicationContext();
                    String chatId = arg == null ? "" : arg.trim();
                    String bot = extras == null ? "" : extras.getString("bot", "");
                    String text = extras == null ? "" : extras.getString("text", "");
                    String replyTo = extras == null ? "" : extras.getString("reply_to", "");
                    String res = BotConnector.sendReply(app, chatId, bot == null ? "" : bot,
                            text == null ? "" : text, replyTo == null ? "" : replyTo, "");
                    out.putString("json", res == null ? "{\"ok\":false}" : res);
                    out.putBoolean("ok", true);
                } catch (Throwable t) {
                    out.putBoolean("ok", false);
                }
                return out;
            }
            if ("bot_consume_launch".equals(method)) {
                try {
                    android.content.Context app = getContext().getApplicationContext();
                    String token = arg == null ? "" : arg.trim();
                    org.json.JSONObject res = BotConnector.consumeLaunchToken(app, token);
                    out.putString("json", res.toString());
                    out.putBoolean("ok", res.optBoolean("ok", false));
                } catch (Throwable t) {
                    out.putBoolean("ok", false);
                }
                return out;
            }
            if ("get".equals(method)) {
                out.putString("json", Store.toJson(sp).toString());
                return out;
            }
            if ("set".equals(method) && extras != null) {
                String key = extras.getString("key");
                String value = extras.getString("value", "");
                if (key != null) {
                    sp.edit().putString(key, value).apply();
                    out.putBoolean("ok", true);
                }
                return out;
            }
        } catch (Throwable t) {
            out.putBoolean("ok", false);
        }
        return out;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
