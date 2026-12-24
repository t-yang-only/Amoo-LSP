package com.lead.amoo;

import android.content.Context;
import android.content.Intent;

import org.json.JSONObject;

/**
 * Module-process helper that builds the fixed trampoline Intent used to open the native virtual
 * Bot session inside Amoo.
 *
 * The Intent component, action and extras are fixed by code (never derived from remote message
 * content); the only extra is a random one-shot token from BotLaunch. Amoo's TestSpaceDeepLinkActivity
 * hook consumes the token via ConfigProvider and calls BotNativeSession.open(); without the hook the
 * trampoline Activity receives no data URI and simply finishes with no side effect.
 */
final class BotLauncher {
    private BotLauncher() { }

    static Intent buildOpenIntent(String token) {
        Intent it = new Intent();
        it.setClassName(BotLaunch.AMOO_PKG, BotLaunch.TRAMPOLINE_CLS);
        it.setAction(BotLaunch.ACTION);
        it.putExtra(BotLaunch.EXTRA_TOKEN, token == null ? "" : token);
        it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return it;
    }

    /**
     * Used by BotNotifier inside the poll's STORE_LOCK: registers the one-shot token in the
     * in-memory store (caller saves it) and returns the fixed trampoline Intent.
     */
    static Intent intentWithTokenInStore(JSONObject store, String chatId, long nowMs, long ttlMs) {
        String token = BotLaunch.newToken();
        BotLaunch.issue(store, token, chatId, nowMs, ttlMs);
        return buildOpenIntent(token);
    }

    /** Issues and persists a one-shot token in the module store, returning the trampoline Intent. */
    static Intent issuePersistedIntent(Context ctx, String chatId, long ttlMs) {
        if (ctx == null) return null;
        String token = BotConnector.issueLaunchToken(ctx, chatId, ttlMs);
        if (token == null || token.isEmpty()) return null;
        return buildOpenIntent(token);
    }

    /** Settings button entry: issue a one-shot token and start the Amoo trampoline Activity. */
    static boolean openNative(Context ctx, String chatId) {
        if (ctx == null) return false;
        Intent it = issuePersistedIntent(ctx, chatId, BotLaunch.TTL_SETTINGS_MS);
        if (it == null) return false;
        try {
            ctx.startActivity(it);
            return true;
        } catch (Throwable ignore) {
            return false;
        }
    }
}
