package com.lead.amoo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 无经验冷启动探索与闭环追踪引擎（ExploreTracker）：
 * <ol>
 *   <li><b>智能候选应用发现（rankCandidateApps）</b>：无知识库经验时，按领域同义词（如「课表/课程/教务」→
 *       今日校园/学习通/WakeUp/超级课程表/智慧校园/日历等）对手机已装应用打分排序，1 步定位目标 App；</li>
 *   <li><b>页面指纹与状态变化检测（analyzeDump + waitForPageSettle）</b>：识别 WebView/SSO 慢加载
 *       （「加载中/正在登录/空树」）并自适应等待稳定；对比动作前后页面指纹判断 {@code page_changed}，
 *       连续原地停滞（{@code stagnant_streak >= 2}）时自动给出换策略恢复提示，杜绝死循环盲点；</li>
 *   <li><b>有效路径剪枝（recordStep / exportCleanTrail）</b>：自动剔除无效点击与走错后按返回撤销的死胡同，
 *       在任务收尾（{@code vs_close}）吐出最短可复现路径 {@code effective_trail}，
 *       供智能体一键沉淀到 {@code /storage/emulated/0/LLM/apps/<app>.md}，把冷启动转为永久热启动。</li>
 * </ol>
 */
final class ExploreTracker {

    private static final Pattern PAT_WEEK_HEADER = Pattern.compile("第\\s*\\d{1,2}\\s*周");
    private static final String[] LOADING_TOKENS = new String[] {
            "加载中", "正在加载", "请稍候", "请稍等", "正在登录", "认证中", "跳转中",
            "正在获取", "loading", "please wait", "redirecting", "authorizing"
    };

    private static final Map<Integer, SlotTrace> TRACES = new HashMap<Integer, SlotTrace>();

    private ExploreTracker() { }

    static final class AppEntry {
        final String label;
        final String packageName;
        AppEntry(String label, String packageName) {
            this.label = label == null ? "" : label.trim();
            this.packageName = packageName == null ? "" : packageName.trim();
        }
    }

    static final class RankedApp {
        final String label;
        final String packageName;
        final int score;
        final String reason;
        RankedApp(String label, String packageName, int score, String reason) {
            this.label = label;
            this.packageName = packageName;
            this.score = score;
            this.reason = reason;
        }
    }

    static final class ScreenState {
        final int nodeCount;
        final int clickableCount;
        final boolean hasWebView;
        final boolean isLoading;
        final boolean isTimetableLike;
        final String fingerprint;
        final String weekHint;
        final String rawDump;

        ScreenState(int nodeCount, int clickableCount, boolean hasWebView,
                    boolean isLoading, boolean isTimetableLike,
                    String fingerprint, String weekHint, String rawDump) {
            this.nodeCount = nodeCount;
            this.clickableCount = clickableCount;
            this.hasWebView = hasWebView;
            this.isLoading = isLoading;
            this.isTimetableLike = isTimetableLike;
            this.fingerprint = fingerprint;
            this.weekHint = weekHint;
            this.rawDump = rawDump;
        }
    }

    static final class TrailStep {
        final String pkg;
        final String action;
        final String target;
        final double fx;
        final double fy;
        final boolean changed;

        TrailStep(String pkg, String action, String target, double fx, double fy, boolean changed) {
            this.pkg = pkg == null ? "" : pkg;
            this.action = action == null ? "" : action;
            this.target = target == null ? "" : target;
            this.fx = fx;
            this.fy = fy;
            this.changed = changed;
        }
    }

    static final class DiffOutcome {
        final boolean pageChanged;
        final int stagnantStreak;
        final String recoveryHint;
        final boolean isTimetableLike;
        final String weekHint;

        DiffOutcome(boolean pageChanged, int stagnantStreak, String recoveryHint,
                    boolean isTimetableLike, String weekHint) {
            this.pageChanged = pageChanged;
            this.stagnantStreak = stagnantStreak;
            this.recoveryHint = recoveryHint;
            this.isTimetableLike = isTimetableLike;
            this.weekHint = weekHint;
        }
    }

    private static final class SlotTrace {
        String lastFingerprint = "";
        int stagnantStreak = 0;
        final List<TrailStep> steps = new ArrayList<TrailStep>();
    }

