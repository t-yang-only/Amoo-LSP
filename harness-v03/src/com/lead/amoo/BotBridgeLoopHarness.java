package com.lead.amoo;

import android.content.Context;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Offline loopback integration test: local HTTP bridge simulator <-> real BotConnector / BotStore.
 * Exercises /ping, /bot/events, /bot/send, /bot/ask_reply, /bot/chats, cursor de-duplication,
 * outbox/local-echo merge, unread state and persisted store reload — no device or external network.
 */
public final class BotBridgeLoopHarness {
    private static int pass = 0;
    private static int fail = 0;

    private static void check(String name, boolean ok, String detail) {
        if (ok) {
            pass++;
            System.out.println("ASSERT " + name + " PASS");
        } else {
            fail++;
            System.out.println("ASSERT " + name + " FAIL  " + detail);
        }
    }

    private static String readBody(InputStream in) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        return new String(bo.toByteArray(), "UTF-8");
    }

    private static void sendJson(HttpExchange ex, int code, String json) throws java.io.IOException {
        byte[] b = json.getBytes("UTF-8");
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(code, b.length);
        OutputStream os = ex.getResponseBody();
        os.write(b);
        os.close();
    }

    public static void main(String[] args) throws Throwable {
        final List<String> sentBodies = Collections.synchronizedList(new ArrayList<String>());
        final List<String> askBodies = Collections.synchronizedList(new ArrayList<String>());
        final List<String> authHeaders = Collections.synchronizedList(new ArrayList<String>());
        final AtomicInteger eventsCalls = new AtomicInteger(0);
        final long nowSec = System.currentTimeMillis() / 1000L;

        final String page0 = "{\"ok\":true,\"cursor\":2,\"events\":["
                + "{\"seq\":1,\"type\":\"message\",\"msg_id\":\"m1\",\"bot\":\"botA\",\"chat_id\":\"c1\",\"chat_title\":\"Home\",\"role\":\"user\",\"text\":\"hello\",\"ts\":" + (nowSec - 10) + "},"
                + "{\"seq\":2,\"type\":\"message\",\"msg_id\":\"m2\",\"bot\":\"botA\",\"chat_id\":\"c1\",\"role\":\"assistant\",\"text\":\"hi\",\"ts\":" + (nowSec - 9) + "}]}";
        final String page2 = "{\"ok\":true,\"cursor\":4,\"events\":["
                + "{\"seq\":3,\"type\":\"message\",\"msg_id\":\"m3\",\"bot\":\"botA\",\"chat_id\":\"c1\",\"role\":\"user\",\"subject\":\"Amoo\",\"text\":\"Amoo\\n\\nreply text\",\"ts\":" + (nowSec + 2) + "},"
                + "{\"seq\":4,\"type\":\"message\",\"msg_id\":\"m4\",\"bot\":\"botA\",\"chat_id\":\"c1\",\"role\":\"assistant\",\"text\":\"done\",\"ts\":" + (nowSec + 3) + "}]}";
        final String pageEmpty = "{\"ok\":true,\"cursor\":4,\"events\":[]}";

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ping", new HttpHandler() {
            @Override public void handle(HttpExchange ex) throws java.io.IOException {
                try {
                    authHeaders.add(String.valueOf(ex.getRequestHeaders().getFirst("Authorization")));
                    sendJson(ex, 200, "{\"ok\":true,\"service\":\"orca-amoo-bridge\",\"version\":\"offline-test\",\"bots\":[\"botA\"],\"chats\":1,\"lastInboxError\":\"\"}");
                } catch (Throwable t) { sendJson(ex, 500, "{\"ok\":false}"); }
            }
        });
        server.createContext("/bot/events", new HttpHandler() {
            @Override public void handle(HttpExchange ex) throws java.io.IOException {
                try {
                    authHeaders.add(String.valueOf(ex.getRequestHeaders().getFirst("Authorization")));
                    String q = ex.getRequestURI().getQuery();
                    int after = 0;
                    if (q != null) {
                        for (String kv : q.split("&")) {
                            if (kv.startsWith("after=")) {
                                try { after = Integer.parseInt(kv.substring(6)); } catch (Throwable ignore) { }
                            }
                        }
                    }
                    eventsCalls.incrementAndGet();
                    if (after <= 0) sendJson(ex, 200, page0);
                    else if (after == 2) sendJson(ex, 200, page2);
                    else sendJson(ex, 200, pageEmpty);
                } catch (Throwable t) { sendJson(ex, 500, "{\"ok\":false}"); }
            }
        });
        server.createContext("/bot/send", new HttpHandler() {
            @Override public void handle(HttpExchange ex) throws java.io.IOException {
                try {
                    authHeaders.add(String.valueOf(ex.getRequestHeaders().getFirst("Authorization")));
                    sentBodies.add(readBody(ex.getRequestBody()));
                    sendJson(ex, 200, "{\"ok\":true,\"msg_id\":\"m3\"}");
                } catch (Throwable t) { sendJson(ex, 500, "{\"ok\":false}"); }
            }
        });
        server.createContext("/bot/ask_reply", new HttpHandler() {
            @Override public void handle(HttpExchange ex) throws java.io.IOException {
                try {
                    authHeaders.add(String.valueOf(ex.getRequestHeaders().getFirst("Authorization")));
                    askBodies.add(readBody(ex.getRequestBody()));
                    sendJson(ex, 200, "{\"ok\":true}");
                } catch (Throwable t) { sendJson(ex, 500, "{\"ok\":false}"); }
            }
        });
        server.createContext("/bot/chats", new HttpHandler() {
            @Override public void handle(HttpExchange ex) throws java.io.IOException {
                try {
                    authHeaders.add(String.valueOf(ex.getRequestHeaders().getFirst("Authorization")));
                    sendJson(ex, 200, "{\"ok\":true,\"chats\":[{\"id\":\"c1\",\"bot\":\"botA\",\"title\":\"Home\"}]}");
                } catch (Throwable t) { sendJson(ex, 500, "{\"ok\":false}"); }
            }
        });
        server.start();
        int port = server.getAddress().getPort();
        try {
            JSONObject cfg = Store.defaultsJson();
            cfg.put(Store.K_BOT_ENABLED, "true");
            cfg.put(Store.K_BOT_BASE_URL, "http://127.0.0.1:" + port);
            cfg.put(Store.K_BOT_TOKEN, "test-token");
            cfg.put(Store.K_BOT_NAMES, "");
            CfgClient.stubCfg = cfg;

            Context ctx = new Context();
            JSONObject store = BotStore.emptyStore();

            // 1) initial poll: GET /bot/events?after=0 -> 2 messages; duplicate response is a no-op
            int n0 = BotConnector.pollOnce(cfg, store, 0);
            int dup = BotConnector.ingestResponseText(store, page0);
            check("bridge_poll_initial_dedupe",
                    n0 == 2 && dup == 0 && BotStore.cursorOf(store) == 2
                    && BotStore.messages(store, "botA", "c1").length() == 2
                    && BotStore.totalUnread(store) == 1
                    && authHeaders.contains("Bearer test-token"),
                    "n0=" + n0 + " dup=" + dup + " cur=" + BotStore.cursorOf(store));
            BotConnector.saveStore(ctx, store);

            // 2) outbound POST /bot/send + local echo/outbox persisted
            String sendRes = BotConnector.sendReply(ctx, "c1", "botA", "reply text");
            JSONObject sendJo = new JSONObject(sendRes);
            JSONObject sentBody = sentBodies.size() > 0 ? new JSONObject(sentBodies.get(0)) : new JSONObject();
            store = BotConnector.loadStore(ctx);
            JSONArray msgsAfterSend = BotStore.messages(store, "botA", "c1");
            JSONObject localEcho = msgsAfterSend.length() > 0 ? msgsAfterSend.optJSONObject(msgsAfterSend.length() - 1) : null;
            check("bridge_send_local_echo",
                    sendJo.optBoolean("ok", false) && "m3".equals(sendJo.optString("msg_id", ""))
                    && sentBodies.size() == 1
                    && "c1".equals(sentBody.optString("chat_id", ""))
                    && "botA".equals(sentBody.optString("bot", ""))
                    && "reply text".equals(sentBody.optString("text", ""))
                    && sentBody.optString("idem_key", "").startsWith("amoo-")
                    && localEcho != null && localEcho.optBoolean("self", false)
                    && "reply text".equals(localEcho.optString("text", ""))
                    && BotStore.totalUnread(store) == 1,
                    "sendRes=" + sendRes + " body=" + sentBodies);

            // 3) bridge echo + assistant reply: echo merges with local echo, new assistant message appended
            int n2 = BotConnector.pollOnce(cfg, store, 0);
            JSONArray msgsAfterEcho = BotStore.messages(store, "botA", "c1");
            JSONObject merged = null;
            JSONObject doneMsg = null;
            for (int i = 0; i < msgsAfterEcho.length(); i++) {
                JSONObject m = msgsAfterEcho.optJSONObject(i);
                if (m == null) continue;
                if ("m3".equals(m.optString("id", ""))) merged = m;
                if ("m4".equals(m.optString("id", ""))) doneMsg = m;
            }
            int replay = BotConnector.ingestResponseText(store, page2);
            check("bridge_echo_merge_dedupe",
                    n2 == 1 && replay == 0 && BotStore.cursorOf(store) == 4
                    && msgsAfterEcho.length() == 4
                    && merged != null && merged.optBoolean("self", false)
                    && "reply text".equals(merged.optString("text", ""))
                    && "".equals(merged.optString("subject", ""))
                    && doneMsg != null && "done".equals(doneMsg.optString("text", ""))
                    && BotStore.totalUnread(store) == 1,
                    "n2=" + n2 + " replay=" + replay + " len=" + msgsAfterEcho.length());

            // 4) ask reply POST
            String askRes = BotConnector.sendAskReply(ctx, "c1", "botA", "ask1", "A");
            JSONObject askBody = askBodies.size() > 0 ? new JSONObject(askBodies.get(0)) : new JSONObject();
            check("bridge_ask_reply",
                    new JSONObject(askRes).optBoolean("ok", false)
                    && askBodies.size() == 1
                    && "c1".equals(askBody.optString("chat_id", ""))
                    && "botA".equals(askBody.optString("bot", ""))
                    && "ask1".equals(askBody.optString("ask_id", ""))
                    && "ask1".equals(askBody.optString("reply_to", ""))
                    && "A".equals(askBody.optString("answer", "")),
                    "askRes=" + askRes + " body=" + askBodies);

            // 5) testConnection + fetchChats
            JSONObject pingRes = new JSONObject(BotConnector.testConnection(ctx));
            JSONObject chatsRes = BotConnector.fetchChats(ctx);
            check("bridge_ping_chats",
                    pingRes.optBoolean("ok", false) && pingRes.optBoolean("auth_ok", false)
                    && "orca-amoo-bridge".equals(pingRes.optString("service", ""))
                    && pingRes.optJSONArray("bots") != null && pingRes.optJSONArray("bots").length() == 1
                    && chatsRes != null && chatsRes.optBoolean("ok", false)
                    && chatsRes.optJSONArray("chats") != null && chatsRes.optJSONArray("chats").length() == 1,
                    "ping=" + pingRes + " chats=" + chatsRes);

            // 6) view / mark-read / persist state loop
            JSONObject view = BotStore.viewJson(store, "c1", true);
            BotStore.markRead(store, "c1");
            BotConnector.saveStore(ctx, store);
            JSONObject reloaded = BotConnector.loadStore(ctx);
            JSONObject view2 = BotStore.viewJson(reloaded, "c1", true);
            check("bridge_state_loop",
                    "c1".equals(view.optString("activeChat", ""))
                    && view.optJSONArray("messages") != null && view.optJSONArray("messages").length() == 4
                    && view.optInt("unread", -1) == 1
                    && view2.optInt("unread", -1) == 0
                    && view2.optJSONArray("messages") != null && view2.optJSONArray("messages").length() == 4
                    && BotStore.cursorOf(reloaded) == 4,
                    "view=" + view.optString("activeChat", "") + " unread=" + view.optInt("unread", -1)
                            + " view2.unread=" + view2.optInt("unread", -1));
        } finally {
            try { server.stop(0); } catch (Throwable ignore) { }
        }
        System.out.println("RESULT pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }
}
