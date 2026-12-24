package com.lead.amoo;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Third-party Bot bridge client (Stage 1: Orca bridge mode).
 *
 * Talks to the PC-side `orca-amoo-bridge` HTTP API:
 *   GET  {base}/ping
 *   GET  {base}/bot/events?after=<cursor>&limit=50&wait=<sec>
 *   POST {base}/bot/send  {"chat_id","bot","text","reply_to","idem_key"}
 * All requests carry `Authorization: Bearer <bot_token>`.
 *
 * The connector is intentionally small and Android-free in its core parsers
 * (buildEventsUrl / parseEventsResponse / mergeEvents) so the offline JVM
 * harness can cover cursor de-duplication and session mapping.
 */
final class BotConnector {
    private static final String TAG = "AmooBotConnector";
    private static final Object LOCK = new Object();
    /** Guards read-modify-write of bot_store.json across poll thread / UI thread / activity. */
    static final Object STORE_LOCK = new Object();
    private static volatile boolean sRunning = false;
    private static Thread sThread;
    private static volatile Context sAppCtx;
    private static volatile boolean sKick = false;
    private static final CopyOnWriteArrayList<Listener> sListeners = new CopyOnWriteArrayList<Listener>();

    interface Listener {
        void onBotStoreChanged();
    }

    private BotConnector() { }

    static void addListener(Listener l) {
        if (l != null && !sListeners.contains(l)) sListeners.add(l);
    }

    static void removeListener(Listener l) {
        if (l != null) sListeners.remove(l);
    }

    private static void notifyListeners() {
        for (int i = 0; i < sListeners.size(); i++) {
            try { sListeners.get(i).onBotStoreChanged(); } catch (Throwable ignore) { }
        }
    }

