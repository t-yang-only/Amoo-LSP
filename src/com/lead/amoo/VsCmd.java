package com.lead.amoo;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.Locale;

/**
 * 口令与双模态点击路由：
 * - 视觉坐标 (fx/fy 或 x/y) + 无障碍控件树 (text/desc) 双信号融合点击；
 * - 虚拟屏多槽位操作、知识库自由读写快捷口令、root 检查与常用快捷动作。
 */
final class VsCmd {
    private static final String TAG = "AmooVsCmd";
    private static final double DUAL_SNAP_MAX_DIST = 0.20;

    private VsCmd() { }

    static String run(Context ctx, String raw) { return runOnSlot(ctx, 0, raw); }

    static String runOnSlot(Context ctx, int slot, String raw) {
        try {
            if (raw == null) return "{\"ok\":false,\"error\":\"empty\"}";
            String rawLow = raw.toLowerCase(Locale.US);
            if (raw.contains("检查root") || raw.contains("查root") || rawLow.contains("checkroot") || raw.contains("有没有root"))
                return rootCheck();
            if (raw.contains("列出应用") || raw.contains("已安装应用") || rawLow.equals("apps") || rawLow.equals("list_apps"))
                return listApps(ctx);
            if (rawLow.equals("back") || raw.trim().equals("返回"))
                return VsScreen.inputSlot(slot, "keyevent", "4");
            if (rawLow.equals("enter") || raw.trim().equals("回车") || raw.trim().equals("确认键"))
                return VsScreen.inputSlot(slot, "keyevent", "66");
            if (raw.contains("回虚拟屏") || raw.contains("到虚拟屏") || raw.contains("拉回虚拟屏"))
                return VsScreen.moveTask(0, VsScreen.displayId(slot));
            if (raw.contains("拉真屏") || raw.contains("到真屏"))
                return VsScreen.moveTask(VsScreen.displayId(slot), 0);
            if (raw.contains("接管真屏") || raw.contains("真屏填表") || rawLow.equals("attach_real"))
                return VsScreen.attachRealScreen(ctx, slot, "");

            String s = raw.replace("虚拟屏", " ").replace("vs ", " ").replace("vs:", " ")
                    .replace("一下", " ").replace("点击", "点").trim();
            s = s.replaceFirst("^(在|用|请|帮我|把|给我|我|来)+", "").trim();
            if (s.startsWith("开 ")) s = s.replace("开 ", "打开 ");
            String low = s.toLowerCase(Locale.US);
            if (low.startsWith("open ")) s = "打开" + s.substring(5);
            else if (low.startsWith("tap ") || low.startsWith("click ")) s = "点" + s.substring(low.indexOf(' ') + 1);
            else if (low.startsWith("type ")) s = "输入" + s.substring(5);
            else if (low.startsWith("see") || low.startsWith("shot")) s = "看看";
            else if (low.startsWith("close")) s = "关闭";
            Log.i(TAG, "cmd(slot=" + slot + "): " + raw + " => " + s);
            if (s.startsWith("知识")) return kb(ctx, s.substring(2).trim());
            if (s.contains("筛选近一个月")) return filterRecent(ctx, slot);
            if (s.contains("读订单") || s.contains("读金额")) return readOrders(slot);
            if (s.startsWith("点")) return tapOnSlot(ctx, slot, s.substring(1).trim());
            if (s.startsWith("输入")) return VsScreen.type(ctx, slot, s.substring(2).trim());
            if (s.startsWith("关")) return VsScreen.closeSlot(slot, false);
            if (s.startsWith("打开") || s.startsWith("开")) {
                return openByLabelOnSlot(ctx, slot, s.replaceFirst("^打开|^开", "").trim());
            }
            if (s.startsWith("打") || s.startsWith("写")) {
                return VsScreen.type(ctx, slot, s.replaceFirst("^打|^写", "").trim());
            }
            if (s.startsWith("看看") || s.startsWith("截图") || s.contains("看") || s.isEmpty()) {
                return VsScreen.see(ctx, slot);
            }
            return "{\"ok\":false,\"error\":\"未识别口令: " + VsScreen.esc(raw) + "\"}";
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    /**
     * 智能坐标归一化：
     * - [0, 1] -> 比例坐标 * dim
     * - (1, 100] -> 自动按百分比 (v / 100) * dim 换算（避免把 50 当成 1.0 点右下角！）
     * - > 100 -> 视为误传的像素坐标，截断到 [0, dim-1]
     */
    static int normalizeCoordToPx(double v, int dim, String[] warnOut) {
        if (dim <= 0) return 0;
        if (Double.isNaN(v) || Double.isInfinite(v)) return dim / 2;
        if (v < 0.0) return 0;
        if (v <= 1.0) return Math.max(0, Math.min(dim - 1, (int) Math.round(v * dim)));
        if (v <= 100.0) {
            if (warnOut != null && warnOut.length > 0) warnOut[0] = "percent_converted";
            return Math.max(0, Math.min(dim - 1, (int) Math.round((v / 100.0) * dim)));
        }
        if (warnOut != null && warnOut.length > 0) warnOut[0] = "pixel_interpreted";
        return Math.max(0, Math.min(dim - 1, (int) Math.round(v)));
    }

    /**
     * 视觉 + 控件双信号融合点击：
     * 1. 同时给 text/desc 与视觉坐标 (fx/fy 或 x/y)：用视觉坐标对候选控件消歧；
     *    若命中节点在 0.20 归一化距离内（或坐标落在控件框内），精准吸附到控件中心（dual_snap）；
     *    若控件树无命中或仅远处有同名标题，则信任视觉坐标直接点击（vision_override），绝不误点错位节点！
     * 2. 仅给 text/desc：走 VsUi.findBest 打分匹配（过滤 0x0/离屏节点），命中即点，并按需兜底 a11y_click；
     * 3. 仅给坐标：智能归一化点击（input -d + 失败时自动回退 vsui inject_touch），同时回报落点下方控件信息。
     */
    static String dualTap(Context ctx, int slot, String text, String desc,
                          boolean hasFx, double rawFx, double rawFy,
                          boolean hasXy, int rawX, int rawY) {
        try {
            boolean migratedNow = VsScreen.ensureSlotDisplaySynced(slot);
            VsScreen.ConflictOutcome co = VsScreen.resolveVirtualConflict(ctx, slot, 25000);
            if (co.blocked) return co.errorJson;
            if (migratedNow || co.recovered) {
                try { Thread.sleep(250L); } catch (InterruptedException ignore) { }
            }
            int did = VsScreen.activeDisplay(slot);
            if (did < 0) return "{\"ok\":false,\"error\":\"虚拟屏未创建，请先打开应用或调用 vs_attach_real\"}";
            int w = VsScreen.screenW(slot), h = VsScreen.screenH(slot);
            if (w <= 0) w = 1200;
            if (h <= 0) h = 2670;

            String t = text == null ? "" : text.trim();
            String d = desc == null ? "" : desc.trim();
            boolean hasText = !t.isEmpty() || !d.isEmpty();
            boolean hasCoord = hasFx || hasXy;
            if (!hasText && !hasCoord) {
                return "{\"ok\":false,\"error\":\"vs_tap 需要 text/desc 或 fx/fy 或 x/y\"}";
            }

            String[] coordWarn = new String[1];
            int vx = -1, vy = -1;
            double vfx = -1.0, vfy = -1.0;
            if (hasFx) {
                vx = normalizeCoordToPx(rawFx, w, coordWarn);
                vy = normalizeCoordToPx(rawFy, h, coordWarn);
                vfx = vx / (double) w;
                vfy = vy / (double) h;
            } else if (hasXy) {
                vx = Math.max(0, Math.min(w - 1, rawX));
                vy = Math.max(0, Math.min(h - 1, rawY));
                vfx = vx / (double) w;
                vfy = vy / (double) h;
            }

            int tapX, tapY;
            String method;
            VsUi.NodeHit matched = null;
            String note = null;

            if (hasText && hasCoord) {
                VsUi.NodeHit hit = VsUi.findBest(did, t, d, vfx, vfy, w, h);
                boolean near = hit != null && (
                        (vx >= hit.l - 24 && vx <= hit.r + 24 && vy >= hit.t - 24 && vy <= hit.b + 24)
                                || (hit.dist >= 0.0 && hit.dist <= DUAL_SNAP_MAX_DIST));
                if (near) {
                    tapX = hit.cx;
                    tapY = hit.cy;
                    matched = hit;
                    method = "dual_snap";
                } else {
                    tapX = vx;
                    tapY = vy;
                    method = "vision_override";
                    if (hit != null) {
                        note = String.format(Locale.US, "控件「%s」位于(%.2f,%.2f)距视觉点%.2f过远，已按视觉坐标点击",
                                !hit.text.isEmpty() ? hit.text : hit.desc,
                                hit.cx / (double) w, hit.cy / (double) h, hit.dist);
                    } else {
                        note = "控件树未找到该文字，已按视觉坐标直接点击";
                    }
                }
            } else if (hasText) {
                VsUi.NodeHit hit = VsUi.findBest(did, t, d, -1.0, -1.0, w, h);
                if (hit == null) {
                    return "{\"ok\":false,\"error\":\"控件树未找到: " + VsScreen.esc(!t.isEmpty() ? t : d)
                            + "（若为 WebView/图片按钮，请先调 vs_see 看标尺并传 fx/fy）\"}";
                }
                tapX = hit.cx;
                tapY = hit.cy;
                matched = hit;
                method = "node";
            } else {
                tapX = vx;
                tapY = vy;
                method = hasFx ? "vision_fx" : "pixel_xy";
                matched = VsUi.nodeAtPoint(did, tapX, tapY, w, h);
            }

            boolean allowA11yFallback = false;
            try {
                JSONObject cfg = CfgClient.get(ctx);
                allowA11yFallback = "true".equalsIgnoreCase(Store.str(cfg, "a11y_fallback", "false"));
            } catch (Throwable ignore) { }
            String beforeFp = "";
            if (matched != null) {
                try { beforeFp = ExploreTracker.analyzeDump(VsUi.dump(did)).fingerprint; } catch (Throwable ignore) { }
            }

            // Prefer fast in-process VsUiDaemon inject_touch (~15-40ms) over slow su + /system/bin/input (~500-980ms)!
            boolean ok = false;
            String transport = "inject_touch";
            String tapRes = "";
            String inj = VsUi.injectClick(did, tapX, tapY);
            if (inj != null && inj.contains("\"ok\":true")) {
                ok = true;
                VsScreen.markAction(slot);
                // 针对部分 WebView / 自定义容器：inject_touch 返回成功但页面无反应时补打一次 a11y_click。
                // 安全约束：默认关闭（需 store 开关 a11y_fallback=true 才启用）；且仅对「明确 clickable 且带文本匹配」的
                // 非提交/开关类元素重试一次，避免慢页面或重复点击开关/提交造成二次触发。
                if (allowA11yFallback
                        && matched != null && matched.clickable && matched.score >= 60
                        && (!t.isEmpty() || !d.isEmpty())
                        && !isRiskyRetryTarget(t, d)
                        && !isRiskyRetryTarget(matched.text, matched.desc)
                        && !isSwitchLikeControl(matched.cls)
                        && !beforeFp.isEmpty() && !"empty".equals(beforeFp)) {
                    try {
                        Thread.sleep(320L);
                        String afterFp = ExploreTracker.analyzeDump(VsUi.dump(did)).fingerprint;
                        if (beforeFp.equals(afterFp)) {
                            String a11y = VsUi.a11yClick(did, tapX, tapY, !t.isEmpty() ? t : d);
                            if (a11y != null && a11y.contains("\"ok\":true")) {
                                transport = "inject_touch+a11y_fallback";
                            }
                        }
                    } catch (Throwable ignore) { }
                }
            } else {
                // Fallback 1: AccessibilityNodeInfo.ACTION_CLICK when we matched a concrete node
                if (matched != null) {
                    String a11y = VsUi.a11yClick(did, tapX, tapY, !t.isEmpty() ? t : d);
                    if (a11y != null && a11y.contains("\"ok\":true")) {
                        ok = true;
                        transport = "a11y_click";
                        VsScreen.markAction(slot);
                    }
                }
                // Fallback 2: su /system/bin/input (skip redundant conflict checks already performed above)
                if (!ok) {
                    tapRes = VsScreen.inputSlot(slot, true, "tap", String.valueOf(tapX), String.valueOf(tapY));
                    ok = tapRes != null && tapRes.contains("\"ok\":true");
                    transport = "input_tap";
                }
            }

            JSONObject out = new JSONObject();
            out.put("ok", ok);
            out.put("slot", slot > 0 ? slot : VsScreen.activeSlotId());
            out.put("displayId", did);
            if (migratedNow) out.put("migratedToVirtual", true);
            if (co.recovered) {
                out.put("conflictRecovered", true);
                out.put("conflictWaitedMs", co.waitedMs);
                out.put("conflictNote", co.note);
            }
            out.put("method", method);
            out.put("transport", transport);
            out.put("x", tapX);
            out.put("y", tapY);
            out.put("fx", Math.round((tapX / (double) w) * 1000.0) / 1000.0);
            out.put("fy", Math.round((tapY / (double) h) * 1000.0) / 1000.0);
            if (coordWarn[0] != null) out.put("coord_note", coordWarn[0]);
            if (note != null) out.put("note", note);
            if (matched != null) {
                JSONObject mj = new JSONObject();
                if (!matched.text.isEmpty()) mj.put("text", matched.text);
                if (!matched.desc.isEmpty()) mj.put("desc", matched.desc);
                mj.put("clickable", matched.clickable);
                JSONArray ba = new JSONArray();
                ba.put(matched.l); ba.put(matched.t); ba.put(matched.r); ba.put(matched.b);
                mj.put("bounds", ba);
                out.put("matched_node", mj);
            }
            if (!ok) out.put("raw_error", tapRes);
            Log.i(TAG, "dualTap(slot=" + slot + ") method=" + method + " via=" + transport + " at " + tapX + "," + tapY + " ok=" + ok);
            return out.toString();
        } catch (Throwable ex) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(ex)) + "\"}";
        }
    }

