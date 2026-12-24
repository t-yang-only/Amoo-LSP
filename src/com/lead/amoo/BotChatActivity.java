package com.lead.amoo;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Bot 会话面板（事项 15 · 阶段 2）：
 *  - 会话列表（未读计数、最近消息、bot 标签）+ 桥接状态卡片
 *  - 消息流（对方 / 我 / Orca 状态与任务卡片）+ 底部输入框回复
 *  - 数据来自本模块 BotStore（bot_store.json），由 BotConnector 长轮询刷新；前台实时更新
 * 风格与 SettingsActivity / AuditActivity 一致（Obsidian Glass）。
 */
public class BotChatActivity extends Activity {
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;

    public static final String EXTRA_CHAT_ID = "chat_id";
    public static final String EXTRA_BOT = "bot";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat hmFmt = new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault());

    private LinearLayout topBarSlot;
    private LinearLayout content;
    private ScrollView scroll;
    private LinearLayout inputBar;
    private EditText input;
    private TextView sendBtn;
    private TextView replyHint;

    private String activeChatId = "";
    private String activeBot = "";
    private String pendingReplyTo = "";
    private String pendingReplyLabel = "";
    private boolean sending = false;
    private boolean scrollToBottomPending = false;

    private final BotConnector.Listener storeListener = new BotConnector.Listener() {
        @Override public void onBotStoreChanged() {
            ui.post(new Runnable() { @Override public void run() { render(); } });
        }
    };

    private int dp(float v) { return UiStyle.dp(this, v); }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (!allowedLauncher()) {
            Toast.makeText(this, "仅允许从 Amoo / Amoo LSP 打开", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        setupEdgeToEdge();
        Intent it = getIntent();
        if (it != null) {
            activeChatId = safe(it.getStringExtra(EXTRA_CHAT_ID));
            activeBot = safe(it.getStringExtra(EXTRA_BOT));
        }
        if (!activeChatId.isEmpty()) scrollToBottomPending = true;
        BotConnector.startIfEnabled(getApplicationContext());

        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(UiStyle.BG_CANVAS);
        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setPadding(dp(16), dp(36), dp(16), dp(10));

        topBarSlot = new LinearLayout(this);
        topBarSlot.setOrientation(LinearLayout.VERTICAL);
        outer.addView(topBarSlot, new LinearLayout.LayoutParams(MATCH, WRAP));

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setBackgroundColor(Color.TRANSPARENT);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(0, dp(6), 0, dp(16));
        scroll.addView(content, new ViewGroup.LayoutParams(MATCH, WRAP));
        outer.addView(scroll, new LinearLayout.LayoutParams(MATCH, 0, 1f));

        inputBar = new LinearLayout(this);
        inputBar.setOrientation(LinearLayout.VERTICAL);
        inputBar.setVisibility(View.GONE);
        outer.addView(inputBar, new LinearLayout.LayoutParams(MATCH, WRAP));

        frame.addView(outer, new FrameLayout.LayoutParams(MATCH, MATCH));
        frame.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                int top = dp(28);
                int bottom = dp(16);
                try {
                    android.graphics.Insets sb = insets.getInsets(
                            WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    android.graphics.Insets ime = insets.getInsets(WindowInsets.Type.ime());
                    top = sb.top;
                    bottom = Math.max(sb.bottom, ime.bottom);
                } catch (Throwable ignore) { }
                outer.setPadding(dp(16), top + dp(10), dp(16), bottom + dp(8));
                return insets;
            }
        });
        setContentView(frame);
        render();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent == null) return;
        String cid = safe(intent.getStringExtra(EXTRA_CHAT_ID));
        if (!cid.isEmpty()) {
            activeChatId = cid;
            activeBot = safe(intent.getStringExtra(EXTRA_BOT));
            pendingReplyTo = "";
            scrollToBottomPending = true;
            markActiveRead();
            ui.post(new Runnable() { @Override public void run() {
                try { render(); } catch (Throwable ignore) { }
            } });
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        BotConnector.addListener(storeListener);
        if (!activeChatId.isEmpty()) markActiveRead();
        BotConnector.kick();
        render();
    }

    @Override
    protected void onPause() {
        BotConnector.removeListener(storeListener);
        super.onPause();
    }

    /** Only module itself, adb shell/root, or Amoo (com.stepos.ailauncher) may open this panel. */
    private boolean allowedLauncher() {
        try {
            int uid = getLaunchedFromUid();
            if (uid == android.os.Process.myUid() || uid == 0 || uid == 1000 || uid == 2000) return true;
            if (uid > 0) {
                // Known caller uid: only Amoo family packages may open the bot panel.
                String[] pkgs = getPackageManager().getPackagesForUid(uid);
                if (pkgs != null) {
                    for (String p : pkgs) {
                        if ("com.stepos.ailauncher".equals(p) || "com.stepos.ability".equals(p)) return true;
                    }
                }
                android.util.Log.w("AmooBotChat", "blocked launch from uid=" + uid);
                return false;
            }
            // Some ROMs report -1 for cross-app starts; fall back to the trusted referrer authority
            // (adb shell for testing, Amoo launcher/ability, or our own SettingsActivity).
            String ref = "";
            try {
                android.net.Uri r = getReferrer();
                if (r != null && r.getAuthority() != null) ref = r.getAuthority();
            } catch (Throwable ignore) { }
            if ("com.android.shell".equals(ref) || "com.stepos.ailauncher".equals(ref)
                    || "com.stepos.ability".equals(ref) || "com.lead.amoo".equals(ref)) return true;
            android.util.Log.w("AmooBotChat", "blocked launch from uid=" + uid + " referrer=" + ref);
        } catch (Throwable t) {
            android.util.Log.w("AmooBotChat", "allowedLauncher err: " + t);
        }
        return false;
    }

    private static String safe(String s) { return s == null ? "" : s.trim(); }

    private void setupEdgeToEdge() {
        Window w = getWindow();
        if (w == null) return;
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                w.setDecorFitsSystemWindows(false);
                WindowInsetsController ctrl = w.getInsetsController();
                if (ctrl != null) {
                    ctrl.setSystemBarsAppearance(0,
                            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                }
            }
        } catch (Throwable ignore) { }
        try { w.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE); } catch (Throwable ignore) { }
    }

    private void markActiveRead() {
        if (activeChatId.isEmpty()) return;
        try {
            Context ctx = getApplicationContext();
            synchronized (BotConnector.STORE_LOCK) {
                JSONObject store = BotStore.load(BotConnector.storeFile(ctx));
                BotStore.markRead(store, activeChatId);
                BotStore.save(BotConnector.storeFile(ctx), store);
            }
            BotNotifier.cancelChat(ctx, activeChatId);
        } catch (Throwable ignore) { }
    }

    // ---------------------------------------------------------------- render dispatch

    private void render() {
        try {
            JSONObject cfg = CfgClient.get(this);
            JSONObject store = BotConnector.loadStore(getApplicationContext());
            topBarSlot.removeAllViews();
            buildTopBar(cfg, store, activeChatId.isEmpty());
            content.removeAllViews();
            if (activeChatId.isEmpty()) {
                inputBar.setVisibility(View.GONE);
                renderList(cfg, store);
            } else {
                inputBar.setVisibility(View.VISIBLE);
                renderChat(cfg, store);
                renderInputBar();
                if (scrollToBottomPending) {
                    scrollToBottomPending = false;
                    scroll.post(new Runnable() {
                        @Override public void run() {
                            try { scroll.fullScroll(View.FOCUS_DOWN); } catch (Throwable ignore) { }
                        }
                    });
                }
            }
        } catch (Throwable t) {
            content.removeAllViews();
            TextView err = new TextView(this);
            err.setText("渲染失败：" + t);
            err.setTextColor(UiStyle.DANGER);
            err.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            content.addView(err);
        }
    }

    private void buildTopBar(JSONObject cfg, JSONObject store, boolean listMode) {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);

        ImageView back = new ImageView(this);
        back.setScaleType(ImageView.ScaleType.CENTER);
        back.setImageDrawable(UiStyle.icon(this, UiStyle.ICON_CHEVRON_LEFT, UiStyle.TEXT_PRIMARY, 18));
        back.setBackground(UiStyle.rippleRounded(this, UiStyle.BG_CARD, 12, UiStyle.STROKE_CARD, 1f));
        back.setClickable(true);
        back.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!activeChatId.isEmpty()) {
                    activeChatId = "";
                    activeBot = "";
                    pendingReplyTo = "";
                    pendingReplyLabel = "";
                    render();
                } else {
                    finish();
                }
            }
        });
        bar.addView(back, new LinearLayout.LayoutParams(dp(36), dp(36)));

        LinearLayout titleWrap = new LinearLayout(this);
        titleWrap.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams twlp = new LinearLayout.LayoutParams(0, WRAP, 1f);
        twlp.leftMargin = dp(12);
        TextView title = new TextView(this);
        String tName = "Bot 会话";
        String subline;
        if (listMode) {
            int unread = BotStore.totalUnread(store);
            int chats = 0;
            try { chats = store.optJSONObject("chats") == null ? 0 : store.optJSONObject("chats").length(); } catch (Throwable ignore) { }
            subline = "会话 " + chats + " · 未读 " + unread + " · " + bridgeStatusText(cfg, store);
        } else {
            JSONObject chat = chatOf(store, activeChatId);
            String bot = chat == null ? activeBot : chat.optString("bot", activeBot);
            tName = BotStore.chatTitle(chat, bot, activeChatId);
            subline = (bot.isEmpty() ? "" : bot + " · ") + bridgeStatusText(cfg, store);
        }
        title.setText(tName);
        title.setTextColor(UiStyle.TEXT_PRIMARY);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        titleWrap.addView(title);
        TextView sub = new TextView(this);
        sub.setText(subline);
        sub.setTextColor(UiStyle.TEXT_MUTED);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        titleWrap.addView(sub);
        bar.addView(titleWrap, twlp);

        bar.addView(topPill("刷新", UiStyle.ACCENT_TEXT, UiStyle.ACCENT_SOFT, UiStyle.ACCENT_STROKE, new View.OnClickListener() {
            @Override public void onClick(View v) {
                BotConnector.kick();
                render();
            }
        }));

        if (listMode) {
            TextView settingsBtn = topPill("设置", UiStyle.TEXT_PRIMARY, UiStyle.BG_CARD_ALT, UiStyle.STROKE_CARD, new View.OnClickListener() {
                @Override public void onClick(View v) {
                    try { startActivity(new Intent(BotChatActivity.this, SettingsActivity.class)); } catch (Throwable ignore) { }
                }
            });
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(WRAP, WRAP);
            slp.leftMargin = dp(6);
            bar.addView(settingsBtn, slp);
        }

        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(MATCH, WRAP);
        blp.bottomMargin = dp(6);
        topBarSlot.addView(bar, blp);
    }

    private String bridgeStatusText(JSONObject cfg, JSONObject store) {
        boolean enabled = Store.bool(cfg, Store.K_BOT_ENABLED, false);
        String base = Store.str(cfg, Store.K_BOT_BASE_URL, "").trim();
        if (!enabled) return "未启用";
        if (base.isEmpty()) return "未配置地址";
        long lastPoll = store == null ? 0L : store.optLong("lastPollTs", 0L);
        String err = store == null ? "" : store.optString("lastError", "");
        if (lastPoll <= 0L) return err.isEmpty() ? "等待首次拉取" : ("异常：" + err);
        long ageSec = Math.max(0L, (System.currentTimeMillis() - lastPoll) / 1000L);
        if (!err.isEmpty()) return "重连中（" + ageSec + "s 前 · " + err + "）";
        return "已连接（" + ageSec + "s 前拉取）";
    }

    private TextView topPill(String text, int tc, int bg, int st, View.OnClickListener l) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(tc);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setTypeface(UiStyle.medium());
        tv.setPadding(dp(11), dp(7), dp(11), dp(7));
        tv.setBackground(UiStyle.rippleRounded(this, bg, 12, st, 0.9f));
        tv.setClickable(true);
        tv.setOnClickListener(l);
        return tv;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(UiStyle.rounded(this, UiStyle.BG_CARD, 22, UiStyle.STROKE_CARD, 1f));
        c.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lp.bottomMargin = dp(12);
        c.setLayoutParams(lp);
        return c;
    }

    private JSONObject chatOf(JSONObject store, String chatId) {
        try {
            JSONObject chats = store.optJSONObject("chats");
            return chats == null ? null : chats.optJSONObject(chatId);
        } catch (Throwable ignore) {
            return null;
        }
    }

    // ---------------------------------------------------------------- list mode

    private void renderList(JSONObject cfg, JSONObject store) {
        // Bridge status card
        LinearLayout st = card();
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView label = new TextView(this);
        label.setText("Orca 桥接状态");
        label.setTextColor(UiStyle.TEXT_PRIMARY);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        label.setTypeface(UiStyle.medium());
        row.addView(label, new LinearLayout.LayoutParams(0, WRAP, 1f));
        boolean enabled = Store.bool(cfg, Store.K_BOT_ENABLED, false);
        String base = Store.str(cfg, Store.K_BOT_BASE_URL, "").trim();
        boolean ok = enabled && !base.isEmpty() && store.optString("lastError", "").isEmpty() && store.optLong("lastPollTs", 0L) > 0L;
        TextView badge = UiStyle.pillBadge(this, !enabled ? "未启用" : (base.isEmpty() ? "未配置" : (ok ? "已连接" : "重连中")),
                ok ? UiStyle.SUCCESS : (enabled ? UiStyle.TEXT_SECONDARY : UiStyle.TEXT_MUTED),
                ok ? UiStyle.SUCCESS_SOFT : UiStyle.BG_CARD_ALT,
                ok ? UiStyle.SUCCESS_STROKE : UiStyle.STROKE_CARD);
        row.addView(badge);
        st.addView(row);
        addKv(st, "桥接地址", base.isEmpty() ? "—" : base);
        long lastPoll = store.optLong("lastPollTs", 0L);
        addKv(st, "最近拉取", lastPoll <= 0L ? "—" : hmFmt.format(new Date(lastPoll)));
        addKv(st, "游标 / 未读", "#" + BotStore.cursorOf(store) + " · " + BotStore.totalUnread(store) + " 条未读");
        String err = store.optString("lastError", "");
        if (!err.isEmpty()) addKv(st, "最近错误", err);
        if (!enabled || base.isEmpty()) {
            TextView hint = new TextView(this);
            hint.setText("请先在「Amoo LSP 设置 → 第三方 Bot 接入」中启用并填写桥接地址与令牌。");
            hint.setTextColor(UiStyle.TEXT_MUTED);
            hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(MATCH, WRAP);
            hlp.topMargin = dp(8);
            st.addView(hint, hlp);
            st.setClickable(true);
            st.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    try { startActivity(new Intent(BotChatActivity.this, SettingsActivity.class)); } catch (Throwable ignore) { }
                }
            });
        }
        content.addView(st);

        // Chat list
        JSONArray chats = BotStore.chatsList(store);
        if (chats.length() == 0) {
            LinearLayout empty = card();
            TextView t = new TextView(this);
            t.setText("暂无 Bot 会话");
            t.setTextColor(UiStyle.TEXT_PRIMARY);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
            t.setTypeface(UiStyle.medium());
            empty.addView(t);
            TextView s = new TextView(this);
            s.setText(enabled ? "等待 Orca 侧发来消息；新消息会出现在这里并触发通知。" : "启用第三方 Bot 接入后，这里会列出 bot 会话。");
            s.setTextColor(UiStyle.TEXT_MUTED);
            s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(MATCH, WRAP);
            slp.topMargin = dp(4);
            empty.addView(s, slp);
            content.addView(empty);
            return;
        }
        for (int i = 0; i < chats.length(); i++) {
            final JSONObject c = chats.optJSONObject(i);
            if (c == null) continue;
            final String cid = c.optString("id", "");
            final String bot = c.optString("bot", "");
            LinearLayout item = card();
            item.setClickable(true);
            item.setBackground(UiStyle.rippleRounded(this, UiStyle.BG_CARD, 22, UiStyle.STROKE_CARD, 1f));

            LinearLayout top = new LinearLayout(this);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);
            TextView name = new TextView(this);
            name.setText(BotStore.chatTitle(c, bot, cid));
            name.setTextColor(UiStyle.TEXT_PRIMARY);
            name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
            name.setTypeface(UiStyle.medium());
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.END);
            top.addView(name, new LinearLayout.LayoutParams(0, WRAP, 1f));
            int unread = c.optInt("unread", 0);
            if (unread > 0) {
                TextView ub = UiStyle.pillBadge(this, unread > 99 ? "99+" : String.valueOf(unread),
                        UiStyle.ACCENT_DARK, UiStyle.ACCENT, UiStyle.ACCENT);
                top.addView(ub);
            }
            item.addView(top);

            LinearLayout meta = new LinearLayout(this);
            meta.setOrientation(LinearLayout.HORIZONTAL);
            meta.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(MATCH, WRAP);
            mlp.topMargin = dp(4);
            TextView botTag = new TextView(this);
            botTag.setText(bot.isEmpty() ? "bot" : bot);
            botTag.setTextColor(UiStyle.ACCENT_TEXT);
            botTag.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            botTag.setTypeface(UiStyle.medium());
            meta.addView(botTag);
            long ts = c.optLong("lastTs", 0L);
            if (ts > 0L) {
                TextView tm = new TextView(this);
                tm.setText("  ·  " + hmFmt.format(new Date(ts * 1000L)));
                tm.setTextColor(UiStyle.TEXT_MUTED);
                tm.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
                meta.addView(tm);
            }
            item.addView(meta, mlp);

            TextView last = new TextView(this);
            String lt = c.optString("lastText", "");
            last.setText(lt.isEmpty() ? "（暂无消息）" : lt);
            last.setTextColor(unread > 0 ? UiStyle.TEXT_PRIMARY : UiStyle.TEXT_SECONDARY);
            last.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            last.setMaxLines(2);
            last.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(MATCH, WRAP);
            llp.topMargin = dp(6);
            item.addView(last, llp);

            item.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    activeChatId = cid;
                    activeBot = bot;
                    pendingReplyTo = "";
                    pendingReplyLabel = "";
                    scrollToBottomPending = true;
                    markActiveRead();
                    render();
                }
            });
            content.addView(item);
        }
    }

    private void addKv(LinearLayout parent, String k, String v) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(5), 0, 0);
        TextView kt = new TextView(this);
        kt.setText(k);
        kt.setTextColor(UiStyle.TEXT_MUTED);
        kt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        row.addView(kt, new LinearLayout.LayoutParams(dp(88), WRAP));
        TextView vt = new TextView(this);
        vt.setText(v);
        vt.setTextColor(UiStyle.TEXT_SECONDARY);
        vt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        vt.setSingleLine(true);
        vt.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(vt, new LinearLayout.LayoutParams(0, WRAP, 1f));
        parent.addView(row);
    }

    // ---------------------------------------------------------------- chat mode

    private void renderChat(JSONObject cfg, JSONObject store) {
        JSONObject chat = chatOf(store, activeChatId);
        String bot = chat == null ? activeBot : chat.optString("bot", activeBot);
        JSONArray msgs = BotStore.messages(store, bot, activeChatId);
        boolean enabled = Store.bool(cfg, Store.K_BOT_ENABLED, false);
        String base = Store.str(cfg, Store.K_BOT_BASE_URL, "").trim();
        if (!enabled || base.isEmpty()) {
            LinearLayout warn = card();
            TextView t = new TextView(this);
            t.setText("Bot 接入未启用或未配置桥接地址：仅显示本地已缓存消息，无法发送回复。");
            t.setTextColor(UiStyle.DANGER);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            warn.addView(t);
            content.addView(warn);
        }
        if (msgs.length() == 0) {
            LinearLayout empty = card();
            TextView t = new TextView(this);
            t.setText("该会话暂无消息");
            t.setTextColor(UiStyle.TEXT_MUTED);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            empty.addView(t);
            content.addView(empty);
            return;
        }
        for (int i = 0; i < msgs.length(); i++) {
            JSONObject m = msgs.optJSONObject(i);
            if (m == null) continue;
            if (isTaskCard(m)) content.addView(buildTaskCard(m, bot));
            else content.addView(buildBubble(m, bot));
        }
    }

    private boolean isTaskCard(JSONObject m) {
        String kind = m.optString("kind", "message");
        String mt = m.optString("msg_type", "");
        String subj = m.optString("subject", "").trim();
        if ("ask".equals(kind)) return true;
        if ("question".equals(mt) || "handoff".equals(mt) || "status".equals(mt)) return !subj.isEmpty() || !mt.isEmpty();
        return false;
    }

    private String typeLabel(JSONObject m) {
        String kind = m.optString("kind", "message");
        String mt = m.optString("msg_type", "");
        if ("ask".equals(kind)) return "待回复";
        if ("question".equals(mt)) return "提问";
        if ("handoff".equals(mt)) return "交接";
        if ("status".equals(mt)) return "状态";
        return "消息";
    }

    private int typeColor(JSONObject m) {
        String kind = m.optString("kind", "message");
        String mt = m.optString("msg_type", "");
        if ("ask".equals(kind)) return 0xFFFFB74D;
        if ("handoff".equals(mt)) return UiStyle.ACCENT_TEXT;
        if ("status".equals(mt)) return 0xFF64B5F6;
        return UiStyle.TEXT_SECONDARY;
    }

    private View buildTaskCard(final JSONObject m, final String bot) {
        boolean self = m.optBoolean("self", false);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiStyle.rounded(this, UiStyle.BG_CARD, 18, UiStyle.STROKE_CARD, 1f));
        card.setPadding(dp(14), dp(11), dp(14), dp(11));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lp.bottomMargin = dp(10);
        lp.leftMargin = self ? dp(28) : 0;
        lp.rightMargin = self ? 0 : dp(28);
        card.setLayoutParams(lp);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        View bar = new View(this);
        bar.setBackground(UiStyle.rounded(this, typeColor(m), 2, 0, 0));
        head.addView(bar, new LinearLayout.LayoutParams(dp(3), dp(13)));

        TextView subj = new TextView(this);
        String subject = m.optString("subject", "").trim();
        String text = m.optString("text", "").trim();
        String body = text;
        if (!subject.isEmpty() && body.startsWith(subject)) body = body.substring(subject.length()).trim();
        subj.setText(subject.isEmpty() ? typeLabel(m) : subject);
        subj.setTextColor(UiStyle.TEXT_PRIMARY);
        subj.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        subj.setTypeface(UiStyle.medium());
        subj.setMaxLines(2);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, WRAP, 1f);
        slp.leftMargin = dp(8);
        head.addView(subj, slp);

        TextView pill = UiStyle.pillBadge(this, typeLabel(m), typeColor(m), UiStyle.BG_CARD_ALT, UiStyle.STROKE_CARD);
        head.addView(pill);
        card.addView(head);

        if (!body.isEmpty()) {
            TextView bt = new TextView(this);
            bt.setText(body);
            bt.setTextColor(UiStyle.TEXT_SECONDARY);
            bt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            bt.setLineSpacing(dp(3), 1f);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(MATCH, WRAP);
            blp.topMargin = dp(7);
            card.addView(bt, blp);
        }

        String who = self ? "我" : ("assistant".equals(m.optString("role", "")) ? bot : "Orca");
        long ts = m.optLong("ts", 0L);
        TextView meta = new TextView(this);
        meta.setText((who.isEmpty() ? "bot" : who) + (ts > 0L ? (" · " + hmFmt.format(new Date(ts * 1000L))) : ""));
        meta.setTextColor(UiStyle.TEXT_MUTED);
        meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        mlp.topMargin = dp(6);
        card.addView(meta, mlp);

        final String id = m.optString("id", "");
        if ("ask".equals(m.optString("kind", "")) && !self && !id.isEmpty()) {
            TextView reply = new TextView(this);
            reply.setText("回复此任务");
            reply.setTextColor(UiStyle.ACCENT_TEXT);
            reply.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            reply.setTypeface(UiStyle.medium());
            reply.setPadding(dp(11), dp(6), dp(11), dp(6));
            reply.setBackground(UiStyle.rippleRounded(this, UiStyle.ACCENT_SOFT, 12, UiStyle.ACCENT_STROKE, 0.9f, UiStyle.RIPPLE_ACCENT));
            reply.setClickable(true);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(WRAP, WRAP);
            rlp.topMargin = dp(8);
            reply.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    pendingReplyTo = id;
                    pendingReplyLabel = subject.isEmpty() ? id : subject;
                    renderInputBar();
                    showKeyboard();
                }
            });
            card.addView(reply, rlp);
        }
        return card;
    }

    private View buildBubble(JSONObject m, String bot) {
        boolean self = m.optBoolean("self", false);
        boolean assistant = "assistant".equals(m.optString("role", ""));
        String text = m.optString("text", "");
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        rlp.bottomMargin = dp(8);
        row.setLayoutParams(rlp);

        final TextView bubble = new TextView(this);
        bubble.setText(text);
        bubble.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        bubble.setLineSpacing(dp(3), 1f);
        bubble.setTextColor(self ? UiStyle.TEXT_PRIMARY : UiStyle.TEXT_PRIMARY);
        bubble.setBackground(UiStyle.rounded(this,
                self ? UiStyle.ACCENT_SOFT : UiStyle.BG_CARD,
                self ? 18 : 18,
                self ? UiStyle.ACCENT_STROKE : UiStyle.STROKE_CARD, 1f));
        bubble.setPadding(dp(13), dp(9), dp(13), dp(9));
        bubble.setMaxWidth((int) (getResources().getDisplayMetrics().widthPixels * 0.80f));
        bubble.setClickable(true);
        bubble.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) {
                try {
                    android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("bot_msg", bubble.getText()));
                        Toast.makeText(BotChatActivity.this, "已复制消息", Toast.LENGTH_SHORT).show();
                    }
                } catch (Throwable ignore) { }
                return true;
            }
        });

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(self ? Gravity.END : Gravity.START);

        TextView who = new TextView(this);
        String label = self ? "我" : (assistant ? (bot.isEmpty() ? "Bot" : bot) : "Orca");
        long ts = m.optLong("ts", 0L);
        who.setText(label + (ts > 0L ? (" · " + hmFmt.format(new Date(ts * 1000L))) : ""));
        who.setTextColor(self ? UiStyle.ACCENT_TEXT : UiStyle.TEXT_MUTED);
        who.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        who.setGravity(self ? Gravity.END : Gravity.START);
        col.addView(who, new LinearLayout.LayoutParams(WRAP, WRAP));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(WRAP, WRAP);
        blp.topMargin = dp(2);
        col.addView(bubble, blp);

        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(WRAP, WRAP);
        row.addView(col, clp);
        if (self) row.setGravity(Gravity.END);
        return row;
    }

    // ---------------------------------------------------------------- input bar

    private void renderInputBar() {
        try {
            if (inputBar == null) return;
            if (inputBar.getChildCount() > 0 && input != null && input.getParent() == inputBar) {
                // update hint only; keep typed text
                updateReplyHint();
                return;
            }
            inputBar.removeAllViews();
            JSONObject cfg = CfgClient.get(this);
            String base = Store.str(cfg, Store.K_BOT_BASE_URL, "").trim();
            boolean enabled = Store.bool(cfg, Store.K_BOT_ENABLED, false) && !base.isEmpty();

            replyHint = new TextView(this);
            replyHint.setTextColor(UiStyle.ACCENT_TEXT);
            replyHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            replyHint.setPadding(dp(4), 0, dp(4), dp(6));
            inputBar.addView(replyHint, new LinearLayout.LayoutParams(MATCH, WRAP));
            updateReplyHint();

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(UiStyle.rounded(this, UiStyle.BG_CARD, 20, UiStyle.STROKE_CARD, 1f));
            row.setPadding(dp(6), dp(4), dp(6), dp(4));

            input = new EditText(this);
            input.setSingleLine(false);
            input.setMaxLines(4);
            input.setMinHeight(dp(42));
            input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            input.setTextColor(UiStyle.TEXT_PRIMARY);
            input.setHintTextColor(UiStyle.TEXT_HINT);
            input.setHint(enabled ? "回复消息…" : "未配置桥接，无法发送");
            input.setBackground(null);
            input.setPadding(dp(10), dp(8), dp(10), dp(8));
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            input.setEnabled(enabled);
            UiStyle.styleCursor(this, input);
            input.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
                @Override public void afterTextChanged(Editable s) { updateSendBtn(); }
            });
            row.addView(input, new LinearLayout.LayoutParams(0, WRAP, 1f));

            sendBtn = new TextView(this);
            sendBtn.setText("发送");
            sendBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            sendBtn.setTypeface(UiStyle.medium());
            sendBtn.setGravity(Gravity.CENTER);
            sendBtn.setPadding(dp(15), dp(9), dp(15), dp(9));
            sendBtn.setBackground(UiStyle.rippleRounded(this, UiStyle.ACCENT, 16, 0, 0, UiStyle.RIPPLE_LIGHT));
            sendBtn.setClickable(true);
            sendBtn.setTextColor(UiStyle.ACCENT_DARK);
            sendBtn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { doSend(); }
            });
            row.addView(sendBtn);
            inputBar.addView(row, new LinearLayout.LayoutParams(MATCH, WRAP));
            updateSendBtn();
        } catch (Throwable ignore) { }
    }

    private void updateReplyHint() {
        if (replyHint == null) return;
        if (TextUtils.isEmpty(pendingReplyTo)) {
            replyHint.setVisibility(View.GONE);
        } else {
            replyHint.setVisibility(View.VISIBLE);
            replyHint.setText("↳ 正在回复任务：" + BotStore.snippet(pendingReplyLabel, 36) + "（点此取消）");
            replyHint.setClickable(true);
            replyHint.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    pendingReplyTo = "";
                    pendingReplyLabel = "";
                    updateReplyHint();
                }
            });
        }
    }

    private void updateSendBtn() {
        if (sendBtn == null || input == null) return;
        boolean can = !sending && input.getText().toString().trim().length() > 0;
        sendBtn.setAlpha(can ? 1f : 0.45f);
        sendBtn.setEnabled(can);
    }

    private void showKeyboard() {
        try {
            if (input != null) {
                input.requestFocus();
                InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
            }
        } catch (Throwable ignore) { }
    }

    private void hideKeyboard() {
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null && input != null) imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
        } catch (Throwable ignore) { }
    }

    private void doSend() {
        if (sending || input == null) return;
        final String text = input.getText().toString().trim();
        if (text.isEmpty()) return;
        final String chatId = activeChatId;
        if (chatId.isEmpty()) return;
        final String replyTo = pendingReplyTo == null ? "" : pendingReplyTo;
        JSONObject store = BotConnector.loadStore(getApplicationContext());
        JSONObject chat = chatOf(store, chatId);
        final String bot = chat == null ? activeBot : chat.optString("bot", activeBot);
        sending = true;
        updateSendBtn();
        final Context app = getApplicationContext();
        new Thread(new Runnable() {
            @Override public void run() {
                String res;
                try {
                    res = BotConnector.sendReply(app, chatId, bot, text, replyTo, "");
                } catch (Throwable t) {
                    res = "{\"ok\":false,\"error\":\"" + BotConnector.jsonEsc(String.valueOf(t)) + "\"}";
                }
                final String out = res;
                ui.post(new Runnable() {
                    @Override public void run() {
                        sending = false;
                        boolean ok = false;
                        String err = "";
                        try {
                            JSONObject rj = new JSONObject(out);
                            ok = rj.optBoolean("ok", false);
                            err = rj.optString("error", "");
                            if (!ok && err.isEmpty()) err = rj.optString("raw", "发送失败");
                        } catch (Throwable ignore) {
                            err = out;
                        }
                        if (ok) {
                            if (input != null) input.setText("");
                            pendingReplyTo = "";
                            pendingReplyLabel = "";
                            hideKeyboard();
                            render();
                            Toast.makeText(BotChatActivity.this, "已发送", Toast.LENGTH_SHORT).show();
                        } else {
                            updateSendBtn();
                            Toast.makeText(BotChatActivity.this, "发送失败：" + BotStore.snippet(err, 120), Toast.LENGTH_LONG).show();
                        }
                    }
                });
            }
        }, "amoo-bot-ui-send").start();
    }
}
