package com.lead.amoo;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.util.TypedValue;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.Surface;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;

final class InputUi {

    static final String PKG = "com.stepos.ailauncher";
    static final String TAG_PILL = "amoo_lsp_pill";

    /** Bot session entry: visible in the panel when bot integration is enabled; shows unread count. */
    static final String TAG_BOT_ENTRY_PREFIX = "amoo_lsp_bot_entry_";

    private static final String[] LEVEL_KEYS   = {"off", "low", "medium", "high", "max"};
    private static final String[] LEVEL_LABELS = {"即时", "标准", "高", "极高", "Max"};
    private static final String[] LEVEL_DESCS  = {
            "直接作答，响应最快，不展开深度思考",
            "适度思考与校验，速度与质量均衡",
            "深度分析问题并拆解步骤，适合中复杂任务",
            "高强度深度推理，适合多步研究与分析",
            "极限推理预算（Max），全力攻克最复杂难题"
    };

    private static final int[] CTX_PRESETS       = {16384, 32768, 65536, 131072};
    private static final String[] CTX_LABELS   = {"16K", "32K", "64K", "128K"};

    private static final String[] PERM_KEYS   = {
            PermissionGate.MODE_ASK,
            PermissionGate.MODE_ACCEPT_EDITS,
            PermissionGate.MODE_AUTO_REVIEW,
            PermissionGate.MODE_FULL_ACCESS
    };
    private static final String[] PERM_LABELS = {
            "请求批准",
            "接受编辑",
            "替我批准",
            "完全访问"
    };
    private static final String[] PERM_DESCS  = {
            "在执行尚未获准的编辑或命令前询问",
            "批准文件编辑，其余操作会询问",
            "代你审核批准请求",
            "编辑或运行命令前从不询问"
    };
    private static final int[] PERM_DOT_COLORS = {
            0xFFFFB74D, // ask: amber
            0xFF64B5F6, // accept_edits: blue
            0xFFF3A382, // auto_review: peach accent
            0xFFFF6B6B  // full_access: coral red
    };

    private static final int COL_MAX_TEXT   = 0xFFFFD8A6;
    private static final int COL_MAX_BG     = 0x22FFFFFF;
    private static final int COL_MAX_STROKE = 0x33FFFFFF;

    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP  = ViewGroup.LayoutParams.WRAP_CONTENT;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final List<WeakReference<TextView>> LIVE_PILLS = new ArrayList<WeakReference<TextView>>();
    private static final Set<View> FOCUS_HOOKED = Collections.newSetFromMap(new WeakHashMap<View, Boolean>());

    private InputUi() { }

    // ---------------------------------------------------------------- host injection

    static void onActivityResumed(final Activity a) {
        if (a == null) return;
        try {
            if (!PKG.equals(a.getPackageName())) return;
            if (!ensure(a)) retryActivity(a, 8);
        } catch (Throwable ignore) { }
    }

    /** 兼容 Activity 内与负一屏浮层窗口（LauncherAssistantOverlayWindow 等非 Activity 上下文）的 BaseInputView 挂载。 */
    static void onInputAttached(final ViewGroup baseInput) {
        if (baseInput == null) return;
        try {
            Context c = baseInput.getContext();
            if (c == null || !PKG.equals(c.getPackageName())) return;
            AskUserBridge.onInputAttached(baseInput);
            suppressOverlayFocusHighlight(baseInput);
            attachFocusSync(baseInput);
            if (!ensureInRoot(c, baseInput)) retryView(baseInput, 8);
        } catch (Throwable t) {
            HookBridge.log("InputUi.onInputAttached", t);
        }
    }

    private static volatile boolean sSwitchHlResolved;
    private static java.lang.reflect.Method sSwitchHlMethod;

    /**
     * 负一屏 ViewPager2 内部 RecyclerView 默认 focusableInTouchMode=true 且开启系统默认焦点高亮，
     * 冷启动/解锁处于非触控模式时会给整屏容器挂上 #1FFFFFFF RippleDrawable 遮罩并持续残留。
     * 关闭所有祖先容器的 defaultFocusHighlight，并在已高亮时刷新清除而不抢占 EditText 焦点。
     */
    static void suppressOverlayFocusHighlight(View start) {
        if (start == null || Build.VERSION.SDK_INT < 26) return;
        try {
            android.view.ViewParent p = start.getParent();
            int guard = 0;
            while (p instanceof View && guard++ < 24) {
                View cur = (View) p;
                if (!(cur instanceof EditText)) {
                    disableFocusHighlightOn(cur);
                    if (cur instanceof ViewGroup && cur.getClass().getName().endsWith("ViewPager2")) {
                        ViewGroup vg = (ViewGroup) cur;
                        for (int i = 0; i < vg.getChildCount(); i++) {
                            disableFocusHighlightOn(vg.getChildAt(i));
                        }
                    }
                }
                p = cur.getParent();
            }
        } catch (Throwable ignore) { }
    }

    private static void disableFocusHighlightOn(View v) {
        if (v == null || v instanceof EditText) return;
        try {
            v.setDefaultFocusHighlightEnabled(false);
            if (!v.isFocused()) return;
            if (!sSwitchHlResolved) {
                sSwitchHlResolved = true;
                try {
                    java.lang.reflect.Method m = View.class.getDeclaredMethod("switchDefaultFocusHighlight");
                    m.setAccessible(true);
                    sSwitchHlMethod = m;
                } catch (Throwable ignore) { }
            }
            if (sSwitchHlMethod != null) {
                sSwitchHlMethod.invoke(v);
            } else {
                v.clearFocus();
            }
            v.invalidate();
        } catch (Throwable ignore) { }
    }

    private static void attachFocusSync(final View root) {
        synchronized (FOCUS_HOOKED) {
            if (!FOCUS_HOOKED.add(root)) return;
        }
        try {
            root.getViewTreeObserver().addOnWindowFocusChangeListener(new ViewTreeObserver.OnWindowFocusChangeListener() {
                @Override public void onWindowFocusChanged(boolean hasFocus) {
                    if (!hasFocus) return;
                    try {
                        suppressOverlayFocusHighlight(root);
                        Context c = root.getContext();
                        if (c != null) updateAll(c);
                    } catch (Throwable ignore) { }
                }
            });
        } catch (Throwable ignore) { }
    }

    private static void retryActivity(final Activity a, final int left) {
        if (left <= 0) return;
        try {
            a.getWindow().getDecorView().postDelayed(new Runnable() {
                @Override public void run() {
                    try {
                        if (!ensure(a)) retryActivity(a, left - 1);
                    } catch (Throwable ignore) { }
                }
            }, 400);
        } catch (Throwable ignore) { }
    }

    private static void retryView(final ViewGroup root, final int left) {
        if (left <= 0) return;
        try {
            root.postDelayed(new Runnable() {
                @Override public void run() {
                    try {
                        Context c = root.getContext();
                        if (c != null && !ensureInRoot(c, root)) retryView(root, left - 1);
                    } catch (Throwable ignore) { }
                }
            }, 300);
        } catch (Throwable ignore) { }
    }

    private static boolean ensure(Activity a) {
        View decor = a.getWindow() != null ? a.getWindow().getDecorView() : null;
        if (decor instanceof ViewGroup) {
            return ensureInRoot(a, (ViewGroup) decor);
        }
        return false;
    }

    private static boolean ensureInRoot(Context c, ViewGroup searchRoot) {
        int id = c.getResources().getIdentifier("llInputMain", "id", PKG);
        if (id == 0) return false;
        List<ViewGroup> mains = new ArrayList<ViewGroup>();
        collectById(searchRoot, id, mains);
        if (mains.isEmpty()) return false;
        boolean any = false;
        for (int i = 0; i < mains.size(); i++) {
            if (injectForMain(c, mains.get(i))) any = true;
        }
        if (any) updateAll(c);
        return any;
    }

