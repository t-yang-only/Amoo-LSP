package com.lead.amoo;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.Locale;

/**
 * 本地 9300 无障碍控件树与可靠点击客户端（优先拉起内置于 AmooLsp.apk 的按需型 VsUiDaemon，
 * 无需单独安装 VsUi.apk；空闲 45s 自动释放 UiAutomation 并退出，零常驻耗电）。
 * 内置多候选打分匹配（精确/前缀/包含 + clickable/enabled + 视觉坐标近邻消歧），杜绝误点 0x0 隐藏节点或错误标题栏。
 */
final class VsUi {
    private static final String TAG = "AmooVsUi";
    private static final Object WATCHER_LOCK = new Object();

    private VsUi() { }

    static final class NodeHit {
        final int l, t, r, b, cx, cy, score;
        final String text, desc, id, cls;
        final boolean clickable;
        final double dist;

        NodeHit(int l, int t, int r, int b, int score, String text, String desc, String id, String cls, boolean clickable, double dist) {
            this.l = l; this.t = t; this.r = r; this.b = b;
            this.cx = (l + r) / 2;
            this.cy = (t + b) / 2;
            this.score = score;
            this.text = text; this.desc = desc; this.id = id; this.cls = cls;
            this.clickable = clickable;
            this.dist = dist;
        }
    }

