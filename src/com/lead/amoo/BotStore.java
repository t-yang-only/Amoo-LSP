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
        return ingest(store, resp, null);
    }

    /** Same as ingest() but appends each newly-created message object to addedOut (for notifications). */
    static int ingest(JSONObject store, JSONObject resp, List<JSONObject> addedOut) {
        if (store == null || resp == null) return 0;
        int added = 0;
        try {
            JSONArray events = resp.optJSONArray("events");
            if (events != null) {
                for (int i = 0; i < events.length(); i++) {
                    JSONObject ev = events.optJSONObject(i);
                    if (ev == null) continue;
                    JSONObject made = applyEventEx(store, ev);
                    if (made != null) {
                        added++;
                        if (addedOut != null) addedOut.add(made);
                    }
                }
            }
            int cur = resp.optInt("cursor", -1);
            if (cur > cursorOf(store)) store.put("cursor", cur);
        } catch (Throwable ignore) { }
        return added;
    }

    /** Applies a single event; returns 1 if it produced a new message, 0 if duplicate/ignored. */
    static int applyEvent(JSONObject store, JSONObject ev) {
        return applyEventEx(store, ev) != null ? 1 : 0;
    }

    /** Applies a single event; returns the new message object or null if duplicate/ignored. */
    static JSONObject applyEventEx(JSONObject store, JSONObject ev) {
        if (store == null || ev == null) return null;
        try {
            // Pure remote-message boundary: only passive message/ask events are stored for display/notify.
            if (!BotInbound.isDisplayOnlyEvent(ev)) return null;
            String msgId = ev.optString("msg_id", "");
            if (msgId.isEmpty()) {
                int seq = ev.optInt("seq", 0);
                if (seq <= 0) return null;
                msgId = "seq:" + seq;
            }
            String chatId = ev.optString("chat_id", "").trim();
            if (chatId.isEmpty()) return null;
            String bot = ev.optString("bot", "").trim();
            String conv = conversationId(bot, chatId);
            JSONObject messages = store.optJSONObject("messages");
            if (messages == null) { messages = new JSONObject(); store.put("messages", messages); }
            JSONArray arr = messages.optJSONArray(conv);
            if (arr == null) { arr = new JSONArray(); messages.put(conv, arr); }
            for (int i = 0; i < arr.length(); i++) {
                JSONObject m = arr.optJSONObject(i);
                if (m != null && msgId.equals(m.optString("id", ""))) return null;
            }
            String text = ev.optString("text", "");
            String subject = ev.optString("subject", "");
            // The Orca bridge renders inbox messages as "subject\n\nbody". Our outbound reply is echoed
            // back with the bridge's default subject ("Amoo"), so match the outbox/local echo against
            // the body (without the subject prefix) and store the body once merged.
            String body = stripSubjectPrefix(subject, text);
            if (text.length() > MAX_TEXT_CHARS) text = text.substring(0, MAX_TEXT_CHARS) + "…";
            if (body.length() > MAX_TEXT_CHARS) body = body.substring(0, MAX_TEXT_CHARS) + "…";
            long ts = ev.optLong("ts", 0L);
            if (ts <= 0L) ts = System.currentTimeMillis() / 1000L;
            String role = ev.optString("role", "user");
            boolean self = ev.optBoolean("self", false);
            // Echo of our own outbound reply coming back from the bridge: match the pending outbox entry
            // (same chat + text within 120s) so it is displayed once as "self" and never notified/unread.
            if (!self && "user".equals(role)) {
                JSONObject pend = consumePendingOutbox(store, chatId, body, ts);
                if (pend == null && !body.equals(text)) pend = consumePendingOutbox(store, chatId, text, ts);
                if (pend != null) {
                    self = true;
                    text = body;
                    // If we already appended an optimistic local echo ("local-…"), patch it in place
                    // instead of showing the same reply twice.
                    JSONObject local = findLocalEcho(arr, text, pend.optLong("ts", 0L), ts);
                    if (local != null) {
                        local.put("id", msgId);
                        local.put("ts", ts);
                        local.put("self", true);
                        local.put("subject", "");
                        JSONObject chats0 = store.optJSONObject("chats");
                        JSONObject chat0 = chats0 == null ? null : chats0.optJSONObject(chatId);
                        if (chat0 != null && ts >= chat0.optLong("lastTs", 0L)) {
                            chat0.put("lastTs", ts);
                            chat0.put("lastText", text.length() > 120 ? text.substring(0, 120) + "…" : text);
                        }
                        return null;
                    }
                }
            }
            JSONObject m = new JSONObject();
            m.put("id", msgId);
            m.put("role", role);
            m.put("text", text);
            m.put("ts", ts);
            m.put("kind", ev.optString("kind", "message"));
            m.put("msg_type", ev.optString("msg_type", ""));
            m.put("subject", self ? "" : subject);
            m.put("chat_id", chatId);
            m.put("bot", bot);
            if (self) m.put("self", true);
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
            boolean fromAssistant = "assistant".equals(role);
            if (!fromAssistant && !self) chat.put("unread", chat.optInt("unread", 0) + 1);
            chats.put(chatId, chat);
            pruneSessions(chats, messages);
            return m;
        } catch (Throwable ignore) {
            return null;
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

    // ---------------- Pure helpers for the native virtual Bot session (Plan A) ----------------

    static final int MAX_VIEW_MESSAGES = 80;
    static final int MAX_VIEW_CHARS = 160000;

    static JSONObject chatOf(JSONObject store, String chatId) {
        if (store == null || chatId == null || chatId.isEmpty()) return null;
        JSONObject chats = store.optJSONObject("chats");
        return chats == null ? null : chats.optJSONObject(chatId);
    }

    /** Picks the chat shown in the native virtual session: preferred if known, else newest unread, else newest. */
    static String activeChatId(JSONObject store, String preferred) {
        if (store == null) return "";
        JSONObject chats = store.optJSONObject("chats");
        if (chats == null) return "";
        String pref = preferred == null ? "" : preferred.trim();
        if (!pref.isEmpty() && chats.optJSONObject(pref) != null) return pref;
        JSONArray list = chatsList(store);
        for (int i = 0; i < list.length(); i++) {
            JSONObject c = list.optJSONObject(i);
            if (c != null && c.optInt("unread", 0) > 0) return c.optString("id", "");
        }
        JSONObject first = list.optJSONObject(0);
        return first == null ? "" : first.optString("id", "");
    }

    /** Messages of one chat in arrival order; tolerates bot-name drift by scanning conversation keys. */
    static JSONArray messagesForChat(JSONObject store, String chatId) {
        if (store == null || chatId == null || chatId.isEmpty()) return new JSONArray();
        JSONObject c = chatOf(store, chatId);
        String bot = c == null ? "" : c.optString("bot", "");
        JSONArray arr = messages(store, bot, chatId);
        if (arr.length() > 0 || c == null) return arr;
        JSONObject messages = store.optJSONObject("messages");
        if (messages == null) return arr;
        java.util.Iterator<String> it = messages.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (k != null && k.endsWith(":" + chatId)) {
                JSONArray a = messages.optJSONArray(k);
                if (a != null && a.length() > 0) return a;
            }
        }
        return arr;
    }

    /** Display-only text for a stored message: optional subject header + body. Never parsed. */
    static String displayText(JSONObject m) {
        if (m == null) return "";
        String text = m.optString("text", "");
        String subj = m.optString("subject", "").trim();
        if (subj.isEmpty()) return text;
        if (text.equals(subj)) return subj;
        if (text.startsWith(subj + "\n")) return text;
        return text.isEmpty() ? subj : (subj + "\n\n" + text);
    }

    /**
     * Snapshot consumed by the Amoo-process native virtual session through ConfigProvider "bot_view".
     * Bounded in message count and chars so the Binder transaction stays small.
     */
    static JSONObject viewJson(JSONObject store, String preferredChatId, boolean enabled) {
        JSONObject out = new JSONObject();
        try {
            String chatId = activeChatId(store, preferredChatId);
            JSONObject chat = chatOf(store, chatId);
            String bot = chat == null ? "" : chat.optString("bot", "");
            String title = chat == null ? "" : chatTitle(chat, bot, chatId);
            JSONArray msgs = messagesForChat(store, chatId);
            int start = Math.max(0, msgs.length() - MAX_VIEW_MESSAGES);
            List<JSONObject> keep = new ArrayList<JSONObject>();
            int chars = 0;
            for (int i = msgs.length() - 1; i >= start; i--) {
                JSONObject m = msgs.optJSONObject(i);
                if (m == null) continue;
                JSONObject copy = new JSONObject();
                copy.put("id", m.optString("id", ""));
                copy.put("role", m.optString("role", "user"));
                copy.put("text", m.optString("text", ""));
                copy.put("subject", m.optString("subject", ""));
                copy.put("kind", m.optString("kind", "message"));
                copy.put("ts", m.optLong("ts", 0L));
                copy.put("self", m.optBoolean("self", false));
                copy.put("chat_id", m.optString("chat_id", chatId));
                copy.put("bot", m.optString("bot", bot));
                int cost = copy.optString("text", "").length() + 96;
                if (!keep.isEmpty() && chars + cost > MAX_VIEW_CHARS) break;
                chars += cost;
                keep.add(copy);
            }
            JSONArray trimmed = new JSONArray();
            for (int i = keep.size() - 1; i >= 0; i--) trimmed.put(keep.get(i));
            JSONArray chatsOut = new JSONArray();
            JSONArray all = chatsList(store);
            for (int i = 0; i < all.length(); i++) {
                JSONObject c = all.optJSONObject(i);
                if (c == null) continue;
                JSONObject cc = new JSONObject();
                cc.put("id", c.optString("id", ""));
                cc.put("bot", c.optString("bot", ""));
                cc.put("title", c.optString("title", ""));
                cc.put("unread", c.optInt("unread", 0));
                cc.put("lastTs", c.optLong("lastTs", 0L));
                chatsOut.put(cc);
            }
            out.put("ok", true);
            out.put("enabled", enabled);
            out.put("activeChat", chatId);
            out.put("activeBot", bot);
            out.put("activeTitle", title);
            out.put("unread", chat == null ? 0 : chat.optInt("unread", 0));
            out.put("totalUnread", totalUnread(store));
            out.put("chats", chatsOut);
            out.put("messages", trimmed);
            out.put("cursor", cursorOf(store));
            out.put("lastPollTs", store.optLong("lastPollTs", 0L));
            out.put("lastError", store.optString("lastError", ""));
        } catch (Throwable ignore) { }
        return out;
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

    // ---------------- Pure helpers for Stage 2 (list / notify / outbox) ----------------

    /** Comma-separated bot filter: empty list means "all bots". */
    static boolean botAllowed(String bot, String namesCsv) {
        String csv = namesCsv == null ? "" : namesCsv.trim();
        if (csv.isEmpty()) return true;
        String b = bot == null ? "" : bot.trim();
        String[] parts = csv.split("[,，;；\\s]+");
        for (String p : parts) {
            String t = p == null ? "" : p.trim();
            if (!t.isEmpty() && t.equalsIgnoreCase(b)) return true;
        }
        return false;
    }

    /** Notification id namespace: 0x9300 + (hash & 0x7FF). */
    static int notificationId(String chatId) {
        String k = chatId == null ? "" : chatId;
        return 0x9300 + (k.hashCode() & 0x7FF);
    }

    static final int MAX_NOTIFIED_IDS = 300;

    /** Dedupe: returns true exactly once per msg_id (records it in store.notified, bounded LRU). */
    static boolean claimNotify(JSONObject store, String msgId) {
        if (store == null || msgId == null || msgId.trim().isEmpty()) return false;
        String id = msgId.trim();
        try {
            JSONArray arr = store.optJSONArray("notified");
            if (arr == null) { arr = new JSONArray(); store.put("notified", arr); }
            for (int i = 0; i < arr.length(); i++) {
                if (id.equals(arr.optString(i, ""))) return false;
            }
            arr.put(id);
            while (arr.length() > MAX_NOTIFIED_IDS) arr.remove(0);
            return true;
        } catch (Throwable ignore) {
            return false;
        }
    }

    /** Only messages newer than windowSec are worth a system notification (avoids storm on first backlog sync). */
    static boolean isFreshForNotify(long msgTsSec, long nowSec, long windowSec) {
        if (msgTsSec <= 0L) return false;
        return nowSec - msgTsSec <= Math.max(1L, windowSec) && msgTsSec - nowSec <= 60L;
    }

    /** Short display title for a chat/bot. */
    static String chatTitle(JSONObject chat, String bot, String chatId) {
        String t = chat == null ? "" : chat.optString("title", "").trim();
        if (t.isEmpty()) t = (bot == null ? "" : bot.trim());
        if (t.isEmpty()) t = chatId == null ? "" : chatId;
        if (t.length() > 28) t = t.substring(0, 28) + "…";
        return t;
    }

    static String snippet(String s, int max) {
        String t = s == null ? "" : s.replace('\n', ' ').replace('\r', ' ').trim();
        if (t.length() > max) t = t.substring(0, max) + "…";
        return t;
    }

    /** Notification title. Preview off hides the chat/peer title behind the generic app label. */
    static String notificationTitle(String bot, String chatTitle, boolean preview) {
        if (!preview) return "Amoo Bot";
        String t = chatTitle == null ? "" : chatTitle.trim();
        String b = bot == null ? "" : bot.trim();
        if (!t.isEmpty() && !b.isEmpty() && !t.equals(b)) return t + " · " + b;
        return !t.isEmpty() ? t : (b.isEmpty() ? "Amoo Bot" : b);
    }

    /** Notification body text; preview off yields a generic one-liner. */
    static String notificationText(JSONObject msg, boolean preview, int unreadCount) {
        if (!preview) {
            return unreadCount > 1 ? ("收到 " + unreadCount + " 条新消息") : "收到新消息";
        }
        String subj = msg == null ? "" : msg.optString("subject", "").trim();
        String text = msg == null ? "" : msg.optString("text", "").trim();
        String body = text;
        if (!subj.isEmpty()) {
            if (body.startsWith(subj)) body = body.substring(subj.length()).trim();
            body = body.isEmpty() ? subj : (subj + " · " + body);
        }
        if (body.isEmpty()) body = unreadCount > 1 ? ("收到 " + unreadCount + " 条新消息") : "收到新消息";
        return snippet(body, 120);
    }

    /** Stable idempotency key for outbound sends (same chat+text within a short window maps to the same key). */
    static String makeIdemKey(String chatId, String text, long nowMs) {
        String base = (chatId == null ? "" : chatId) + "|" + (text == null ? "" : text.trim());
        long h = 1125899906842597L;
        for (int i = 0; i < base.length(); i++) h = 31L * h + base.charAt(i);
        return "amoo-" + Long.toHexString(h) + "-" + (nowMs / 1000L / 5L);
    }

    /** First-sync backlog import: history is shown but not counted as unread (only fresh arrivals bump unread). */
    static void suppressUnread(JSONObject store) {
        if (store == null) return;
        try {
            JSONObject chats = store.optJSONObject("chats");
            if (chats == null) return;
            java.util.Iterator<String> it = chats.keys();
            while (it.hasNext()) {
                JSONObject c = chats.optJSONObject(it.next());
                if (c != null) c.put("unread", 0);
            }
        } catch (Throwable ignore) { }
    }

    static boolean isFirstSync(JSONObject store) {
        return store == null || store.optLong("syncedAt", 0L) <= 0L;
    }

    static void touchPoll(JSONObject store, long nowMs, String err) {
        if (store == null) return;
        try {
            store.put("lastPollTs", nowMs);
            store.put("lastError", err == null ? "" : err);
        } catch (Throwable ignore) { }
    }

    static final int OUTBOX_MATCH_WINDOW_SEC = 120;

    /** Remembers an outbound reply so the bridge's echo (role=user, same text) is tagged self instead of unread. */
    static void recordPendingOutbox(JSONObject store, String chatId, String text, long nowSec) {
        if (store == null || chatId == null || text == null) return;
        try {
            JSONArray arr = store.optJSONArray("outbox");
            if (arr == null) { arr = new JSONArray(); store.put("outbox", arr); }
            JSONObject o = new JSONObject();
            o.put("chat_id", chatId);
            o.put("text", text.length() > 200 ? text.substring(0, 200) : text);
            o.put("ts", nowSec);
            arr.put(o);
            while (arr.length() > 20) arr.remove(0);
        } catch (Throwable ignore) { }
    }

    /** True if the conversation already holds a message with the given id (e.g. bridge echo arrived first). */
    static boolean hasMessage(JSONObject store, String bot, String chatId, String msgId) {
        if (store == null || msgId == null || msgId.isEmpty()) return false;
        try {
            JSONObject messages = store.optJSONObject("messages");
            JSONArray arr = messages == null ? null : messages.optJSONArray(conversationId(bot, chatId));
            if (arr == null) return false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject m = arr.optJSONObject(i);
                if (m != null && msgId.equals(m.optString("id", ""))) return true;
            }
        } catch (Throwable ignore) { }
        return false;
    }

    /** Drops a specific pending outbox entry (send failed before any echo could consume it). */
    static void cancelPendingOutbox(JSONObject store, String chatId, String text, long tsSec) {
        if (store == null || chatId == null || text == null) return;
        JSONArray arr = store.optJSONArray("outbox");
        if (arr == null) return;
        String t = text.trim();
        if (t.length() > 200) t = t.substring(0, 200);
        try {
            for (int i = arr.length() - 1; i >= 0; i--) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                if (!chatId.equals(o.optString("chat_id", ""))) continue;
                if (!t.equals(o.optString("text", "").trim())) continue;
                if (o.optLong("ts", 0L) != tsSec) continue;
                arr.remove(i);
                return;
            }
        } catch (Throwable ignore) { }
    }

    /**
     * Strips the bridge inbox "subject\n\n" prefix from an event text. The bridge builds
     * text = subject + "\n\n" + body when a subject exists; outbound echoes carry the default
     * subject "Amoo". Returns the original text when no subject prefix is present.
     */
    static String stripSubjectPrefix(String subject, String text) {
        if (text == null) return "";
        String s = subject == null ? "" : subject.trim();
        if (!s.isEmpty()) {
            if (text.equals(s)) return "";
            if (text.startsWith(s + "\n\n")) return text.substring(s.length() + 2).trim();
            if (text.startsWith(s + "\n")) return text.substring(s.length() + 1).trim();
        }
        return text;
    }

    private static JSONObject consumePendingOutbox(JSONObject store, String chatId, String text, long tsSec) {
        JSONArray arr = store.optJSONArray("outbox");
        if (arr == null || text == null) return null;
        String t = text.trim();
        if (t.length() > 200) t = t.substring(0, 200);
        try {
            for (int i = arr.length() - 1; i >= 0; i--) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                if (!chatId.equals(o.optString("chat_id", ""))) continue;
                if (!t.equals(o.optString("text", "").trim())) continue;
                long d = Math.abs(tsSec - o.optLong("ts", 0L));
                if (d > OUTBOX_MATCH_WINDOW_SEC) continue;
                arr.remove(i);
                return o;
            }
        } catch (Throwable ignore) { }
        return null;
    }

    private static JSONObject findLocalEcho(JSONArray arr, String text, long pendTsSec, long echoTsSec) {
        try {
            for (int i = arr.length() - 1; i >= 0; i--) {
                JSONObject m = arr.optJSONObject(i);
                if (m == null) continue;
                if (!m.optBoolean("self", false)) continue;
                if (!m.optString("id", "").startsWith("local-")) continue;
                if (!text.trim().equals(m.optString("text", "").trim())) continue;
                // The pending outbox entry was already time-matched by the caller; any still-pending
                // local echo with the same text in this chat is the one to patch in place.
                return m;
            }
        } catch (Throwable ignore) { }
        return null;
    }

    /** Appends a locally-echoed outbound message (already sent through /bot/send) flagged self (no unread, no notify). */
    static JSONObject appendLocalMessage(JSONObject store, String bot, String chatId, String role, String text, String msgId, String kind, String subject) {
        try {
            JSONObject ev = new JSONObject();
            ev.put("type", "message");
            ev.put("kind", kind == null ? "message" : kind);
            ev.put("msg_id", msgId);
            ev.put("bot", bot == null ? "" : bot);
            ev.put("chat_id", chatId);
            ev.put("role", role == null ? "user" : role);
            ev.put("text", text == null ? "" : text);
            ev.put("subject", subject == null ? "" : subject);
            ev.put("ts", System.currentTimeMillis() / 1000L);
            ev.put("self", true);
            return applyEventEx(store, ev);
        } catch (Throwable ignore) {
            return null;
        }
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
