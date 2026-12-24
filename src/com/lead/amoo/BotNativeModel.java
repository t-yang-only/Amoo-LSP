package com.lead.amoo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashSet;

/**
 * Pure model helpers for the native virtual Bot session (Plan A: embedded in Amoo's own
 * session/message layer instead of a standalone Activity or a global model switch).
 *
 * Everything here is Android-free so the offline JVM harness covers:
 *   - chronological, de-duplicated message rows for rendering
 *   - stable view signatures (avoid redundant re-renders)
 *   - send routing decisions (only the virtual Bot layout may route to bridge /bot/send)
 *   - display text normalization (subject prefix is display-only, never executed)
 */
final class BotNativeModel {
    static final String ROLE_USER = "user";
    static final String ROLE_ASSISTANT = "assistant";
    static final String SESSION_PREFIX = "bot:";

    private BotNativeModel() { }

    /** Native virtual session id, e.g. "bot:<bot>:<chat_id>" (same key as BotStore). */
    static String sessionId(String bot, String chatId) {
        return BotStore.conversationId(bot, chatId);
    }

    static boolean isVirtualSessionId(String sessionId) {
        return sessionId != null && sessionId.startsWith(SESSION_PREFIX);
    }

    static String roleOf(JSONObject m) {
        if (m == null) return ROLE_USER;
        return ROLE_ASSISTANT.equals(m.optString("role", "")) ? ROLE_ASSISTANT : ROLE_USER;
    }

    /** Display text: optional subject header + body. Pure string formatting; never parsed. */
    static String displayText(JSONObject m) {
        return BotStore.displayText(m);
    }

    static long timeMs(long tsSec, long nowMs) {
        return tsSec > 0L ? tsSec * 1000L : nowMs;
    }

    static String messageId(JSONObject row, int index) {
        String id = row == null ? "" : row.optString("id", "").trim();
        if (id.isEmpty()) id = "bot-msg-" + index;
        return id;
    }

    /**
     * Chronological, de-duplicated rows for the virtual session. Duplicate ids keep the first
     * occurrence (the store already dedupes on ingest; this protects the native render path from
     * overlapping provider snapshots / optimistic echoes).
     */
    static JSONArray rows(JSONArray raw) {
        JSONArray out = new JSONArray();
        if (raw == null) return out;
        HashSet<String> seen = new HashSet<String>();
        for (int i = 0; i < raw.length(); i++) {
            JSONObject m = raw.optJSONObject(i);
            if (m == null) continue;
            String id = messageId(m, i);
            if (!seen.add(id)) continue;
            JSONObject r = new JSONObject();
            try {
                r.put("id", id);
                r.put("role", roleOf(m));
                r.put("self", m.optBoolean("self", false));
                r.put("text", displayText(m));
                r.put("ts", m.optLong("ts", 0L));
                r.put("kind", m.optString("kind", "message"));
                r.put("chat_id", m.optString("chat_id", ""));
                r.put("bot", m.optString("bot", ""));
            } catch (Throwable ignore) { }
            out.put(r);
        }
        return out;
    }

    static JSONArray rowsFromView(JSONObject view) {
        return view == null ? new JSONArray() : rows(view.optJSONArray("messages"));
    }

    /** Signature of what the virtual session would render: chat + count + last id/ts. */
    static String signature(JSONObject view) {
        if (view == null) return "";
        JSONArray rows = rowsFromView(view);
        JSONObject last = rows.length() > 0 ? rows.optJSONObject(rows.length() - 1) : null;
        return view.optString("activeChat", "") + "|" + rows.length() + "|"
                + (last == null ? "" : last.optString("id", "")) + "|"
                + (last == null ? 0L : last.optLong("ts", 0L));
    }

    /** Only sends originating from the virtual Bot layout (and non-empty text) go to bridge /bot/send. */
    static boolean shouldRouteSend(boolean virtualLayout, String text) {
        return virtualLayout && text != null && text.trim().length() > 0;
    }

    /** Target chat for an outbound send: preferred when it exists in the view's chat list, else active. */
    static String sendChatId(JSONObject view, String preferred) {
        if (view == null) return "";
        String pref = preferred == null ? "" : preferred.trim();
        JSONArray chats = view.optJSONArray("chats");
        if (!pref.isEmpty()) {
            for (int i = 0; chats != null && i < chats.length(); i++) {
                JSONObject c = chats.optJSONObject(i);
                if (c != null && pref.equals(c.optString("id", ""))) return pref;
            }
        }
        return view.optString("activeChat", "");
    }

    /** Bot name owning the target chat (from view.chats, falling back to activeBot). */
    static String sendBotFor(JSONObject view, String chatId) {
        if (view == null) return "";
        JSONArray chats = view.optJSONArray("chats");
        for (int i = 0; chats != null && i < chats.length(); i++) {
            JSONObject c = chats.optJSONObject(i);
            if (c != null && chatId != null && chatId.equals(c.optString("id", ""))) {
                return c.optString("bot", "");
            }
        }
        if (chatId != null && chatId.equals(view.optString("activeChat", ""))) {
            return view.optString("activeBot", "");
        }
        return "";
    }
}