    /** 解析 VsUi.dump() 原始 JSON，提取页面指纹、加载中状态、WebView 与课表特征。 */
    static ScreenState analyzeDump(String rawDump) {
        if (rawDump == null || rawDump.trim().isEmpty()) {
            return new ScreenState(0, 0, false, true, false, "empty", "", "");
        }
        try {
            JSONObject obj = new JSONObject(rawDump);
            JSONArray nodes = obj.optJSONArray("nodes");
            if (nodes == null || nodes.length() == 0) {
                return new ScreenState(0, 0, false, true, false, "empty", "", rawDump);
            }
            int total = 0;
            int clickable = 0;
            boolean hasWeb = false;
            boolean loadingWord = false;
            boolean hasWeekdayA = false;
            boolean hasWeekdayB = false;
            boolean hasCourseWord = false;
            String weekHint = "";
            StringBuilder fp = new StringBuilder();
            int fpItems = 0;

            for (int i = 0; i < nodes.length(); i++) {
                JSONObject n = nodes.optJSONObject(i);
                if (n == null) continue;
                JSONArray b = n.optJSONArray("bounds");
                if (b != null && b.length() >= 4) {
                    int bw = b.optInt(2, 0) - b.optInt(0, 0);
                    int bh = b.optInt(3, 0) - b.optInt(1, 0);
                    if (bw <= 1 || bh <= 1) continue;
                }
                total++;
                if (n.optBoolean("clickable", false) || n.optBoolean("parentClickable", false)) {
                    clickable++;
                }
                String cls = n.optString("cls", "").toLowerCase(Locale.US);
                if (cls.contains("webview")) hasWeb = true;

                String txt = n.optString("text", "").trim();
                String desc = n.optString("desc", "").trim();
                String label = !txt.isEmpty() ? txt : desc;
                if (!label.isEmpty()) {
                    String low = label.toLowerCase(Locale.US);
                    if (!loadingWord) {
                        for (int k = 0; k < LOADING_TOKENS.length; k++) {
                            if (low.contains(LOADING_TOKENS[k])) {
                                loadingWord = true;
                                break;
                            }
                        }
                    }
                    if (weekHint.isEmpty() && PAT_WEEK_HEADER.matcher(label).find()) {
                        weekHint = label.length() > 30 ? label.substring(0, 30) : label;
                    }
                    if (label.contains("周一") || label.contains("星期一")) hasWeekdayA = true;
                    if (label.contains("周二") || label.contains("星期二") || label.contains("周三") || label.contains("星期三")) hasWeekdayB = true;
                    if (label.contains("课表") || label.contains("课程表") || label.contains("理论课表") || label.contains("节次")) hasCourseWord = true;

                    if (fpItems < 36) {
                        fp.append(label.length() > 24 ? label.substring(0, 24) : label).append('|');
                        fpItems++;
                    }
                }
            }
            boolean isLoading = (total <= 2) || (loadingWord && clickable <= 4);
            boolean isTimetable = (hasWeekdayA && hasWeekdayB) || (hasCourseWord && !weekHint.isEmpty());
            String fpStr = total + ":" + clickable + ":" + Integer.toHexString(fp.toString().hashCode());
            return new ScreenState(total, clickable, hasWeb, isLoading, isTimetable, fpStr, weekHint, rawDump);
        } catch (Throwable ignore) {
            return new ScreenState(0, 0, false, false, false, "err", "", rawDump);
        }
    }

    /**
     * 自适应等待页面稳定（专治教务 H5 / SSO / 微应用慢加载）：
     * 若当前页面仍与操作前相同或处于「加载中 / 空节点」态，按 400ms 间隔轮询至稳定或触及 maxWaitMs。
     */
    static ScreenState waitForPageSettle(int displayId, String beforeFingerprint, int maxWaitMs) {
        if (displayId < 0) return analyzeDump("");
        int cap = Math.max(400, Math.min(maxWaitMs > 0 ? maxWaitMs : 2400, 5000));
        long deadline = System.currentTimeMillis() + cap;
        ScreenState last = analyzeDump(VsUi.dump(displayId));
        while (System.currentTimeMillis() < deadline) {
            boolean unchanged = beforeFingerprint != null && !beforeFingerprint.isEmpty()
                    && beforeFingerprint.equals(last.fingerprint);
            if (!last.isLoading && !unchanged) {
                break;
            }
            // 若页面已变化但仍在 loading（如进入 WebView 跳转页），继续等它加载出内容
            long rem = deadline - System.currentTimeMillis();
            if (rem <= 0) break;
            try { Thread.sleep(Math.min(400L, rem)); } catch (InterruptedException ignore) { break; }
            last = analyzeDump(VsUi.dump(displayId));
        }
        return last;
    }

    static synchronized String getLastFingerprint(int slot) {
        SlotTrace tr = TRACES.get(Integer.valueOf(slot));
        return tr == null ? "" : tr.lastFingerprint;
    }

    static synchronized void updateBaseline(int slot, ScreenState state) {
        if (state == null) return;
        SlotTrace tr = getOrCreate(slot);
        tr.lastFingerprint = state.fingerprint;
    }

