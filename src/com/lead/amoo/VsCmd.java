package com.lead.amoo;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.util.Log;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 口令路由：虚拟屏多槽位操作、知识库自由读写快捷口令、root 检查与淘宝快捷动作。
 */
final class VsCmd {
    private static final String TAG = "AmooVsCmd";
    private static final Map<String, Long> sSeen = new ConcurrentHashMap<String, Long>();

    private VsCmd() { }

    static String run(Context ctx, String raw) { return runOnSlot(ctx, 0, raw); }

    static String runOnSlot(Context ctx, int slot, String raw) {
        try {
            if (raw == null) return "{\"ok\":false,\"error\":\"empty\"}";
            String rawLow = raw.toLowerCase();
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

            String s = raw.replace("虚拟屏", " ").replace("vs ", " ").replace("vs:", " ")
                    .replace("一下", " ").replace("点击", "点").trim();
            s = s.replaceFirst("^(在|用|请|帮我|把|给我|我|来)+", "").trim();
            if (s.startsWith("开 ")) s = s.replace("开 ", "打开 ");
            String low = s.toLowerCase();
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

    /** 列出手机桌面可启动的应用名称与包名，方便精确调用 vs_open。 */
    static String listApps(Context ctx) {
        try {
            List<ResolveInfo> ris = ctx.getPackageManager().queryIntentActivities(
                    new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0);
            org.json.JSONArray arr = new org.json.JSONArray();
            if (ris != null) {
                for (ResolveInfo ri : ris) {
                    if (ri.activityInfo == null) continue;
                    CharSequence n = ri.loadLabel(ctx.getPackageManager());
                    String lab = n == null ? "" : n.toString().trim();
                    arr.put(lab + " (" + ri.activityInfo.packageName + ")");
                }
            }
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("ok", true);
            o.put("count", arr.length());
            o.put("apps", arr);
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    /** 走 su 验证 root（KernelSU 界面读不到时用这个为准）。 */
    static String rootCheck() {
        try {
            Process p = new ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start();
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
            StringBuilder sb = new StringBuilder(); String l;
            while ((l = r.readLine()) != null) sb.append(l).append(' ');
            r.close(); p.waitFor();
            String out = sb.toString().trim();
            boolean ok = out.contains("uid=0");
            org.json.JSONObject o = new org.json.JSONObject();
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
            else if (key.toUpperCase().contains("README") || key.contains("说明")) rel = "README.md";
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
            org.json.JSONObject j = new org.json.JSONObject(VsUi.dump(did));
            org.json.JSONArray a = j.optJSONArray("nodes");
            if (a == null) return "{\"ok\":false,\"error\":\"no nodes\"}";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < a.length(); i++) {
                org.json.JSONObject n = a.getJSONObject(i);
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
                    org.json.JSONObject m = a.getJSONObject(k);
                    String mtext = m.optString("text", "").trim();
                    String mdesc = m.optString("desc", "").trim();
                    String mv = !mtext.isEmpty() ? mtext : mdesc;
                    boolean st = mv.equals("交易成功") || mv.equals("已完成") || mv.equals("已使用")
                            || mv.equals("交易关闭") || mv.startsWith("待");
                    if (!st) continue;
                    if (k >= 2) {
                        org.json.JSONObject q = a.getJSONObject(k - 2);
                        String qv = q.optString("text", "").trim();
                        if (qv.isEmpty()) qv = q.optString("desc", "").trim();
                        if (!qv.isEmpty() && !qv.equals("门店") && !qv.equals("接受预订")) shop = qv;
                    }
                    if (shop.isEmpty() && k >= 1) {
                        org.json.JSONObject q = a.getJSONObject(k - 1);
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
            VsScreen.ensureOnVirtual(slot);
            return "{\"ok\":true,\"note\":\"已点 近1个月 + 交易成功 + 确认，等页面刷新\"}";
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String tap(Context ctx, String target) { return tapOnSlot(ctx, 0, target); }

    static String tapOnSlot(Context ctx, int slot, String target) {
        try {
            int did = VsScreen.activeDisplay(slot);
            int[] b = VsUi.find(did, target, target);
            if (b == null) return "{\"ok\":false,\"error\":\"找不到控件: " + VsScreen.esc(target) + "\"}";
            int cx = (b[0] + b[2]) / 2, cy = (b[1] + b[3]) / 2;
            String r = VsScreen.inputSlot(slot, "tap", String.valueOf(cx), String.valueOf(cy));
            Log.i(TAG, "tap(slot=" + slot + ") " + target + " at " + cx + "," + cy + " => " + r);
            return r;
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    static String openByLabel(Context ctx, String label) { return openByLabelOnSlot(ctx, 0, label); }

    static String openByLabelOnSlot(Context ctx, int slot, String label) {
        try {
            if (label == null || label.isEmpty()) return "{\"ok\":false,\"error\":\"缺少应用名\"}";
            String clean = label.trim();
            String pkg = null;
            // Direct package name check first
            if (clean.indexOf('.') > 0 && ctx.getPackageManager().getLaunchIntentForPackage(clean) != null) {
                pkg = clean;
            }
            String want = clean.toLowerCase();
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
                            String pn = ri.activityInfo.packageName.toLowerCase();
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
            String c = VsScreen.createSlot(ctx, slot, false, 0, 0, 0);
            int effSlot = slot;
            try { effSlot = new org.json.JSONObject(c).optInt("slot", slot); } catch (Throwable ignore) { }
            String l = VsScreen.launch(ctx, effSlot, pkg);
            Log.i(TAG, "open(slot=" + effSlot + ") " + pkg + " => " + c + " | " + l);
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