    private static void collectById(View v, int id, List<ViewGroup> out) {
        if (v == null) return;
        if (v.getId() == id && v instanceof ViewGroup) {
            out.add((ViewGroup) v);
            return;
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                collectById(vg.getChildAt(i), id, out);
            }
        }
    }

    private static boolean injectForMain(Context c, ViewGroup main) {
        LinearLayout rows = pillParent(main);
        if (rows == null) return false;
        TextView pill = (TextView) rows.findViewWithTag(TAG_PILL);
        if (pill == null) {
            View inputRow = main.getParent() == rows ? main : (View) main.getParent();
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(WRAP, WRAP);
            lp.gravity = Gravity.RIGHT;
            lp.bottomMargin = dp(c, 6);
            if (main.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams margins = (ViewGroup.MarginLayoutParams) main.getLayoutParams();
                lp.leftMargin = margins.leftMargin;
                lp.rightMargin = margins.rightMargin;
            }
            pill = buildPill(c);
            if (rows.getOrientation() != LinearLayout.VERTICAL) rows.setOrientation(LinearLayout.VERTICAL);
            rows.setClipChildren(false);
            rows.setClipToPadding(false);
            rows.addView(pill, rows.indexOfChild(inputRow), lp);
            if (inputRow != main) alignFloatPill(c, rows, (ViewGroup) inputRow, main, pill);
        }
        registerPill(pill);
        return true;
    }

    private static void registerPill(TextView pill) {
        if (pill == null) return;
        synchronized (LIVE_PILLS) {
            Iterator<WeakReference<TextView>> it = LIVE_PILLS.iterator();
            while (it.hasNext()) {
                TextView existing = it.next().get();
                if (existing == null) it.remove();
                else if (existing == pill) return;
            }
            LIVE_PILLS.add(new WeakReference<TextView>(pill));
        }
    }

    /**
     * 浮窗（负一屏）输入容器顶部自带空白槽（语音提示未显示时约 12dp）。
     * 通过调整 bottomMargin 吃掉该空白槽而不是撑高外层容器，避免推高负一屏底部渐变遮罩及压到 ^ 按钮。
     */
    private static void alignFloatPill(final Context c, final LinearLayout rows, final ViewGroup root,
                                       final View main, final TextView pill) {
        final int gapPx = dp(c, 6);
        rows.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b,
                                                 int oldL, int oldT, int oldR, int oldB) {
                boolean hasVisibleSibling = false;
                for (int i = 0; i < root.getChildCount(); i++) {
                    View child = root.getChildAt(i);
                    if (child != main && child.getVisibility() == View.VISIBLE) {
                        hasVisibleSibling = true;
                        break;
                    }
                }
                int wantBottom = hasVisibleSibling ? gapPx : (gapPx - Math.max(0, main.getTop()));
                ViewGroup.LayoutParams raw = pill.getLayoutParams();
                if (raw instanceof LinearLayout.LayoutParams) {
                    final LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) raw;
                    if (lp.bottomMargin != wantBottom) {
                        lp.bottomMargin = wantBottom;
                        pill.post(new Runnable() {
                            @Override public void run() { pill.setLayoutParams(lp); }
                        });
                    }
                }
                if (pill.getTranslationY() != 0f) pill.setTranslationY(0f);
            }
        });
    }

    private static LinearLayout pillParent(ViewGroup main) {
        if (main == null || !(main.getParent() instanceof ViewGroup)) return null;
        ViewGroup root = (ViewGroup) main.getParent();
        if (root instanceof LinearLayout && ((LinearLayout) root).getOrientation() == LinearLayout.VERTICAL) {
            return (LinearLayout) root;
        }
        if (!(root.getParent() instanceof LinearLayout)) return null;
        LinearLayout rows = (LinearLayout) root.getParent();
        for (Class<?> type = rows.getClass(); type != null; type = type.getSuperclass()) {
            if ("com.stepos.ailauncher.chat.view.BaseInputView".equals(type.getName())) {
                return rows.getOrientation() == LinearLayout.VERTICAL || rows.getChildCount() == 1
                        ? rows : null;
            }
        }
        return null;
    }

    private static int dp(Context c, float v) {
        return UiStyle.dp(c, v);
    }

    private static Activity findActivity(Context c) {
        while (c instanceof ContextWrapper) {
            if (c instanceof Activity) return (Activity) c;
            c = ((ContextWrapper) c).getBaseContext();
        }
        return null;
    }

    private static Context dialogContext(Context c) {
        Activity act = findActivity(c);
        if (act != null) return act;
        return new ContextThemeWrapper(c.getApplicationContext(), android.R.style.Theme_Material_NoActionBar);
    }

    private static TextView buildPill(final Context c) {
        TextView tv = new TextView(c);
        tv.setTag(TAG_PILL);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tv.setTextColor(UiStyle.TEXT_PRIMARY);
        tv.setTypeface(UiStyle.medium());
        tv.setIncludeFontPadding(false);
        tv.setGravity(Gravity.CENTER_VERTICAL);
        tv.setBackground(UiStyle.rippleRounded(c, UiStyle.BG_PILL, 99, 0x1EFFFFFF, 0.8f));
        tv.setPadding(dp(c, 11), dp(c, 5.5f), dp(c, 10), dp(c, 5.5f));
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setClickable(true);
        UiStyle.applyPressScale(tv);
        tv.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showPanel(v.getContext(), v, null); }
        });
        tv.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) {
                try {
                    if (Store.bool(CfgClient.get(v.getContext()), Store.K_VD_LAB, false)) {
                        showLab(v.getContext());
                        return true;
                    }
                } catch (Throwable ignore) { }
                return false;
            }
        });
        return tv;
    }

    static void update(Activity a) {
        if (a != null) updateAll(a);
    }

    static void updateAll(Context c) {
        if (c == null) return;
        try {
            JSONObject cfg = CfgClient.get(c);
            CharSequence formatted = formatPillText(cfg);
            synchronized (LIVE_PILLS) {
                Iterator<WeakReference<TextView>> it = LIVE_PILLS.iterator();
                while (it.hasNext()) {
                    TextView pill = it.next().get();
                    if (pill == null) {
                        it.remove();
                    } else {
                        pill.setText(formatted);
                    }
                }
            }
        } catch (Throwable ignore) { }
    }

    private static CharSequence formatPillText(JSONObject c) {
        String model = modelLabel(c);
        String level = levelLabel(c);
        boolean isMax = "Max".equals(level);
        boolean customOrActive = !"auto".equals(model) || !"即时".equals(level);

        SpannableStringBuilder sb = new SpannableStringBuilder();
        int dotStart = sb.length();
        sb.append("● ");
        sb.setSpan(new ForegroundColorSpan(isMax ? COL_MAX_TEXT : (customOrActive ? UiStyle.ACCENT : UiStyle.TEXT_MUTED)),
                dotStart, dotStart + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new RelativeSizeSpan(0.72f),
                dotStart, dotStart + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);

        int mStart = sb.length();
        sb.append(model);
        sb.setSpan(new ForegroundColorSpan(UiStyle.TEXT_PRIMARY),
                mStart, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);

        int sepStart = sb.length();
        sb.append(" · ");
        sb.setSpan(new ForegroundColorSpan(UiStyle.TEXT_MUTED),
                sepStart, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);

        int lvStart = sb.length();
        sb.append(level);
        int lvColor = isMax ? UiStyle.TEXT_PRIMARY : (!"即时".equals(level) ? 0xD9FFFFFF : UiStyle.TEXT_SECONDARY);
        sb.setSpan(new ForegroundColorSpan(lvColor),
                lvStart, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);

        int chStart = sb.length();
        sb.append(" ›");
        sb.setSpan(new ForegroundColorSpan(UiStyle.TEXT_SECONDARY),
                chStart, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);

        return sb;
    }

    // ---------------------------------------------------------------- labels / values

    static String modelLabel(JSONObject c) {
        String m = Store.str(c, Store.K_MODEL, "");
        if (m.length() == 0) return "auto";
        return m.length() > 18 ? m.substring(0, 18) + "…" : m;
    }

    static String imageModelLabel(JSONObject c) {
        String m = Store.str(c, Store.K_IMAGE_MODEL, "");
        return m.length() == 0 ? "默认" : m;
    }

    static String levelLabel(JSONObject c) {
        String k = Store.str(c, Store.K_THINK, "follow");
        if ("low".equals(k)) return "标准";
        if ("medium".equals(k)) return "高";
        if ("high".equals(k)) return "极高";
        if ("max".equals(k)) return "Max";
        return "即时";
    }

    private static int progressOf(JSONObject c) {
        String k = Store.str(c, Store.K_THINK, "follow");
        if ("low".equals(k)) return 1;
        if ("medium".equals(k)) return 2;
        if ("high".equals(k)) return 3;
        if ("max".equals(k)) return 4;
        return 0;
    }

    // ---------------------------------------------------------------- bottom sheet

    /** Opens the native virtual Bot session inside Amoo (never the legacy standalone BotChatActivity). */
    private static void openBotChat(Context c, String chatId) {
        try {
            BotNativeSession.open(c, chatId == null ? "" : chatId);
        } catch (Throwable t) {
            HookBridge.log("InputUi.openBot", t);
        }
    }

    static void showPanel(final Activity a) {
        showPanel((Context) a, null, null);
    }

    static void showPanel(final Activity a, final Runnable onDismiss) {
        showPanel((Context) a, null, onDismiss);
    }

    static void showPanel(final Context c, final Runnable onDismiss) {
        showPanel(c, null, onDismiss);
    }

    static void showPanel(final Context c, final View hostView, final Runnable onDismiss) {
        if (c == null) return;
        try {
            new Sheet(c, hostView, onDismiss).show();
        } catch (Throwable t) {
            HookBridge.log("InputUi.showPanel", t);
        }
    }

    /**
     * 全屏无边框透明承载 + 自绘边缘到边缘平滑遮罩 + 实心黑曜石浮卡（档位 / 对话模型列表 / 自定义输入单窗切换）。
     * 彻底消除负一屏 TYPE_APPLICATION_OVERLAY 下 FLAG_DIM_BEHIND 产生的双层暗框、surfaceInsets 阴影黑边与文字透底。
     */
    private static final class Sheet {
        final Context ctx;
        final boolean overlayMode;
        final View hostView;
        final Dialog d;
        final FrameLayout backdrop;
        final View scrim;
        final LinearLayout card;
        final FrameLayout.LayoutParams cardLp;
        int mode; // 0 = levels, 1 = chat models, 2 = custom model input, 3 = permission control
        boolean triedModels;
        boolean dismissing;
        View.OnAttachStateChangeListener hostAttachListener;

        Sheet(Context rawCtx, View hostView, final Runnable onDismiss) {
            Activity act = findActivity(rawCtx);
            this.overlayMode = (act == null);
            this.hostView = hostView;
            this.ctx = dialogContext(rawCtx);

            d = new Dialog(this.ctx, android.R.style.Theme_Translucent_NoTitleBar);
            d.requestWindowFeature(Window.FEATURE_NO_TITLE);
            d.setCanceledOnTouchOutside(true);

            backdrop = new FrameLayout(this.ctx);
            backdrop.setLayoutParams(new ViewGroup.LayoutParams(MATCH, MATCH));

            // 1) Seamless full-screen scrim (covers status bar & nav bar cleanly, zero seams)
            scrim = new View(this.ctx);
            scrim.setBackgroundColor(UiStyle.BG_SCRIM);
            scrim.setClickable(true);
            scrim.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { dismissAnimated(); }
            });
            backdrop.addView(scrim, new FrameLayout.LayoutParams(MATCH, MATCH));

            // 2) Amoo-native flush full-width bottom sheet (matches bg_amoo_store_panel / bg_add_agent_sheet)
            card = new LinearLayout(this.ctx);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(UiStyle.roundedTop(this.ctx, UiStyle.BG_SHEET, 28, UiStyle.STROKE_SHEET, 0.8f));
            card.setPadding(dp(this.ctx, 20), dp(this.ctx, 12), dp(this.ctx, 20), dp(this.ctx, 22));
            card.setClickable(true); // absorb touches inside card

            cardLp = new FrameLayout.LayoutParams(MATCH, WRAP);
            cardLp.gravity = Gravity.BOTTOM;
            backdrop.addView(card, cardLp);

            backdrop.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                @Override public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                    int navBottom = dp(ctx, 16);
                    int imeBottom = 0;
                    try {
                        if (Build.VERSION.SDK_INT >= 30) {
                            navBottom = insets.getInsets(WindowInsets.Type.navigationBars()).bottom;
                            imeBottom = insets.getInsets(WindowInsets.Type.ime()).bottom;
                        }
                    } catch (Throwable ignore) { }
                    int padBottom = Math.max(navBottom, dp(ctx, 14)) + dp(ctx, 12);
                    card.setPadding(dp(ctx, 20), dp(ctx, 12), dp(ctx, 20), padBottom);
                    if (cardLp.bottomMargin != imeBottom) {
                        cardLp.bottomMargin = imeBottom;
                        card.setLayoutParams(cardLp);
                    }
                    return insets;
                }
            });

            d.setContentView(backdrop);
            d.setOnDismissListener(new DialogInterface.OnDismissListener() {
                @Override public void onDismiss(DialogInterface dialog) {
                    detachHostGuard();
                    if (onDismiss != null) onDismiss.run();
                }
            });

            Window w = d.getWindow();
            if (w != null) {
                if (overlayMode) {
                    w.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY);
                }
                w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
                w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
                w.setDimAmount(0f);
                w.setStatusBarColor(Color.TRANSPARENT);
                w.setNavigationBarColor(Color.TRANSPARENT);
                w.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
                try {
                    if (Build.VERSION.SDK_INT >= 30) w.setDecorFitsSystemWindows(false);
                } catch (Throwable ignore) { }
                WindowManager.LayoutParams lp = w.getAttributes();
                lp.width = MATCH;
                lp.height = MATCH;
                lp.gravity = Gravity.FILL;
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE;
                w.setAttributes(lp);
            }

            attachHostGuard();
        }

        private void attachHostGuard() {
            if (!overlayMode || hostView == null) return;
            hostAttachListener = new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View v) { }
                @Override public void onViewDetachedFromWindow(View v) {
                    try { if (d.isShowing()) d.dismiss(); } catch (Throwable ignore) { }
                }
            };
            try { hostView.addOnAttachStateChangeListener(hostAttachListener); } catch (Throwable ignore) { }
        }

        private void detachHostGuard() {
            if (hostView != null && hostAttachListener != null) {
                try { hostView.removeOnAttachStateChangeListener(hostAttachListener); } catch (Throwable ignore) { }
                hostAttachListener = null;
            }
        }

        void show() {
            render();
            scrim.setAlpha(0f);
            card.setTranslationY(dp(ctx, 48));
            card.setAlpha(0f);
            d.show();
            scrim.animate().alpha(1f).setDuration(180).start();
            card.animate()
                    .translationY(0f)
                    .alpha(1f)
                    .setDuration(220)
                    .setInterpolator(new DecelerateInterpolator(1.6f))
                    .start();
        }

        void dismissAnimated() {
            if (dismissing) return;
            dismissing = true;
            hideKeyboard();
            scrim.animate().alpha(0f).setDuration(140).start();
            card.animate()
                    .translationY(dp(ctx, 36))
                    .alpha(0f)
                    .setDuration(140)
                    .withEndAction(new Runnable() {
                        @Override public void run() {
                            try { d.dismiss(); } catch (Throwable ignore) { }
                        }
                    })
                    .start();
        }

        private void hideKeyboard() {
            try {
                InputMethodManager imm = (InputMethodManager) ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
                View f = d.getCurrentFocus();
                if (imm != null && f != null) imm.hideSoftInputFromWindow(f.getWindowToken(), 0);
            } catch (Throwable ignore) { }
        }

        void render() {
            card.removeAllViews();
            addGrabber();
            if (mode == 1) renderModels();
            else if (mode == 2) renderCustomModel();
            else if (mode == 3) renderPermModes();
            else renderLevels();
        }

        private void addGrabber() {
            View bar = new View(ctx);
            bar.setBackground(UiStyle.rounded(ctx, 0x4DFFFFFF, 99, 0, 0));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(ctx, 36), dp(ctx, 4));
            lp.gravity = Gravity.CENTER_HORIZONTAL;
            lp.bottomMargin = dp(ctx, 16);
            card.addView(bar, lp);
        }

        private void styleLiveBadge(TextView badge, int idx) {
            badge.setText(LEVEL_LABELS[idx]);
            if (idx == 4) {
                badge.setTextColor(UiStyle.TEXT_PRIMARY);
                badge.setBackground(UiStyle.rounded(ctx, UiStyle.BG_GLASS_ACTIVE, 99, 0x26FFFFFF, 0.8f));
            } else if (idx > 0) {
                badge.setTextColor(0xE6FFFFFF);
                badge.setBackground(UiStyle.rounded(ctx, 0x1AFFFFFF, 99, 0x1EFFFFFF, 0.8f));
            } else {
                badge.setTextColor(UiStyle.TEXT_SECONDARY);
                badge.setBackground(UiStyle.rounded(ctx, 0x10FFFFFF, 99, 0x14FFFFFF, 0.8f));
            }
        }

        private void renderLevels() {
            final JSONObject c = CfgClient.get(ctx);
            final int curIdx = progressOf(c);

            LinearLayout head = new LinearLayout(ctx);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);

            TextView title = new TextView(ctx);
            title.setText("推理强度");
            title.setTextColor(UiStyle.TEXT_SECONDARY);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            title.setTypeface(UiStyle.medium());
            head.addView(title, new LinearLayout.LayoutParams(0, WRAP, 1f));

            final TextView liveBadge = UiStyle.pillBadge(ctx, LEVEL_LABELS[curIdx],
                    UiStyle.ACCENT_TEXT, UiStyle.ACCENT_SOFT, UiStyle.ACCENT_STROKE);
            liveBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            liveBadge.setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 10), dp(ctx, 4));
            styleLiveBadge(liveBadge, curIdx);
            head.addView(liveBadge);
            card.addView(head, new LinearLayout.LayoutParams(MATCH, WRAP));

            // 5-segment tactile selector: 即时 | 标准 | 高 | 极高 | Max
            LinearLayout segTrack = new LinearLayout(ctx);
            segTrack.setOrientation(LinearLayout.HORIZONTAL);
            segTrack.setBackground(UiStyle.rounded(ctx, UiStyle.BG_CARD_ALT, 16, UiStyle.STROKE_CARD, 1f));
            segTrack.setPadding(dp(ctx, 4), dp(ctx, 4), dp(ctx, 4), dp(ctx, 4));
            LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(MATCH, WRAP);
            stlp.topMargin = dp(ctx, 10);

            final TextView[] segs = new TextView[LEVEL_LABELS.length];
            final TextView desc = new TextView(ctx);

            for (int i = 0; i < LEVEL_LABELS.length; i++) {
                final int idx = i;
                TextView seg = new TextView(ctx);
                seg.setText(LEVEL_LABELS[i]);
                seg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
                seg.setTypeface(UiStyle.medium());
                seg.setSingleLine(true);
                seg.setGravity(Gravity.CENTER);
                seg.setClickable(true);
                styleSegment(seg, i, i == curIdx);
                seg.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                        for (int j = 0; j < segs.length; j++) styleSegment(segs[j], j, j == idx);
                        styleLiveBadge(liveBadge, idx);
                        desc.setText(LEVEL_DESCS[idx]);
                        try {
                            CfgClient.set(ctx, Store.K_THINK, LEVEL_KEYS[idx]);
                            HookBridge.invalidate();
                            updateAll(ctx);
                        } catch (Throwable ignore) { }
                    }
                });
                segTrack.addView(seg, new LinearLayout.LayoutParams(0, dp(ctx, 42), 1f));
                segs[i] = seg;
            }
            card.addView(segTrack, stlp);

            desc.setText(LEVEL_DESCS[curIdx]);
            desc.setTextColor(UiStyle.TEXT_MUTED);
            desc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(MATCH, WRAP);
            dlp.topMargin = dp(ctx, 8);
            card.addView(desc, dlp);

            // Chat model selector row (unified Amoo frosted glass card)
            LinearLayout modelRow = new LinearLayout(ctx);
            modelRow.setOrientation(LinearLayout.HORIZONTAL);
            modelRow.setGravity(Gravity.CENTER_VERTICAL);
            modelRow.setBackground(UiStyle.rippleRounded(ctx, UiStyle.BG_CARD_ALT, 18, UiStyle.STROKE_CARD, 0.8f));
            modelRow.setPadding(dp(ctx, 16), dp(ctx, 13), dp(ctx, 14), dp(ctx, 13));
            modelRow.setClickable(true);
            UiStyle.applyPressScale(modelRow);
            modelRow.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { mode = 1; render(); }
            });

            LinearLayout mLeft = new LinearLayout(ctx);
            mLeft.setOrientation(LinearLayout.VERTICAL);
            TextView mCap = new TextView(ctx);
            mCap.setText("对话模型");
            mCap.setTextColor(UiStyle.TEXT_MUTED);
            mCap.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            mLeft.addView(mCap);

            String mLabel = modelLabel(c);
            TextView mVal = new TextView(ctx);
            mVal.setText("auto".equals(mLabel) ? "自动跟随（官方）" : mLabel);
            mVal.setTextColor(UiStyle.TEXT_PRIMARY);
            mVal.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
            mVal.setTypeface(UiStyle.medium());
            mVal.setSingleLine(true);
            mVal.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams mvlp = new LinearLayout.LayoutParams(MATCH, WRAP);
            mvlp.topMargin = dp(ctx, 2);
            mLeft.addView(mVal, mvlp);
            modelRow.addView(mLeft, new LinearLayout.LayoutParams(0, WRAP, 1f));

            TextView swHint = new TextView(ctx);
            swHint.setText("切换");
            swHint.setTextColor(UiStyle.TEXT_SECONDARY);
            swHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            swHint.setTypeface(UiStyle.medium());
            modelRow.addView(swHint);

            ImageView chev = new ImageView(ctx);
            chev.setImageDrawable(UiStyle.icon(ctx, UiStyle.ICON_CHEVRON_RIGHT, UiStyle.TEXT_SECONDARY, 15));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(ctx, 15), dp(ctx, 15));
            clp.leftMargin = dp(ctx, 4);
            modelRow.addView(chev, clp);

            LinearLayout.LayoutParams mrlp = new LinearLayout.LayoutParams(MATCH, WRAP);
            mrlp.topMargin = dp(ctx, 14);
            card.addView(modelRow, mrlp);

            // Permission control row (4 modes: 请求批准 / 接受编辑 / 替我批准 / 完全访问)
            String curPerm = PermissionGate.normalizeMode(Store.str(c, Store.K_PERM_MODE, PermissionGate.MODE_AUTO_REVIEW));
            int permIdx = permIndexOf(curPerm);

            LinearLayout permRow = new LinearLayout(ctx);
            permRow.setOrientation(LinearLayout.HORIZONTAL);
            permRow.setGravity(Gravity.CENTER_VERTICAL);
            permRow.setBackground(UiStyle.rippleRounded(ctx, UiStyle.BG_CARD_ALT, 18, UiStyle.STROKE_CARD, 0.8f));
            permRow.setPadding(dp(ctx, 16), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12));
            permRow.setClickable(true);
            UiStyle.applyPressScale(permRow);
            permRow.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { mode = 3; render(); }
            });

            LinearLayout pLeft = new LinearLayout(ctx);
            pLeft.setOrientation(LinearLayout.VERTICAL);
            TextView pCap = new TextView(ctx);
            pCap.setText("权限控制 · 文件与命令非Root降权");
            pCap.setTextColor(UiStyle.TEXT_MUTED);
            pCap.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            pLeft.addView(pCap);

            boolean aiRevOn = PermissionGate.MODE_AUTO_REVIEW.equals(curPerm)
                    && Store.bool(c, Store.K_AI_REVIEW_ON, false);
            SpannableStringBuilder pValText = new SpannableStringBuilder();
            pValText.append("● ");
            pValText.setSpan(new ForegroundColorSpan(PERM_DOT_COLORS[permIdx]), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            pValText.setSpan(new RelativeSizeSpan(0.75f), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            pValText.append(aiRevOn ? "替我批准 · AI审批" : PERM_LABELS[permIdx]);
            int descStart = pValText.length();
            pValText.append("  ").append(aiRevOn ? "用你的 AI 审核命令与脚本" : PERM_DESCS[permIdx]);
            pValText.setSpan(new ForegroundColorSpan(UiStyle.TEXT_MUTED), descStart, pValText.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            pValText.setSpan(new RelativeSizeSpan(0.78f), descStart, pValText.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);

            TextView pVal = new TextView(ctx);
            pVal.setText(pValText);
            pVal.setTextColor(UiStyle.TEXT_PRIMARY);
            pVal.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
            pVal.setTypeface(UiStyle.medium());
            pVal.setSingleLine(true);
            pVal.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams pvlp = new LinearLayout.LayoutParams(MATCH, WRAP);
            pvlp.topMargin = dp(ctx, 2);
            pLeft.addView(pVal, pvlp);
            permRow.addView(pLeft, new LinearLayout.LayoutParams(0, WRAP, 1f));

            TextView pSw = new TextView(ctx);
            pSw.setText("切换");
            pSw.setTextColor(UiStyle.TEXT_SECONDARY);
            pSw.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            pSw.setTypeface(UiStyle.medium());
            permRow.addView(pSw);

            ImageView pChev = new ImageView(ctx);
            pChev.setImageDrawable(UiStyle.icon(ctx, UiStyle.ICON_CHEVRON_RIGHT, UiStyle.TEXT_SECONDARY, 15));
            LinearLayout.LayoutParams pclp = new LinearLayout.LayoutParams(dp(ctx, 15), dp(ctx, 15));
            pclp.leftMargin = dp(ctx, 4);
            permRow.addView(pChev, pclp);

            LinearLayout.LayoutParams prlp = new LinearLayout.LayoutParams(MATCH, WRAP);
            prlp.topMargin = dp(ctx, 10);
            card.addView(permRow, prlp);

            // Context window & compaction strip (unified monochrome glass)
            int curCtx = intOf(c, Store.K_CTX_TOKENS, 65536);
            final boolean compOn = Store.bool(c, Store.K_CTX_COMPRESS, true);

            LinearLayout ctxBox = new LinearLayout(ctx);
            ctxBox.setOrientation(LinearLayout.VERTICAL);
            ctxBox.setBackground(UiStyle.rounded(ctx, UiStyle.BG_CARD_ALT, 18, UiStyle.STROKE_CARD, 0.8f));
            ctxBox.setPadding(dp(ctx, 14), dp(ctx, 11), dp(ctx, 14), dp(ctx, 11));
            LinearLayout.LayoutParams cblp2 = new LinearLayout.LayoutParams(MATCH, WRAP);
            cblp2.topMargin = dp(ctx, 10);

            LinearLayout ctxHead = new LinearLayout(ctx);
            ctxHead.setOrientation(LinearLayout.HORIZONTAL);
            ctxHead.setGravity(Gravity.CENTER_VERTICAL);
            TextView ctxTitle = new TextView(ctx);
            ctxTitle.setText("上下文上限 · 按模型自适应");
            ctxTitle.setTextColor(UiStyle.TEXT_MUTED);
            ctxTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            ctxTitle.setSingleLine(true);
            ctxTitle.setEllipsize(TextUtils.TruncateAt.END);
            ctxHead.addView(ctxTitle, new LinearLayout.LayoutParams(0, WRAP, 1f));

            TextView compToggle = new TextView(ctx);
            compToggle.setText(compOn ? "● 自动压缩" : "○ 压缩关闭");
            compToggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            compToggle.setTypeface(UiStyle.medium());
            compToggle.setTextColor(compOn ? UiStyle.TEXT_PRIMARY : UiStyle.TEXT_MUTED);
            compToggle.setPadding(dp(ctx, 9), dp(ctx, 4), dp(ctx, 9), dp(ctx, 4));
            compToggle.setBackground(UiStyle.rippleRounded(ctx,
                    compOn ? UiStyle.BG_GLASS_ACTIVE : 0x0CFFFFFF, 99, 0x1AFFFFFF, 0.7f));
            compToggle.setClickable(true);
            compToggle.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    boolean next = !compOn;
                    CfgClient.set(ctx, Store.K_CTX_COMPRESS, next ? "true" : "false");
                    HookBridge.invalidate();
                    Toast.makeText(ctx, next ? "已开启上下文自动压缩" : "已关闭上下文压缩", Toast.LENGTH_SHORT).show();
                    render();
                }
            });
            ctxHead.addView(compToggle);
            ctxBox.addView(ctxHead, new LinearLayout.LayoutParams(MATCH, WRAP));

            LinearLayout ctxSegs = new LinearLayout(ctx);
            ctxSegs.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams cslp = new LinearLayout.LayoutParams(MATCH, WRAP);
            cslp.topMargin = dp(ctx, 8);
            for (int i = 0; i < CTX_PRESETS.length; i++) {
                final int val = CTX_PRESETS[i];
                boolean active = (curCtx == val);
                TextView pill = new TextView(ctx);
                pill.setText(CTX_LABELS[i]);
                pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
                pill.setTypeface(UiStyle.medium());
                pill.setGravity(Gravity.CENTER);
                pill.setTextColor(active ? UiStyle.TEXT_PRIMARY : UiStyle.TEXT_SECONDARY);
                pill.setBackground(UiStyle.rippleRounded(ctx,
                        active ? UiStyle.BG_GLASS_ACTIVE : 0x0AFFFFFF, 11,
                        active ? 0x26FFFFFF : 0x10FFFFFF, 0.7f));
                pill.setClickable(true);
                pill.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                        CfgClient.set(ctx, Store.K_CTX_TOKENS, String.valueOf(val));
                        HookBridge.invalidate();
                        render();
                    }
                });
                LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(0, dp(ctx, 34), 1f);
                if (i > 0) plp.leftMargin = dp(ctx, 6);
                ctxSegs.addView(pill, plp);
            }
            ctxBox.addView(ctxSegs, cslp);
            card.addView(ctxBox, cblp2);

            // Quick official/custom toggle strip (monochrome frosted glass with delicate status dot)
            LinearLayout chips = new LinearLayout(ctx);
            chips.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams chlp = new LinearLayout.LayoutParams(MATCH, WRAP);
            chlp.topMargin = dp(ctx, 10);

            final boolean imgCustom = Store.bool(c, Store.K_USE_CUSTOM_IMAGE, true);
            final boolean searchCustom = Store.bool(c, Store.K_USE_CUSTOM_SEARCH, true);

            TextView imgChip = buildQuickChip(
                    imgCustom ? "生图：自定义" : "生图：官方",
                    imgCustom,
                    new Runnable() {
                        @Override public void run() {
                            boolean next = !imgCustom;
                            CfgClient.set(ctx, Store.K_USE_CUSTOM_IMAGE, next ? "true" : "false");
                            HookBridge.invalidate();
                            Toast.makeText(ctx, next ? "生图：自定义模型" : "生图：已切回官方", Toast.LENGTH_SHORT).show();
                            render();
                        }
                    });
            LinearLayout.LayoutParams c1 = new LinearLayout.LayoutParams(0, dp(ctx, 40), 1f);
            c1.rightMargin = dp(ctx, 5);
            chips.addView(imgChip, c1);

            TextView searchChip = buildQuickChip(
                    searchCustom ? "搜索：Tavily" : "搜索：官方",
                    searchCustom,
                    new Runnable() {
                        @Override public void run() {
                            boolean next = !searchCustom;
                            CfgClient.set(ctx, Store.K_USE_CUSTOM_SEARCH, next ? "true" : "false");
                            HookBridge.invalidate();
                            Toast.makeText(ctx, next ? "搜索：已开启 Tavily" : "搜索：已切回官方", Toast.LENGTH_SHORT).show();
                            render();
                        }
                    });
            LinearLayout.LayoutParams c2 = new LinearLayout.LayoutParams(0, dp(ctx, 40), 1f);
            c2.leftMargin = dp(ctx, 5);
            chips.addView(searchChip, c2);

            card.addView(chips, chlp);

            // Third-party bot entry (shown only when bot integration is enabled or has unread messages)
            try {
                JSONObject bs = BotConnector.readBotSummary(ctx);
                int botUnread = bs.optInt("unread", 0);
                boolean botOn = bs.optBoolean("enabled", false) || Store.bool(c, Store.K_BOT_ENABLED, false);
                if (botOn || botUnread > 0) {
                    final String cid = botUnread > 0 ? bs.optString("lastChat", "") : "";
                    LinearLayout botRow = new LinearLayout(ctx);
                    botRow.setOrientation(LinearLayout.HORIZONTAL);
                    botRow.setGravity(Gravity.CENTER_VERTICAL);
                    botRow.setBackground(UiStyle.rippleRounded(ctx, UiStyle.BG_CARD_ALT, 16, UiStyle.STROKE_CARD, 0.8f));
                    botRow.setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10));
                    botRow.setClickable(true);
                    UiStyle.applyPressScale(botRow);
                    TextView bt = new TextView(ctx);
                    bt.setText(botUnread > 0 ? ("● Bot 会话 · " + botUnread + " 条未读") : "Bot 会话");
                    bt.setTextColor(UiStyle.TEXT_PRIMARY);
                    bt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
                    bt.setTypeface(UiStyle.medium());
                    botRow.addView(bt, new LinearLayout.LayoutParams(0, WRAP, 1f));
                    TextView go = new TextView(ctx);
                    go.setText("打开");
                    go.setTextColor(UiStyle.ACCENT_TEXT);
                    go.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
                    go.setTypeface(UiStyle.medium());
                    botRow.addView(go);
                    ImageView bchev = new ImageView(ctx);
                    bchev.setImageDrawable(UiStyle.icon(ctx, UiStyle.ICON_CHEVRON_RIGHT, UiStyle.TEXT_SECONDARY, 15));
                    LinearLayout.LayoutParams bclp = new LinearLayout.LayoutParams(dp(ctx, 15), dp(ctx, 15));
                    bclp.leftMargin = dp(ctx, 4);
                    botRow.addView(bchev, bclp);
                    LinearLayout.LayoutParams brlp = new LinearLayout.LayoutParams(MATCH, WRAP);
                    brlp.topMargin = dp(ctx, 10);
                    card.addView(botRow, brlp);
                    final Context fctx = ctx;
                    botRow.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            // Dismiss the sheet before opening the native session; otherwise the dialog stays
                            // on top of the already-opened Bot chat when ChatActivity is reused (SINGLE_TOP).
                            try { d.dismiss(); } catch (Throwable ignore) { }
                            openBotChat(fctx, cid);
                        }
                    });
                }
            } catch (Throwable ignore) { }
        }

        private void styleSegment(TextView seg, int idx, boolean active) {
            if (active) {
                seg.setTextColor(0xFFFFFFFF);
                seg.setBackground(UiStyle.rounded(ctx, UiStyle.BG_GLASS_ACTIVE, 12, 0x24FFFFFF, 0.8f));
            } else {
                seg.setTextColor(UiStyle.TEXT_SECONDARY);
                seg.setBackground(UiStyle.rippleRounded(ctx, 0x00000000, 12, 0, 0));
            }
        }

        private TextView buildQuickChip(String text, boolean active, final Runnable onClick) {
            TextView tv = new TextView(ctx);
            SpannableStringBuilder sb = new SpannableStringBuilder();
            sb.append(active ? "● " : "○ ");
            sb.setSpan(new ForegroundColorSpan(active ? UiStyle.ACCENT : UiStyle.TEXT_MUTED),
                    0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new RelativeSizeSpan(0.75f), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.append(text);
            tv.setText(sb);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            tv.setTypeface(UiStyle.medium());
            tv.setGravity(Gravity.CENTER);
            tv.setTextColor(active ? UiStyle.TEXT_PRIMARY : UiStyle.TEXT_SECONDARY);
            tv.setBackground(UiStyle.rippleRounded(ctx,
                    active ? 0x1EFFFFFF : 0x0DFFFFFF, 14,
                    active ? 0x22FFFFFF : 0x12FFFFFF, 0.8f));
            tv.setClickable(true);
            UiStyle.applyPressScale(tv);
            tv.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { onClick.run(); }
            });
            return tv;
        }

        private int permIndexOf(String mode) {
            for (int i = 0; i < PERM_KEYS.length; i++) {
                if (PERM_KEYS[i].equals(mode)) return i;
            }
            return 2; // auto_review
        }

        /** 权限控制子面板：四档审批策略（请求批准 / 接受编辑 / 替我批准 / 完全访问）。 */
        private void renderPermModes() {
            hideKeyboard();
            final JSONObject c = CfgClient.get(ctx);
            final String cur = PermissionGate.normalizeMode(Store.str(c, Store.K_PERM_MODE, PermissionGate.MODE_AUTO_REVIEW));

            LinearLayout topBar = new LinearLayout(ctx);
            topBar.setOrientation(LinearLayout.HORIZONTAL);
            topBar.setGravity(Gravity.CENTER_VERTICAL);
            topBar.addView(buildBackButton(new Runnable() {
                @Override public void run() { mode = 0; render(); }
            }));

            TextView title = new TextView(ctx);
            title.setText("权限控制");
            title.setTextColor(UiStyle.TEXT_PRIMARY);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
            title.setTypeface(UiStyle.medium());
            title.setGravity(Gravity.CENTER);
            topBar.addView(title, new LinearLayout.LayoutParams(0, WRAP, 1f));

            View spacer = new View(ctx);
            topBar.addView(spacer, new LinearLayout.LayoutParams(dp(ctx, 56), dp(ctx, 1)));

            LinearLayout.LayoutParams tblp = new LinearLayout.LayoutParams(MATCH, WRAP);
            tblp.bottomMargin = dp(ctx, 8);
            card.addView(topBar, tblp);

            TextView hint = new TextView(ctx);
            hint.setText("文件工具与命令已降级为非 Root 沙箱执行（禁止 su 提权与系统分区修改）；以下策略同时作用于官方 auto 与自定义模型。");
            hint.setTextColor(UiStyle.TEXT_MUTED);
            hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(MATCH, WRAP);
            hlp.bottomMargin = dp(ctx, 12);
            card.addView(hint, hlp);

            LinearLayout list = new LinearLayout(ctx);
            list.setOrientation(LinearLayout.VERTICAL);
            list.setBackground(UiStyle.rounded(ctx, UiStyle.BG_CARD_ALT, 18, UiStyle.STROKE_CARD, 1f));
            UiStyle.clipRounded(list, UiStyle.dpf(ctx, 18));

            for (int i = 0; i < PERM_KEYS.length; i++) {
                final int idx = i;
                final boolean selected = PERM_KEYS[i].equals(cur);
                if (i > 0) {
                    View div = new View(ctx);
                    div.setBackgroundColor(UiStyle.DIVIDER);
                    LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(MATCH, Math.max(1, dp(ctx, 0.8f)));
                    dlp.leftMargin = dp(ctx, 16);
                    list.addView(div, dlp);
                }

                LinearLayout row = new LinearLayout(ctx);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(ctx, 16), dp(ctx, 13), dp(ctx, 16), dp(ctx, 13));
                row.setBackground(UiStyle.rippleRounded(ctx,
                        selected ? 0x1CFFFFFF : 0x00000000, 0, 0, 0,
                        UiStyle.RIPPLE_LIGHT));
                row.setClickable(true);
                row.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                        CfgClient.set(ctx, Store.K_PERM_MODE, PERM_KEYS[idx]);
                        HookBridge.invalidate();
                        updateAll(ctx);
                        Toast.makeText(ctx, "权限模式：" + PERM_LABELS[idx], Toast.LENGTH_SHORT).show();
                        mode = 0;
                        render();
                    }
                });

                LinearLayout left = new LinearLayout(ctx);
                left.setOrientation(LinearLayout.VERTICAL);

                SpannableStringBuilder tsb = new SpannableStringBuilder();
                tsb.append("● ");
                tsb.setSpan(new ForegroundColorSpan(PERM_DOT_COLORS[i]), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                tsb.setSpan(new RelativeSizeSpan(0.75f), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                tsb.append(PERM_LABELS[i]);

                TextView tvTitle = new TextView(ctx);
                tvTitle.setText(tsb);
                tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
                tvTitle.setTextColor(selected ? 0xFFFFFFFF : UiStyle.TEXT_PRIMARY);
                tvTitle.setTypeface(selected ? Typeface.DEFAULT_BOLD : UiStyle.medium());
                left.addView(tvTitle);

                TextView tvDesc = new TextView(ctx);
                tvDesc.setText(PERM_DESCS[i]);
                tvDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
                tvDesc.setTextColor(UiStyle.TEXT_SECONDARY);
                LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(MATCH, WRAP);
                dLp.topMargin = dp(ctx, 3);
                left.addView(tvDesc, dLp);

                row.addView(left, new LinearLayout.LayoutParams(0, WRAP, 1f));

                if (selected) {
                    ImageView chk = new ImageView(ctx);
                    chk.setImageDrawable(UiStyle.icon(ctx, UiStyle.ICON_CHECK, UiStyle.TEXT_PRIMARY, 17));
                    LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(ctx, 17), dp(ctx, 17));
                    clp.leftMargin = dp(ctx, 10);
                    row.addView(chk, clp);
                }

                list.addView(row, new LinearLayout.LayoutParams(MATCH, WRAP));
            }

            card.addView(list, new LinearLayout.LayoutParams(MATCH, WRAP));

            // 替我批准：审核引擎切换（本地规则 vs 我的 AI 审批 / AI 只审批模式）
            final boolean aiOn = Store.bool(c, Store.K_AI_REVIEW_ON, false);
            final String curScope = AiReviewer.normalizeScope(Store.str(c, Store.K_AI_REVIEW_SCOPE, AiReviewer.SCOPE_HIGH_RISK));
            final AiReviewer.ReviewConfig rc = AiReviewer.resolveConfig(c);

            LinearLayout aiBox = new LinearLayout(ctx);
            aiBox.setOrientation(LinearLayout.VERTICAL);
            aiBox.setBackground(UiStyle.rounded(ctx, UiStyle.BG_CARD_ALT, 18, UiStyle.STROKE_CARD, 0.9f));
            aiBox.setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12));
            LinearLayout.LayoutParams ablp = new LinearLayout.LayoutParams(MATCH, WRAP);
            ablp.topMargin = dp(ctx, 10);

            LinearLayout aiHead = new LinearLayout(ctx);
            aiHead.setOrientation(LinearLayout.HORIZONTAL);
            aiHead.setGravity(Gravity.CENTER_VERTICAL);
            TextView aiTitle = new TextView(ctx);
            aiTitle.setText("替我批准 · 审核方式（支持 AI 只审批）");
            aiTitle.setTextColor(UiStyle.TEXT_PRIMARY);
            aiTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            aiTitle.setTypeface(UiStyle.medium());
            aiHead.addView(aiTitle, new LinearLayout.LayoutParams(0, WRAP, 1f));

            TextView aiModelTag = UiStyle.pillBadge(ctx,
                    aiOn ? (rc.isReady() ? rc.model : "未配API") : "本地规则",
                    aiOn ? (rc.isReady() ? UiStyle.SUCCESS : 0xFFFFB74D) : UiStyle.TEXT_MUTED,
                    0x16FFFFFF, 0x22FFFFFF);
            aiHead.addView(aiModelTag);
            aiBox.addView(aiHead, new LinearLayout.LayoutParams(MATCH, WRAP));

            LinearLayout aiToggleRow = new LinearLayout(ctx);
            aiToggleRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams atlp = new LinearLayout.LayoutParams(MATCH, WRAP);
            atlp.topMargin = dp(ctx, 8);

            TextView ruleChip = buildQuickChip("本地规则审核", !aiOn, new Runnable() {
                @Override public void run() {
                    CfgClient.set(ctx, Store.K_PERM_MODE, PermissionGate.MODE_AUTO_REVIEW);
                    CfgClient.set(ctx, Store.K_AI_REVIEW_ON, "false");
                    HookBridge.invalidate();
                    updateAll(ctx);
                    Toast.makeText(ctx, "替我批准：已切为本地规则审核", Toast.LENGTH_SHORT).show();
                    render();
                }
            });
            LinearLayout.LayoutParams r1 = new LinearLayout.LayoutParams(0, dp(ctx, 38), 1f);
            r1.rightMargin = dp(ctx, 5);
            aiToggleRow.addView(ruleChip, r1);

            TextView aiChip = buildQuickChip("我的 AI 审批", aiOn, new Runnable() {
                @Override public void run() {
                    CfgClient.set(ctx, Store.K_PERM_MODE, PermissionGate.MODE_AUTO_REVIEW);
                    CfgClient.set(ctx, Store.K_AI_REVIEW_ON, "true");
                    HookBridge.invalidate();
                    updateAll(ctx);
                    Toast.makeText(ctx, rc.isReady()
                            ? ("已启用我的 AI 审批（" + rc.model + "），执行脚本将发给你的 AI 审核")
                            : "已开启 AI 审批；请先在 Amoo LSP 设置中配置第三方 API", Toast.LENGTH_SHORT).show();
                    render();
                }
            });
            LinearLayout.LayoutParams r2 = new LinearLayout.LayoutParams(0, dp(ctx, 38), 1f);
            r2.leftMargin = dp(ctx, 5);
            aiToggleRow.addView(aiChip, r2);
            aiBox.addView(aiToggleRow, atlp);

            if (aiOn) {
                LinearLayout scopeRow = new LinearLayout(ctx);
                scopeRow.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams srlp = new LinearLayout.LayoutParams(MATCH, WRAP);
                srlp.topMargin = dp(ctx, 7);

                boolean isAll = AiReviewer.SCOPE_ALL_MUTATING.equals(curScope);
                TextView scHigh = buildQuickChip("仅审高风险/脚本", !isAll, new Runnable() {
                    @Override public void run() {
                        CfgClient.set(ctx, Store.K_AI_REVIEW_SCOPE, AiReviewer.SCOPE_HIGH_RISK);
                        HookBridge.invalidate();
                        render();
                    }
                });
                LinearLayout.LayoutParams s1 = new LinearLayout.LayoutParams(0, dp(ctx, 34), 1f);
                s1.rightMargin = dp(ctx, 5);
                scopeRow.addView(scHigh, s1);

                TextView scAll = buildQuickChip("审全部非只读", isAll, new Runnable() {
                    @Override public void run() {
                        CfgClient.set(ctx, Store.K_AI_REVIEW_SCOPE, AiReviewer.SCOPE_ALL_MUTATING);
                        HookBridge.invalidate();
                        render();
                    }
                });
                LinearLayout.LayoutParams s2 = new LinearLayout.LayoutParams(0, dp(ctx, 34), 1f);
                s2.leftMargin = dp(ctx, 5);
                scopeRow.addView(scAll, s2);
                aiBox.addView(scopeRow, srlp);

                TextView aiHint = new TextView(ctx);
                aiHint.setText("会把完整命令、脚本正文与用户意图发给你的 AI 审核；即使主对话用官方 auto，也可仅用你的 AI 负责审批。");
                aiHint.setTextColor(UiStyle.TEXT_MUTED);
                aiHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
                LinearLayout.LayoutParams ahlp = new LinearLayout.LayoutParams(MATCH, WRAP);
                ahlp.topMargin = dp(ctx, 7);
                aiBox.addView(aiHint, ahlp);
            }

            card.addView(aiBox, ablp);
        }

        private void renderModels() {
            hideKeyboard();
            final JSONObject c = CfgClient.get(ctx);

            LinearLayout topBar = new LinearLayout(ctx);
            topBar.setOrientation(LinearLayout.HORIZONTAL);
            topBar.setGravity(Gravity.CENTER_VERTICAL);

            LinearLayout backBtn = buildBackButton(new Runnable() {
                @Override public void run() { mode = 0; render(); }
            });
            topBar.addView(backBtn);

            TextView title = new TextView(ctx);
            title.setText("选择对话模型");
            title.setTextColor(UiStyle.TEXT_PRIMARY);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
            title.setTypeface(UiStyle.medium());
            title.setGravity(Gravity.CENTER);
            topBar.addView(title, new LinearLayout.LayoutParams(0, WRAP, 1f));

            LinearLayout refreshBtn = new LinearLayout(ctx);
            refreshBtn.setOrientation(LinearLayout.HORIZONTAL);
            refreshBtn.setGravity(Gravity.CENTER_VERTICAL);
            refreshBtn.setPadding(dp(ctx, 10), dp(ctx, 7), dp(ctx, 10), dp(ctx, 7));
            refreshBtn.setBackground(UiStyle.rippleRounded(ctx, UiStyle.BG_CARD_ALT, 12, UiStyle.STROKE_CARD, 1f));
            refreshBtn.setClickable(true);
            ImageView refIv = new ImageView(ctx);
            refIv.setImageDrawable(UiStyle.icon(ctx, UiStyle.ICON_REFRESH, UiStyle.ACCENT_TEXT, 14));
            refreshBtn.addView(refIv, new LinearLayout.LayoutParams(dp(ctx, 14), dp(ctx, 14)));
            TextView refTv = new TextView(ctx);
            refTv.setText("刷新");
            refTv.setTextColor(UiStyle.ACCENT_TEXT);
            refTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            refTv.setTypeface(UiStyle.medium());
            LinearLayout.LayoutParams rtlp = new LinearLayout.LayoutParams(WRAP, WRAP);
            rtlp.leftMargin = dp(ctx, 4);
            refreshBtn.addView(refTv, rtlp);
            refreshBtn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    triedModels = true;
                    ModelApi.load(ctx, reloadDone(), true);
                    render();
                }
            });
            topBar.addView(refreshBtn);

            LinearLayout.LayoutParams tblp = new LinearLayout.LayoutParams(MATCH, WRAP);
            tblp.bottomMargin = dp(ctx, 12);
            card.addView(topBar, tblp);

            final int maxH = Math.round(ctx.getResources().getDisplayMetrics().heightPixels * 0.46f);
            ScrollView sv = new ScrollView(ctx) {
                @Override protected void onMeasure(int wSpec, int hSpec) {
                    super.onMeasure(wSpec, MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST));
                }
            };
            sv.setVerticalScrollBarEnabled(false);
            sv.setBackground(UiStyle.rounded(ctx, UiStyle.BG_CARD_ALT, 18, UiStyle.STROKE_CARD, 1f));
            UiStyle.clipRounded(sv, UiStyle.dpf(ctx, 18));

            LinearLayout list = new LinearLayout(ctx);
            list.setOrientation(LinearLayout.VERTICAL);

            final String cur = Store.str(c, Store.K_MODEL, "");
            boolean curSeen = false;
            int rowsAdded = 0;

            addModelRow(list, "自动跟随（官方默认）", cur.length() == 0, rowsAdded++ > 0, new Runnable() {
                @Override public void run() {
                    CfgClient.set(ctx, Store.K_MODEL, "");
                    HookBridge.invalidate();
                    updateAll(ctx);
                    mode = 0;
                    render();
                }
            });
            if (cur.length() == 0) curSeen = true;

            final List<String> models = ModelApi.cached();
            if (models == null || models.isEmpty()) {
                String err = ModelApi.error();
                String label = ModelApi.loading() || err == null
                        ? "正在读取上游模型列表…"
                        : "读取失败：" + err + "（点此重试）";
                addModelRow(list, label, false, rowsAdded++ > 0, new Runnable() {
                    @Override public void run() { ModelApi.load(ctx, reloadDone(), true); render(); }
                });
                if (!triedModels) {
                    triedModels = true;
                    ModelApi.load(ctx, reloadDone(), false);
                }
            } else {
                for (int i = 0; i < models.size(); i++) {
                    final String id = models.get(i);
                    if (ModelApi.isImageModel(id, c)) continue; // 图像模型不进对话模型列表
                    final boolean on = id.equals(cur);
                    if (on) curSeen = true;
                    addModelRow(list, id, on, rowsAdded++ > 0, new Runnable() {
                        @Override public void run() {
                            CfgClient.set(ctx, Store.K_MODEL, id);
                            HookBridge.invalidate();
                            updateAll(ctx);
                            mode = 0;
                            render();
                        }
                    });
                }
            }

            if (!curSeen && cur.length() > 0 && !ModelApi.isImageModel(cur, c)) {
                addModelRow(list, cur + "（当前自定义）", true, rowsAdded++ > 0, new Runnable() {
                    @Override public void run() { mode = 0; render(); }
                });
            }

            sv.addView(list, new ViewGroup.LayoutParams(MATCH, WRAP));
            card.addView(sv, new LinearLayout.LayoutParams(MATCH, WRAP));

            TextView customBtn = new TextView(ctx);
            customBtn.setText("+ 自定义模型名称…");
            customBtn.setTextColor(UiStyle.TEXT_PRIMARY);
            customBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            customBtn.setTypeface(UiStyle.medium());
            customBtn.setGravity(Gravity.CENTER);
            customBtn.setPadding(dp(ctx, 14), dp(ctx, 13), dp(ctx, 14), dp(ctx, 13));
            customBtn.setBackground(UiStyle.rippleRounded(ctx, UiStyle.BG_CARD_ALT, 16, UiStyle.STROKE_CONTROL, 1f));
            customBtn.setClickable(true);
            UiStyle.applyPressScale(customBtn);
            customBtn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    mode = 2;
                    render();
                }
            });
            LinearLayout.LayoutParams cblp = new LinearLayout.LayoutParams(MATCH, WRAP);
            cblp.topMargin = dp(ctx, 10);
            card.addView(customBtn, cblp);
        }

        /** 单窗内嵌自定义模型输入视图，不再叠加第二层 Dialog 造成双层遮罩。 */
        private void renderCustomModel() {
            final JSONObject c = CfgClient.get(ctx);
            final String cur = Store.str(c, Store.K_MODEL, "");

            LinearLayout topBar = new LinearLayout(ctx);
            topBar.setOrientation(LinearLayout.HORIZONTAL);
            topBar.setGravity(Gravity.CENTER_VERTICAL);
            topBar.addView(buildBackButton(new Runnable() {
                @Override public void run() { hideKeyboard(); mode = 1; render(); }
            }));

            TextView title = new TextView(ctx);
            title.setText("自定义对话模型");
            title.setTextColor(UiStyle.TEXT_PRIMARY);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
            title.setTypeface(UiStyle.medium());
            title.setGravity(Gravity.CENTER);
            topBar.addView(title, new LinearLayout.LayoutParams(0, WRAP, 1f));

            View spacer = new View(ctx);
            topBar.addView(spacer, new LinearLayout.LayoutParams(dp(ctx, 56), dp(ctx, 1)));

            LinearLayout.LayoutParams tblp = new LinearLayout.LayoutParams(MATCH, WRAP);
            tblp.bottomMargin = dp(ctx, 14);
            card.addView(topBar, tblp);

            final EditText et = new EditText(ctx);
            et.setSingleLine(true);
            et.setInputType(InputType.TYPE_CLASS_TEXT);
            et.setHint("留空 = 自动跟随官方");
            et.setText(cur);
            et.setTextColor(UiStyle.TEXT_PRIMARY);
            et.setHintTextColor(UiStyle.TEXT_HINT);
            et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
            et.setBackground(UiStyle.inputBg(ctx, 14));
            UiStyle.styleCursor(ctx, et);
            et.setPadding(dp(ctx, 14), dp(ctx, 13), dp(ctx, 14), dp(ctx, 13));
            card.addView(et, new LinearLayout.LayoutParams(MATCH, WRAP));

            LinearLayout btns = new LinearLayout(ctx);
            btns.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(MATCH, WRAP);
            blp.topMargin = dp(ctx, 14);

            TextView cancel = new TextView(ctx);
            cancel.setText("取消");
            cancel.setTextColor(UiStyle.TEXT_SECONDARY);
            cancel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
            cancel.setTypeface(UiStyle.medium());
            cancel.setGravity(Gravity.CENTER);
            cancel.setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12));
            cancel.setBackground(UiStyle.rippleRounded(ctx, UiStyle.BG_CARD_ALT, 14, UiStyle.STROKE_CARD, 1f));
            cancel.setClickable(true);
            cancel.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { hideKeyboard(); mode = 1; render(); }
            });
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, WRAP, 1f);
            clp.rightMargin = dp(ctx, 6);
            btns.addView(cancel, clp);

            TextView save = new TextView(ctx);
            save.setText("保存");
            save.setTextColor(UiStyle.ACCENT_DARK);
            save.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
            save.setTypeface(Typeface.DEFAULT_BOLD);
            save.setGravity(Gravity.CENTER);
            save.setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12));
            save.setBackground(UiStyle.rippleRounded(ctx, UiStyle.ACCENT, 14, 0, 0));
            save.setClickable(true);
            save.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    String val = et.getText().toString().trim();
                    CfgClient.set(ctx, Store.K_MODEL, val);
                    HookBridge.invalidate();
                    updateAll(ctx);
                    hideKeyboard();
                    mode = 0;
                    render();
                }
            });
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, WRAP, 1f);
            slp.leftMargin = dp(ctx, 6);
            btns.addView(save, slp);

            card.addView(btns, blp);

            et.post(new Runnable() {
                @Override public void run() {
                    et.requestFocus();
                    et.setSelection(et.getText().length());
                    try {
                        InputMethodManager imm = (InputMethodManager) ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
                        if (imm != null) imm.showSoftInput(et, InputMethodManager.SHOW_IMPLICIT);
                    } catch (Throwable ignore) { }
                }
            });
        }

        private LinearLayout buildBackButton(final Runnable onClick) {
            LinearLayout backBtn = new LinearLayout(ctx);
            backBtn.setOrientation(LinearLayout.HORIZONTAL);
            backBtn.setGravity(Gravity.CENTER_VERTICAL);
            backBtn.setPadding(dp(ctx, 6), dp(ctx, 8), dp(ctx, 10), dp(ctx, 8));
            backBtn.setBackground(UiStyle.rippleRounded(ctx, 0x00000000, 12, 0, 0));
            backBtn.setClickable(true);
            ImageView backIv = new ImageView(ctx);
            backIv.setImageDrawable(UiStyle.icon(ctx, UiStyle.ICON_CHEVRON_LEFT, UiStyle.TEXT_SECONDARY, 16));
            backBtn.addView(backIv, new LinearLayout.LayoutParams(dp(ctx, 16), dp(ctx, 16)));
            TextView backTv = new TextView(ctx);
            backTv.setText("返回");
            backTv.setTextColor(UiStyle.TEXT_SECONDARY);
            backTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            backTv.setTypeface(UiStyle.medium());
            LinearLayout.LayoutParams btlp = new LinearLayout.LayoutParams(WRAP, WRAP);
            btlp.leftMargin = dp(ctx, 2);
            backBtn.addView(backTv, btlp);
            backBtn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { onClick.run(); }
            });
            return backBtn;
        }

        private void addModelRow(LinearLayout parent, String text, boolean selected, boolean dividerAbove, final Runnable onClick) {
            if (dividerAbove) {
                View div = new View(ctx);
                div.setBackgroundColor(UiStyle.DIVIDER);
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(MATCH, Math.max(1, dp(ctx, 0.8f)));
                dlp.leftMargin = dp(ctx, 16);
                parent.addView(div, dlp);
            }
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(ctx, 16), dp(ctx, 14), dp(ctx, 16), dp(ctx, 14));
            row.setBackground(UiStyle.rippleRounded(ctx,
                    selected ? 0x1CFFFFFF : 0x00000000, 0, 0, 0,
                    UiStyle.RIPPLE_LIGHT));
            row.setClickable(true);
            row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { onClick.run(); }
            });

            TextView tv = new TextView(ctx);
            tv.setText(text);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
            tv.setTextColor(selected ? 0xFFFFFFFF : UiStyle.TEXT_PRIMARY);
            tv.setTypeface(selected ? UiStyle.medium() : Typeface.DEFAULT);
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(tv, new LinearLayout.LayoutParams(0, WRAP, 1f));

            if (selected) {
                ImageView chk = new ImageView(ctx);
                chk.setImageDrawable(UiStyle.icon(ctx, UiStyle.ICON_CHECK, UiStyle.TEXT_PRIMARY, 17));
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(ctx, 17), dp(ctx, 17));
                clp.leftMargin = dp(ctx, 10);
                row.addView(chk, clp);
            }

            parent.addView(row, new LinearLayout.LayoutParams(MATCH, WRAP));
        }

        private ModelApi.Done reloadDone() {
            return new ModelApi.Done() {
                @Override public void onDone() {
                    MAIN.post(new Runnable() {
                        @Override public void run() { if (d.isShowing()) render(); }
                    });
                }
            };
        }
    }

    /** 从配置读整数，非法值回落到给定默认（不做抛错，避免实验入口因一个错字不可用）。 */
    private static int intOf(JSONObject c, String key, int def) {
        try { return Integer.parseInt(Store.str(c, key, String.valueOf(def)).trim()); }
        catch (Throwable ignore) { return def; }
    }

    // ---------------------------------------------------------------- lab（研究用，默认关）

    private static void submit(final View trigger, final SurfaceView sv, final EditText params,
                               final TextView status, final int n) {
        Context ac = trigger.getContext();
        if (!AbilityLab.isBound() && n < 3) {
            AbilityLab.bind(ac.getApplicationContext());
            trigger.postDelayed(new Runnable() {
                @Override public void run() { submit(trigger, sv, params, status, n + 1); }
            }, 600);
            return;
        }
        try {
            Surface s = sv.getHolder().getSurface();
            boolean ready = s != null && s.isValid();
            JSONObject c = CfgClient.get(ac);
            String model = Store.str(c, Store.K_MODEL, "");
            int guiType = intOf(c, Store.K_VD_GUI_TYPE, 1);
            int startMode = intOf(c, Store.K_VD_START_MODE, 0);
            String r = AbilityLab.submitGui(ac.getApplicationContext(), s,
                    params.getText().toString(), model, guiType, startMode);
            status.setText("surface=" + ready + " ⇒ " + r);
        } catch (Throwable t2) {
            status.setText("异常：" + t2);
        }
    }

    private static String lastTaskField(String s) {
        if (s == null) return "";
        String trimmed = s.trim();
        int i = trimmed.indexOf("\"package\":\"");
        if (i >= 0) {
            int st = i + 10;
            int en = trimmed.indexOf('"', st);
            if (en > st) return trimmed.substring(st, en);
        }
        if (trimmed.matches("[a-zA-Z0-9_.]+") && trimmed.indexOf('.') > 0) return trimmed;
        return "";
    }

    private static LinearLayout.LayoutParams labChipLp(Context c, float leftDp, float rightDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, WRAP, 1f);
        if (leftDp > 0) lp.leftMargin = dp(c, leftDp);
        if (rightDp > 0) lp.rightMargin = dp(c, rightDp);
        return lp;
    }

    private static TextView labChip(Context c, String label, boolean accent, View.OnClickListener l) {
        TextView tv = new TextView(c);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setTypeface(UiStyle.medium());
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setTextColor(accent ? UiStyle.ACCENT_TEXT : UiStyle.TEXT_PRIMARY);
        tv.setBackground(UiStyle.rippleRounded(c,
                accent ? UiStyle.ACCENT_SOFT : UiStyle.BG_CARD_ALT, 12,
                accent ? UiStyle.ACCENT_STROKE : UiStyle.STROKE_CARD, 1f));
        tv.setPadding(dp(c, 8), dp(c, 9), dp(c, 8), dp(c, 9));
        tv.setClickable(true);
        tv.setOnClickListener(l);
        return tv;
    }

    static void showLab(final Activity a) {
        showLab((Context) a);
    }

    static void showLab(final Context rawCtx) {
        if (rawCtx == null) return;
        final boolean overlayMode = (findActivity(rawCtx) == null);
        final Context c = dialogContext(rawCtx);
        final Dialog d = new Dialog(c);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout root = new LinearLayout(c);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(UiStyle.rounded(c, UiStyle.BG_SHEET, 24, UiStyle.STROKE_SHEET, 1f));
        root.setPadding(dp(c, 16), dp(c, 16), dp(c, 16), dp(c, 14));

        LinearLayout header = new LinearLayout(c);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = new TextView(c);
        t.setText("Ability 投屏试验");
        t.setTextColor(UiStyle.TEXT_PRIMARY);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        t.setTypeface(UiStyle.medium());
        header.addView(t, new LinearLayout.LayoutParams(0, WRAP, 1f));

        ImageView closeIc = new ImageView(c);
        closeIc.setScaleType(ImageView.ScaleType.CENTER);
        closeIc.setImageDrawable(UiStyle.icon(c, UiStyle.ICON_CLOSE, UiStyle.TEXT_SECONDARY, 16));
        closeIc.setBackground(UiStyle.rippleRounded(c, UiStyle.BG_CARD_ALT, 99, UiStyle.STROKE_CARD, 1f));
        closeIc.setClickable(true);
        closeIc.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { d.dismiss(); }
        });
        header.addView(closeIc, new LinearLayout.LayoutParams(dp(c, 32), dp(c, 32)));
        root.addView(header, new LinearLayout.LayoutParams(MATCH, WRAP));

        final SurfaceView sv = new SurfaceView(c);
        UiStyle.clipRounded(sv, UiStyle.dpf(c, 14));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(MATCH, 0, 1f);
        slp.topMargin = dp(c, 10);
        root.addView(sv, slp);

        final TextView status = new TextView(c);
        status.setText(AbilityLab.isBound() ? "服务已绑定" : "服务未绑定（点提交会先绑定）");
        status.setTextColor(UiStyle.TEXT_SECONDARY);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        status.setPadding(0, dp(c, 8), 0, dp(c, 8));
        root.addView(status, new LinearLayout.LayoutParams(MATCH, WRAP));

        final EditText params = new EditText(c);
        params.setSingleLine(false);
        params.setMinLines(2);
        params.setText("{\"text\":\"打开设置\"}");
        params.setTextColor(UiStyle.TEXT_PRIMARY);
        params.setHintTextColor(UiStyle.TEXT_HINT);
        params.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        params.setBackground(UiStyle.inputBg(c, 12));
        UiStyle.styleCursor(c, params);
        params.setPadding(dp(c, 12), dp(c, 10), dp(c, 12), dp(c, 10));
        root.addView(params, new LinearLayout.LayoutParams(MATCH, WRAP));

        LinearLayout row1 = new LinearLayout(c);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams r1lp = new LinearLayout.LayoutParams(MATCH, WRAP);
        r1lp.topMargin = dp(c, 10);

        row1.addView(labChip(c, "提交", true, new View.OnClickListener() {
            @Override public void onClick(View v) { submit(v, sv, params, status, 0); }
        }), labChipLp(c, 0, 5));
        row1.addView(labChip(c, "MCP 建任务", true, new View.OnClickListener() {
            @Override public void onClick(View v) {
                McpDemo.run(c.getApplicationContext(), new McpDemo.Ui() {
                    @Override public void status(final String s) {
                        MAIN.post(new Runnable() { public void run() { status.setText(s); } });
                    }
                }, null);
            }
        }), labChipLp(c, 3, 3));
        row1.addView(labChip(c, "MCP 开应用", false, new View.OnClickListener() {
            @Override public void onClick(View v) {
                final String pkg = lastTaskField(params.getText().toString());
                McpDemo.run(c.getApplicationContext(), new McpDemo.Ui() {
                    @Override public void status(final String s) {
                        MAIN.post(new Runnable() { public void run() { status.setText(s); } });
                    }
                }, pkg);
            }
        }), labChipLp(c, 5, 0));
        root.addView(row1, r1lp);

        LinearLayout row2 = new LinearLayout(c);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams r2lp = new LinearLayout.LayoutParams(MATCH, WRAP);
        r2lp.topMargin = dp(c, 8);
        row2.addView(labChip(c, "查询状态", false, new View.OnClickListener() {
            @Override public void onClick(View v) {
                status.setText("bound=" + AbilityLab.isBound() + " active=" + AbilityLab.listActive());
            }
        }), labChipLp(c, 0, 5));
        row2.addView(labChip(c, "活跃任务", false, new View.OnClickListener() {
            @Override public void onClick(View v) { status.setText(AbilityLab.listActive()); }
        }), labChipLp(c, 3, 3));
        row2.addView(labChip(c, "关闭", false, new View.OnClickListener() {
            @Override public void onClick(View v) { d.dismiss(); }
        }), labChipLp(c, 5, 0));
        root.addView(row2, r2lp);

        d.setContentView(root);
        AbilityLab.bind(c.getApplicationContext());
        McpDemo.bind(c.getApplicationContext(), new McpDemo.Ui() {
            @Override public void status(final String s) {
                MAIN.post(new Runnable() { public void run() { status.setText(s); } });
            }
        });

        Window w = d.getWindow();
        if (w != null) {
            if (overlayMode) {
                w.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY);
            }
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.width = (int) (c.getResources().getDisplayMetrics().widthPixels * 0.92f);
            lp.height = (int) (c.getResources().getDisplayMetrics().heightPixels * 0.72f);
            lp.gravity = Gravity.CENTER;
            w.setAttributes(lp);
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            w.setDimAmount(0.6f);
        }
        d.show();
    }
}
