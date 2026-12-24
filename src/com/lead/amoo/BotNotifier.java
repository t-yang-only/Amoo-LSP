package com.lead.amoo;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * System notifications for incoming third-party bot messages (Stage 2).
 *  - Channel "amoo_bot" (IMPORTANCE_HIGH)
 *  - Per-chat notification with group "amoo_bot" + InboxStyle (last messages of the chat)
 *  - VISIBILITY_PRIVATE; preview text is controlled by Store.K_BOT_NOTIFY_PREVIEW
 *  - Dedupe by msg_id via BotStore.claimNotify (bounded LRU persisted in bot_store.json)
 *  - Tap opens the native virtual Bot session: the module process starts Amoo's fixed exported
 *    TestSpaceDeepLinkActivity trampoline with a one-shot token (BotLauncher/BotLaunch); the Amoo
 *    hook consumes the token via ConfigProvider and calls BotNativeSession.open(). Remote message
 *    text never enters the Intent.
 *  - Android 13+ requires runtime POST_NOTIFICATIONS
 */
final class BotNotifier {
    static final String CHANNEL_ID = "amoo_bot";
    static final String GROUP_KEY = "amoo_bot";
    static final int SUMMARY_ID = 0x92FF;
    static final int REQ_POST_NOTIFICATIONS = 0x9301;

    private static final int MAX_LINES = 5;
    private static final long FRESH_WINDOW_SEC = 300L;

    private BotNotifier() { }

    static boolean hasPermission(Context ctx) {
        if (ctx == null) return false;
        try {
            if (Build.VERSION.SDK_INT < 33) return true;
            return ctx.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignore) {
            return true;
        }
    }

