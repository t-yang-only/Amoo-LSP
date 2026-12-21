package com.lead.amoo;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/**
 * 行为统计 · Token 统计 · 命令统计 · 详细溯源日志面板（Obsidian Glass 风格）。
 * 直接读取本进程 AuditStore（统计快照 + 按日 JSONL 审计日志），支持检索、查看完整脚本与审批理由、一键导出到 /storage/emulated/0/LLM/audit/。
 */
public class AuditActivity extends Activity {

    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;

    private static final String[] TAB_LABELS = {"总览", "Token", "命令与行为", "溯源日志"};
    private static final String[] FILTER_KEYS = {"all", "ai_review", "command", "action", "token", "turn", "approval", "error"};
    private static final String[] FILTER_LABELS = {"全部", "AI审批", "命令", "行为", "Token", "对话", "全部审批", "错误"};

    private int activeTab = 0;
    private String logTypeFilter = "all";
    private String logKeyword = "";

    private LinearLayout tabBar;
    private LinearLayout contentBox;
    private TextView[] tabViews;
    private JSONObject lastSummary;

    private int dp(float v) { return UiStyle.dp(this, v); }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setupEdgeToEdge();

        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(UiStyle.BG_CANVAS);

        final LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setPadding(dp(16), dp(36), dp(16), dp(16));

        buildTopBar(outer);
        buildTabBar(outer);

        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.setVerticalScrollBarEnabled(false);

        contentBox = new LinearLayout(this);
        contentBox.setOrientation(LinearLayout.VERTICAL);
        contentBox.setPadding(0, dp(8), 0, dp(24));
        sv.addView(contentBox, new ViewGroup.LayoutParams(MATCH, WRAP));
        outer.addView(sv, new LinearLayout.LayoutParams(MATCH, 0, 1f));

