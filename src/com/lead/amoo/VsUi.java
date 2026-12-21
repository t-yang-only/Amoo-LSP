package com.lead.amoo;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;

/**
 * 通过 com.lead.vsui 的本地 9300 HTTP 读取任意 displayId 的控件树（支持熄屏无头虚拟屏，不误唤醒主屏）。
 */
final class VsUi {
    private static final String TAG = "AmooVsUi";

    private VsUi() { }

    static boolean isAlive() {
        java.net.HttpURLConnection c = null;
        try {
            java.net.URL u = new java.net.URL("http://127.0.0.1:9300/dump?display=-1");
            c = (java.net.HttpURLConnection) u.openConnection();
            c.setConnectTimeout(600);
            c.setReadTimeout(1200);
            int code = c.getResponseCode();
            return code == 200;
        } catch (Throwable ignore) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 确保 vsui (9300) 在运行；崩溃时自动拉起，不触碰物理屏幕。 */
    static void ensureWatcherRunning() {
        try {
            if (isAlive()) return;
            String sc = "ps -A | grep -q com.lead.vsui || (nohup am instrument -w -e watch 1 -e cmd 0 com.lead.vsui/.VsUiInstr > /data/local/tmp/vs_watch.log 2>&1 &)";
            new ProcessBuilder("su", "-c", sc).start();
            for (int i = 0; i < 6; i++) {
                Thread.sleep(250L);
                if (isAlive()) return;
            }
        } catch (Throwable ignore) { }
    }

    static String dump(int displayId) {
        if (displayId > 0) {
            VsScreen.Slot s = VsScreen.getSlotByDisplayId(displayId);
            if (s != null) {
                try { VsScreen.ensureOnVirtual(s.slot); } catch (Throwable ignore) { }
            }
        }
        String r = dumpOnce(displayId);
        if (r != null && r.contains("ui server not reachable")) {
            ensureWatcherRunning();
            r = dumpOnce(displayId);
        }
        // 虚拟屏 (displayId > 0) 绝不强制唤醒物理主屏；仅短暂重试一次等待窗口就绪
        if (displayId > 0 && r != null && r.contains("\"nodes\":[]")) {
            try { Thread.sleep(350L); } catch (InterruptedException ignore) { }
            String r2 = dumpOnce(displayId);
            if (r2 != null && !r2.contains("\"nodes\":[]")) return r2;
            return r2 != null ? r2 : r;
        }
        // 仅当显式操作物理主屏(0)且节点为空时才唤醒解锁
        if (displayId == 0 && r != null && r.contains("\"nodes\":[]")) {
            try {
                wakeAndUnlock();
                String r2 = dumpOnce(displayId);
                if (r2 != null && !r2.contains("\"nodes\":[]")) return r2;
            } catch (Throwable ignore) { }
        }
        return r;
    }

    /** 精准判断物理主屏(displayId=0, type=INTERNAL)是否亮屏，不受同行 VIRTUAL viewport 影响。 */
    static boolean screenAwake() {
        try {
            String vp = run("su", "-c", "dumpsys display | grep -m1 'DisplayViewport{type=INTERNAL'");
            if (vp != null) {
                int i = vp.indexOf("type=INTERNAL");
                if (i >= 0) {
                    int end = vp.indexOf('}', i);
                    String seg = end > i ? vp.substring(i, end) : vp.substring(i);
                    if (seg.contains("isActive=")) return seg.contains("isActive=true");
                }
            }
            return run("su", "-c", "dumpsys power | grep -m1 mWakefulness=").contains("Awake");
        } catch (Throwable t) { return true; }
    }

    private static boolean keyguardShowing() {
        try { return run("su", "-c", "dumpsys window | grep -m1 isKeyguardShowing").contains("true"); }
        catch (Throwable t) { return false; }
    }

    static void wakeAndUnlock() {
        try {
            if (!screenAwake()) { run("su", "-c", "input keyevent 224"); Thread.sleep(900); }
            if (keyguardShowing()) {
                run("su", "-c", "input swipe 540 1800 540 700 300");
                Thread.sleep(500);
            }
        } catch (Throwable ignore) { }
    }

    private static String dumpOnce(int displayId) {
        java.net.HttpURLConnection c = null;
        try {
            java.net.URL u = new java.net.URL("http://127.0.0.1:9300/dump?display=" + displayId);
            c = (java.net.HttpURLConnection) u.openConnection();
            c.setConnectTimeout(1500);
            c.setReadTimeout(8000);
            java.io.InputStream in = c.getInputStream();
            StringBuilder sb = new StringBuilder();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) sb.append(new String(buf, 0, n, "UTF-8"));
            in.close();
            return sb.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"ui server not reachable: " + VsScreen.esc(String.valueOf(t)) + "\"}";
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 按 text/desc 找节点，返回 [l,t,r,b]，找不到 null。 */
    static int[] find(int displayId, String text, String desc) {
        try {
            String json = dump(displayId);
            JSONObject o = new JSONObject(json);
            JSONArray nodes = o.optJSONArray("nodes");
            if (nodes == null) return null;
            for (int i = 0; i < nodes.length(); i++) {
                JSONObject n = nodes.getJSONObject(i);
                String t = n.optString("text", "");
                String d = n.optString("desc", "");
                String id = n.optString("id", "");
                boolean hit = (text != null && !text.isEmpty()
                        && (t.contains(text) || d.contains(text) || id.contains(text)))
                        || (desc != null && !desc.isEmpty() && (d.contains(desc) || t.contains(desc)));
                if (hit) {
                    JSONArray b = n.getJSONArray("bounds");
                    return new int[]{b.getInt(0), b.getInt(1), b.getInt(2), b.getInt(3)};
                }
            }
        } catch (Throwable t) { Log.w(TAG, "find: " + t); }
        return null;
    }

    private static String run(String... argv) throws Exception {
        Process p = new ProcessBuilder(argv).redirectErrorStream(true).start();
        StringBuilder sb = new StringBuilder();
        BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
        String l;
        while ((l = r.readLine()) != null) sb.append(l).append('\n');
        p.waitFor();
        return sb.toString().trim();
    }
}
