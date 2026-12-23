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
import java.util.Locale;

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
    private static volatile boolean sRunning = false;
    private static Thread sThread;

    private BotConnector() { }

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
                // Authenticated probe: pull a tiny events page (cursor kept untouched beyond store cursor? use after=current)
                JSONObject store = BotStore.load(storeFile(ctx));
                String evUrl = buildEventsUrl(base, BotStore.cursorOf(store), 5, 0);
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
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    /** Sends a user reply to a bot chat through the bridge (best-effort, returns JSON string). */
    static String sendReply(Context ctx, String chatId, String bot, String text) {
        try {
            JSONObject cfg = CfgClient.get(ctx);
            String base = Store.str(cfg, Store.K_BOT_BASE_URL, "").trim();
            String token = Store.str(cfg, Store.K_BOT_TOKEN, "").trim();
            JSONObject body = BotStore.buildSendBody(chatId, bot, text, "", "amoo-" + System.currentTimeMillis());
            String res = httpPost(buildSendUrl(base), token, body, 20000);
            return res == null ? "{\"ok\":false,\"error\":\"empty response\"}" : res;
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static void startLoop(Context ctx) {
        synchronized (LOCK) {
            if (sRunning) return;
            sRunning = true;
            final Context app = ctx.getApplicationContext() == null ? ctx : ctx.getApplicationContext();
            sThread = new Thread(new Runnable() {
                @Override public void run() {
                    while (sRunning) {
                        try {
                            JSONObject cfg = CfgClient.get(app);
                            if (!isConfigured(cfg)) {
                                sleepQuiet(1000L);
                                continue;
                            }
                            JSONObject store = BotStore.load(storeFile(app));
                            int waitSec = 15;
                            try { waitSec = Math.max(0, Math.min(25, Integer.parseInt(Store.str(cfg, Store.K_BOT_POLL_SEC, "15").trim()))); } catch (Throwable ignore) { }
                            pollOnce(cfg, store, waitSec);
                            BotStore.save(storeFile(app), store);
                        } catch (Throwable t) {
                            sleepQuiet(2000L);
                        }
                    }
                }
            }, "amoo-bot-connector");
            sThread.setDaemon(true);
            sThread.start();
        }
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