    /** 轻量心跳检测：仅访问 /ping（不触发控件树遍历、不重置空闲退出计时）。 */
    static boolean isAlive() {
        HttpURLConnection c = null;
        try {
            URL u = new URL("http://127.0.0.1:9300/ping");
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(450);
            c.setReadTimeout(800);
            return c.getResponseCode() == 200;
        } catch (Throwable ignore) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /**
     * 按需拉起内置于 AmooLsp.apk 的 VsUiDaemon（app_process + uiautomator.jar，空闲 45s 自动退出释放无障碍连接）。
     * 仅在极少数 ROM 无法启动内置 daemon 且手机装有旧版 com.lead.vsui 时才回退旧版。
     */
    static void ensureWatcherRunning() {
        synchronized (WATCHER_LOCK) {
            try {
                if (isAlive()) return;
                // fail-closed: never launch the 9300 daemon without an auth token (it would refuse all calls anyway)
                String tok = daemonToken();
                if (tok.isEmpty()) {
                    Log.w(TAG, "ensureWatcherRunning: VsServer token not ready, skip launching 9300 daemon");
                    return;
                }
                String sc = "APK=$(pm path com.lead.amoo 2>/dev/null | head -n 1 | sed 's/^package://'); "
                        + "if [ -n \"$APK\" ] && [ -f \"$APK\" ]; then "
                        + "mkdir -p /data/local/tmp/dalvik-cache; "
                        + "nohup env ANDROID_DATA=/data/local/tmp CLASSPATH=\"$APK:/system/framework/uiautomator.jar\" "
                        + "/system/bin/app_process /system/bin com.lead.amoo.VsUiDaemon --idle-ms " + VsUiDaemon.DEFAULT_IDLE_MS
                        + " --token " + SuExec.shQuote(tok)
                        + " > /data/local/tmp/vs_ui_daemon.log 2>&1 < /dev/null & fi";
                SuExec.run(sc, 4000L);
                for (int i = 0; i < 12; i++) {
                    Thread.sleep(200L);
                    if (isAlive()) return;
                }
                // Fallback only if legacy com.lead.vsui package is installed
                String fb = "if pm path com.lead.vsui >/dev/null 2>&1; then "
                        + "ps -A | grep -q com.lead.vsui || (nohup am instrument -w -e watch 1 -e cmd 0 com.lead.vsui/.VsUiInstr > /data/local/tmp/vs_watch.log 2>&1 < /dev/null &); fi";
                SuExec.run(fb, 4000L);
                for (int i = 0; i < 8; i++) {
                    Thread.sleep(250L);
                    if (isAlive()) return;
                }
            } catch (Throwable ignore) { }
        }
    }

    /** 所有虚拟屏关闭后主动通知内置 VsUiDaemon 退出，立即释放 UiAutomation 与内存。 */
    static void shutdownDaemonAsync() {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                HttpURLConnection c = null;
                try {
                    URL u = new URL(withTok("http://127.0.0.1:9300/shutdown"));
                    c = (HttpURLConnection) u.openConnection();
                    c.setConnectTimeout(400);
                    c.setReadTimeout(600);
                    c.getResponseCode();
                } catch (Throwable ignore) {
                } finally {
                    if (c != null) c.disconnect();
                }
            }
        }, "amoo-vsui-stop");
        t.setDaemon(true);
        t.start();
    }

    /** Appends the local X-Amoo-Vs-equivalent token query param expected by VsUiDaemon (9300). */
    private static String daemonToken() {
        try {
            String tok = VsServer.tokenValue();
            return tok == null ? "" : tok.trim();
        } catch (Throwable ignore) {
            return "";
        }
    }

    private static String withTok(String url) {
        try {
            String tok = daemonToken();
            if (tok.isEmpty()) return url;
            return url + (url.indexOf('?') >= 0 ? "&" : "?") + "tok=" + URLEncoder.encode(tok, "UTF-8");
        } catch (Throwable ignore) {
            return url;
        }
    }

    private static String httpGetWithWake(String urlStr, int readTimeoutMs) {
        urlStr = withTok(urlStr);
        String r = httpGet(urlStr, readTimeoutMs);
        if (r != null && r.contains("ui server not reachable")) {
            ensureWatcherRunning();
            r = httpGet(urlStr, readTimeoutMs);
        }
        return r;
    }

    static String dump(int displayId) {
        String r = httpGetWithWake("http://127.0.0.1:9300/dump?display=" + displayId, 8000);
        if (displayId > 0 && r != null && r.contains("\"nodes\":[]")) {
            try { Thread.sleep(350L); } catch (InterruptedException ignore) { }
            String r2 = httpGet(withTok("http://127.0.0.1:9300/dump?display=" + displayId), 8000);
            if (r2 != null && !r2.contains("\"nodes\":[]")) return r2;
            return r2 != null ? r2 : r;
        }
        if (displayId == 0 && r != null && r.contains("\"nodes\":[]")) {
            try {
                wakeAndUnlock();
                String r2 = httpGet(withTok("http://127.0.0.1:9300/dump?display=" + displayId), 8000);
                if (r2 != null && !r2.contains("\"nodes\":[]")) return r2;
            } catch (Throwable ignore) { }
        }
        return r;
    }

    /** 请求内置 VsUiDaemon 对匹配控件直接执行无障碍 ACTION_CLICK。 */
    static String a11yClick(int displayId, int x, int y, String text) {
        try {
            String q = "http://127.0.0.1:9300/a11y_click?display=" + displayId + "&x=" + x + "&y=" + y
                    + (text != null && !text.isEmpty() ? ("&text=" + URLEncoder.encode(text, "UTF-8")) : "");
            return httpGetWithWake(q, 5000);
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    /** 请求内置 VsUiDaemon 用 UiAutomation.injectInputEvent 注入触摸点击（~15-40ms，远快于 /system/bin/input）。 */
    static String injectClick(int displayId, int x, int y) {
        return httpGetWithWake("http://127.0.0.1:9300/click?display=" + displayId + "&x=" + x + "&y=" + y, 4000);
    }

    /** 请求内置 VsUiDaemon 用 UiAutomation.injectInputEvent 注入滑动。 */
    static String injectSwipe(int displayId, int x1, int y1, int x2, int y2, int durMs) {
        return httpGetWithWake("http://127.0.0.1:9300/swipe?display=" + displayId
                + "&x1=" + x1 + "&y1=" + y1 + "&x2=" + x2 + "&y2=" + y2 + "&dur=" + durMs, 5000);
    }

    /** 请求内置 VsUiDaemon 用 UiAutomation.injectInputEvent 注入按键。 */
    static String injectKey(int displayId, int keyCode) {
        return httpGetWithWake("http://127.0.0.1:9300/key?display=" + displayId + "&keycode=" + keyCode, 4000);
    }

    /** 请求内置 VsUiDaemon 用无障碍 ACTION_SET_TEXT 直接写入 UTF-8 文本（支持中文/符号，无需剪贴板）。 */
    static String setText(int displayId, String text) {
        try {
            String q = "http://127.0.0.1:9300/set_text?display=" + displayId
                    + "&text=" + URLEncoder.encode(text == null ? "" : text, "UTF-8");
            return httpGetWithWake(q, 5000);
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
        }
    }

    /** 精准判断物理主屏(displayId=0, type=INTERNAL)是否亮屏，不受同行 VIRTUAL viewport 影响。 */
    static boolean screenAwake() {
        try {
            String vp = run("dumpsys display | grep -m1 'DisplayViewport{type=INTERNAL'");
            if (vp != null) {
                int i = vp.indexOf("type=INTERNAL");
                if (i >= 0) {
                    int end = vp.indexOf('}', i);
                    String seg = end > i ? vp.substring(i, end) : vp.substring(i);
                    if (seg.contains("isActive=")) return seg.contains("isActive=true");
                }
            }
            return run("dumpsys power | grep -m1 mWakefulness=").contains("Awake");
        } catch (Throwable t) { return true; }
    }

    private static boolean keyguardShowing() {
        try { return run("dumpsys window | grep -m1 isKeyguardShowing").contains("true"); }
        catch (Throwable t) { return false; }
    }

    static void wakeAndUnlock() {
        try {
            if (!screenAwake()) { run("input keyevent 224"); Thread.sleep(900); }
            if (keyguardShowing()) {
                run("input swipe 540 1800 540 700 300");
                Thread.sleep(500);
            }
        } catch (Throwable ignore) { }
    }

    private static String httpGet(String urlStr, int readTimeoutMs) {
        HttpURLConnection c = null;
        try {
            URL u = new URL(urlStr);
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(1500);
            c.setReadTimeout(readTimeoutMs);
            InputStream in = c.getInputStream();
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

    /** 兼容旧接口：返回最佳匹配节点的 [l,t,r,b]，找不到 null。 */
    static int[] find(int displayId, String text, String desc) {
        NodeHit h = findBest(displayId, text, desc, -1.0, -1.0, 0, 0);
        return h == null ? null : new int[]{h.l, h.t, h.r, h.b};
    }

    /**
     * 多候选打分匹配控件：
     * - 严格剔除零尺寸、负区域、完全离屏的无效节点；
     * - 排序优先级：精确匹配 > 忽略大小写精确 > 前缀 > 包含 > resource-id 兜底；
     * - 加权 clickable / parentClickable / enabled，抑制超长无关句或全屏背景容器；
     * - 若提供视觉坐标 (hintFx, hintFy)，按归一化距离强力消歧同名按钮！
     */
    static NodeHit findBest(int displayId, String text, String desc, double hintFx, double hintFy, int screenW, int screenH) {
        try {
            String json = dump(displayId);
            return scoreBestFromDump(json, text, desc, hintFx, hintFy, screenW, screenH);
        } catch (Throwable t) {
            Log.w(TAG, "findBest: " + t);
            return null;
        }
    }

    /** 纯函数打分逻辑（便于离线单元测试验证）。 */
    static NodeHit scoreBestFromDump(String dumpJson, String text, String desc, double hintFx, double hintFy, int screenW, int screenH) {
        try {
            if (dumpJson == null || dumpJson.isEmpty()) return null;
            JSONObject o = new JSONObject(dumpJson);
            JSONArray nodes = o.optJSONArray("nodes");
            if (nodes == null || nodes.length() == 0) return null;
            String wt = text == null ? "" : text.trim();
            String wd = desc == null ? "" : desc.trim();
            if (wt.isEmpty() && wd.isEmpty()) return null;
            String wtLow = wt.toLowerCase(Locale.US);
            String wdLow = wd.toLowerCase(Locale.US);

            int sw = screenW > 0 ? screenW : 1200;
            int sh = screenH > 0 ? screenH : 2670;
            long screenArea = (long) sw * (long) sh;
            boolean hasHint = hintFx >= 0.0 && hintFx <= 1.0 && hintFy >= 0.0 && hintFy <= 1.0;

            NodeHit best = null;
            for (int i = 0; i < nodes.length(); i++) {
                JSONObject n = nodes.optJSONObject(i);
                if (n == null) continue;
                JSONArray b = n.optJSONArray("bounds");
                if (b == null || b.length() < 4) continue;
                int l = b.optInt(0, 0), t = b.optInt(1, 0), r = b.optInt(2, 0), bt = b.optInt(3, 0);
                int bw = r - l, bh = bt - t;
                if (bw <= 2 || bh <= 2 || r <= 0 || bt <= 0) continue;
                if (l >= sw || t >= sh) continue;

                String nt = n.optString("text", "").trim();
                String nd = n.optString("desc", "").trim();
                String nid = n.optString("id", "").trim();
                String ncls = n.optString("cls", "");
                int matchScore = matchTextScore(nt, nd, nid, wt, wtLow, wd, wdLow);
                if (matchScore <= 0) continue;

                boolean clickable = n.optBoolean("clickable", false);
                boolean parentClickable = n.optBoolean("parentClickable", false);
                boolean enabled = n.optBoolean("enabled", true);
                boolean editable = n.optBoolean("editable", false);

                int score = matchScore;
                if (clickable) score += 26;
                else if (parentClickable) score += 16;
                if (enabled) score += 8;
                else score -= 35;
                if (editable) score += 6;

                long area = (long) bw * (long) bh;
                if (screenArea > 0 && area > (long) (screenArea * 0.85)) {
                    score -= 45; // Penalize full-screen root/container layouts
                }

                int cx = Math.max(0, Math.min(sw - 1, (l + r) / 2));
                int cy = Math.max(0, Math.min(sh - 1, (t + bt) / 2));
                double dist = -1.0;
                if (hasHint) {
                    double nfx = cx / (double) sw;
                    double nfy = cy / (double) sh;
                    dist = Math.hypot(nfx - hintFx, nfy - hintFy);
                    int vx = (int) Math.round(hintFx * sw);
                    int vy = (int) Math.round(hintFy * sh);
                    if (vx >= l - 24 && vx <= r + 24 && vy >= t - 24 && vy <= bt + 24) {
                        score += 95; // Vision point falls directly inside or right on this node!
                    } else if (dist <= 0.08) {
                        score += 80;
                    } else if (dist <= 0.18) {
                        score += 45;
                    } else if (dist <= 0.30) {
                        score += 10;
                    } else {
                        score -= 65; // Far away from vision target -> don't steal click
                    }
                }

                if (best == null || score > best.score) {
                    best = new NodeHit(l, t, r, bt, score, nt, nd, nid, ncls, clickable || parentClickable, dist);
                }
            }
            return best;
        } catch (Throwable t) {
            Log.w(TAG, "scoreBestFromDump: " + t);
            return null;
        }
    }

    /** 查找坐标 (x,y) 处最内层可见节点（用于视觉坐标点击后的诊断回报）。 */
    static NodeHit nodeAtPoint(int displayId, int x, int y, int screenW, int screenH) {
        try {
            String json = dump(displayId);
            JSONObject o = new JSONObject(json);
            JSONArray nodes = o.optJSONArray("nodes");
            if (nodes == null) return null;
            NodeHit best = null;
            long bestArea = Long.MAX_VALUE;
            for (int i = 0; i < nodes.length(); i++) {
                JSONObject n = nodes.optJSONObject(i);
                if (n == null) continue;
                JSONArray b = n.optJSONArray("bounds");
                if (b == null || b.length() < 4) continue;
                int l = b.optInt(0, 0), t = b.optInt(1, 0), r = b.optInt(2, 0), bt = b.optInt(3, 0);
                if (r <= l || bt <= t) continue;
                if (x >= l && x <= r && y >= t && y <= bt) {
                    long area = (long) (r - l) * (long) (bt - t);
                    if (area < bestArea) {
                        bestArea = area;
                        best = new NodeHit(l, t, r, bt, 1,
                                n.optString("text", ""), n.optString("desc", ""),
                                n.optString("id", ""), n.optString("cls", ""),
                                n.optBoolean("clickable", false) || n.optBoolean("parentClickable", false), 0.0);
                    }
                }
            }
            return best;
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static int matchTextScore(String nt, String nd, String nid,
                                      String wt, String wtLow, String wd, String wdLow) {
        int best = 0;
        if (!wt.isEmpty()) {
            best = Math.max(best, fieldScore(nt, wt, wtLow));
            best = Math.max(best, fieldScore(nd, wt, wtLow));
            if (best == 0 && !nid.isEmpty()) {
                String idTail = nid;
                int sl = idTail.lastIndexOf('/');
                if (sl >= 0) idTail = idTail.substring(sl + 1);
                if (idTail.equalsIgnoreCase(wt)) best = 35;
                else if (idTail.toLowerCase(Locale.US).contains(wtLow) && wtLow.length() >= 3) best = 15;
            }
        }
        if (!wd.isEmpty()) {
            best = Math.max(best, fieldScore(nd, wd, wdLow));
            best = Math.max(best, fieldScore(nt, wd, wdLow));
        }
        return best;
    }

    private static int fieldScore(String actual, String want, String wantLow) {
        if (actual == null || actual.isEmpty() || want.isEmpty()) return 0;
        if (actual.equals(want)) return 105;
        String actLow = actual.toLowerCase(Locale.US);
        if (actLow.equals(wantLow)) return 95;
        if (actLow.startsWith(wantLow)) {
            int extra = Math.min(25, Math.max(0, actual.length() - want.length()));
            return 72 - extra;
        }
        if (actLow.contains(wantLow)) {
            int extra = Math.min(35, Math.max(0, actual.length() - want.length()));
            return Math.max(20, 56 - extra);
        }
        return 0;
    }

    private static String run(String cmd) throws Exception {
        SuExec.Result r = SuExec.run(cmd, 5000L);
        return r.output == null ? "" : r.output.trim();
    }
}
