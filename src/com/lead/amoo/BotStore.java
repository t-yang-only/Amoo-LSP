package com.lead.amoo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Local persistent store for third-party bot sessions/messages (Orca bridge mode).
 * Pure JSON state (no Android dependency) so it is covered by the offline JVM harness:
 *   {
 *     "cursor": 12,
 *     "chats": { "<chat_id>": {"id","bot","title","unread","lastTs","lastText"} },
 *     "messages": { "bot:<bot>:<chat_id>": [ {"id","role","text","ts","kind","chat_id","bot","subject"} ] }
 *   }
 */
final class BotStore {
    private static final int MAX_MESSAGES_PER_SESSION = 200;
    private static final int MAX_SESSIONS = 60;
    private static final int MAX_TEXT_CHARS = 6000;

    private BotStore() { }

    static String conversationId(String bot, String chatId) {
        return "bot:" + (bot == null ? "" : bot.trim()) + ":" + (chatId == null ? "" : chatId.trim());
    }

    static JSONObject emptyStore() {
        JSONObject s = new JSONObject();
        try {
            s.put("cursor", 0);
            s.put("chats", new JSONObject());
            s.put("messages", new JSONObject());
        } catch (Throwable ignore) { }
        return s;
    }

    static int cursorOf(JSONObject store) {
        if (store == null) return 0;
        return store.optInt("cursor", 0);
    }

    /**
     * Ingest one /bot/events response:
     *   {"ok":true,"cursor":12,"events":[{"seq":1,"type":"message","msg_id":"...","bot":"...","chat_id":"...",
     *     "role":"user|assistant","text":"...","ts":1700000000,"kind":"message|ask","subject":"..."}]}
     * Returns the number of newly appended messages (duplicates by msg_id/seq are skipped).
     */
    static int ingest(JSONObject store, JSONObject resp) {
        if (store == null || resp == null) return 0;
        int added = 0;
        try {
            JSONArray events = resp.optJSONArray("events");
            if (events != null) {
                for (int i = 0; i < events.length(); i++) {
                    JSONObject ev = events.optJSONObject(i);
                    if (ev == null) continue;
                    added += applyEvent(store, ev);
                }
            }
            int cur = resp.optInt("cursor", -1);
            if (cur > cursorOf(store)) store.put("cursor", cur);
        } catch (Throwable ignore) { }
        return added;
    }

    /** Applies a single event; returns 1 if it produced a new message, 0 if duplicate/ignored. */
    static int applyEvent(JSONObject store, JSONObject ev) {
        if (store == null || ev == null) return 0;
        try {
            String type = ev.optString("type", "message");
            if (!"message".equals(type) && !"ask".equals(type)) return 0;
            String msgId = ev.optString("msg_id", "");
            if (msgId.isEmpty()) {
                int seq = ev.optInt("seq", 0);
                if (seq <= 0) return 0;
                msgId = "seq:" + seq;
            }
            String chatId = ev.optString("chat_id", "").trim();
            if (chatId.isEmpty()) return 0;
            String bot = ev.optString("bot", "").trim();
            String conv = conversationId(bot, chatId);
            JSONObject messages = store.optJSONObject("messages");
            if (messages == null) { messages = new JSONObject(); store.put("messages", messages); }
            JSONArray arr = messages.optJSONArray(conv);
            if (arr == null) { arr = new JSONArray(); messages.put(conv, arr); }
            for (int i = 0; i < arr.length(); i++) {
                JSONObject m = arr.optJSONObject(i);
                if (m != null && msgId.equals(m.optString("id", ""))) return 0;
            }
            String text = ev.optString("text", "");
            if (text.length() > MAX_TEXT_CHARS) text = text.substring(0, MAX_TEXT_CHARS) + "…";
            long ts = ev.optLong("ts", 0L);
            if (ts <= 0L) ts = System.currentTimeMillis() / 1000L;
            JSONObject m = new JSONObject();
            m.put("id", msgId);
            m.put("role", ev.optString("role", "user"));
            m.put("text", text);
            m.put("ts", ts);
            m.put("kind", ev.optString("kind", "message"));
            m.put("msg_type", ev.optString("msg_type", ""));
            m.put("subject", ev.optString("subject", ""));
            m.put("chat_id", chatId);
            m.put("bot", bot);
            arr.put(m);
            while (arr.length() > MAX_MESSAGES_PER_SESSION) arr.remove(0);

            JSONObject chats = store.optJSONObject("chats");
            if (chats == null) { chats = new JSONObject(); store.put("chats", chats); }
            JSONObject chat = chats.optJSONObject(chatId);
            if (chat == null) {
                chat = new JSONObject();
                chat.put("id", chatId);
                chat.put("bot", bot);
                chat.put("title", ev.optString("chat_title", ""));
                chat.put("unread", 0);
                chat.put("lastTs", 0L);
                chat.put("lastText", "");
            }
            chat.put("bot", bot);
            if (chat.optString("title", "").isEmpty()) chat.put("title", ev.optString("chat_title", ""));
            if (ts >= chat.optLong("lastTs", 0L)) {
                chat.put("lastTs", ts);
                chat.put("lastText", text.length() > 120 ? text.substring(0, 120) + "…" : text);
            }
            boolean fromAssistant = "assistant".equals(ev.optString("role", ""));
            if (!fromAssistant) chat.put("unread", chat.optInt("unread", 0) + 1);
            chats.put(chatId, chat);
            pruneSessions(chats, messages);
            return 1;
        } catch (Throwable ignore) {
            return 0;
        }
    }