    private static final String[] RISKY_RETRY_WORDS = new String[]{
            "提交", "确认", "确定", "支付", "付款", "购买", "下单", "接受", "同意", "删除", "清空", "退出",
            "发送", "拨号", "拨打", "登录", "注册", "提交订单", "立即购买", "去支付", "授权", "允许",
            "submit", "confirm", "pay", "buy", "delete", "send", "login", "allow", "accept"
    };

    /** Switch/CheckBox/Toggle 等开关类控件点击会改变状态，自动补点会切回原状态，一律不重试。 */
    static boolean isSwitchLikeControl(String cls) {
        if (cls == null) return false;
        String c = cls.toLowerCase(Locale.US);
        return c.contains("switch") || c.contains("checkbox") || c.contains("toggle") || c.contains("radiobutton")
                || c.contains("compoundbutton");
    }

    /** 提交/支付/开关类目标不做自动补点，避免重复触发。 */
    static boolean isRiskyRetryTarget(String text, String desc) {
        String hay = ((text == null ? "" : text) + " " + (desc == null ? "" : desc)).toLowerCase(Locale.US);
        for (String w : RISKY_RETRY_WORDS) {
            if (hay.contains(w)) return true;
        }
        return false;
    }

    /** 快速滑动：优先走 VsUiDaemon inject_swipe（~20ms 启动），失败回退 /system/bin/input。 */    /** 快速滑动：优先走 VsUiDaemon inject_swipe（~20ms 启动），失败回退 /system/bin/input。 */
    static String fastSwipe(int slot, int x1, int y1, int x2, int y2, int durMs) {
        VsScreen.ensureSlotDisplaySynced(slot);
        VsScreen.ConflictOutcome co = VsScreen.resolveVirtualConflict(null, slot, 25000);
        if (co.blocked) return co.errorJson;
        int did = VsScreen.activeDisplay(slot);
        if (did < 0) return "{\"ok\":false,\"error\":\"虚拟屏未创建\"}";
        String inj = VsUi.injectSwipe(did, x1, y1, x2, y2, durMs);
        if (inj != null && inj.contains("\"ok\":true")) {
            VsScreen.markAction(slot);
            return "{\"ok\":true,\"slot\":" + (slot > 0 ? slot : VsScreen.activeSlotId())
                    + ",\"displayId\":" + did + ",\"transport\":\"inject_swipe\"}";
        }
        return VsScreen.inputSlot(slot, true, "swipe",
                String.valueOf(x1), String.valueOf(y1), String.valueOf(x2), String.valueOf(y2), String.valueOf(durMs));
    }

