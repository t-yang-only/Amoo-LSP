package com.lead.amoo;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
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
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

public class SettingsActivity extends Activity {

    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP  = ViewGroup.LayoutParams.WRAP_CONTENT;

    private boolean syncing = false;
    private boolean labExpanded = false;

    private TextView modelNameView;
    private TextView levelBadgeView;
    private TextView permBadgeView;

    private TextView statusRouteDot;
    private TextView statusImageDot;
    private TextView statusSearchDot;

    private TextView mediaModeBadge;
    private TextView routeModeBadge;
    private TextView officialToggleBtn;
    private LinearLayout imgFieldsBox;
    private LinearLayout searchFieldsBox;

    private TextView aiReviewBadge;
    private LinearLayout aiReviewFieldsBox;
    private TextView aiScopeHighBtn;
    private TextView aiScopeAllBtn;
    private TextView auditSummaryLine;
    private TextView auditSubLine;

    private TextView labCountBadge;
    private ImageView labChevron;
    private LinearLayout labBody;
    private TextView botUnreadBadge;
    private TextView botStatusLine;

    private final List<FieldBinding> fieldBindings = new ArrayList<FieldBinding>();
    private final List<SwitchBinding> switchBindings = new ArrayList<SwitchBinding>();

    private static final class FieldBinding {
        final String key;
        final EditText edit;
        final TextView badge;
        FieldBinding(String key, EditText edit, TextView badge) {
            this.key = key; this.edit = edit; this.badge = badge;
        }
    }

    private static final class SwitchBinding {
        final String key;
        final boolean def;
        final Switch sw;
        SwitchBinding(String key, boolean def, Switch sw) {
            this.key = key; this.def = def; this.sw = sw;
        }
    }