    /** Asks the loop thread to poll immediately (e.g. after opening the native Bot session). */
    static void kick() {
        sKick = true;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    Context c = sAppCtx;
                    if (c == null) return;
                    JSONObject cfg = CfgClient.get(c);
                    if (!isConfigured(cfg)) return;
                    pollAndStore(c, cfg, 0);
                } catch (Throwable ignore) { }
            }
        }, "amoo-bot-kick");
        t.setDaemon(true);
        t.start();
    }

    static JSONObject loadStore(Context ctx) {
        synchronized (STORE_LOCK) {
            return BotStore.load(storeFile(ctx));
        }
    }

    static void saveStore(Context ctx, JSONObject store) {
        synchronized (STORE_LOCK) {
            BotStore.save(storeFile(ctx), store);
        }
    }

    /** Local JSON string escaper so the bot connector stays independent of device-control helpers. */
    static String jsonEsc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '\\': sb.append("\\\\"); break;
                case '"': sb.append("\\\""); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (ch < 0x20) sb.append(String.format("\\u%04x", (int) ch));
                    else sb.append(ch);
            }
        }
        return sb.toString();
    }

    /** Issues and persists a one-shot launch token (module store); returns "" on failure. */
    static String issueLaunchToken(Context ctx, String chatId, long ttlMs) {
        if (ctx == null) return "";
        try {
            String token = BotLaunch.newToken();
            synchronized (STORE_LOCK) {
                JSONObject store = BotStore.load(storeFile(ctx));
                BotLaunch.issue(store, token, chatId, System.currentTimeMillis(), ttlMs);
                BotStore.save(storeFile(ctx), store);
            }
            return token;
        } catch (Throwable t) {
            Log.w(TAG, "issueLaunchToken err: " + t);
            return "";
        }
    }

    /** Consumes a one-shot launch token from the module store (called by ConfigProvider in the module process). */
    static JSONObject consumeLaunchToken(Context ctx, String token) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", false);
            if (ctx == null || token == null || token.trim().isEmpty()) return out;
            synchronized (STORE_LOCK) {
                JSONObject store = BotStore.load(storeFile(ctx));
                JSONObject res = BotLaunch.consume(store, token.trim(), System.currentTimeMillis());
                BotStore.save(storeFile(ctx), store);
                return res;
            }
        } catch (Throwable t) {
            return out;
        }
    }

    /** Tells Amoo-process observers (native virtual Bot session / sidebar) that bot_store.json changed. */
    static void notifyStoreChanged(Context ctx) {
        if (ctx == null) return;
        try {
            ctx.getContentResolver().notifyChange(android.net.Uri.parse(Store.URI), null);
        } catch (Throwable ignore) { }
    }

    static String stripTrailingSlash(String base) {
        String b = base == null ? "" : base.trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        return b;
    }

    /** Builds GET /bot/events URL with cursor/limit/wait parameters. */
    static String buildEventsUrl(String base, int after, int limit, int waitSec) {
        String b = stripTrailingSlash(base);
        return b + "/bot/events?after=" + Math.max(0, after)
                + "&limit=" + Math.max(1, Math.min(limit, 200))
                + "&wait=" + Math.max(0, Math.min(waitSec, 25));
    }

    static String buildSendUrl(String base) {
        return stripTrailingSlash(base) + "/bot/send";
    }

    /** Validates an /bot/events response object; returns null if malformed. */
    static JSONObject parseEventsResponse(String body) {
        try {
            if (body == null || body.trim().isEmpty()) return null;
            JSONObject o = new JSONObject(body);
            if (!o.optBoolean("ok", false)) return null;
            if (!o.has("events") && !o.has("cursor")) return null;
            if (!o.has("events")) o.put("events", new JSONArray());
            return o;
        } catch (Throwable ignore) {
            return null;
        }
    }

    /** Pure helper: ingest raw response text into store; returns number of new messages. */
    static int ingestResponseText(JSONObject store, String body) {
        JSONObject resp = parseEventsResponse(body);
        if (resp == null) return 0;
        return BotStore.ingest(store, resp);
    }

    static boolean isConfigured(JSONObject cfg) {
        if (cfg == null) return false;
        if (!Store.bool(cfg, Store.K_BOT_ENABLED, false)) return false;
        String base = Store.str(cfg, Store.K_BOT_BASE_URL, "").trim();
        return base.startsWith("http://") || base.startsWith("https://");
    }

    static File storeFile(Context ctx) {
        return new File(ctx.getFilesDir(), "bot_store.json");
    }

    private static String httpGet(String url, String token, int timeoutMs) throws Exception {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(4000);
            c.setReadTimeout(timeoutMs);
            c.setRequestMethod("GET");
            c.setRequestProperty("Authorization", "Bearer " + (token == null ? "" : token));
            c.setRequestProperty("Accept", "application/json");
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) return code >= 400 ? ("{\"ok\":false,\"http\":" + code + "}") : "";
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            return new String(bo.toByteArray(), "UTF-8");
        } finally {
            if (c != null) c.disconnect();
        }
    }

    static String httpPost(String url, String token, JSONObject body, int timeoutMs) throws Exception {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(4000);
            c.setReadTimeout(timeoutMs);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Authorization", "Bearer " + (token == null ? "" : token));
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] bytes = (body == null ? "{}" : body.toString()).getBytes("UTF-8");
            OutputStream os = c.getOutputStream();
            os.write(bytes);
            os.flush();
            os.close();
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) return "{\"ok\":false,\"http\":" + code + "}";
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            return new String(bo.toByteArray(), "UTF-8");
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** One synchronous long-poll iteration: fetches events after store cursor and ingests them into store. */
    static int pollOnce(JSONObject cfg, JSONObject store, int waitSec) {
        try {
            String base = Store.str(cfg, Store.K_BOT_BASE_URL, "").trim();
            String token = Store.str(cfg, Store.K_BOT_TOKEN, "").trim();
            if (base.isEmpty()) return 0;
            String url = buildEventsUrl(base, BotStore.cursorOf(store), 50, waitSec);
            String body = httpGet(url, token, Math.max(6000, waitSec * 1000 + 6000));
            JSONObject resp = parseEventsResponse(body);
            if (resp == null) return 0;
            return BotStore.ingest(store, resp);
        } catch (Throwable t) {
            Log.w(TAG, "pollOnce err: " + t);
            return 0;
        }
    }

    /** Lightweight read for Amoo-process callers (InputUi entry row): goes through ConfigProvider's "bot"
     * method so it reads the module process's bot_store.json without touching Amoo's own files dir. */
    static JSONObject readBotSummary(Context ctx) {
        try {
            if (ctx == null) return new JSONObject();
            android.os.Bundle b = ctx.getContentResolver().call(android.net.Uri.parse(Store.URI), "bot", null, null);
            if (b == null) return new JSONObject();
            String j = b.getString("json", "");
            if (j == null || j.trim().isEmpty()) return new JSONObject();
            return new JSONObject(j);
        } catch (Throwable ignore) {
            return new JSONObject();
        }
    }

    /** One poll against the bridge: loads store, ingests events, persists, posts notifications, notifies UIs. */
    static int pollAndStore(Context ctx, JSONObject cfg, int waitSec) {
        if (ctx == null || cfg == null) return 0;
        try {
            String base = Store.str(cfg, Store.K_BOT_BASE_URL, "").trim();
            String token = Store.str(cfg, Store.K_BOT_TOKEN, "").trim();
            if (base.isEmpty()) return 0;
            // 1) Read cursor under the lock, then release it for the (possibly 15s) long-poll HTTP call
            //    so UI threads reading the store never block on network I/O.
            int cursor;
            synchronized (STORE_LOCK) {
                cursor = BotStore.cursorOf(BotStore.load(storeFile(ctx)));
            }
            String body = null;
            String err = "";
            try {
                String url = buildEventsUrl(base, cursor, 50, waitSec);
                body = httpGet(url, token, Math.max(6000, waitSec * 1000 + 6000));
            } catch (Throwable t) {
                body = null;
                err = String.valueOf(t);
            }
            // 2) Apply the response under the lock (re-reading the store in case the UI saved in between).
            List<JSONObject> added = new ArrayList<JSONObject>();
            int n = 0;
            boolean changed = false;
            boolean failed = false;
            synchronized (STORE_LOCK) {
                JSONObject store = BotStore.load(storeFile(ctx));
                if (body != null) {
                    JSONObject resp = parseEventsResponse(body);
                    if (resp != null) {
                        boolean firstSync = BotStore.isFirstSync(store);
                        // ingest() dedupes by msg_id and only advances cursor monotonically, so a stale
                        // response from a concurrent kick thread can never regress or duplicate data.
                        n = BotStore.ingest(store, resp, added);
                        if (firstSync) {
                            // Import backlog as read history; only messages arriving later bump unread.
                            BotStore.suppressUnread(store);
                            store.put("syncedAt", System.currentTimeMillis());
                        }
                        BotStore.touchPoll(store, System.currentTimeMillis(), "");
                        changed = true;
                    } else if (body.contains("401") || body.contains("unauthorized")) {
                        BotStore.touchPoll(store, System.currentTimeMillis(), "unauthorized");
                        changed = true;
                        failed = true;
                    } else {
                        BotStore.touchPoll(store, System.currentTimeMillis(), "bad response");
                        changed = true;
                        failed = true;
                    }
                } else {
                    BotStore.touchPoll(store, System.currentTimeMillis(), err);
                    changed = true;
                    failed = true;
                }
                if (changed) BotStore.save(storeFile(ctx), store);
                if (n > 0) {
                    BotNotifier.onNewMessages(ctx, cfg, store, added);
                    // Persist the dedupe claims (store.notified) written by the notifier.
                    BotStore.save(storeFile(ctx), store);
                }
            }
            if (changed) notifyStoreChanged(ctx);
            if (n > 0) notifyListeners();
            // Transport / auth / malformed-response failure: signal -1 so the poll loop backs off
            // instead of hot-looping on ConnectException (which used to burn ~80% CPU and rewrite
            // bot_store.json every few hundred ms while the bridge was unreachable).
            return failed ? -1 : n;
        } catch (Throwable t) {
            Log.w(TAG, "pollAndStore err: " + t);
            return 0;
        }
    }

    /** Settings "测试连接": returns a readable JSON summary. */
    static String testConnection(Context ctx) {
        try {
            JSONObject cfg = CfgClient.get(ctx);
            String base = Store.str(cfg, Store.K_BOT_BASE_URL, "").trim();
            String token = Store.str(cfg, Store.K_BOT_TOKEN, "").trim();
            if (base.isEmpty()) {
                return "{\"ok\":false,\"error\":\"请先填写 Bot 桥接地址（如 http://<PC-LAN-IP>:19200）\"}";
            }
            String ping = httpGet(stripTrailingSlash(base) + "/ping", token, 5000);
            JSONObject pj = new JSONObject(ping);
            JSONObject out = new JSONObject();
            out.put("ok", pj.optBoolean("ok", false));
            out.put("service", pj.optString("service", ""));
            out.put("version", pj.optString("version", ""));
            out.put("bots", pj.optJSONArray("bots") == null ? new JSONArray() : pj.optJSONArray("bots"));
            out.put("chats", pj.optInt("chats", 0));
            out.put("lastInboxError", pj.optString("lastInboxError", ""));
            if (pj.optBoolean("ok", false)) {
                // Authenticated probe: pull one events page (cursor = current store cursor, non-blocking wait=0)
                JSONObject store = BotStore.load(storeFile(ctx));
                String evUrl = buildEventsUrl(base, BotStore.cursorOf(store), 1, 0);
                String evBody = httpGet(evUrl, token, 5000);
                JSONObject ev = parseEventsResponse(evBody);
                out.put("auth_ok", ev != null);
                if (ev == null) {
                    out.put("ok", false);
                    out.put("error", "鉴权失败或响应异常：" + (evBody.length() > 160 ? evBody.substring(0, 160) : evBody));
                }
            }
            return out.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + jsonEsc(String.valueOf(t)) + "\"}";
        }
    }

    /** Sends a user reply to a bot chat through the bridge (best-effort, returns JSON string). */
    static String sendReply(Context ctx, String chatId, String bot, String text) {
        return sendReply(ctx, chatId, bot, text, "", "");
    }

    /**
     * Sends a reply through POST /bot/send with idempotency key, then records the outbound text in the
     * pending-outbox + local optimistic echo so the UI shows it immediately and the bridge's later echo
     * is merged (not duplicated, not unread, not notified).
     */
    static String sendReply(Context ctx, String chatId, String bot, String text, String replyTo, String idemKey) {
        try {
            if (ctx == null) return "{\"ok\":false,\"error\":\"no context\"}";
            String msg = text == null ? "" : text.trim();
            if (msg.isEmpty()) return "{\"ok\":false,\"error\":\"empty text\"}";
            JSONObject cfg = CfgClient.get(ctx);
            String base = Store.str(cfg, Store.K_BOT_BASE_URL, "").trim();
            String token = Store.str(cfg, Store.K_BOT_TOKEN, "").trim();
            if (base.isEmpty()) return "{\"ok\":false,\"error\":\"未配置 Bot 桥接地址\"}";
            long now = System.currentTimeMillis();
            long nowSec = now / 1000L;
            String idem = (idemKey == null || idemKey.isEmpty()) ? BotStore.makeIdemKey(chatId, msg, now) : idemKey;
            JSONObject body = BotStore.buildSendBody(chatId, bot, msg, replyTo, idem);
            // Record the pending outbox entry BEFORE POST: the bridge may emit the echo event and the
            // long-poll thread may ingest it while this HTTP call is still in flight. Recording after
            // the response lost the match, leaving the raw "Amoo\n\n..." echo as an unread message.
            synchronized (STORE_LOCK) {
                JSONObject store = BotStore.load(storeFile(ctx));
                BotStore.recordPendingOutbox(store, chatId, msg, nowSec);
                BotStore.save(storeFile(ctx), store);
            }
            String res;
            try {
                res = httpPost(buildSendUrl(base), token, body, 20000);
            } catch (Throwable t) {
                cancelPendingOutbox(ctx, chatId, msg, nowSec);
                throw t;
            }
            if (res == null) {
                cancelPendingOutbox(ctx, chatId, msg, nowSec);
                return "{\"ok\":false,\"error\":\"empty response\"}";
            }
            JSONObject rj = null;
            try { rj = new JSONObject(res); } catch (Throwable ignore) { }
            if (rj != null && rj.optBoolean("ok", false)) {
                String mid = rj.optString("msg_id", "");
                if (mid == null) mid = "";
                synchronized (STORE_LOCK) {
                    JSONObject store = BotStore.load(storeFile(ctx));
                    // If the bridge's echo already arrived during POST it is stored under mid; don't add
                    // a duplicate. Otherwise show an optimistic "local-" echo that the later echo event
                    // will patch in place (and consume the pending outbox entry).
                    if (!BotStore.hasMessage(store, bot, chatId, mid)) {
                        BotStore.appendLocalMessage(store, bot, chatId, "user", msg, "local-" + now, "message", "");
                    }
                    BotStore.save(storeFile(ctx), store);
                }
                notifyStoreChanged(ctx);
                notifyListeners();
            } else {
                cancelPendingOutbox(ctx, chatId, msg, nowSec);
            }
            return res;
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + jsonEsc(String.valueOf(t)) + "\"}";
        }
    }

    private static void cancelPendingOutbox(Context ctx, String chatId, String msg, long tsSec) {
        try {
            synchronized (STORE_LOCK) {
                JSONObject store = BotStore.load(storeFile(ctx));
                BotStore.cancelPendingOutbox(store, chatId, msg, tsSec);
                BotStore.save(storeFile(ctx), store);
            }
        } catch (Throwable ignore) { }
    }

    /** Async send used by the legacy unexported viewer; callback receives the raw JSON result on a background thread. */
    static void sendReplyAsync(final Context ctx, final String chatId, final String bot, final String text,
                               final Runnable onDone) {
        final Context app = ctx == null ? null : (ctx.getApplicationContext() == null ? ctx : ctx.getApplicationContext());
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try { sendReply(app, chatId, bot, text); } catch (Throwable ignore) { }
                if (onDone != null) {
                    try { onDone.run(); } catch (Throwable ignore) { }
                }
            }
        }, "amoo-bot-send");
        t.setDaemon(true);
        t.start();
    }

    /** Answers a pending "ask" event via POST /bot/ask_reply (mirrors sendReply for reply_to routing). */
    static String sendAskReply(Context ctx, String chatId, String bot, String askId, String answer) {
        try {
            if (ctx == null) return "{\"ok\":false,\"error\":\"no context\"}";
            String msg = answer == null ? "" : answer.trim();
            if (msg.isEmpty()) return "{\"ok\":false,\"error\":\"empty text\"}";
            JSONObject cfg = CfgClient.get(ctx);
            String base = Store.str(cfg, Store.K_BOT_BASE_URL, "").trim();
            String token = Store.str(cfg, Store.K_BOT_TOKEN, "").trim();
            if (base.isEmpty()) return "{\"ok\":false,\"error\":\"未配置 Bot 桥接地址\"}";
            long now = System.currentTimeMillis();
            JSONObject body = new JSONObject();
            body.put("chat_id", chatId == null ? "" : chatId);
            body.put("bot", bot == null ? "" : bot);
            body.put("ask_id", askId == null ? "" : askId);
            body.put("reply_to", askId == null ? "" : askId);
            body.put("answer", msg);
            body.put("text", msg);
            body.put("idem_key", BotStore.makeIdemKey(chatId, msg, now));
            String res = httpPost(stripTrailingSlash(base) + "/bot/ask_reply", token, body, 20000);
            return res == null ? "{\"ok\":false,\"error\":\"empty response\"}" : res;
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + jsonEsc(String.valueOf(t)) + "\"}";
        }
    }

    /** Fetches the bridge-side chat list (GET /bot/chats) and returns it as JSON; null on error. */
    static JSONObject fetchChats(Context ctx) {
        try {
            JSONObject cfg = CfgClient.get(ctx);
            String base = Store.str(cfg, Store.K_BOT_BASE_URL, "").trim();
            String token = Store.str(cfg, Store.K_BOT_TOKEN, "").trim();
            if (base.isEmpty()) return null;
            String body = httpGet(stripTrailingSlash(base) + "/bot/chats", token, 6000);
            JSONObject o = new JSONObject(body);
            return o.optBoolean("ok", false) ? o : null;
        } catch (Throwable ignore) {
            return null;
        }
    }

    /** Exponential backoff for consecutive failed polls: 1s, 2s, 4s, 8s, capped at 15s. */
    static long pollBackoffMs(int consecutiveFailures) {
        if (consecutiveFailures <= 0) return 0L;
        int shift = Math.min(consecutiveFailures - 1, 4);
        long ms = 1000L << shift;
        return Math.min(ms, 15000L);
    }

    static void startLoop(Context ctx) {
        synchronized (LOCK) {
            if (ctx != null) {
                Context a = ctx.getApplicationContext();
                sAppCtx = a == null ? ctx : a;
            } else if (sAppCtx == null) {
                sAppCtx = Hook.app();
            }
            final Context app = sAppCtx;
            if (app == null) return;
            if (sRunning) return;
            BotNotifier.ensureChannel(app);
            sRunning = true;
            sThread = new Thread(new Runnable() {
                @Override public void run() {
                    int failures = 0;
                    while (sRunning) {
                        try {
                            JSONObject cfg = CfgClient.get(app);
                            if (!isConfigured(cfg)) {
                                sleepQuiet(1000L);
                                continue;
                            }
                            int waitSec = 15;
                            try { waitSec = Math.max(0, Math.min(25, Integer.parseInt(Store.str(cfg, Store.K_BOT_POLL_SEC, "15").trim()))); } catch (Throwable ignore) { }
                            int r = pollAndStore(app, cfg, waitSec);
                            if (r < 0) {
                                failures++;
                                sleepQuiet(pollBackoffMs(failures));
                            } else {
                                failures = 0;
                            }
                        } catch (Throwable t) {
                            failures++;
                            sleepQuiet(pollBackoffMs(failures));
                        }
                    }
                }
            }, "amoo-bot-connector");
            sThread.setDaemon(true);
            sThread.start();
        }
    }

    /** Boot / install hook: start the polling loop only when the user enabled bot integration. */
    static void startIfEnabled(Context ctx) {
        if (ctx == null) return;
        synchronized (LOCK) {
            Context a = ctx.getApplicationContext();
            sAppCtx = a == null ? ctx : a;
        }
        try {
            JSONObject cfg = CfgClient.get(sAppCtx);
            if (isConfigured(cfg)) startLoop(sAppCtx);
        } catch (Throwable ignore) { }
    }

    static void stopLoop() {
        synchronized (LOCK) {
            sRunning = false;
            if (sThread != null) {
                try { sThread.interrupt(); } catch (Throwable ignore) { }
                sThread = null;
            }
        }
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignore) { }
    }
}