    /** 快速按键：优先走 VsUiDaemon inject_key，失败回退 /system/bin/input。 */
    static String fastKey(int slot, int keyCode) {
        VsScreen.ensureSlotDisplaySynced(slot);
        VsScreen.ConflictOutcome co = VsScreen.resolveVirtualConflict(null, slot, 25000);
        if (co.blocked) return co.errorJson;
        int did = VsScreen.activeDisplay(slot);
        if (did < 0) return "{\"ok\":false,\"error\":\"虚拟屏未创建\"}";
        String inj = VsUi.injectKey(did, keyCode);
        if (inj != null && inj.contains("\"ok\":true")) {
            VsScreen.markAction(slot);
            return "{\"ok\":true,\"slot\":" + (slot > 0 ? slot : VsScreen.activeSlotId())
                    + ",\"displayId\":" + did + ",\"transport\":\"inject_key\",\"keycode\":" + keyCode + "}";
        }
        return VsScreen.inputSlot(slot, true, "keyevent", String.valueOf(keyCode));
    }

    /** 列出手机桌面可启动的应用名称与包名；传入 query 时按领域意图智能排序返回候选应用（冷启动首选）。 */
    static String listApps(Context ctx) {
        return listApps(ctx, "");
    }

    static String listApps(Context ctx, String query) {
        try {
            List<ResolveInfo> ris = ctx.getPackageManager().queryIntentActivities(
                    new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0);
            List<ExploreTracker.AppEntry> entries = new java.util.ArrayList<ExploreTracker.AppEntry>();
            if (ris != null) {
                for (ResolveInfo ri : ris) {
                    if (ri.activityInfo == null) continue;
                    CharSequence n = ri.loadLabel(ctx.getPackageManager());
                    String lab = n == null ? "" : n.toString().trim();
                    entries.add(new ExploreTracker.AppEntry(lab, ri.activityInfo.packageName));
                }
            }
            String q = query == null ? "" : query.trim();
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("total_installed", entries.size());
            if (!q.isEmpty()) {
                List<ExploreTracker.RankedApp> ranked = ExploreTracker.rankCandidateApps(entries, q);
                JSONArray cand = new JSONArray();
                int cap = Math.min(ranked.size(), 25);
                for (int i = 0; i < cap; i++) {
                    ExploreTracker.RankedApp ra = ranked.get(i);
                    JSONObject item = new JSONObject();
                    item.put("label", ra.label);
                    item.put("package", ra.packageName);
                    item.put("score", ra.score);
                    if (!ra.reason.isEmpty()) item.put("reason", ra.reason);
                    cand.put(item);
                }
                o.put("query", q);
                o.put("count", cand.length());
                o.put("candidates", cand);
                if (cand.length() == 0) {
                    o.put("hint", "未匹配到相关应用，可传 query=\"\" 列出全部已装应用或用 ask_user 询问用户课表所在 App");
                }
            } else {
                JSONArray arr = new JSONArray();
                for (int i = 0; i < entries.size(); i++) {
                    ExploreTracker.AppEntry ae = entries.get(i);
                    arr.put(ae.label + " (" + ae.packageName + ")");
                }
                o.put("count", arr.length());
                o.put("apps", arr);
            }
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    /** 走 su 验证 root（KernelSU 界面读不到时用这个为准）。 */
    static String rootCheck() {
        try {
            SuExec.Result r = SuExec.run("id", 5000L);
            String out = r.output == null ? "" : r.output.trim();
            boolean ok = !r.timedOut && out.contains("uid=0");
            JSONObject o = new JSONObject();
            o.put("ok", true); o.put("root", ok); o.put("id", out);
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"root\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    /** 知识库快捷入口：全面委托 KbStore，支持目录、搜索、规则、个人画像与任意路径。 */
    private static String kb(Context ctx, String key) {
        try {
            if (key.equals("列表") || key.equals("目录")) return KbStore.list("", true);
            if (key.startsWith("搜索 ")) return KbStore.search(key.substring(3).trim(), "");
            String rel;
            if (key.isEmpty() || key.contains("索引")) rel = "INDEX.md";
            else if (key.contains("规则")) rel = "RULES.md";
            else if (key.contains("个人") || key.contains("我的信息") || key.contains("画像")) rel = "me/profile.md";
            else if (key.contains("偏好")) rel = "me/preferences.md";
            else if (key.contains("习惯")) rel = "me/habits.md";
            else if (key.contains("长期记忆") || key.equals("记忆")) rel = "memory/long_term.md";
            else if (key.contains("事实")) rel = "memory/facts.md";
            else if (key.contains("流程")) rel = "tasks/workflows.md";
            else if (key.contains("推送")) rel = "tasks/push_rules.md";
            else if (key.toUpperCase(Locale.US).contains("README") || key.contains("说明")) rel = "README.md";
            else if (key.contains("模板")) rel = "templates/app.md";
            else if (key.contains(".") || key.contains("/")) rel = key;
            else {
                rel = KbStore.resolveAppPath(key);
                if (rel == null) return "{\"ok\":false,\"error\":\"知识库未收录该条目，可用 kb_list/kb_search 查阅或 kb_write 新建\"}";
            }
            return KbStore.read(rel);
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    /** 读指定虚拟屏上的订单：返回「金额|店铺」列表，便于模型累加。 */
    private static String readOrders(int slot) {
        try {
            int did = VsScreen.activeDisplay(slot);
            JSONObject j = new JSONObject(VsUi.dump(did));
            JSONArray a = j.optJSONArray("nodes");
            if (a == null) return "{\"ok\":false,\"error\":\"no nodes\"}";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < a.length(); i++) {
                JSONObject n = a.getJSONObject(i);
                String t = n.optString("text", "").trim();
                String d = n.optString("desc", "").trim();
                String v = !t.isEmpty() ? t : d;
                if (!"实付款".equals(v)) continue;
                String amt = "";
                for (int k = i + 1; k < a.length() && k < i + 4; k++) {
                    String x = a.getJSONObject(k).optString("text", "").trim();
                    if (x.startsWith("¥")) { amt = x; break; }
                }
                String shop = "";
                for (int k = i - 1; k >= 0 && k > i - 40; k--) {
                    JSONObject m = a.getJSONObject(k);
                    String mtext = m.optString("text", "").trim();
                    String mdesc = m.optString("desc", "").trim();
                    String mv = !mtext.isEmpty() ? mtext : mdesc;
                    boolean st = mv.equals("交易成功") || mv.equals("已完成") || mv.equals("已使用")
                            || mv.equals("交易关闭") || mv.startsWith("待");
                    if (!st) continue;
                    if (k >= 2) {
                        JSONObject q = a.getJSONObject(k - 2);
                        String qv = q.optString("text", "").trim();
                        if (qv.isEmpty()) qv = q.optString("desc", "").trim();
                        if (!qv.isEmpty() && !qv.equals("门店") && !qv.equals("接受预订")) shop = qv;
                    }
                    if (shop.isEmpty() && k >= 1) {
                        JSONObject q = a.getJSONObject(k - 1);
                        String qv = q.optString("text", "").trim();
                        if (qv.isEmpty()) qv = q.optString("desc", "").trim();
                        shop = qv;
                    }
                    break;
                }
                sb.append(amt).append(" | ").append(shop).append("\n");
            }
            String out = VsScreen.esc(sb.toString());
            return "{\"ok\":true,\"text\":\"" + out + "\"}";
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    private static String filterRecent(Context ctx, int slot) {
        try {
            int did = VsScreen.activeDisplay(slot);
            int[] b = VsUi.find(did, "筛选", "筛选");
            if (b == null) return "{\"ok\":false,\"error\":\"找不到筛选按钮\"}";
            VsScreen.inputSlot(slot, "tap", String.valueOf((b[0] + b[2]) / 2), String.valueOf((b[1] + b[3]) / 2));
            Thread.sleep(1500);
            int W = VsScreen.screenW(slot), H = VsScreen.screenH(slot);
            VsScreen.inputSlot(slot, "tap", String.valueOf(Math.round(W * 0.1875f)), String.valueOf(Math.round(H * 0.3352f)));
            Thread.sleep(700);
            VsScreen.inputSlot(slot, "tap", String.valueOf(Math.round(W * 0.1875f)), String.valueOf(Math.round(H * 0.8124f)));
            Thread.sleep(700);
            VsScreen.inputSlot(slot, "tap", String.valueOf(Math.round(W * 0.7325f)), String.valueOf(Math.round(H * 0.9528f)));
            Thread.sleep(2000);
            return "{\"ok\":true,\"note\":\"已点 近1个月 + 交易成功 + 确认，等页面刷新\"}";
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String tap(Context ctx, String target) { return tapOnSlot(ctx, 0, target); }

    static String tapOnSlot(Context ctx, int slot, String target) {
        return dualTap(ctx, slot, target, target, false, -1, -1, false, -1, -1);
    }

    /** 判断目标是否为终端模拟器（如 Termux）；用于拦截模型误用视觉操作敲命令。 */
    static boolean isTerminalApp(String labelOrPkg) {
        if (labelOrPkg == null || labelOrPkg.trim().isEmpty()) return false;
        String s = labelOrPkg.trim().toLowerCase(Locale.US);
        return s.equals("termux") || s.startsWith("com.termux")
                || s.contains("termux")
                || s.equals("终端") || s.equals("终端模拟器") || s.equals("terminal")
                || s.equals("jackpal.androidterm") || s.equals("com.termoneplus");
    }

    static String openByLabel(Context ctx, String label) { return openByLabelOnSlot(ctx, 0, label); }

    static String openByLabelOnSlot(Context ctx, int slot, String label) {
        try {
            if (label == null || label.isEmpty()) return "{\"ok\":false,\"error\":\"缺少应用名\"}";
            String clean = label.trim();
            String pkg = null;
            if (clean.indexOf('.') > 0 && ctx.getPackageManager().getLaunchIntentForPackage(clean) != null) {
                pkg = clean;
            }
            String want = clean.toLowerCase(Locale.US);
            if (pkg == null) {
                List<ResolveInfo> ris = ctx.getPackageManager().queryIntentActivities(
                        new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0);
                Log.i(TAG, "launcher apps=" + (ris == null ? -1 : ris.size()));
                if (ris != null) {
                    for (int pass = 0; pass < 3 && pkg == null; pass++) {
                        for (ResolveInfo ri : ris) {
                            if (ri.activityInfo == null) continue;
                            CharSequence n = ri.loadLabel(ctx.getPackageManager());
                            String lab = n == null ? "" : n.toString();
                            String pn = ri.activityInfo.packageName.toLowerCase(Locale.US);
                            boolean hit;
                            if (pass == 0) hit = lab.equals(clean);
                            else if (pass == 1) hit = lab.contains(clean);
                            else hit = pn.endsWith("." + want) || pn.contains("." + want + ".");
                            if (hit) { pkg = ri.activityInfo.packageName; break; }
                        }
                    }
                }
            }
            if (pkg == null) return "{\"ok\":false,\"error\":\"app not found: " + VsScreen.esc(label) + "\"}";
            boolean existedBefore = VsScreen.getSlot(slot) != null;
            String c = VsScreen.createSlot(ctx, slot, false, 0, 0, 0);
            int effSlot = slot;
            try { effSlot = new JSONObject(c).optInt("slot", slot); } catch (Throwable ignore) { }
            String l = VsScreen.launch(ctx, effSlot, pkg);
            Log.i(TAG, "open(slot=" + effSlot + ") " + pkg + " => " + c + " | " + l);
            try {
                JSONObject lj = new JSONObject(l);
                if (!lj.optBoolean("ok", false)) {
                    // 若刚新建的空槽因用户正在真屏占用同名应用而礼让中断，顺手清理空虚屏避免残留黑屏浮标
                    if (!existedBefore && lj.optBoolean("conflict", false)) {
                        VsScreen.Slot curSlot = VsScreen.getSlot(effSlot);
                        if (curSlot != null && (curSlot.lastPkg == null || curSlot.lastPkg.isEmpty())) {
                            VsScreen.closeSlot(ctx, effSlot, false, Boolean.FALSE);
                        }
                    }
                    return l;
                }
                JSONObject out = new JSONObject();
                out.put("ok", true);
                out.put("slot", effSlot);
                out.put("package", pkg);
                out.put("create", new JSONObject(guard(c)));
                out.put("launch", lj);
                if (lj.optBoolean("conflictRecovered", false)) {
                    out.put("conflictRecovered", true);
                    out.put("conflictWaitedMs", lj.optLong("conflictWaitedMs", 0L));
                    out.put("conflictNote", lj.optString("conflictNote", ""));
                }
                return out.toString();
            } catch (Throwable ignore) { }
            return "{\"ok\":true,\"slot\":" + effSlot + ",\"package\":\"" + VsScreen.esc(pkg)
                    + "\",\"create\":" + guard(c) + ",\"launch\":" + guard(l) + "}";
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    private static String guard(String json) {
        if (json == null || json.isEmpty()) return "{\"ok\":false}";
        return json;
    }
}