    /** 记录一步动作并对比前后指纹，输出 page_changed / stagnant_streak / recovery_hint。 */
    static synchronized DiffOutcome recordAndEvaluate(int slot, String pkg, String action,
                                                      String target, double fx, double fy,
                                                      String beforeFp, ScreenState after) {
        SlotTrace tr = getOrCreate(slot);
        String refFp = (beforeFp != null && !beforeFp.isEmpty()) ? beforeFp : tr.lastFingerprint;
        String afterFp = after != null ? after.fingerprint : "empty";
        boolean isOpen = "vs_open".equals(action) || "vs_attach_real".equals(action);
        boolean changed = isOpen || refFp.isEmpty() || !refFp.equals(afterFp);

        if (changed) {
            tr.stagnantStreak = 0;
        } else if ("vs_tap".equals(action) || "vs_swipe".equals(action) || "vs_type".equals(action) || "vs_key".equals(action)) {
            tr.stagnantStreak++;
        }
        tr.lastFingerprint = afterFp;

        if (tr.steps.size() < 60) {
            tr.steps.add(new TrailStep(pkg, action, target, fx, fy, changed));
        }

        String hint = "";
        if (!changed && tr.stagnantStreak >= 2) {
            hint = "界面已连续 " + tr.stagnantStreak + " 步未变化，请勿重复相同点击！请立刻切换策略："
                    + "1) 调用 vs_see 查看标尺并用精确 (fx,fy) 点击；"
                    + "2) 尝试上下滑动寻找入口或先关闭弹窗；"
                    + "3) 优先使用应用内搜索框直接搜目标功能，或按 back 退回换入口。";
        } else if (after != null && after.isLoading) {
            hint = "页面仍在加载中，可稍候再调 vs_see/vs_nodes 确认内容渲染完成，切勿误判空白提前返回。";
        } else if (after != null && after.isTimetableLike) {
            hint = "检测到课表网格页面" + (after.weekHint.isEmpty() ? "" : ("（" + after.weekHint + "）"))
                    + "：请核对周次是否匹配用户目标周，检查「放大/详情」开关，格子字小时可用 vs_see(region=\"top\"/\"bottom\") 分半高清读取并下划核查晚课。";
        }
        return new DiffOutcome(changed, tr.stagnantStreak, hint,
                after != null && after.isTimetableLike, after != null ? after.weekHint : "");
    }

    /**
     * 剪枝导出某槽位的最短有效导航路径（剔除未引起页面变化的空点击与「前进+立即返回」死胡同），
     * 便于任务成功后直接沉淀为 {@code apps/<app>.md} 经验。
     */
    static synchronized JSONArray exportCleanTrail(int slot) {
        SlotTrace tr = TRACES.get(Integer.valueOf(slot));
        if (tr == null) return new JSONArray();
        return pruneTrail(tr.steps);
    }

    static JSONArray pruneTrail(List<TrailStep> rawSteps) {
        List<TrailStep> stack = new ArrayList<TrailStep>();
        if (rawSteps != null) {
            for (int i = 0; i < rawSteps.size(); i++) {
                TrailStep st = rawSteps.get(i);
                if (st == null || !st.changed) continue;
                if ("vs_key".equals(st.action) && "back".equalsIgnoreCase(st.target)) {
                    // 撤销上一个非 open 的误入步骤，剪掉死胡同分支
                    if (!stack.isEmpty() && !"vs_open".equals(stack.get(stack.size() - 1).action)) {
                        stack.remove(stack.size() - 1);
                    }
                    continue;
                }
                stack.add(st);
            }
        }
        JSONArray out = new JSONArray();
        for (int i = 0; i < stack.size(); i++) {
            TrailStep st = stack.get(i);
            try {
                JSONObject o = new JSONObject();
                o.put("action", st.action);
                if (!st.pkg.isEmpty()) o.put("pkg", st.pkg);
                if (!st.target.isEmpty()) o.put("target", st.target);
                if (st.fx >= 0.0 && st.fy >= 0.0) {
                    o.put("fx", Math.round(st.fx * 100.0) / 100.0);
                    o.put("fy", Math.round(st.fy * 100.0) / 100.0);
                }
                out.put(o);
            } catch (Throwable ignore) { }
        }
        return out;
    }

    static synchronized void clearSlot(int slot) {
        TRACES.remove(Integer.valueOf(slot));
    }

    static synchronized void clearAll() {
        TRACES.clear();
    }

    private static SlotTrace getOrCreate(int slot) {
        SlotTrace tr = TRACES.get(Integer.valueOf(slot));
        if (tr == null) {
            tr = new SlotTrace();
            TRACES.put(Integer.valueOf(slot), tr);
        }
        return tr;
    }