    private static void pruneSessions(JSONObject chats, JSONObject messages) {
        try {
            if (chats.length() <= MAX_SESSIONS) return;
            List<String> ids = new ArrayList<String>();
            java.util.Iterator<String> it = chats.keys();
            while (it.hasNext()) ids.add(it.next());
            final JSONObject fchats = chats;
            Collections.sort(ids, new Comparator<String>() {
                @Override public int compare(String a, String b) {
                    long ta = (fchats.optJSONObject(a) == null) ? 0L : fchats.optJSONObject(a).optLong("lastTs", 0L);
                    long tb = (fchats.optJSONObject(b) == null) ? 0L : fchats.optJSONObject(b).optLong("lastTs", 0L);
                    return Long.compare(tb, ta);
                }
            });
            while (ids.size() > MAX_SESSIONS) {
                String drop = ids.remove(ids.size() - 1);
                JSONObject c = chats.optJSONObject(drop);
                String bot = c == null ? "" : c.optString("bot", "");
                chats.remove(drop);
                messages.remove(conversationId(bot, drop));
            }
        } catch (Throwable ignore) { }
    }

    static JSONArray messages(JSONObject store, String bot, String chatId) {
        if (store == null) return new JSONArray();
        JSONObject messages = store.optJSONObject("messages");
        if (messages == null) return new JSONArray();
        JSONArray arr = messages.optJSONArray(conversationId(bot, chatId));
        return arr == null ? new JSONArray() : arr;
    }

    static JSONArray chatsList(JSONObject store) {
        JSONArray out = new JSONArray();
        if (store == null) return out;
        JSONObject chats = store.optJSONObject("chats");
        if (chats == null) return out;
        List<JSONObject> list = new ArrayList<JSONObject>();
        java.util.Iterator<String> it = chats.keys();
        while (it.hasNext()) {
            JSONObject c = chats.optJSONObject(it.next());
            if (c != null) list.add(c);
        }
        Collections.sort(list, new Comparator<JSONObject>() {
            @Override public int compare(JSONObject a, JSONObject b) {
                return Long.compare(b.optLong("lastTs", 0L), a.optLong("lastTs", 0L));
            }
        });
        for (int i = 0; i < list.size(); i++) out.put(list.get(i));
        return out;
    }

    static int totalUnread(JSONObject store) {
        int n = 0;
        if (store == null) return 0;
        JSONObject chats = store.optJSONObject("chats");
        if (chats == null) return 0;
        java.util.Iterator<String> it = chats.keys();
        while (it.hasNext()) {
            JSONObject c = chats.optJSONObject(it.next());
            if (c != null) n += c.optInt("unread", 0);
        }
        return n;
    }

    static void markRead(JSONObject store, String chatId) {
        if (store == null || chatId == null) return;
        JSONObject chats = store.optJSONObject("chats");
        if (chats == null) return;
        JSONObject c = chats.optJSONObject(chatId);
        if (c != null) {
            try { c.put("unread", 0); } catch (Throwable ignore) { }
        }
    }

    static JSONObject buildSendBody(String chatId, String bot, String text, String replyTo, String idemKey) {
        JSONObject b = new JSONObject();
        try {
            if (chatId != null && !chatId.isEmpty()) b.put("chat_id", chatId);
            if (bot != null && !bot.isEmpty()) b.put("bot", bot);
            if (replyTo != null && !replyTo.isEmpty()) b.put("reply_to", replyTo);
            b.put("text", text == null ? "" : text);
            if (idemKey != null && !idemKey.isEmpty()) b.put("idem_key", idemKey);
        } catch (Throwable ignore) { }
        return b;
    }

    /** Loads store JSON from file (or returns empty store). */
    static JSONObject load(File f) {
        try {
            if (f == null || !f.isFile()) return emptyStore();
            InputStream in = new FileInputStream(f);
            byte[] buf = new byte[(int) Math.min(f.length(), 4 * 1024 * 1024)];
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n < 0) break;
                off += n;
            }
            in.close();
            String s = new String(buf, 0, off, "UTF-8");
            JSONObject o = new JSONObject(s);
            if (!o.has("cursor")) o.put("cursor", 0);
            if (!o.has("chats")) o.put("chats", new JSONObject());
            if (!o.has("messages")) o.put("messages", new JSONObject());
            return o;
        } catch (Throwable ignore) {
            return emptyStore();
        }
    }

    static void save(File f, JSONObject store) {
        try {
            if (f == null || store == null) return;
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            FileOutputStream fos = new FileOutputStream(f);
            fos.write(store.toString().getBytes("UTF-8"));
            fos.close();
        } catch (Throwable ignore) { }
    }
}