    private int dp(float v) { return UiStyle.dp(this, v); }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        VsServer.install(getApplicationContext());
        setupEdgeToEdge();

        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(UiStyle.BG_CANVAS);

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(UiStyle.BG_CANVAS);
        sv.setFillViewport(true);
        sv.setVerticalScrollBarEnabled(false);

        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(36), dp(16), dp(36));
        sv.addView(root, new ViewGroup.LayoutParams(MATCH, WRAP));
        frame.addView(sv, new FrameLayout.LayoutParams(MATCH, MATCH));

        // Top translucent status-bar gradient scrim so scrolling cards never collide with clock/battery
        final View topScrim = new View(this);
        GradientDrawable scrim = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xF20E0E10, 0xCC0E0E10, 0x000E0E10});
        topScrim.setBackground(scrim);
        final FrameLayout.LayoutParams scrimLp = new FrameLayout.LayoutParams(MATCH, dp(52));
        scrimLp.gravity = Gravity.TOP;
        frame.addView(topScrim, scrimLp);

        frame.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                int top = dp(28);
                int bottom = dp(24);
                try {
                    android.graphics.Insets sb = insets.getInsets(
                            WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    top = sb.top;
                    bottom = sb.bottom;
                } catch (Throwable ignore) { }
                root.setPadding(dp(16), top + dp(14), dp(16), bottom + dp(28));
                scrimLp.height = top + dp(18);
                topScrim.setLayoutParams(scrimLp);
                return insets;
            }
        });

        setContentView(frame);
        JSONObject cfg = CfgClient.get(this);
        try { BotConnector.startIfEnabled(getApplicationContext()); } catch (Throwable ignore) { }

        buildHeader(root);
        buildStatusStrip(root);
        buildModelCard(root);
        buildAuditDashboardCard(root);
        buildAiReviewCard(root, cfg);
        buildContextCard(root, cfg);
        buildKbCard(root, cfg);
        buildMediaAndSearchCard(root, cfg);
        buildAuditCard(root, cfg);
        buildThirdPartyCard(root, cfg);
        buildBotCard(root, cfg);
        buildLabAccordionCard(root, cfg);
        buildFooter(root);

        refreshAll();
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

    @Override
    protected void onResume() {
        super.onResume();
        try { BotConnector.startIfEnabled(getApplicationContext()); } catch (Throwable ignore) { }
        refreshAll();
    }

    // ---------------------------------------------------------------- Hero Header

    private void buildHeader(LinearLayout root) {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        FrameLayout iconWrap = new FrameLayout(this);
        iconWrap.setBackground(UiStyle.rounded(this, 0x1AF3A382, 16, 0x33F3A382, 1f));
        iconWrap.setPadding(dp(3), dp(3), dp(3), dp(3));

        ImageView icon = new ImageView(this);
        int iconId = getResources().getIdentifier("ic_launcher", "drawable", getPackageName());
        if (iconId != 0) icon.setImageResource(iconId);
        icon.setScaleType(ImageView.ScaleType.CENTER_CROP);
        UiStyle.clipRounded(icon, UiStyle.dpf(this, 13));
        iconWrap.addView(icon, new FrameLayout.LayoutParams(dp(48), dp(48)));
        header.addView(iconWrap, new LinearLayout.LayoutParams(dp(54), dp(54)));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, WRAP, 1f);
        tlp.leftMargin = dp(14);

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText("Amoo LSP");
        title.setTextColor(UiStyle.TEXT_PRIMARY);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 23f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setLetterSpacing(0.01f);
        titleRow.addView(title);

        TextView ver = UiStyle.pillBadge(this, "v0.3", UiStyle.ACCENT_TEXT, UiStyle.ACCENT_SOFT, UiStyle.ACCENT_STROKE);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(WRAP, WRAP);
        vlp.leftMargin = dp(8);
        titleRow.addView(ver, vlp);
        texts.addView(titleRow);

        TextView sub = new TextView(this);
        sub.setText("模型调度 · 自定义生图 · 联网搜索 · 隐私规则");
        sub.setTextColor(UiStyle.TEXT_SECONDARY);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(WRAP, WRAP);
        slp.topMargin = dp(2);
        texts.addView(sub, slp);

        header.addView(texts, tlp);

        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        hlp.bottomMargin = dp(14);
        root.addView(header, hlp);
    }

    private void buildStatusStrip(LinearLayout root) {
        LinearLayout strip = new LinearLayout(this);
        strip.setOrientation(LinearLayout.HORIZONTAL);
        strip.setGravity(Gravity.CENTER_VERTICAL);
        strip.setBackground(UiStyle.rounded(this, UiStyle.BG_CARD, 16, UiStyle.STROKE_CARD, 1f));
        strip.setPadding(dp(12), dp(10), dp(12), dp(10));

        statusRouteDot = buildStatusChip(strip, true);
        addVerticalSep(strip);
        statusImageDot = buildStatusChip(strip, false);
        addVerticalSep(strip);
        statusSearchDot = buildStatusChip(strip, false);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lp.bottomMargin = dp(14);
        root.addView(strip, lp);
    }

    private TextView buildStatusChip(LinearLayout parent, boolean first) {
        TextView tv = new TextView(this);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tv.setTypeface(UiStyle.medium());
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        parent.addView(tv, new LinearLayout.LayoutParams(0, WRAP, 1f));
        return tv;
    }

    private void addVerticalSep(LinearLayout parent) {
        View v = new View(this);
        v.setBackgroundColor(UiStyle.DIVIDER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(Math.max(1, dp(1)), dp(14));
        lp.leftMargin = dp(6);
        lp.rightMargin = dp(6);
        parent.addView(v, lp);
    }

    // ---------------------------------------------------------------- Card 1: Model & Thinking

    private void buildModelCard(LinearLayout root) {
        LinearLayout card = card();
        addSectionHeader(card, "模型、思考与权限", null);

        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.HORIZONTAL);
        tile.setGravity(Gravity.CENTER_VERTICAL);
        tile.setBackground(UiStyle.rippleRounded(this, UiStyle.BG_CARD_ALT, 16, UiStyle.STROKE_CONTROL, 1f));
        tile.setPadding(dp(16), dp(14), dp(14), dp(14));
        tile.setClickable(true);
        UiStyle.applyPressScale(tile);
        tile.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                InputUi.showPanel(SettingsActivity.this, new Runnable() {
                    @Override public void run() { refreshAll(); }
                });
            }
        });

        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        TextView lbl = new TextView(this);
        lbl.setText("当前对话模型");
        lbl.setTextColor(UiStyle.TEXT_MUTED);
        lbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        left.addView(lbl);

        modelNameView = new TextView(this);
        modelNameView.setTextColor(UiStyle.TEXT_PRIMARY);
        modelNameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f);
        modelNameView.setTypeface(UiStyle.medium());
        modelNameView.setSingleLine(true);
        modelNameView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams mnlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        mnlp.topMargin = dp(2);
        left.addView(modelNameView, mnlp);
        tile.addView(left, new LinearLayout.LayoutParams(0, WRAP, 1f));

        levelBadgeView = UiStyle.pillBadge(this, "即时", UiStyle.ACCENT_TEXT, UiStyle.ACCENT_SOFT, UiStyle.ACCENT_STROKE);
        levelBadgeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        levelBadgeView.setPadding(dp(10), dp(5), dp(10), dp(5));
        LinearLayout.LayoutParams lblp = new LinearLayout.LayoutParams(WRAP, WRAP);
        lblp.leftMargin = dp(8);
        tile.addView(levelBadgeView, lblp);

        permBadgeView = UiStyle.pillBadge(this, "替我批准", UiStyle.TEXT_SECONDARY, UiStyle.BG_INPUT, UiStyle.STROKE_CARD);
        permBadgeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        permBadgeView.setPadding(dp(9), dp(5), dp(9), dp(5));
        LinearLayout.LayoutParams pblp = new LinearLayout.LayoutParams(WRAP, WRAP);
        pblp.leftMargin = dp(6);
        tile.addView(permBadgeView, pblp);

        ImageView chev = new ImageView(this);
        chev.setImageDrawable(UiStyle.icon(this, UiStyle.ICON_CHEVRON_RIGHT, UiStyle.TEXT_SECONDARY, 16));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(16), dp(16));
        clp.leftMargin = dp(8);
        tile.addView(chev, clp);

        card.addView(tile, new LinearLayout.LayoutParams(MATCH, WRAP));
        addNote(card, "点按打开底部面板，快速切换模型、推理强度、权限控制（请求批准/接受编辑/替我批准/完全访问）与上下文上限。");
        root.addView(card);
    }

    // ---------------------------------------------------------------- Card 1a: Audit Stats & Traceability

    private void buildAuditDashboardCard(LinearLayout root) {
        LinearLayout card = card();
        addSectionHeader(card, "行为、Token 与命令统计", null);

        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.HORIZONTAL);
        tile.setGravity(Gravity.CENTER_VERTICAL);
        tile.setBackground(UiStyle.rippleRounded(this, UiStyle.BG_CARD_ALT, 16, UiStyle.STROKE_CONTROL, 1f));
        tile.setPadding(dp(16), dp(13), dp(14), dp(13));
        tile.setClickable(true);
        UiStyle.applyPressScale(tile);
        tile.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(SettingsActivity.this, AuditActivity.class));
            }
        });

        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);

        auditSummaryLine = new TextView(this);
        auditSummaryLine.setText("今日 0 tokens · 行为 0 · 命令 0");
        auditSummaryLine.setTextColor(UiStyle.TEXT_PRIMARY);
        auditSummaryLine.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        auditSummaryLine.setTypeface(UiStyle.medium());
        left.addView(auditSummaryLine);

        auditSubLine = new TextView(this);
        auditSubLine.setText("点按查看累计 Token、高频命令、AI 审批记录与详细溯源日志");
        auditSubLine.setTextColor(UiStyle.TEXT_MUTED);
        auditSubLine.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(MATCH, WRAP);
        slp.topMargin = dp(3);
        left.addView(auditSubLine, slp);
        tile.addView(left, new LinearLayout.LayoutParams(0, WRAP, 1f));

        ImageView chev = new ImageView(this);
        chev.setImageDrawable(UiStyle.icon(this, UiStyle.ICON_CHEVRON_RIGHT, UiStyle.TEXT_SECONDARY, 16));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(16), dp(16));
        clp.leftMargin = dp(8);
        tile.addView(chev, clp);

        card.addView(tile, new LinearLayout.LayoutParams(MATCH, WRAP));
        root.addView(card);
    }

    // ---------------------------------------------------------------- Card 1a2: AI Reviewer (替我批准 -> 我的 AI 审批)

    private void buildAiReviewCard(LinearLayout root, JSONObject cfg) {
        LinearLayout card = card();
        aiReviewBadge = UiStyle.pillBadge(this, "本地规则", UiStyle.TEXT_SECONDARY, UiStyle.BG_CARD_ALT, UiStyle.STROKE_CARD);
        addSectionHeader(card, "替我批准 · 我的 AI 审批", aiReviewBadge);

        addSwitchRow(card, "使用我的 AI 审批请求（支持 AI 只审批）",
                "开启后，「替我批准」会把待执行的完整命令、脚本正文、工具参数与用户意图发给你的自定义 AI 审核（官方 auto 对话时也可仅让你的 AI 担任审批官）",
                Store.K_AI_REVIEW_ON, false, new Runnable() {
                    @Override public void run() { updateAiReviewVisibility(); refreshStatus(); }
                });

        aiReviewFieldsBox = new LinearLayout(this);
        aiReviewFieldsBox.setOrientation(LinearLayout.VERTICAL);

        TextView scopeCap = new TextView(this);
        scopeCap.setText("AI 审批范围");
        scopeCap.setTextColor(UiStyle.TEXT_SECONDARY);
        scopeCap.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        scopeCap.setTypeface(UiStyle.medium());
        LinearLayout.LayoutParams sclp = new LinearLayout.LayoutParams(MATCH, WRAP);
        sclp.topMargin = dp(10);
        aiReviewFieldsBox.addView(scopeCap, sclp);

        LinearLayout scopeRow = new LinearLayout(this);
        scopeRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams srlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        srlp.topMargin = dp(6);

        aiScopeHighBtn = new TextView(this);
        aiScopeHighBtn.setText("高风险命令与脚本");
        aiScopeHighBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        aiScopeHighBtn.setTypeface(UiStyle.medium());
        aiScopeHighBtn.setGravity(Gravity.CENTER);
        aiScopeHighBtn.setClickable(true);
        aiScopeHighBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                CfgClient.set(SettingsActivity.this, Store.K_AI_REVIEW_SCOPE, AiReviewer.SCOPE_HIGH_RISK);
                HookBridge.invalidate();
                refreshStatus();
            }
        });
        LinearLayout.LayoutParams shLp = new LinearLayout.LayoutParams(0, dp(38), 1f);
        shLp.rightMargin = dp(5);
        scopeRow.addView(aiScopeHighBtn, shLp);

        aiScopeAllBtn = new TextView(this);
        aiScopeAllBtn.setText("全部非只读操作");
        aiScopeAllBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        aiScopeAllBtn.setTypeface(UiStyle.medium());
        aiScopeAllBtn.setGravity(Gravity.CENTER);
        aiScopeAllBtn.setClickable(true);
        aiScopeAllBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                CfgClient.set(SettingsActivity.this, Store.K_AI_REVIEW_SCOPE, AiReviewer.SCOPE_ALL_MUTATING);
                HookBridge.invalidate();
                refreshStatus();
            }
        });
        LinearLayout.LayoutParams saLp = new LinearLayout.LayoutParams(0, dp(38), 1f);
        saLp.leftMargin = dp(5);
        scopeRow.addView(aiScopeAllBtn, saLp);
        aiReviewFieldsBox.addView(scopeRow, srlp);

        addField(aiReviewFieldsBox, "审批模型（留空 = 自动复用第三方默认模型）", Store.K_AI_REVIEW_MODEL,
                "如 deepseek-pro / gpt-4o-mini（留空自动复用）", 0, false);
        addField(aiReviewFieldsBox, "独立审批 API Base URL（可选，留空复用第三方 API）", Store.K_AI_REVIEW_BASE,
                "留空=复用下方第三方 API", 0, false);
        addField(aiReviewFieldsBox, "独立审批 API Key（可选，留空复用第三方 API）", Store.K_AI_REVIEW_KEY,
                "留空=复用下方第三方 API Key", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, true);

        addNote(aiReviewFieldsBox, "AI 判定 ALLOW 自动放行、DENY 直接拦截、ASK_USER 或接口超时自动降级弹出人工悬浮审批卡（并附 AI 审核理由），全过程记入溯源日志。");
        card.addView(aiReviewFieldsBox, new LinearLayout.LayoutParams(MATCH, WRAP));
        root.addView(card);
    }

    private void updateAiReviewVisibility() {
        JSONObject c = CfgClient.get(this);
        boolean on = Store.bool(c, Store.K_AI_REVIEW_ON, false);
        if (aiReviewFieldsBox != null) aiReviewFieldsBox.setVisibility(on ? View.VISIBLE : View.GONE);
    }

    // ---------------------------------------------------------------- Card 1b: Context & Compaction

    private void buildContextCard(LinearLayout root, JSONObject cfg) {
        LinearLayout card = card();
        addSectionHeader(card, "上下文与自动压缩", null);
        addField(card, "目标上下文上限（tokens，默认 65536 = 64K）", Store.K_CTX_TOKENS,
                "65536（超出所选模型上限时自动按模型最大值适配）", InputType.TYPE_CLASS_NUMBER, false);
        addDivider(card, 10);
        addSwitchRow(card, "启用自动上下文压缩",
                "对话历史或长步骤接近预算上限（约 72%）时自动提炼结构化摘要，防止串台或超长报错",
                Store.K_CTX_COMPRESS, true, null);
        addNote(card, "统一目标 64K；若官方或第三方模型本身上限更低（如 32K），会在发送前及报错时自动适配至模型支持上限并触发压缩。");
        root.addView(card);
    }

    // ---------------------------------------------------------------- Card 1c: Knowledge Base & Persona

    private void buildKbCard(LinearLayout root, JSONObject cfg) {
        LinearLayout card = card();
        TextView badge = UiStyle.pillBadge(this, "人格 · 技能 · 记忆", UiStyle.SUCCESS, UiStyle.BG_CARD_ALT, UiStyle.STROKE_CARD);
        addSectionHeader(card, "知识库与人格记忆", badge);

        addField(card, "知识库根目录路径", Store.K_KB_ROOT, "/storage/emulated/0/LLM", 0, false);
        addDivider(card, 10);
        addSwitchRow(card, "对话开始自动注入规范与人格",
                "官方 auto 与第三方模型新对话均自动读取 RULES.md、人格/情绪状态与 skills/INDEX.md",
                Store.K_KB_AUTO_INJECT, true, null);
        addNote(card, "临时文件（截图/生图/草稿）统一存放在 /storage/emulated/0/tmp/，并在知识库 tmp/README.md 备案。");

        TextView initBtn = new TextView(this);
        initBtn.setText("初始化 / 补全目录与规范文件");
        initBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        initBtn.setTypeface(UiStyle.medium());
        initBtn.setTextColor(UiStyle.ACCENT_TEXT);
        initBtn.setGravity(Gravity.CENTER);
        initBtn.setPadding(dp(14), dp(12), dp(14), dp(12));
        initBtn.setBackground(UiStyle.rippleRounded(this, UiStyle.ACCENT_SOFT, 14, UiStyle.ACCENT_STROKE, 1f, UiStyle.RIPPLE_ACCENT));
        initBtn.setClickable(true);
        UiStyle.applyPressScale(initBtn);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(MATCH, WRAP);
        blp.topMargin = dp(12);
        initBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                new Thread(new Runnable() {
                    @Override public void run() {
                        final String res = KbStore.ensureScaffold(SettingsActivity.this);
                        runOnUiThread(new Runnable() {
                            @Override public void run() {
                                try {
                                    JSONObject jo = new JSONObject(res);
                                    if (jo.optBoolean("ok", false)) {
                                        Toast.makeText(SettingsActivity.this,
                                                "知识库已就绪（新建 " + jo.optInt("created_files", 0) + " 个模板文件）\n"
                                                        + jo.optString("kb_root", ""),
                                                Toast.LENGTH_LONG).show();
                                    } else {
                                        Toast.makeText(SettingsActivity.this,
                                                "初始化失败：" + jo.optString("error", res), Toast.LENGTH_LONG).show();
                                    }
                                } catch (Throwable ignore) {
                                    Toast.makeText(SettingsActivity.this, res, Toast.LENGTH_LONG).show();
                                }
                            }
                        });
                    }
                }, "amoo-kb-init").start();
            }
        });
        card.addView(initBtn, blp);
        root.addView(card);
    }

    // ---------------------------------------------------------------- Card 2: Image & Search

    private void buildMediaAndSearchCard(LinearLayout root, JSONObject cfg) {
        LinearLayout card = card();
        mediaModeBadge = UiStyle.pillBadge(this, "自定义", UiStyle.ACCENT_TEXT, UiStyle.ACCENT_SOFT, UiStyle.ACCENT_STROKE);
        addSectionHeader(card, "生图与联网搜索", mediaModeBadge);

        addSwitchRow(card, "替换官方生图模型", "开启后画图走自定义生图接口；关闭即切回官方生图（不丢密钥）",
                Store.K_USE_CUSTOM_IMAGE, true, new Runnable() {
                    @Override public void run() { updateMediaVisibility(); refreshStatus(); }
                });

        imgFieldsBox = new LinearLayout(this);
        imgFieldsBox.setOrientation(LinearLayout.VERTICAL);
        addField(imgFieldsBox, "生图模型", Store.K_IMAGE_MODEL, "如 gpt-image-2-1k", 0, false);
        addField(imgFieldsBox, "生图接口 Base URL", Store.K_IMAGE_BASE, "https://api.openai.com", 0, false);
        addField(imgFieldsBox, "生图 API Key", Store.K_IMAGE_KEY, "sk-…",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, true);
        card.addView(imgFieldsBox, new LinearLayout.LayoutParams(MATCH, WRAP));

        addDivider(card, 14);

        addSwitchRow(card, "启用 Tavily 联网搜索", "开启后查询新闻、价格或实时资料时调用 Tavily；关闭则不干预",
                Store.K_USE_CUSTOM_SEARCH, true, new Runnable() {
                    @Override public void run() { updateMediaVisibility(); refreshStatus(); }
                });

        searchFieldsBox = new LinearLayout(this);
        searchFieldsBox.setOrientation(LinearLayout.VERTICAL);
        addField(searchFieldsBox, "Tavily API Key", Store.K_SEARCH_KEY, "tvly-…",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, true);
        card.addView(searchFieldsBox, new LinearLayout.LayoutParams(MATCH, WRAP));

        // Action row: non-destructive official switch + optional clear keys
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(MATCH, WRAP);
        alp.topMargin = dp(16);

        officialToggleBtn = new TextView(this);
        officialToggleBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        officialToggleBtn.setTypeface(UiStyle.medium());
        officialToggleBtn.setGravity(Gravity.CENTER);
        officialToggleBtn.setPadding(dp(14), dp(12), dp(14), dp(12));
        officialToggleBtn.setClickable(true);
        UiStyle.applyPressScale(officialToggleBtn);
        officialToggleBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleOfficialMedia(); }
        });
        actions.addView(officialToggleBtn, new LinearLayout.LayoutParams(0, WRAP, 1f));

        TextView clearBtn = new TextView(this);
        clearBtn.setText("清空密钥");
        clearBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        clearBtn.setTypeface(UiStyle.medium());
        clearBtn.setTextColor(UiStyle.DANGER);
        clearBtn.setGravity(Gravity.CENTER);
        clearBtn.setPadding(dp(14), dp(12), dp(14), dp(12));
        clearBtn.setBackground(UiStyle.rippleRounded(this, UiStyle.DANGER_SOFT, 14, UiStyle.DANGER_STROKE, 1f));
        clearBtn.setClickable(true);
        UiStyle.applyPressScale(clearBtn);
        clearBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { confirmClearMediaKeys(); }
        });
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(WRAP, WRAP);
        clp.leftMargin = dp(10);
        actions.addView(clearBtn, clp);

        card.addView(actions, alp);
        root.addView(card);
    }

    private void toggleOfficialMedia() {
        JSONObject c = CfgClient.get(this);
        boolean anyCustom = Store.bool(c, Store.K_USE_CUSTOM_IMAGE, true)
                || Store.bool(c, Store.K_USE_CUSTOM_SEARCH, true);
        String next = anyCustom ? "false" : "true";
        CfgClient.set(this, Store.K_USE_CUSTOM_IMAGE, next);
        CfgClient.set(this, Store.K_USE_CUSTOM_SEARCH, next);
        HookBridge.invalidate();
        refreshAll();
        Toast.makeText(this, anyCustom
                ? "已一键切回官方默认（已保留密钥，随时可恢复）"
                : "已恢复自定义生图与联网搜索", Toast.LENGTH_SHORT).show();
    }

    private void confirmClearMediaKeys() {
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("清空生图与搜索配置？")
                .setMessage("会清空生图模型、接口地址、生图 Key 与 Tavily Key，并切回官方默认。")
                .setNegativeButton("取消", null)
                .setPositiveButton("清空", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        CfgClient.set(SettingsActivity.this, Store.K_IMAGE_MODEL, "");
                        CfgClient.set(SettingsActivity.this, Store.K_IMAGE_BASE, "");
                        CfgClient.set(SettingsActivity.this, Store.K_IMAGE_KEY, "");
                        CfgClient.set(SettingsActivity.this, Store.K_SEARCH_KEY, "");
                        CfgClient.set(SettingsActivity.this, Store.K_USE_CUSTOM_IMAGE, "false");
                        CfgClient.set(SettingsActivity.this, Store.K_USE_CUSTOM_SEARCH, "false");
                        HookBridge.invalidate();
                        refreshAll();
                        Toast.makeText(SettingsActivity.this, "已清空并切回官方", Toast.LENGTH_SHORT).show();
                    }
                }).show();
    }

    // ---------------------------------------------------------------- Card 3: Audit

    private void buildAuditCard(LinearLayout root, JSONObject cfg) {
        LinearLayout card = card();
        addSectionHeader(card, "审查与请求控制", null);
        addSwitchRow(card, "关闭云审查", "跳过云端内容审核拦截（默认关闭）", Store.K_AUDIT_OFF, false, null);
        addDivider(card, 2);
        addSwitchRow(card, "关闭敏感词改写", "保留原始提问，不触发内置敏感词表替换（默认关闭）", Store.K_TERMS_OFF, false, null);
        addDivider(card, 2);
        addSwitchRow(card, "注入 thinkingLevel", "在请求元数据中附带当前推理档位（实验项）", Store.K_INJECT_LEVEL, false, null);
        root.addView(card);
    }

    // ---------------------------------------------------------------- Card 4: Third-Party API

    private void buildThirdPartyCard(LinearLayout root, JSONObject cfg) {
        LinearLayout card = card();
        routeModeBadge = UiStyle.pillBadge(this, "官方", UiStyle.TEXT_SECONDARY, UiStyle.BG_CARD_ALT, UiStyle.STROKE_CARD);
        addSectionHeader(card, "第三方对话 API", routeModeBadge);

        addSwitchRow(card, "启用第三方对话路由", "开启后在聊天胶囊选择具体模型即走下方 API；选 auto 时走官方 Amoo（实时生效）",
                Store.K_CHAT_ROUTE, false, new Runnable() {
                    @Override public void run() { refreshStatus(); }
                });
        addDivider(card, 10);

        addField(card, "Provider", Store.K_PROVIDER, "如 openai / deepseek / custom", 0, false);
        addField(card, "Base URL", Store.K_BASE_URL, "https://api.example.com/v1", 0, false);
        addField(card, "默认模型", Store.K_THIRD_MODEL, "如 deepseek-pro", 0, false);
        addField(card, "API Key", Store.K_API_KEY, "sk-…",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, true);
        addField(card, "Coze 中转端点", Store.K_COZE_BASE, "http://127.0.0.1:9100/", 0, false);

        addNote(card, "auto 永远走官方 Amoo；选定自定义模型时经本地中转转发到上面的 OpenAI 兼容 API。");
        root.addView(card);
    }

    // ---------------------------------------------------------------- Card 4b: Third-party Bot bridge

    private void buildBotCard(LinearLayout root, JSONObject cfg) {
        LinearLayout card = card();
        botUnreadBadge = UiStyle.pillBadge(this, "0 未读", UiStyle.TEXT_MUTED, UiStyle.BG_CARD_ALT, UiStyle.STROKE_CARD);
        addSectionHeader(card, "第三方 Bot 接入（Orca 桥接）", botUnreadBadge);
        addSwitchRow(card, "启用 Bot 接入", "开启后通过 PC 侧 orca-amoo-bridge 接收/发送 Orca bot 会话消息（后台长轮询 + 系统通知）",
                Store.K_BOT_ENABLED, false, new Runnable() {
                    @Override public void run() {
                        JSONObject cur = CfgClient.get(SettingsActivity.this);
                        if (Store.bool(cur, Store.K_BOT_ENABLED, false)) {
                            ensureNotifyPermission();
                            BotConnector.startLoop(SettingsActivity.this);
                        } else {
                            BotConnector.stopLoop();
                            BotNotifier.cancelAll(SettingsActivity.this, BotConnector.loadStore(getApplicationContext()));
                        }
                        refreshBotStatus();
                    }
                });
        addDivider(card, 10);
        addField(card, "桥接地址（Bot Base URL）", Store.K_BOT_BASE_URL, "http://<PC局域网IP>:19200", 0, false);
        addField(card, "桥接令牌（Bot Token）", Store.K_BOT_TOKEN, "bridge_config.json 中的 token",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, true);
        addField(card, "监听 Bot 名称（逗号分隔，留空=全部）", Store.K_BOT_NAMES, "如 my_bot", 0, false);
        addField(card, "长轮询等待秒数（0-25）", Store.K_BOT_POLL_SEC, "15", 0, false);
        addDivider(card, 8);
        addSwitchRow(card, "接收系统通知", "新 bot 消息以高优先级通知（通道 amoo_bot）送达；Android 13+ 需授予通知权限",
                Store.K_BOT_NOTIFY, true, new Runnable() {
                    @Override public void run() {
                        if (Store.bool(CfgClient.get(SettingsActivity.this), Store.K_BOT_NOTIFY, true)) ensureNotifyPermission();
                    }
                });
        addSwitchRow(card, "通知显示消息预览", "关闭时锁屏/通知栏仅显示「收到新消息」（VISIBILITY_PRIVATE + 锁屏脱敏）",
                Store.K_BOT_NOTIFY_PREVIEW, false, null);

        botStatusLine = new TextView(this);
        botStatusLine.setTextColor(UiStyle.TEXT_MUTED);
        botStatusLine.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        botStatusLine.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        stlp.topMargin = dp(10);
        card.addView(botStatusLine, stlp);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams brlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        brlp.topMargin = dp(12);

        TextView testBtn = botBtn("测试连接（/ping + 鉴权）", true);
        testBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                new Thread(new Runnable() {
                    @Override public void run() {
                        final String res = BotConnector.testConnection(SettingsActivity.this);
                        runOnUiThread(new Runnable() {
                            @Override public void run() {
                                try {
                                    JSONObject jo = new JSONObject(res);
                                    if (jo.optBoolean("ok", false)) {
                                        JSONArray bots = jo.optJSONArray("bots");
                                        StringBuilder names = new StringBuilder();
                                        if (bots != null) {
                                            for (int i = 0; i < bots.length(); i++) {
                                                if (i > 0) names.append("、");
                                                names.append(bots.optString(i));
                                            }
                                        }
                                        Toast.makeText(SettingsActivity.this,
                                                "连接成功：" + jo.optString("service", "bridge") + " v" + jo.optString("version", "")
                                                        + "\nBots(" + (bots == null ? 0 : bots.length()) + ")：" + names
                                                        + "\n会话数：" + jo.optInt("chats", 0),
                                                Toast.LENGTH_LONG).show();
                                    } else {
                                        Toast.makeText(SettingsActivity.this,
                                                "连接失败：" + jo.optString("error", res), Toast.LENGTH_LONG).show();
                                    }
                                } catch (Throwable ignore) {
                                    Toast.makeText(SettingsActivity.this, res, Toast.LENGTH_LONG).show();
                                }
                            }
                        });
                    }
                }, "amoo-bot-test").start();
            }
        });
        btnRow.addView(testBtn, botBtnLp(false));

        // Open the native virtual Bot session inside Amoo: issue a one-shot launch token and start
        // Amoo's fixed trampoline Activity (BotLauncher/BotLaunch); the Amoo hook consumes the token
        // via ConfigProvider and calls BotNativeSession.open(). Never opens the legacy BotChatActivity.
        TextView openBtn = botBtn("打开 Bot 会话", false);
        openBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean ok = BotLauncher.openNative(SettingsActivity.this, "");
                if (!ok) {
                    Toast.makeText(SettingsActivity.this, "无法唤起 Amoo 原生会话（请确认 Amoo 已安装并启用模块）", Toast.LENGTH_LONG).show();
                }
            }
        });
        btnRow.addView(openBtn, botBtnLp(true));
        card.addView(btnRow, brlp);

        LinearLayout btnRow2 = new LinearLayout(this);
        btnRow2.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams brlp2 = new LinearLayout.LayoutParams(MATCH, WRAP);
        brlp2.topMargin = dp(8);

        TextView notifyBtn = botBtn("发送测试通知", false);
        notifyBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!BotNotifier.hasPermission(SettingsActivity.this)) {
                    ensureNotifyPermission();
                    Toast.makeText(SettingsActivity.this, "请先允许通知权限，再点一次测试", Toast.LENGTH_LONG).show();
                    return;
                }
                String r = BotNotifier.showTestNotification(SettingsActivity.this, CfgClient.get(SettingsActivity.this));
                Toast.makeText(SettingsActivity.this, r, Toast.LENGTH_SHORT).show();
            }
        });
        btnRow2.addView(notifyBtn, botBtnLp(false));

        TextView permBtn = botBtn("通知权限状态", false);
        permBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean p = BotNotifier.hasPermission(SettingsActivity.this);
                Toast.makeText(SettingsActivity.this, p ? "通知权限已授予" : "通知权限未授予（Android 13+ 需运行时允许）", Toast.LENGTH_SHORT).show();
                if (!p) ensureNotifyPermission();
            }
        });
        btnRow2.addView(permBtn, botBtnLp(true));
        card.addView(btnRow2, brlp2);

        addNote(card, "PC 桥默认只监听回环/局域网地址（不建隧道/端口转发）；PC 侧桥脚本需另行部署（接口：/ping、/bot/events、/bot/send、/bot/ask_reply）。\nBot 只做远程消息连接：入站文本仅展示/通知，不参与本机命令、工具调用或 Agent 调度；侧栏、输入面板、通知点击与本按钮都会打开 Amoo 原生会话层内嵌的虚拟 Bot 会话（不切换全局模型，也不再打开旧版独立查看器）。");
        root.addView(card);
    }

    private LinearLayout.LayoutParams botBtnLp(boolean second) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, WRAP, 1f);
        if (second) lp.leftMargin = dp(8);
        return lp;
    }

    private TextView botBtn(String text, boolean accent) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        tv.setTypeface(UiStyle.medium());
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setTextColor(accent ? UiStyle.ACCENT_TEXT : UiStyle.TEXT_PRIMARY);
        tv.setPadding(dp(10), dp(11), dp(10), dp(11));
        tv.setBackground(UiStyle.rippleRounded(this,
                accent ? UiStyle.ACCENT_SOFT : UiStyle.BG_CARD_ALT, 14,
                accent ? UiStyle.ACCENT_STROKE : UiStyle.STROKE_CARD, 1f,
                accent ? UiStyle.RIPPLE_ACCENT : UiStyle.RIPPLE_LIGHT));
        tv.setClickable(true);
        UiStyle.applyPressScale(tv);
        return tv;
    }

    /** Android 13+ runtime POST_NOTIFICATIONS request (for bot notifications). */
    private void ensureNotifyPermission() {
        try {
            if (Build.VERSION.SDK_INT >= 33 && !BotNotifier.hasPermission(this)) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, BotNotifier.REQ_POST_NOTIFICATIONS);
            }
        } catch (Throwable ignore) { }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == BotNotifier.REQ_POST_NOTIFICATIONS) {
            boolean ok = grantResults != null && grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            Toast.makeText(this, ok ? "已授予通知权限" : "未授予通知权限：bot 消息仍会进入 Bot 会话，但不会弹出系统通知",
                    Toast.LENGTH_LONG).show();
            refreshBotStatus();
        }
    }

    private void refreshBotStatus() {
        try {
            JSONObject cfg = CfgClient.get(this);
            JSONObject store = BotConnector.loadStore(getApplicationContext());
            int unread = BotStore.totalUnread(store);
            if (botUnreadBadge != null) {
                botUnreadBadge.setText(unread > 99 ? "99+ 未读" : (unread + " 未读"));
                botUnreadBadge.setTextColor(unread > 0 ? UiStyle.ACCENT_DARK : UiStyle.TEXT_MUTED);
                botUnreadBadge.setBackground(UiStyle.rounded(this,
                        unread > 0 ? UiStyle.ACCENT : UiStyle.BG_CARD_ALT, 99,
                        unread > 0 ? UiStyle.ACCENT : UiStyle.STROKE_CARD, 0.8f));
            }
            if (botStatusLine != null) {
                boolean enabled = Store.bool(cfg, Store.K_BOT_ENABLED, false);
                boolean notifyPerm = BotNotifier.hasPermission(this);
                long lastPoll = store.optLong("lastPollTs", 0L);
                String err = store.optString("lastError", "");
                String pollTxt;
                if (lastPoll <= 0L) pollTxt = "尚未拉取";
                else pollTxt = ((System.currentTimeMillis() - lastPoll) / 1000L) + "s 前拉取";
                int chats = 0;
                try { chats = store.optJSONObject("chats") == null ? 0 : store.optJSONObject("chats").length(); } catch (Throwable ignore) { }
                botStatusLine.setText("状态：" + (enabled ? "已启用" : "未启用")
                        + " · 会话 " + chats + " · 游标 #" + BotStore.cursorOf(store)
                        + " · " + pollTxt
                        + (err.isEmpty() ? "" : (" · 错误：" + err))
                        + "\n通知权限：" + (notifyPerm ? "已授予" : "未授予（Android 13+ 需允许）")
                        + " · 通知开关：" + (Store.bool(cfg, Store.K_BOT_NOTIFY, true) ? "开" : "关")
                        + " · 预览：" + (Store.bool(cfg, Store.K_BOT_NOTIFY_PREVIEW, false) ? "显示正文" : "隐藏"));
            }
        } catch (Throwable ignore) { }
    }

    // ---------------------------------------------------------------- Card 5: Collapsible Lab & VS

    private void buildLabAccordionCard(LinearLayout root, JSONObject cfg) {
        LinearLayout card = card();
        card.setPadding(0, 0, 0, 0);
        UiStyle.clipRounded(card, UiStyle.dpf(this, 22));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(18), dp(16), dp(18), dp(16));
        head.setBackground(UiStyle.rippleRounded(this, 0x00000000, 0, 0, 0));
        head.setClickable(true);
        head.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                labExpanded = !labExpanded;
                updateLabAccordion();
            }
        });

        View bar = new View(this);
        bar.setBackground(UiStyle.rounded(this, UiStyle.TEXT_MUTED, 2, 0, 0));
        head.addView(bar, new LinearLayout.LayoutParams(dp(3), dp(14)));

        LinearLayout hTexts = new LinearLayout(this);
        hTexts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams htlp = new LinearLayout.LayoutParams(0, WRAP, 1f);
        htlp.leftMargin = dp(10);

        TextView title = new TextView(this);
        title.setText("高级与实验功能");
        title.setTextColor(UiStyle.TEXT_PRIMARY);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        title.setTypeface(UiStyle.medium());
        hTexts.addView(title);

        TextView sub = new TextView(this);
        sub.setText("虚拟屏控制面 · 网络取证 · Ability 投屏");
        sub.setTextColor(UiStyle.TEXT_MUTED);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        hTexts.addView(sub);
        head.addView(hTexts, htlp);

        labCountBadge = UiStyle.pillBadge(this, "0 项已开", UiStyle.TEXT_SECONDARY, UiStyle.BG_CARD_ALT, UiStyle.STROKE_CARD);
        head.addView(labCountBadge);

        labChevron = new ImageView(this);
        labChevron.setImageDrawable(UiStyle.icon(this, UiStyle.ICON_CHEVRON_DOWN, UiStyle.TEXT_SECONDARY, 16));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(16), dp(16));
        clp.leftMargin = dp(8);
        head.addView(labChevron, clp);

        card.addView(head, new LinearLayout.LayoutParams(MATCH, WRAP));

        labBody = new LinearLayout(this);
        labBody.setOrientation(LinearLayout.VERTICAL);
        labBody.setPadding(dp(18), 0, dp(18), dp(16));
        labBody.setVisibility(View.GONE);

        addDivider(labBody, 0);
        addSwitchRow(labBody, "虚拟屏本机控制面", "单包内置无障碍守护 + 零轮询省电待机，开机/打开 Amoo 自动就绪（仅运行虚屏时显示通知）",
                Store.K_VS_SERVER, false, new Runnable() { @Override public void run() { VsServer.install(getApplicationContext()); refreshStatus(); } });
        addDivider(labBody, 2);
        addSwitchRow(labBody, "高权限命令行（Root + Termux 工具链）", "默认关闭：开启后 sys_cmd / net_capture 才直跑 Root 与 Termux 工具链（仍硬拦破坏分区/刷机并保留完整审计）；关闭时走非 Root 沙箱",
                Store.K_ROOT_CMD, false, new Runnable() { @Override public void run() { refreshStatus(); } });
        addDivider(labBody, 2);
        addSwitchRow(labBody, "关闭虚拟屏时杀掉应用进程", "关=仅关闭虚拟屏与悬浮标并保留应用进程；开=同步 force-stop 结束应用",
                Store.K_CLOSE_KILL_APP, false, new Runnable() { @Override public void run() { refreshStatus(); } });
        addDivider(labBody, 2);
        addSwitchRow(labBody, "网络取证探针", "记录 REST / WebSocket 帧到 amoo_net.log，日常建议关闭",
                Store.K_NET_PROBE, false, new Runnable() { @Override public void run() { refreshStatus(); } });
        addDivider(labBody, 2);
        addSwitchRow(labBody, "Ability 投屏试验", "开启后长按聊天胶囊可打开系统 GUI 任务投屏实验面板",
                Store.K_VD_LAB, false, new Runnable() { @Override public void run() { refreshStatus(); } });

        // Side-by-side compact numeric fields
        LinearLayout numRow = new LinearLayout(this);
        numRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout col1 = new LinearLayout(this);
        col1.setOrientation(LinearLayout.VERTICAL);
        addField(col1, "GUI taskType", Store.K_VD_GUI_TYPE, "默认 1", InputType.TYPE_CLASS_NUMBER, false);
        LinearLayout col2 = new LinearLayout(this);
        col2.setOrientation(LinearLayout.VERTICAL);
        addField(col2, "startMode", Store.K_VD_START_MODE, "默认 0", InputType.TYPE_CLASS_NUMBER, false);

        LinearLayout.LayoutParams c1lp = new LinearLayout.LayoutParams(0, WRAP, 1f);
        c1lp.rightMargin = dp(6);
        LinearLayout.LayoutParams c2lp = new LinearLayout.LayoutParams(0, WRAP, 1f);
        c2lp.leftMargin = dp(6);
        numRow.addView(col1, c1lp);
        numRow.addView(col2, c2lp);
        labBody.addView(numRow, new LinearLayout.LayoutParams(MATCH, WRAP));

        addNote(labBody, "控制面支持 create / launch / see / tap / swipe / key / type / pinch / close。");
        card.addView(labBody, new LinearLayout.LayoutParams(MATCH, WRAP));
        root.addView(card);
    }

    private void updateLabAccordion() {
        if (labBody != null) labBody.setVisibility(labExpanded ? View.VISIBLE : View.GONE);
        if (labChevron != null) {
            labChevron.setImageDrawable(UiStyle.icon(this,
                    labExpanded ? UiStyle.ICON_CHEVRON_UP : UiStyle.ICON_CHEVRON_DOWN,
                    UiStyle.TEXT_SECONDARY, 16));
        }
    }

    private void buildFooter(LinearLayout root) {
        TextView footer = new TextView(this);
        footer.setText("仅对 com.stepos.ailauncher 生效 · 所有设置即时保存");
        footer.setTextColor(UiStyle.TEXT_MUTED);
        footer.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        footer.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(MATCH, WRAP);
        flp.topMargin = dp(6);
        root.addView(footer, flp);
    }

    // ---------------------------------------------------------------- Live Refresh

    private void refreshAll() {
        try {
            syncing = true;
            JSONObject c = CfgClient.get(this);
            for (int i = 0; i < switchBindings.size(); i++) {
                SwitchBinding sb = switchBindings.get(i);
                boolean want = Store.bool(c, sb.key, sb.def);
                if (sb.sw.isChecked() != want) sb.sw.setChecked(want);
            }
            for (int i = 0; i < fieldBindings.size(); i++) {
                FieldBinding fb = fieldBindings.get(i);
                String want = Store.str(c, fb.key, "");
                if (!fb.edit.hasFocus() && !want.equals(fb.edit.getText().toString())) {
                    fb.edit.setText(want);
                }
                updateKeyBadge(fb.badge, want);
            }
            syncing = false;
            updateMediaVisibility();
            updateAiReviewVisibility();
            refreshStatus();
            refreshBotStatus();
        } catch (Throwable ignore) {
            syncing = false;
        }
    }

    private void updateMediaVisibility() {
        JSONObject c = CfgClient.get(this);
        boolean useImg = Store.bool(c, Store.K_USE_CUSTOM_IMAGE, true);
        boolean useSearch = Store.bool(c, Store.K_USE_CUSTOM_SEARCH, true);
        if (imgFieldsBox != null) imgFieldsBox.setVisibility(useImg ? View.VISIBLE : View.GONE);
        if (searchFieldsBox != null) searchFieldsBox.setVisibility(useSearch ? View.VISIBLE : View.GONE);
    }

    private void refreshStatus() {
        try {
            JSONObject c = CfgClient.get(this);
            String m = InputUi.modelLabel(c);
            String lv = InputUi.levelLabel(c);
            if (modelNameView != null) modelNameView.setText("auto".equals(m) ? "官方 auto" : m);
            if (levelBadgeView != null) {
                boolean isMax = "Max".equals(lv);
                boolean active = !"即时".equals(lv);
                levelBadgeView.setText("推理 · " + lv);
                levelBadgeView.setTextColor(isMax ? 0xFFFFD08A : (active ? UiStyle.ACCENT_TEXT : UiStyle.TEXT_SECONDARY));
                levelBadgeView.setBackground(UiStyle.rounded(this,
                        isMax ? 0x2AFFC46B : (active ? UiStyle.ACCENT_SOFT : UiStyle.BG_INPUT), 99,
                        isMax ? 0x70FFC46B : (active ? UiStyle.ACCENT_STROKE : UiStyle.STROKE_CARD), 0.9f));
            }

            if (permBadgeView != null) {
                String pm = PermissionGate.normalizeMode(Store.str(c, Store.K_PERM_MODE, PermissionGate.MODE_AUTO_REVIEW));
                boolean aiRev = PermissionGate.MODE_AUTO_REVIEW.equals(pm) && Store.bool(c, Store.K_AI_REVIEW_ON, false);
                permBadgeView.setText(aiRev ? "替我批准 · AI" : PermissionGate.modeLabel(pm));
                int col = PermissionGate.MODE_ASK.equals(pm) ? 0xFFFFB74D
                        : (PermissionGate.MODE_ACCEPT_EDITS.equals(pm) ? 0xFF64B5F6
                        : (PermissionGate.MODE_FULL_ACCESS.equals(pm) ? 0xFFFF6B6B : UiStyle.ACCENT_TEXT));
                permBadgeView.setTextColor(col);
                permBadgeView.setBackground(UiStyle.rounded(this, UiStyle.BG_INPUT, 99, UiStyle.STROKE_CARD, 0.8f));
            }

            if (aiReviewBadge != null) {
                boolean aiOn = Store.bool(c, Store.K_AI_REVIEW_ON, false);
                AiReviewer.ReviewConfig rc = AiReviewer.resolveConfig(c);
                aiReviewBadge.setText(aiOn ? (rc.isReady() ? ("AI 审批 · " + rc.model) : "AI 未配接口") : "本地规则");
                aiReviewBadge.setTextColor(aiOn ? (rc.isReady() ? UiStyle.SUCCESS : 0xFFFFB74D) : UiStyle.TEXT_SECONDARY);
                aiReviewBadge.setBackground(UiStyle.rounded(this,
                        aiOn ? (rc.isReady() ? UiStyle.SUCCESS_SOFT : 0x26FFB74D) : UiStyle.BG_CARD_ALT, 99,
                        aiOn ? (rc.isReady() ? UiStyle.SUCCESS_STROKE : 0x55FFB74D) : UiStyle.STROKE_CARD, 0.8f));
            }
            if (aiScopeHighBtn != null && aiScopeAllBtn != null) {
                boolean allScope = AiReviewer.SCOPE_ALL_MUTATING.equals(
                        AiReviewer.normalizeScope(Store.str(c, Store.K_AI_REVIEW_SCOPE, AiReviewer.SCOPE_HIGH_RISK)));
                styleScopeChip(aiScopeHighBtn, !allScope);
                styleScopeChip(aiScopeAllBtn, allScope);
            }
            if (auditSummaryLine != null && auditSubLine != null) {
                try {
                    JSONObject sum = new JSONObject(AuditStore.summaryJson(this));
                    JSONObject td = sum.optJSONObject("today");
                    JSONObject tok = sum.optJSONObject("tokens");
                    JSONObject beh = sum.optJSONObject("behavior");
                    JSONObject cmds = sum.optJSONObject("commands");
                    long tdTok = td != null ? td.optLong("total_tokens", 0) : 0;
                    long tdAct = td != null ? td.optLong("actions", 0) : 0;
                    long tdCmd = td != null ? td.optLong("commands", 0) : 0;
                    long allTok = tok != null ? tok.optLong("total_tokens", 0) : 0;
                    long allAct = beh != null ? beh.optLong("actions_total", 0) : 0;
                    long allCmd = cmds != null ? cmds.optLong("total", 0) : 0;
                    auditSummaryLine.setText("今日 " + tdTok + " tokens · 行为 " + tdAct + " · 命令 " + tdCmd);
                    auditSubLine.setText("累计 " + allTok + " tokens · 行为 " + allAct + " · 命令 " + allCmd + " · 点按查看详情与溯源日志");
                } catch (Throwable ignore) { }
            }

            boolean routeOn = Store.bool(c, Store.K_CHAT_ROUTE, false);
            boolean usingCustomModel = routeOn && !"auto".equals(m);
            boolean imgOn = Store.isCustomImageReady(c);
            boolean searchOn = Store.isCustomSearchReady(c);

            setStatusChip(statusRouteDot, usingCustomModel ? "● 第三方模型" : "● 官方 auto",
                    usingCustomModel ? UiStyle.SUCCESS : UiStyle.ACCENT_TEXT);
            setStatusChip(statusImageDot, imgOn ? "● 自定义生图" : "○ 官方生图", imgOn ? UiStyle.ACCENT_TEXT : UiStyle.TEXT_MUTED);
            setStatusChip(statusSearchDot, searchOn ? "● 联网搜索" : "○ 搜索关闭", searchOn ? UiStyle.SUCCESS : UiStyle.TEXT_MUTED);

            boolean imgSwitchOn = Store.bool(c, Store.K_USE_CUSTOM_IMAGE, true);
            boolean searchSwitchOn = Store.bool(c, Store.K_USE_CUSTOM_SEARCH, true);
            boolean anyCustom = imgSwitchOn || searchSwitchOn;

            if (mediaModeBadge != null) {
                mediaModeBadge.setText(anyCustom ? "自定义" : "官方默认");
                mediaModeBadge.setTextColor(anyCustom ? UiStyle.ACCENT_TEXT : UiStyle.TEXT_SECONDARY);
                mediaModeBadge.setBackground(UiStyle.rounded(this,
                        anyCustom ? UiStyle.ACCENT_SOFT : UiStyle.BG_CARD_ALT, 99,
                        anyCustom ? UiStyle.ACCENT_STROKE : UiStyle.STROKE_CARD, 0.8f));
            }
            if (officialToggleBtn != null) {
                if (anyCustom) {
                    officialToggleBtn.setText("一键切回官方默认");
                    officialToggleBtn.setTextColor(UiStyle.ACCENT_TEXT);
                    officialToggleBtn.setBackground(UiStyle.rippleRounded(this,
                            UiStyle.ACCENT_SOFT, 14, UiStyle.ACCENT_STROKE, 1f, UiStyle.RIPPLE_ACCENT));
                } else {
                    officialToggleBtn.setText("一键恢复自定义");
                    officialToggleBtn.setTextColor(UiStyle.ACCENT_DARK);
                    officialToggleBtn.setBackground(UiStyle.rippleRounded(this,
                            UiStyle.ACCENT, 14, 0, 0, UiStyle.RIPPLE_LIGHT));
                }
            }

            if (routeModeBadge != null) {
                routeModeBadge.setText(usingCustomModel ? "第三方" : (routeOn ? "待命·官方" : "官方"));
                routeModeBadge.setTextColor(usingCustomModel ? UiStyle.SUCCESS : UiStyle.TEXT_SECONDARY);
                routeModeBadge.setBackground(UiStyle.rounded(this,
                        usingCustomModel ? UiStyle.SUCCESS_SOFT : UiStyle.BG_CARD_ALT, 99,
                        usingCustomModel ? UiStyle.SUCCESS_STROKE : UiStyle.STROKE_CARD, 0.8f));
            }

            int labActive = 0;
            if (Store.bool(c, Store.K_VS_SERVER, false)) labActive++;
            if (Store.bool(c, Store.K_ROOT_CMD, false)) labActive++;
            if (Store.bool(c, Store.K_NET_PROBE, false)) labActive++;
            if (Store.bool(c, Store.K_VD_LAB, false)) labActive++;
            if (labCountBadge != null) {
                labCountBadge.setText(labActive > 0 ? (labActive + " 项已开") : "全部关闭");
                labCountBadge.setTextColor(labActive > 0 ? UiStyle.ACCENT_TEXT : UiStyle.TEXT_MUTED);
                labCountBadge.setBackground(UiStyle.rounded(this,
                        labActive > 0 ? UiStyle.ACCENT_SOFT : UiStyle.BG_CARD_ALT, 99,
                        labActive > 0 ? UiStyle.ACCENT_STROKE : UiStyle.STROKE_CARD, 0.8f));
            }
        } catch (Throwable ignore) { }
    }

    private void styleScopeChip(TextView tv, boolean active) {
        tv.setTextColor(active ? 0xFFFFFFFF : UiStyle.TEXT_SECONDARY);
        tv.setBackground(UiStyle.rippleRounded(this,
                active ? UiStyle.BG_GLASS_ACTIVE : 0x0CFFFFFF, 12,
                active ? 0x33FFFFFF : UiStyle.STROKE_CARD, 0.8f));
    }

    private void setStatusChip(TextView tv, String text, int color) {
        if (tv == null) return;
        tv.setText(text);
        tv.setTextColor(color);
    }

    private void updateKeyBadge(TextView badge, String val) {
        if (badge == null) return;
        boolean ok = val != null && !val.trim().isEmpty();
        badge.setText(ok ? "已配置" : "未填");
        badge.setTextColor(ok ? UiStyle.SUCCESS : UiStyle.TEXT_MUTED);
        badge.setBackground(UiStyle.rounded(this,
                ok ? UiStyle.SUCCESS_SOFT : UiStyle.BG_CARD_ALT, 99,
                ok ? UiStyle.SUCCESS_STROKE : UiStyle.STROKE_CARD, 0.8f));
    }

    // ---------------------------------------------------------------- UI Building Blocks

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiStyle.rounded(this, UiStyle.BG_CARD, 22, UiStyle.STROKE_CARD, 1f));
        card.setPadding(dp(18), dp(16), dp(18), dp(16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lp.bottomMargin = dp(14);
        card.setLayoutParams(lp);
        return card;
    }

    private void addSectionHeader(LinearLayout card, String titleText, View trailingBadge) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        View bar = new View(this);
        bar.setBackground(UiStyle.rounded(this, UiStyle.ACCENT, 2, 0, 0));
        row.addView(bar, new LinearLayout.LayoutParams(dp(3), dp(13)));

        TextView t = new TextView(this);
        t.setText(titleText);
        t.setTextColor(UiStyle.TEXT_PRIMARY);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        t.setTypeface(UiStyle.medium());
        t.setLetterSpacing(0.02f);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, WRAP, 1f);
        tlp.leftMargin = dp(9);
        row.addView(t, tlp);

        if (trailingBadge != null) row.addView(trailingBadge);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lp.bottomMargin = dp(12);
        card.addView(row, lp);
    }

    private void addDivider(LinearLayout parent, float vMarginDp) {
        View v = new View(this);
        v.setBackgroundColor(UiStyle.DIVIDER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, Math.max(1, dp(0.8f)));
        lp.topMargin = dp(vMarginDp);
        lp.bottomMargin = dp(vMarginDp);
        parent.addView(v, lp);
    }

    private void addNote(LinearLayout card, String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(UiStyle.TEXT_MUTED);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        t.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lp.topMargin = dp(10);
        card.addView(t, lp);
    }

    private void addSwitchRow(LinearLayout card, String title, String sub,
                              final String key, boolean def, final Runnable onChange) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(8), 0, dp(8));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(UiStyle.TEXT_PRIMARY);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        t.setTypeface(UiStyle.medium());
        texts.addView(t);

        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextColor(UiStyle.TEXT_SECONDARY);
        s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        s.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(MATCH, WRAP);
        slp.topMargin = dp(2);
        texts.addView(s, slp);

        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, WRAP, 1f);
        tlp.rightMargin = dp(14);
        row.addView(texts, tlp);

        final Switch sw = UiStyle.styledSwitch(this, Store.bool(CfgClient.get(this), key, def),
                new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                        if (syncing) return;
                        CfgClient.set(SettingsActivity.this, key, isChecked ? "true" : "false");
                        HookBridge.invalidate();
                        if (onChange != null) onChange.run();
                    }
                });
        row.addView(sw);
        row.setClickable(true);
        row.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sw.toggle(); }
        });

        switchBindings.add(new SwitchBinding(key, def, sw));
        card.addView(row, new LinearLayout.LayoutParams(MATCH, WRAP));
    }

    private void addField(LinearLayout parent, String label, final String key, String hint,
                          final int inputType, boolean secretToggle) {
        LinearLayout labelRow = new LinearLayout(this);
        labelRow.setOrientation(LinearLayout.HORIZONTAL);
        labelRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lrlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lrlp.topMargin = dp(12);

        TextView l = new TextView(this);
        l.setText(label);
        l.setTextColor(UiStyle.TEXT_SECONDARY);
        l.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        l.setTypeface(UiStyle.medium());
        labelRow.addView(l, new LinearLayout.LayoutParams(0, WRAP, 1f));

        final TextView badge = secretToggle
                ? UiStyle.pillBadge(this, "未填", UiStyle.TEXT_MUTED, UiStyle.BG_CARD_ALT, UiStyle.STROKE_CARD)
                : null;
        if (badge != null) labelRow.addView(badge);
        parent.addView(labelRow, lrlp);

        FrameLayout box = new FrameLayout(this);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(MATCH, WRAP);
        blp.topMargin = dp(6);

        final EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        et.setTextColor(UiStyle.TEXT_PRIMARY);
        et.setHintTextColor(UiStyle.TEXT_HINT);
        et.setHint(hint);
        et.setBackground(UiStyle.inputBg(this, 14));
        UiStyle.styleCursor(this, et);
        et.setPadding(dp(14), dp(12), secretToggle ? dp(46) : dp(14), dp(12));
        if (inputType != 0) et.setInputType(inputType);
        String init = Store.str(CfgClient.get(this), key, "");
        et.setText(init);
        updateKeyBadge(badge, init);

        et.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable s) {
                if (syncing) return;
                String val = s.toString();
                CfgClient.set(SettingsActivity.this, key, val);
                if (Store.K_BASE_URL.equals(key) || Store.K_API_KEY.equals(key)) ModelApi.clear();
                HookBridge.invalidate();
                updateKeyBadge(badge, val);
                refreshStatus();
                if (key.startsWith("bot_")) refreshBotStatus();
            }
        });
        box.addView(et, new FrameLayout.LayoutParams(MATCH, WRAP));

        if (secretToggle) {
            final boolean[] revealed = new boolean[]{false};
            final ImageView eye = new ImageView(this);
            eye.setScaleType(ImageView.ScaleType.CENTER);
            eye.setImageDrawable(UiStyle.icon(this, UiStyle.ICON_EYE_OFF, UiStyle.TEXT_MUTED, 18));
            eye.setBackground(UiStyle.rippleRounded(this, 0x00000000, 12, 0, 0));
            eye.setClickable(true);
            eye.setContentDescription("显示或隐藏密钥");
            eye.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    revealed[0] = !revealed[0];
                    int sel = et.getSelectionEnd();
                    et.setInputType(revealed[0]
                            ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
                            : (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD));
                    et.setTypeface(Typeface.DEFAULT);
                    if (sel >= 0 && sel <= et.length()) et.setSelection(sel);
                    eye.setImageDrawable(UiStyle.icon(SettingsActivity.this,
                            revealed[0] ? UiStyle.ICON_EYE_OPEN : UiStyle.ICON_EYE_OFF,
                            revealed[0] ? UiStyle.ACCENT_TEXT : UiStyle.TEXT_MUTED, 18));
                }
            });
            FrameLayout.LayoutParams elp = new FrameLayout.LayoutParams(dp(40), dp(40));
            elp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
            elp.rightMargin = dp(4);
            box.addView(eye, elp);
        }

        fieldBindings.add(new FieldBinding(key, et, badge));
        parent.addView(box, blp);
    }
}