    /**
     * 无经验冷启动候选应用智能排序（纯 Java，支持离线单测）：
     * 根据自然语言查询（如「课表」「查课程」「校园教务」「外卖」「购物」「账单」）匹配手机实际安装的应用并给出置信分与理由。
     */
    static List<RankedApp> rankCandidateApps(List<AppEntry> installed, String rawQuery) {
        List<RankedApp> out = new ArrayList<RankedApp>();
        if (installed == null || installed.isEmpty()) return out;
        String q = rawQuery == null ? "" : rawQuery.trim();
        String qLow = q.toLowerCase(Locale.US);

        boolean isCourseIntent = containsAny(qLow,
                "课表", "课程", "上课", "教务", "选课", "学分", "成绩", "校园", "timetable", "schedule", "course", "class");
        boolean isBillIntent = containsAny(qLow,
                "账单", "消费", "支出", "订单", "快递", "买", "购物", "bill", "order");
        boolean isChatIntent = containsAny(qLow,
                "聊天", "消息", "微信", "发消息", "通知", "群");

        String[] tokens = qLow.isEmpty() ? new String[0] : qLow.split("[\\s,，、/+|]+");

        for (int i = 0; i < installed.size(); i++) {
            AppEntry app = installed.get(i);
            String lab = app.label;
            String labLow = lab.toLowerCase(Locale.US);
            String pkgLow = app.packageName.toLowerCase(Locale.US);

            int score = 0;
            String reason = "";

            // 1. 直接字面/分词匹配
            if (!qLow.isEmpty()) {
                if (labLow.equals(qLow) || pkgLow.equals(qLow)) {
                    score += 120;
                    reason = "精确匹配";
                } else if (labLow.contains(qLow) || pkgLow.contains(qLow)) {
                    score += 85;
                    reason = "名称/包名匹配";
                } else {
                    for (int t = 0; t < tokens.length; t++) {
                        String tok = tokens[t].trim();
                        if (tok.length() < 2) continue;
                        if (labLow.contains(tok) || pkgLow.contains(tok)) {
                            score += 45;
                            if (reason.isEmpty()) reason = "关键词「" + tok + "」匹配";
                        }
                    }
                }
            }

            // 2. 课表/教务领域先验打分（冷启动核心：快速锁定高校/课表类已装 App）
            if (isCourseIntent) {
                if (containsAny(labLow, "课程表", "课表", "wakeup") || containsAny(pkgLow, "wakeup", "timetable", "schedule", "supercurriculum")) {
                    score += 95;
                    reason = "专用课表应用";
                } else if (containsAny(labLow, "今日校园", "学习通", "超星", "雨课堂", "智慧树", "教务", "校园", "学堂", "青果", "正方", "强智")
                        || containsAny(pkgLow, "cpdaily", "wisedu", "chaoxing", "yuketang", "zhihuishu", "campus", "jwxt", "edu")) {
                    score += 88;
                    reason = "高校教务/校园门户（通常内含课表入口）";
                } else if (containsAny(labLow, "企业微信", "钉钉", "飞书")
                        || containsAny(pkgLow, "wework", "rimet", "lark")) {
                    score += 48;
                    reason = "组织工作台（部分学校在工作台内提供课表微应用）";
                } else if (containsAny(labLow, "日历") || pkgLow.contains("calendar")) {
                    score += 36;
                    reason = "系统日历（若已导入课表可直接读取）";
                } else if (containsAny(labLow, "微信") || "com.tencent.mm".equals(pkgLow)) {
                    score += 30;
                    reason = "微信（部分学校通过教务小程序/公众号查课表）";
                }
            }

            if (isBillIntent) {
                if (containsAny(labLow, "支付宝", "微信", "淘宝", "京东", "拼多多", "美团", "饿了么")
                        || containsAny(pkgLow, "alipay", "taobao", "jingdong", "pinduoduo", "meituan")) {
                    score += 65;
                    if (reason.isEmpty()) reason = "支付/电商账单应用";
                }
            }

            if (isChatIntent) {
                if (containsAny(labLow, "微信", "qq", "钉钉", "飞书", "企业微信", "telegram")) {
                    score += 65;
                    if (reason.isEmpty()) reason = "即时通讯应用";
                }
            }

            if (qLow.isEmpty() || score > 0) {
                out.add(new RankedApp(lab, app.packageName, score, reason));
            }
        }

        Collections.sort(out, new Comparator<RankedApp>() {
            @Override public int compare(RankedApp a, RankedApp b) {
                if (a.score != b.score) return Integer.compare(b.score, a.score);
                return a.label.compareToIgnoreCase(b.label);
            }
        });
        return out;
    }

    private static boolean containsAny(String haystack, String... needles) {
        if (haystack == null || haystack.isEmpty()) return false;
        for (int i = 0; i < needles.length; i++) {
            if (haystack.contains(needles[i])) return true;
        }
        return false;
    }
}