        frame.addView(outer, new FrameLayout.LayoutParams(MATCH, MATCH));
        frame.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                int top = dp(28);
                int bottom = dp(16);
                try {
                    android.graphics.Insets sb = insets.getInsets(
                            WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    top = sb.top;
                    bottom = sb.bottom;
                } catch (Throwable ignore) { }
                outer.setPadding(dp(16), top + dp(10), dp(16), bottom + dp(10));
                return insets;
            }
        });

        setContentView(frame);
        reloadAndRender();
    }

    @Override
    protected void onResume() {
        super.onResume();
        reloadAndRender();
    }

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
    }

    private void buildTopBar(LinearLayout parent) {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);

        ImageView back = new ImageView(this);
        back.setScaleType(ImageView.ScaleType.CENTER);
        back.setImageDrawable(UiStyle.icon(this, UiStyle.ICON_CHEVRON_LEFT, UiStyle.TEXT_PRIMARY, 18));
        back.setBackground(UiStyle.rippleRounded(this, UiStyle.BG_CARD, 12, UiStyle.STROKE_CARD, 1f));
        back.setClickable(true);
        back.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        bar.addView(back, new LinearLayout.LayoutParams(dp(36), dp(36)));

        LinearLayout titleWrap = new LinearLayout(this);
        titleWrap.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams twlp = new LinearLayout.LayoutParams(0, WRAP, 1f);
        twlp.leftMargin = dp(12);
        TextView title = new TextView(this);
        title.setText("统计与溯源日志");
        title.setTextColor(UiStyle.TEXT_PRIMARY);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titleWrap.addView(title);
        TextView sub = new TextView(this);
        sub.setText("行为 · Token · 命令 · AI 审批审计");
        sub.setTextColor(UiStyle.TEXT_MUTED);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        titleWrap.addView(sub);
        bar.addView(titleWrap, twlp);

        bar.addView(topPill("导出", UiStyle.ACCENT_TEXT, UiStyle.ACCENT_SOFT, UiStyle.ACCENT_STROKE, new View.OnClickListener() {
            @Override public void onClick(View v) { exportLogs(); }
        }));

        TextView clearBtn = topPill("清空", UiStyle.DANGER, UiStyle.DANGER_SOFT, UiStyle.DANGER_STROKE, new View.OnClickListener() {
            @Override public void onClick(View v) { confirmClear(); }
        });
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(WRAP, WRAP);
        clp.leftMargin = dp(6);
        bar.addView(clearBtn, clp);

        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(MATCH, WRAP);
        blp.bottomMargin = dp(12);
        parent.addView(bar, blp);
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

    private void buildTabBar(LinearLayout parent) {
        tabBar = new LinearLayout(this);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setBackground(UiStyle.rounded(this, UiStyle.BG_CARD, 15, UiStyle.STROKE_CARD, 1f));
        tabBar.setPadding(dp(4), dp(4), dp(4), dp(4));
        tabViews = new TextView[TAB_LABELS.length];
        for (int i = 0; i < TAB_LABELS.length; i++) {
            final int idx = i;
            TextView tv = new TextView(this);
            tv.setText(TAB_LABELS[i]);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            tv.setTypeface(UiStyle.medium());
            tv.setGravity(Gravity.CENTER);
            tv.setSingleLine(true);
            tv.setClickable(true);
            tv.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    activeTab = idx;
                    styleTabs();
                    renderCurrentTab();
                }
            });
            tabBar.addView(tv, new LinearLayout.LayoutParams(0, dp(36), 1f));
            tabViews[i] = tv;
        }
        styleTabs();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lp.bottomMargin = dp(8);
        parent.addView(tabBar, lp);
    }

    private void styleTabs() {
        for (int i = 0; i < tabViews.length; i++) {
            boolean on = (i == activeTab);
            tabViews[i].setTextColor(on ? 0xFFFFFFFF : UiStyle.TEXT_SECONDARY);
            tabViews[i].setBackground(on
                    ? UiStyle.rounded(this, UiStyle.BG_GLASS_ACTIVE, 11, 0x26FFFFFF, 0.8f)
                    : UiStyle.rippleRounded(this, 0x00000000, 11, 0, 0));
        }
    }

    private void reloadAndRender() {
        try {
            lastSummary = new JSONObject(AuditStore.summaryJson(this));
        } catch (Throwable t) {
            lastSummary = new JSONObject();
        }
        renderCurrentTab();
    }

    private void renderCurrentTab() {
        contentBox.removeAllViews();
        if (activeTab == 0) renderOverviewTab();
        else if (activeTab == 1) renderTokensTab();
        else if (activeTab == 2) renderCommandsAndActionsTab();
        else renderLogsTab();
    }

    // ---------------------------------------------------------------- Tab 0: Overview

    private void renderOverviewTab() {
        JSONObject td = lastSummary != null ? lastSummary.optJSONObject("today") : null;
        JSONObject beh = lastSummary != null ? lastSummary.optJSONObject("behavior") : null;
        JSONObject tok = lastSummary != null ? lastSummary.optJSONObject("tokens") : null;
        JSONObject cmds = lastSummary != null ? lastSummary.optJSONObject("commands") : null;
        JSONObject appr = beh != null ? beh.optJSONObject("approvals") : null;

        // KPI grid row 1
        LinearLayout row1 = kpiRow();
        addKpiTile(row1, "累计 Token", fmtNum(tok != null ? tok.optLong("total_tokens", 0) : 0),
                "今日 " + fmtNum(td != null ? td.optLong("total_tokens", 0) : 0), UiStyle.ACCENT_TEXT, false);
        addKpiTile(row1, "行为次数", fmtNum(beh != null ? beh.optLong("actions_total", 0) : 0),
                "今日 " + fmtNum(td != null ? td.optLong("actions", 0) : 0), UiStyle.SUCCESS, true);
        contentBox.addView(row1);

        // KPI grid row 2
        LinearLayout row2 = kpiRow();
        addKpiTile(row2, "命令执行", fmtNum(cmds != null ? cmds.optLong("total", 0) : 0),
                "拦截 " + fmtNum(cmds != null ? cmds.optLong("denied", 0) : 0), 0xFF64B5F6, false);
        long aiAll = appr == null ? 0 : (appr.optLong("ai_allow", 0) + appr.optLong("ai_deny", 0) + appr.optLong("ai_escalate", 0));
        addKpiTile(row2, "我的 AI 审批", fmtNum(aiAll),
                "放行 " + (appr != null ? appr.optLong("ai_allow", 0) : 0)
                        + " · 拒 " + (appr != null ? appr.optLong("ai_deny", 0) : 0), 0xFFFFD08A, true);
        contentBox.addView(row2);

        // Route & Turn breakdown card
        LinearLayout routeCard = card();
        addCardTitle(routeCard, "对话路由分布");
        long turnsTotal = beh != null ? beh.optLong("turns_total", 0) : 0;
        JSONObject byRoute = beh != null ? beh.optJSONObject("turns_by_route") : null;
        addKvRow(routeCard, "总对话轮次", turnsTotal + " 次（今日 " + (td != null ? td.optLong("turns", 0) : 0) + " 次）", UiStyle.TEXT_PRIMARY);
        addKvRow(routeCard, "官方 auto", (byRoute != null ? byRoute.optLong("official_auto", 0) : 0) + " 次", UiStyle.ACCENT_TEXT);
        addKvRow(routeCard, "第三方模型", (byRoute != null ? byRoute.optLong("custom_relay", 0) : 0) + " 次", UiStyle.SUCCESS);
        addKvRow(routeCard, "本地直通命令 (/fs /sys)", (byRoute != null ? byRoute.optLong("slash_cmd", 0) : 0) + " 次", 0xFF64B5F6);
        addKvRow(routeCard, "熄屏后台任务", (byRoute != null ? byRoute.optLong("headless", 0) : 0) + " 次", UiStyle.TEXT_SECONDARY);
        contentBox.addView(routeCard);

        // Approval breakdown card
        LinearLayout apprCard = card();
        addCardTitle(apprCard, "权限审批决策分布");
        addKvRow(apprCard, "AI 审批放行 / 拒绝 / 转人工",
                (appr != null ? appr.optLong("ai_allow", 0) : 0) + " / "
                        + (appr != null ? appr.optLong("ai_deny", 0) : 0) + " / "
                        + (appr != null ? appr.optLong("ai_escalate", 0) : 0), 0xFFFFD08A);
        addKvRow(apprCard, "人工弹窗 放行 / 本类免问 / 拒绝",
                (appr != null ? appr.optLong("user_allow", 0) : 0) + " / "
                        + (appr != null ? appr.optLong("user_allow_cat", 0) : 0) + " / "
                        + (appr != null ? appr.optLong("user_deny", 0) : 0), UiStyle.TEXT_PRIMARY);
        addKvRow(apprCard, "本地规则自动放行", (appr != null ? appr.optLong("rule_allow", 0) : 0) + " 次", UiStyle.TEXT_SECONDARY);
        addKvRow(apprCard, "安全底线硬拦截（防提权/护核心目录）", (appr != null ? appr.optLong("hard_block", 0) : 0) + " 次", UiStyle.DANGER);
        contentBox.addView(apprCard);

        // Log storage info
        LinearLayout stCard = card();
        addCardTitle(stCard, "溯源日志存储");
        addKvRow(stCard, "日志天数", (lastSummary != null ? lastSummary.optInt("log_file_count", 0) : 0) + " 天（自动保留 30 天）", UiStyle.TEXT_PRIMARY);
        addKvRow(stCard, "占用空间", fmtBytes(lastSummary != null ? lastSummary.optLong("log_bytes", 0) : 0), UiStyle.TEXT_SECONDARY);
        addKvRow(stCard, "本机导出目录", "/storage/emulated/0/LLM/audit/", UiStyle.ACCENT_TEXT);
        contentBox.addView(stCard);
    }

    // ---------------------------------------------------------------- Tab 1: Tokens

    private void renderTokensTab() {
        JSONObject td = lastSummary != null ? lastSummary.optJSONObject("today") : null;
        JSONObject tok = lastSummary != null ? lastSummary.optJSONObject("tokens") : null;

        LinearLayout sumCard = card();
        addCardTitle(sumCard, "Token 消耗总览");
        addKvRow(sumCard, "今日输入 / 输出 / 思考",
                fmtNum(td != null ? td.optLong("prompt_tokens", 0) : 0) + " / "
                        + fmtNum(td != null ? td.optLong("completion_tokens", 0) : 0) + " / "
                        + fmtNum(td != null ? td.optLong("reasoning_tokens", 0) : 0), UiStyle.ACCENT_TEXT);
        addKvRow(sumCard, "今日合计", fmtNum(td != null ? td.optLong("total_tokens", 0) : 0) + " tokens", UiStyle.TEXT_PRIMARY);
        addDivider(sumCard);
        addKvRow(sumCard, "累计输入 (Prompt)", fmtNum(tok != null ? tok.optLong("prompt_tokens", 0) : 0), UiStyle.TEXT_PRIMARY);
        addKvRow(sumCard, "累计输出 (Completion)", fmtNum(tok != null ? tok.optLong("completion_tokens", 0) : 0), UiStyle.TEXT_PRIMARY);
        addKvRow(sumCard, "其中深度思考 (Reasoning)", fmtNum(tok != null ? tok.optLong("reasoning_tokens", 0) : 0), 0xFFFFD08A);
        addKvRow(sumCard, "缓存命中 (Cached)", fmtNum(tok != null ? tok.optLong("cached_tokens", 0) : 0), UiStyle.SUCCESS);
        addKvRow(sumCard, "累计合计", fmtNum(tok != null ? tok.optLong("total_tokens", 0) : 0) + " tokens", UiStyle.ACCENT_TEXT);
        addKvRow(sumCard, "API 精确计数 / 估算请求",
                (tok != null ? tok.optLong("exact_requests", 0) : 0) + " 精确 · "
                        + (tok != null ? tok.optLong("estimated_requests", 0) : 0) + " 估算", UiStyle.TEXT_MUTED);
        contentBox.addView(sumCard);

        LinearLayout purpCard = card();
        addCardTitle(purpCard, "按用途统计");
        renderTokenBuckets(purpCard, tok != null ? tok.optJSONObject("by_purpose") : null, true);
        contentBox.addView(purpCard);

        LinearLayout modCard = card();
        addCardTitle(modCard, "按模型统计");
        renderTokenBuckets(modCard, tok != null ? tok.optJSONObject("by_model") : null, false);
        contentBox.addView(modCard);
    }

    private void renderTokenBuckets(LinearLayout parent, JSONObject map, boolean mapPurpose) {
        if (map == null || map.length() == 0) {
            addEmptyHint(parent, "暂无 Token 消耗记录");
            return;
        }
        List<MapEntry> list = new ArrayList<MapEntry>();
        Iterator<String> it = map.keys();
        while (it.hasNext()) {
            String k = it.next();
            JSONObject b = map.optJSONObject(k);
            if (b != null) list.add(new MapEntry(k, b.optLong("total", 0L), b));
        }
        Collections.sort(list, new Comparator<MapEntry>() {
            @Override public int compare(MapEntry a, MapEntry b) { return Long.compare(b.val, a.val); }
        });
        for (int i = 0; i < list.size(); i++) {
            MapEntry e = list.get(i);
            JSONObject b = (JSONObject) e.extra;
            String label = mapPurpose ? purposeLabel(e.key) : e.key;
            String val = fmtNum(b.optLong("total", 0))
                    + "  (入 " + fmtNum(b.optLong("prompt", 0))
                    + " / 出 " + fmtNum(b.optLong("completion", 0))
                    + " · " + b.optLong("requests", 0) + "次)";
            addKvRow(parent, label, val, UiStyle.TEXT_PRIMARY);
        }
    }

    private String purposeLabel(String p) {
        if ("chat".equals(p)) return "主对话（第三方模型）";
        if ("ai_reviewer".equals(p)) return "我的 AI 审批（替我批准）";
        if ("vision_eye".equals(p)) return "视觉双通道看屏";
        if ("compaction".equals(p)) return "上下文自动压缩";
        if ("official_auto".equals(p)) return "官方 auto（输入估算）";
        return p;
    }

    // ---------------------------------------------------------------- Tab 2: Commands & Actions

    private void renderCommandsAndActionsTab() {
        JSONObject beh = lastSummary != null ? lastSummary.optJSONObject("behavior") : null;
        JSONObject cmds = lastSummary != null ? lastSummary.optJSONObject("commands") : null;

        LinearLayout cmdCard = card();
        addCardTitle(cmdCard, "命令与脚本执行统计");
        addKvRow(cmdCard, "总执行 / 成功 / 失败",
                (cmds != null ? cmds.optLong("total", 0) : 0) + " / "
                        + (cmds != null ? cmds.optLong("ok", 0) : 0) + " / "
                        + (cmds != null ? cmds.optLong("failed", 0) : 0), UiStyle.TEXT_PRIMARY);
        addKvRow(cmdCard, "AI 审批 放行 / 拒绝",
                (cmds != null ? cmds.optLong("ai_approved", 0) : 0) + " / "
                        + (cmds != null ? cmds.optLong("ai_denied", 0) : 0), 0xFFFFD08A);
        addKvRow(cmdCard, "人工确认 放行 / 拒绝",
                (cmds != null ? cmds.optLong("user_approved", 0) : 0) + " / "
                        + (cmds != null ? cmds.optLong("user_denied", 0) : 0), UiStyle.TEXT_SECONDARY);
        addKvRow(cmdCard, "硬拦截（防提权/系统保护）",
                (cmds != null ? cmds.optLong("hard_blocked", 0) : 0) + " 次", UiStyle.DANGER);
        contentBox.addView(cmdCard);

        LinearLayout binCard = card();
        addCardTitle(binCard, "高频命令词排行");
        renderCountMap(binCard, cmds != null ? cmds.optJSONObject("by_bin") : null, 15, false);
        contentBox.addView(binCard);

        LinearLayout catCard = card();
        addCardTitle(catCard, "行为分类统计");
        long actTotal = beh != null ? beh.optLong("actions_total", 0) : 0;
        long actOk = beh != null ? beh.optLong("actions_ok", 0) : 0;
        long avgMs = actTotal > 0 && beh != null ? (beh.optLong("actions_duration_ms", 0) / actTotal) : 0;
        addKvRow(catCard, "行为成功率 / 平均耗时",
                (actTotal > 0 ? ((actOk * 100 / actTotal) + "%") : "-") + " · " + avgMs + " ms", UiStyle.SUCCESS);
        addDivider(catCard);
        renderCountMap(catCard, beh != null ? beh.optJSONObject("by_category") : null, 12, true);
        contentBox.addView(catCard);

        LinearLayout toolCard = card();
        addCardTitle(toolCard, "高频工具调用排行");
        renderCountMap(toolCard, beh != null ? beh.optJSONObject("by_tool") : null, 20, false);
        contentBox.addView(toolCard);
    }

    private void renderCountMap(LinearLayout parent, JSONObject map, int limit, boolean mapCat) {
        if (map == null || map.length() == 0) {
            addEmptyHint(parent, "暂无统计记录");
            return;
        }
        List<MapEntry> list = new ArrayList<MapEntry>();
        Iterator<String> it = map.keys();
        while (it.hasNext()) {
            String k = it.next();
            list.add(new MapEntry(k, map.optLong(k, 0L), null));
        }
        Collections.sort(list, new Comparator<MapEntry>() {
            @Override public int compare(MapEntry a, MapEntry b) { return Long.compare(b.val, a.val); }
        });
        int n = Math.min(list.size(), limit);
        for (int i = 0; i < n; i++) {
            MapEntry e = list.get(i);
            String lbl = mapCat ? catLabel(e.key) : e.key;
            addKvRow(parent, lbl, e.val + " 次", UiStyle.TEXT_PRIMARY);
        }
    }

    private String catLabel(String c) {
        if ("ui".equals(c)) return "界面操作（点击/滑动/输入/看屏）";
        if ("file".equals(c)) return "本机文件操作（非Root沙箱）";
        if ("cmd".equals(c)) return "命令行与脚本执行";
        if ("kb".equals(c)) return "个性化知识库读写";
        if ("search".equals(c)) return "联网搜索";
        if ("image".equals(c)) return "AI 生图";
        if ("interact".equals(c)) return "人工等待 / 选项提问";
        return c;
    }

    // ---------------------------------------------------------------- Tab 3: Trace Logs

    private void renderLogsTab() {
        // Search box
        final EditText search = new EditText(this);
        search.setSingleLine(true);
        search.setHint("搜索命令、脚本、工具名、模型、理由或会话 ID…");
        search.setText(logKeyword);
        search.setTextColor(UiStyle.TEXT_PRIMARY);
        search.setHintTextColor(UiStyle.TEXT_HINT);
        search.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        search.setBackground(UiStyle.inputBg(this, 14));
        UiStyle.styleCursor(this, search);
        search.setPadding(dp(14), dp(10), dp(14), dp(10));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(MATCH, WRAP);
        slp.bottomMargin = dp(8);
        contentBox.addView(search, slp);

        // Filter chips
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < FILTER_KEYS.length; i++) {
            final String fk = FILTER_KEYS[i];
            boolean on = fk.equals(logTypeFilter);
            TextView ch = new TextView(this);
            ch.setText(FILTER_LABELS[i]);
            ch.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            ch.setTypeface(UiStyle.medium());
            ch.setTextColor(on ? 0xFFFFFFFF : UiStyle.TEXT_SECONDARY);
            ch.setPadding(dp(11), dp(6), dp(11), dp(6));
            ch.setBackground(UiStyle.rippleRounded(this,
                    on ? UiStyle.BG_GLASS_ACTIVE : UiStyle.BG_CARD, 99,
                    on ? 0x33FFFFFF : UiStyle.STROKE_CARD, 0.8f));
            ch.setClickable(true);
            ch.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    logTypeFilter = fk;
                    renderCurrentTab();
                }
            });
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(WRAP, WRAP);
            if (i > 0) clp.leftMargin = dp(6);
            chips.addView(ch, clp);
        }
        hsv.addView(chips);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        hlp.bottomMargin = dp(10);
        contentBox.addView(hsv, hlp);

        final LinearLayout listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        contentBox.addView(listBox, new LinearLayout.LayoutParams(MATCH, WRAP));

        populateLogList(listBox);

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable s) {
                logKeyword = s == null ? "" : s.toString().trim();
                populateLogList(listBox);
            }
        });
    }

    private void populateLogList(LinearLayout listBox) {
        listBox.removeAllViews();
        try {
            JSONObject resp = new JSONObject(AuditStore.queryLogsJson(this, logTypeFilter, logKeyword, "", 100));
            JSONArray arr = resp.optJSONArray("events");
            if (arr == null || arr.length() == 0) {
                LinearLayout emptyCard = card();
                addEmptyHint(emptyCard, "暂无匹配的溯源日志记录");
                listBox.addView(emptyCard);
                return;
            }
            for (int i = 0; i < arr.length(); i++) {
                final JSONObject ev = arr.optJSONObject(i);
                if (ev == null) continue;
                listBox.addView(buildLogRowCard(ev));
            }
        } catch (Throwable t) {
            LinearLayout errCard = card();
            addEmptyHint(errCard, "日志读取失败: " + t);
            listBox.addView(errCard);
        }
    }

    private View buildLogRowCard(final JSONObject ev) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(UiStyle.rippleRounded(this, UiStyle.BG_CARD, 16, UiStyle.STROKE_CARD, 0.9f));
        c.setPadding(dp(14), dp(11), dp(14), dp(11));
        c.setClickable(true);
        c.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showEventDetail(ev); }
        });

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        String type = ev.optString("type", "action");
        String badgeTxt = eventTypeLabel(type);
        int badgeCol = eventTypeColor(type, ev);
        TextView badge = UiStyle.pillBadge(this, badgeTxt, badgeCol, 0x1AFFFFFF, 0x26FFFFFF);
        top.addView(badge);

        String route = ev.optString("route", "");
        if (!route.isEmpty()) {
            TextView rb = UiStyle.pillBadge(this, routeShort(route), UiStyle.TEXT_SECONDARY, 0x10FFFFFF, 0);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(WRAP, WRAP);
            rlp.leftMargin = dp(6);
            top.addView(rb, rlp);
        }

        View sp = new View(this);
        top.addView(sp, new LinearLayout.LayoutParams(0, 1, 1f));

        String tm = ev.optString("time", "");
        if (tm.length() >= 19) tm = tm.substring(5, 19);
        TextView tView = new TextView(this);
        tView.setText(tm);
        tView.setTextColor(UiStyle.TEXT_MUTED);
        tView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        top.addView(tView);
        c.addView(top, new LinearLayout.LayoutParams(MATCH, WRAP));

        // Summary line
        TextView headline = new TextView(this);
        headline.setText(buildEventHeadline(ev));
        headline.setTextColor(UiStyle.TEXT_PRIMARY);
        headline.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        headline.setTypeface(UiStyle.medium());
        headline.setMaxLines(2);
        headline.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        hlp.topMargin = dp(6);
        c.addView(headline, hlp);

        String sub = buildEventSubtitle(ev);
        if (!sub.isEmpty()) {
            TextView sv = new TextView(this);
            sv.setText(sub);
            sv.setTextColor(UiStyle.TEXT_SECONDARY);
            sv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            sv.setTypeface("command".equals(type) || "ai_review".equals(type) ? Typeface.MONOSPACE : Typeface.DEFAULT);
            sv.setMaxLines(2);
            sv.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(MATCH, WRAP);
            slp.topMargin = dp(4);
            c.addView(sv, slp);
        }

        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(MATCH, WRAP);
        clp.bottomMargin = dp(8);
        c.setLayoutParams(clp);
        return c;
    }

    private void showEventDetail(final JSONObject ev) {
        final StringBuilder sb = new StringBuilder();
        sb.append("事件 ID：").append(ev.optString("id", "")).append("\n");
        sb.append("时间：").append(ev.optString("time", "")).append("\n");
        sb.append("类型：").append(eventTypeLabel(ev.optString("type", "")))
                .append("  |  来源：").append(ev.optString("route", "")).append("\n");
        if (ev.has("session_id")) sb.append("会话 ID：").append(ev.optString("session_id", "")).append("\n");
        if (ev.has("model")) sb.append("模型：").append(ev.optString("model", "")).append("\n");
        if (ev.has("tool")) sb.append("工具：").append(ev.optString("tool", "")).append("（").append(ev.optString("category", "")).append("）\n");
        if (ev.has("reviewer")) {
            sb.append("审批方：").append(ev.optString("reviewer", ""))
                    .append("  |  结果：").append(ev.optString("decision", "")).append("\n");
        }
        if (ev.has("reason") && !ev.optString("reason", "").isEmpty()) {
            sb.append("理由：").append(ev.optString("reason", "")).append("\n");
        }
        if (ev.has("total_tokens")) {
            sb.append("Token：共 ").append(ev.optInt("total_tokens", 0))
                    .append("（入 ").append(ev.optInt("prompt_tokens", 0))
                    .append(" / 出 ").append(ev.optInt("completion_tokens", 0))
                    .append(" / 思 ").append(ev.optInt("reasoning_tokens", 0))
                    .append(ev.optBoolean("usage_exact", true) ? "，精确" : "，估算").append("）\n");
        }
        if (ev.has("duration_ms")) sb.append("耗时：").append(ev.optLong("duration_ms", 0)).append(" ms\n");
        if (ev.has("exit_code")) sb.append("退出码：").append(ev.optInt("exit_code", 0)).append("\n");
        if (ev.has("user_prompt") && !ev.optString("user_prompt", "").isEmpty()) {
            sb.append("\n【用户原始意图】\n").append(ev.optString("user_prompt", "")).append("\n");
        }
        if (ev.has("script") && !ev.optString("script", "").isEmpty()) {
            sb.append("\n【完整脚本 / 命令 / 内容】\n").append(ev.optString("script", "")).append("\n");
        }
        if (ev.has("args") && !ev.optString("args", "").isEmpty()) {
            sb.append("\n【参数 JSON】\n").append(ev.optString("args", "")).append("\n");
        }
        if (ev.has("result_preview") && !ev.optString("result_preview", "").isEmpty()) {
            sb.append("\n【返回结果摘要】\n").append(ev.optString("result_preview", "")).append("\n");
        }
        final String fullText = sb.toString().trim();

        ScrollView sv = new ScrollView(this);
        TextView tv = new TextView(this);
        tv.setText(fullText);
        tv.setTextColor(0xFFEAECEF);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(18), dp(14), dp(18), dp(14));
        sv.addView(tv);

        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("溯源详情 · " + eventTypeLabel(ev.optString("type", "")))
                .setView(sv)
                .setNeutralButton("复制全文", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        try {
                            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("amoo-audit", fullText));
                            Toast.makeText(AuditActivity.this, "已复制溯源记录", Toast.LENGTH_SHORT).show();
                        } catch (Throwable ignore) { }
                    }
                })
                .setPositiveButton("关闭", null)
                .show();
    }

    private void exportLogs() {
        try {
            JSONObject r = new JSONObject(AuditStore.exportToStorage(this));
            if (r.optBoolean("ok", false)) {
                Toast.makeText(this, "已导出 " + r.optInt("events_exported", 0)
                        + " 条溯源日志至 /storage/emulated/0/LLM/audit/", Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(this, "导出失败：" + r.optString("error", ""), Toast.LENGTH_LONG).show();
            }
        } catch (Throwable t) {
            Toast.makeText(this, "导出异常：" + t, Toast.LENGTH_LONG).show();
        }
    }

    private void confirmClear() {
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("清空统计与溯源日志？")
                .setMessage("将清空所有累计行为统计、Token 统计、命令统计与本地 JSONL 溯源日志（不影响已导出的文件）。")
                .setNegativeButton("取消", null)
                .setPositiveButton("清空", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        AuditStore.clearAll(AuditActivity.this);
                        reloadAndRender();
                        Toast.makeText(AuditActivity.this, "已清空统计与日志", Toast.LENGTH_SHORT).show();
                    }
                }).show();
    }

    // ---------------------------------------------------------------- Helpers

    private String eventTypeLabel(String t) {
        if ("ai_review".equals(t)) return "AI 审批";
        if ("approval".equals(t)) return "审批";
        if ("command".equals(t)) return "命令";
        if ("action".equals(t)) return "行为";
        if ("token".equals(t)) return "Token";
        if ("turn".equals(t)) return "对话";
        if ("error".equals(t)) return "错误";
        return t;
    }

    private int eventTypeColor(String t, JSONObject ev) {
        if ("ai_review".equals(t)) {
            String d = ev.optString("decision", "");
            if ("allow".equals(d)) return UiStyle.SUCCESS;
            if ("deny".equals(d)) return UiStyle.DANGER;
            return 0xFFFFD08A;
        }
        if ("command".equals(t)) return ev.optBoolean("ok", true) ? 0xFF64B5F6 : UiStyle.DANGER;
        if ("token".equals(t)) return UiStyle.ACCENT_TEXT;
        if ("error".equals(t) || !ev.optBoolean("ok", true)) return UiStyle.DANGER;
        return UiStyle.TEXT_PRIMARY;
    }

    private String routeShort(String r) {
        if ("official_auto".equals(r)) return "官方auto";
        if ("custom_relay".equals(r)) return "第三方";
        if ("slash_cmd".equals(r)) return "直通命令";
        if ("headless".equals(r)) return "熄屏任务";
        return r;
    }

    private String buildEventHeadline(JSONObject ev) {
        String t = ev.optString("type", "");
        if ("ai_review".equals(t) || "approval".equals(t)) {
            String dec = ev.optString("decision", "");
            String decCn = "allow".equals(dec) ? "放行" : ("allow_cat".equals(dec) ? "本类免问"
                    : ("escalate".equals(dec) ? "转人工确认" : "拒绝"));
            return ev.optString("tool", "") + " → " + decCn
                    + (ev.optString("model", "").isEmpty() ? "" : (" (" + ev.optString("model") + ")"));
        }
        if ("token".equals(t)) {
            return purposeLabel(ev.optString("purpose", "chat")) + " · " + fmtNum(ev.optInt("total_tokens", 0))
                    + " tokens (" + ev.optString("model", "") + ")";
        }
        if ("turn".equals(t) || "error".equals(t)) {
            String up = ev.optString("user_prompt", "").trim();
            return up.isEmpty() ? ("对话轮次 · " + ev.optString("model", "")) : up;
        }
        String tool = ev.optString("tool", "");
        String okTag = ev.optBoolean("ok", true) ? "✓" : "✗";
        return okTag + " " + tool + " · " + ev.optLong("duration_ms", 0) + "ms";
    }

    private String buildEventSubtitle(JSONObject ev) {
        String t = ev.optString("type", "");
        if ("ai_review".equals(t) || "approval".equals(t)) {
            String r = ev.optString("reason", "");
            String sc = ev.optString("script", "").replace('\n', ' ').trim();
            if (!r.isEmpty() && !sc.isEmpty()) return r + " | " + sc;
            return !r.isEmpty() ? r : sc;
        }
        if ("command".equals(t)) {
            String sc = ev.optString("script", "").replace('\n', ' ').trim();
            return sc.isEmpty() ? ev.optString("args", "") : sc;
        }
        if ("token".equals(t)) {
            return "入 " + ev.optInt("prompt_tokens", 0) + " / 出 " + ev.optInt("completion_tokens", 0)
                    + " / 思 " + ev.optInt("reasoning_tokens", 0)
                    + (ev.optBoolean("usage_exact", true) ? " · API精确" : " · 本地估算");
        }
        return ev.optString("args", "");
    }

    private LinearLayout kpiRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lp.bottomMargin = dp(10);
        row.setLayoutParams(lp);
        return row;
    }

    private void addKpiTile(LinearLayout row, String title, String value, String sub, int valColor, boolean rightMarginLeft) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setBackground(UiStyle.rounded(this, UiStyle.BG_CARD, 18, UiStyle.STROKE_CARD, 1f));
        tile.setPadding(dp(14), dp(12), dp(14), dp(12));

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(UiStyle.TEXT_MUTED);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tile.addView(t);

        TextView v = new TextView(this);
        v.setText(value);
        v.setTextColor(valColor);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f);
        v.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        vlp.topMargin = dp(4);
        tile.addView(v, vlp);

        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextColor(UiStyle.TEXT_SECONDARY);
        s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(MATCH, WRAP);
        slp.topMargin = dp(3);
        tile.addView(s, slp);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, WRAP, 1f);
        if (rightMarginLeft) lp.leftMargin = dp(5); else lp.rightMargin = dp(5);
        row.addView(tile, lp);
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(UiStyle.rounded(this, UiStyle.BG_CARD, 20, UiStyle.STROKE_CARD, 1f));
        c.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lp.bottomMargin = dp(12);
        c.setLayoutParams(lp);
        return c;
    }

    private void addCardTitle(LinearLayout card, String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(UiStyle.TEXT_PRIMARY);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        t.setTypeface(UiStyle.medium());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lp.bottomMargin = dp(8);
        card.addView(t, lp);
    }

    private void addKvRow(LinearLayout parent, String k, String v, int vColor) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(4.5f), 0, dp(4.5f));

        TextView kv = new TextView(this);
        kv.setText(k);
        kv.setTextColor(UiStyle.TEXT_SECONDARY);
        kv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        kv.setSingleLine(true);
        kv.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(kv, new LinearLayout.LayoutParams(0, WRAP, 1f));

        TextView vv = new TextView(this);
        vv.setText(v);
        vv.setTextColor(vColor);
        vv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        vv.setTypeface(UiStyle.medium());
        vv.setGravity(Gravity.END);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(WRAP, WRAP);
        vlp.leftMargin = dp(8);
        row.addView(vv, vlp);

        parent.addView(row, new LinearLayout.LayoutParams(MATCH, WRAP));
    }

    private void addDivider(LinearLayout parent) {
        View d = new View(this);
        d.setBackgroundColor(UiStyle.DIVIDER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, Math.max(1, dp(0.8f)));
        lp.topMargin = dp(6);
        lp.bottomMargin = dp(6);
        parent.addView(d, lp);
    }

    private void addEmptyHint(LinearLayout parent, String msg) {
        TextView tv = new TextView(this);
        tv.setText(msg);
        tv.setTextColor(UiStyle.TEXT_MUTED);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(0, dp(14), 0, dp(14));
        parent.addView(tv, new LinearLayout.LayoutParams(MATCH, WRAP));
    }

    private static String fmtNum(long n) {
        if (n >= 1000000L) return String.format(Locale.US, "%.2fM", n / 1000000.0);
        if (n >= 10000L) return String.format(Locale.US, "%.1fK", n / 1000.0);
        return String.valueOf(n);
    }

    private static String fmtBytes(long b) {
        if (b >= 1024L * 1024L) return String.format(Locale.US, "%.2f MB", b / (1024.0 * 1024.0));
        if (b >= 1024L) return String.format(Locale.US, "%.1f KB", b / 1024.0);
        return b + " B";
    }

    private static final class MapEntry {
        final String key;
        final long val;
        final Object extra;
        MapEntry(String key, long val, Object extra) { this.key = key; this.val = val; this.extra = extra; }
    }
}