    static void ensureChannel(Context ctx) {
        if (ctx == null) return;
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Bot 消息", NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("第三方 Bot 会话的新消息与任务提醒");
                ch.enableVibration(true);
                ch.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
                nm.createNotificationChannel(ch);
            }
        } catch (Throwable ignore) { }
    }

    /** Called by BotConnector after each poll: claims msg_ids, posts one grouped notification per chat. */
    static void onNewMessages(Context ctx, JSONObject cfg, JSONObject store, List<JSONObject> added) {
        if (ctx == null || store == null || added == null || added.isEmpty()) return;
        try {
            boolean notifyOn = Store.bool(cfg, Store.K_BOT_NOTIFY, true);
            if (!notifyOn) return;
            boolean preview = Store.bool(cfg, Store.K_BOT_NOTIFY_PREVIEW, false);
            String names = Store.str(cfg, Store.K_BOT_NAMES, "");
            long nowSec = System.currentTimeMillis() / 1000L;
            Map<String, JSONObject> latestByChat = new LinkedHashMap<String, JSONObject>();
            for (int i = 0; i < added.size(); i++) {
                JSONObject m = added.get(i);
                if (m == null) continue;
                if (m.optBoolean("self", false)) continue;
                String chatId = m.optString("chat_id", "").trim();
                if (chatId.isEmpty()) continue;
                if (!BotStore.botAllowed(m.optString("bot", ""), names)) continue;
                if (!BotStore.isFreshForNotify(m.optLong("ts", 0L), nowSec, FRESH_WINDOW_SEC)) continue;
                if (!BotStore.claimNotify(store, m.optString("id", ""))) continue;
                latestByChat.put(chatId, m);
            }
            if (latestByChat.isEmpty()) return;
            if (!hasPermission(ctx)) return;
            ensureChannel(ctx);
            for (Map.Entry<String, JSONObject> e : latestByChat.entrySet()) {
                postChat(ctx, store, e.getKey(), e.getValue(), preview);
            }
            postSummary(ctx, store, preview);
        } catch (Throwable ignore) { }
    }

    private static JSONObject chatOf(JSONObject store, String chatId) {
        try {
            JSONObject chats = store.optJSONObject("chats");
            return chats == null ? null : chats.optJSONObject(chatId);
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static String[] inboxLines(JSONObject store, String chatId, JSONObject latest, boolean preview) {
        List<String> lines = new ArrayList<String>();
        if (preview) {
            try {
                JSONObject chat = chatOf(store, chatId);
                String bot = chat == null ? "" : chat.optString("bot", "");
                org.json.JSONArray msgs = BotStore.messages(store, bot, chatId);
                int from = Math.max(0, msgs.length() - MAX_LINES);
                for (int i = from; i < msgs.length(); i++) {
                    JSONObject m = msgs.optJSONObject(i);
                    if (m == null) continue;
                    String who = m.optBoolean("self", false) ? "我"
                            : ("assistant".equals(m.optString("role", "")) ? m.optString("bot", "Bot") : "对方");
                    lines.add(who + "：" + BotStore.snippet(m.optString("kind", "message").equals("ask")
                            ? (m.optString("subject", "待回复") + " " + m.optString("text", ""))
                            : m.optString("text", ""), 80));
                }
            } catch (Throwable ignore) { }
            if (lines.isEmpty()) {
                lines.add(BotStore.notificationText(latest, true, 1));
            }
        } else {
            lines.add(BotStore.notificationText(latest, false, 1));
        }
        return lines.toArray(new String[lines.size()]);
    }

    private static PendingIntent contentIntent(Context ctx, Intent openIntent, int requestCode) {
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getActivity(ctx, requestCode, openIntent, flags);
    }

    private static void postChat(Context ctx, JSONObject store, String chatId, JSONObject latest, boolean preview) {
        try {
            JSONObject chat = chatOf(store, chatId);
            String bot = chat == null ? latest.optString("bot", "") : chat.optString("bot", latest.optString("bot", ""));
            int unread = chat == null ? 1 : Math.max(1, chat.optInt("unread", 0));
            String title = BotStore.notificationTitle(bot, BotStore.chatTitle(chat, bot, chatId), preview);
            String text = BotStore.notificationText(latest, preview, unread);
            String[] lines = inboxLines(store, chatId, latest, preview);
            // Issue one single-use token for this notification tap (stored in the poll's in-memory store).
            Intent openIntent = BotLauncher.intentWithTokenInStore(store, chatId,
                    System.currentTimeMillis(), BotLaunch.TTL_NOTIFY_MS);
            PendingIntent pi = contentIntent(ctx, openIntent, BotStore.notificationId(chatId));

            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(ctx, CHANNEL_ID)
                    : new Notification.Builder(ctx);
            b.setSmallIcon(android.R.drawable.ic_dialog_email)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setNumber(unread)
                    .setAutoCancel(true)
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setGroup(GROUP_KEY)
                    .setCategory(Notification.CATEGORY_MESSAGE)
                    .setWhen(latest.optLong("ts", 0L) > 0L ? latest.optLong("ts", 0L) * 1000L : System.currentTimeMillis())
                    .setShowWhen(true)
                    .setContentIntent(pi);
            Notification.InboxStyle style = new Notification.InboxStyle();
            for (int i = 0; i < lines.length; i++) style.addLine(lines[i]);
            if (lines.length > 1) style.setSummaryText(unread + " 条未读");
            b.setStyle(style);
            // Public (lock-screen redacted) version: always generic
            try {
                Notification.Builder pub = Build.VERSION.SDK_INT >= 26
                        ? new Notification.Builder(ctx, CHANNEL_ID) : new Notification.Builder(ctx);
                pub.setSmallIcon(android.R.drawable.ic_dialog_email)
                        .setContentTitle("Amoo Bot")
                        .setContentText("收到新消息")
                        .setVisibility(Notification.VISIBILITY_PUBLIC)
                        .setContentIntent(pi);
                b.setPublicVersion(pub.build());
            } catch (Throwable ignore) { }
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(BotStore.notificationId(chatId), b.build());
        } catch (Throwable ignore) { }
    }

    private static void postSummary(Context ctx, JSONObject store, boolean preview) {
        try {
            org.json.JSONArray chats = BotStore.chatsList(store);
            if (chats.length() == 0) return;
            Notification.BigTextStyle big = new Notification.BigTextStyle();
            StringBuilder sb = new StringBuilder();
            int shown = 0;
            for (int i = 0; i < chats.length() && shown < MAX_LINES; i++) {
                JSONObject c = chats.optJSONObject(i);
                if (c == null || c.optInt("unread", 0) <= 0) continue;
                if (sb.length() > 0) sb.append("\n");
                sb.append(preview ? BotStore.chatTitle(c, c.optString("bot", ""), c.optString("id", "")) : "会话")
                        .append("：")
                        .append(preview ? BotStore.snippet(c.optString("lastText", ""), 60)
                                : (c.optInt("unread", 0) + " 条未读"));
                shown++;
            }
            if (shown == 0) {
                NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.cancel(SUMMARY_ID);
                return;
            }
            big.bigText(sb.toString());
            int total = BotStore.totalUnread(store);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(ctx, CHANNEL_ID) : new Notification.Builder(ctx);
            String summaryChat = "";
            for (int i = 0; i < chats.length(); i++) {
                JSONObject c = chats.optJSONObject(i);
                if (c != null && c.optInt("unread", 0) > 0) {
                    summaryChat = c.optString("id", "");
                    break;
                }
            }
            Intent it = BotLauncher.intentWithTokenInStore(store, summaryChat,
                    System.currentTimeMillis(), BotLaunch.TTL_NOTIFY_MS);
            PendingIntent summaryPi = contentIntent(ctx, it, SUMMARY_ID);
            b.setSmallIcon(android.R.drawable.ic_dialog_email)
                    .setContentTitle(total > 1 ? ("Amoo Bot · " + total + " 条未读") : "Amoo Bot · 新消息")
                    .setContentText(preview ? sb.toString().split("\n")[0] : "收到新消息")
                    .setStyle(big)
                    .setSmallIcon(android.R.drawable.ic_dialog_email)
                    .setAutoCancel(true)
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setGroup(GROUP_KEY)
                    .setGroupSummary(true)
                    .setContentIntent(summaryPi);
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(SUMMARY_ID, b.build());
        } catch (Throwable ignore) { }
    }

    /** Cancels every bot notification (chat + group summary) — used when the user switches Bot off. */
    static void cancelAll(Context ctx, JSONObject store) {
        if (ctx == null) return;
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            nm.cancel(SUMMARY_ID);
            if (store != null) {
                JSONObject chats = store.optJSONObject("chats");
                if (chats != null) {
                    java.util.Iterator<String> it = chats.keys();
                    while (it.hasNext()) nm.cancel(BotStore.notificationId(it.next()));
                }
            }
        } catch (Throwable ignore) { }
    }

    /** Cancels a single chat notification (after the chat is read). */
    static void cancelChat(Context ctx, String chatId) {
        if (ctx == null) return;
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(BotStore.notificationId(chatId));
        } catch (Throwable ignore) { }
    }

    /** Settings "测试通知" button. Respects the preview switch; returns readable text for Toast. */
    static String showTestNotification(Context ctx, JSONObject cfg) {
        if (ctx == null) return "no context";
        if (!hasPermission(ctx)) return "未授予通知权限（Android 13+ 需在系统设置中允许通知）";
        ensureChannel(ctx);
        boolean preview = Store.bool(cfg, Store.K_BOT_NOTIFY_PREVIEW, false);
        try {
            JSONObject fake = new JSONObject();
            fake.put("msg_id", "test-" + System.currentTimeMillis());
            fake.put("chat_id", "test-chat");
            fake.put("bot", "test-bot");
            fake.put("text", "这是一条 Bot 通道测试通知（通道 amoo_bot，HIGH）");
            JSONObject store = new JSONObject();
            JSONObject chats = new JSONObject();
            JSONObject chat = new JSONObject();
            chat.put("id", "test-chat");
            chat.put("bot", "test-bot");
            chat.put("title", "测试会话");
            chat.put("unread", 1);
            chat.put("lastText", fake.optString("text"));
            chats.put("test-chat", chat);
            store.put("chats", chats);
            JSONObject msgs = new JSONObject();
            JSONObject m = new JSONObject();
            m.put("id", fake.optString("msg_id"));
            m.put("role", "assistant");
            m.put("text", fake.optString("text"));
            m.put("kind", "message");
            m.put("bot", "test-bot");
            org.json.JSONArray arr = new org.json.JSONArray();
            arr.put(m);
            msgs.put("bot:test-bot:test-chat", arr);
            store.put("messages", msgs);
            Intent testIntent = BotLauncher.issuePersistedIntent(ctx, "", BotLaunch.TTL_NOTIFY_MS);
            intoNotifierTest(ctx, store, fake, preview, testIntent);
            return preview ? "已发送测试通知（显示预览）" : "已发送测试通知（仅显示「收到新消息」）";
        } catch (Throwable t) {
            return "发送测试通知失败：" + t;
        }
    }

    private static void intoNotifierTest(Context ctx, JSONObject store, JSONObject fake, boolean preview, Intent openIntent) {
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        try {
            String lines[] = inboxLines(store, "test-chat", fake, preview);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(ctx, CHANNEL_ID) : new Notification.Builder(ctx);
            b.setSmallIcon(android.R.drawable.ic_dialog_email)
                    .setContentTitle(BotStore.notificationTitle("test-bot", "测试会话", preview))
                    .setContentText(BotStore.notificationText(fake, preview, 1))
                    .setAutoCancel(true)
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setGroup(GROUP_KEY);
            if (openIntent != null) {
                b.setContentIntent(contentIntent(ctx, openIntent, BotStore.notificationId("test-chat")));
            }
            Notification.InboxStyle st = new Notification.InboxStyle();
            for (int i = 0; i < lines.length; i++) st.addLine(lines[i]);
            b.setStyle(st);
            if (nm != null) nm.notify(BotStore.notificationId("test-chat"), b.build());
        } catch (Throwable ignore) { }
    }
}
