package com.lead.amoo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.UUID;

/**
 * Pure one-shot launch-token model for opening the native virtual Bot session from the module
 * process (notification tap / Settings button).
 *
 * The module process cannot start Amoo's non-exported ChatActivity. Instead it starts a fixed
 * exported Amoo trampoline Activity with a fixed action and a random single-use token; the Amoo
 * process hook consumes the token through ConfigProvider and calls BotNativeSession.open().
 *
 * Security boundary:
 *   - Remote bot message text never enters the Intent: only the random token travels in the Intent.
 *   - The token record (sanitized chat_id + expiry) lives in the module-owned bot_store.json.
 *   - Tokens are one-shot (removed on first consume), TTL-bound and bounded in count, so replays,
 *     stale clicks and forged tokens are rejected.
 */
final class BotLaunch {
    static final String ACTION = "com.lead.amoo.action.OPEN_BOT_NATIVE";
    static final String EXTRA_TOKEN = "com.lead.amoo.extra.BOT_LAUNCH_TOKEN";
    static final String AMOO_PKG = "com.stepos.ailauncher";
    static final String TRAMPOLINE_CLS = "com.stepos.ailauncher.chat.activity.TestSpaceDeepLinkActivity";
    static final String PROVIDER_METHOD = "bot_consume_launch";
    static final String KEY_TOKENS = "launch_tokens";
    static final int MAX_TOKENS = 32;
    static final int MAX_CHAT_ID_CHARS = 128;
    static final long TTL_SETTINGS_MS = 60L * 1000L;
    static final long TTL_NOTIFY_MS = 7L * 24L * 60L * 60L * 1000L;

    private BotLaunch() { }

    static String newToken() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    static boolean isValidToken(String token) {
        if (token == null || token.length() != 32) return false;
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!ok) return false;
        }
        return true;
    }

    /** Chat id is only a lookup key in the module store; strip control chars and bound the length. */
    static String sanitizeChatId(String chatId) {
        if (chatId == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < chatId.length() && sb.length() < MAX_CHAT_ID_CHARS; i++) {
            char c = chatId.charAt(i);
            if (c >= 0x20 && c != 0x7f) sb.append(c);
        }
        return sb.toString().trim();
    }

    /** Registers a one-shot token; prunes expired entries and keeps the newest MAX_TOKENS. */
    static void issue(JSONObject store, String token, String chatId, long nowMs, long ttlMs) {
        if (store == null || !isValidToken(token)) return;
        try {
            JSONArray arr = store.optJSONArray(KEY_TOKENS);
            if (arr == null) { arr = new JSONArray(); store.put(KEY_TOKENS, arr); }
            JSONObject o = new JSONObject();
            o.put("token", token);
            o.put("chat_id", sanitizeChatId(chatId));
            o.put("exp", nowMs + Math.max(1000L, ttlMs));
            arr.put(o);
            prune(store, nowMs);
            arr = store.optJSONArray(KEY_TOKENS);
            if (arr == null) return;
            while (arr.length() > MAX_TOKENS) arr.remove(0);
        } catch (Throwable ignore) { }
    }

    /** Removes expired entries; returns how many were removed. */
    static int prune(JSONObject store, long nowMs) {
        int removed = 0;
        if (store == null) return 0;
        try {
            JSONArray arr = store.optJSONArray(KEY_TOKENS);
            if (arr == null) return 0;
            for (int i = arr.length() - 1; i >= 0; i--) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null || o.optLong("exp", 0L) <= nowMs) {
                    arr.remove(i);
                    removed++;
                }
            }
            if (arr.length() == 0) store.remove(KEY_TOKENS);
        } catch (Throwable ignore) { }
        return removed;
    }

    /**
     * Validates and consumes a token: the matching entry is removed whether valid or expired, so
     * the same token can never succeed twice.
     */
    static JSONObject consume(JSONObject store, String token, long nowMs) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", false);
            if (store == null || !isValidToken(token)) {
                out.put("reason", "bad_token");
                return out;
            }
            JSONArray arr = store.optJSONArray(KEY_TOKENS);
            if (arr == null) {
                out.put("reason", "no_tokens");
                return out;
            }
            String chatId = null;
            boolean found = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                if (token.equals(o.optString("token", ""))) {
                    found = true;
                    if (o.optLong("exp", 0L) > nowMs) chatId = o.optString("chat_id", "");
                    arr.remove(i);
                    break;
                }
            }
            prune(store, nowMs);
            if (!found) {
                out.put("reason", "unknown");
                return out;
            }
            if (chatId == null) {
                out.put("reason", "expired");
                return out;
            }
            out.put("ok", true);
            out.put("chat_id", chatId);
            return out;
        } catch (Throwable ignore) {
            return out;
        }
    }
}
