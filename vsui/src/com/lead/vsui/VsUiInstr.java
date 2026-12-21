package com.lead.vsui;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.util.SparseArray;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Root/instrumentation 控件树读取与可靠点击服务（监听 127.0.0.1:9300）。
 * 改进点：
 * 1. UiAutomation.setServiceInfo 只在初始化时配置一次，避免每次 /dump 重置 AMS 窗口缓存；
 * 2. 全程 mUaLock 互斥 + 固定线程池 + Socket SO_TIMEOUT，杜绝并发竞态与线程泄漏；
 * 3. 过滤不可见/零尺寸/越界节点，保留无文字但可点击/可编辑控件（带 id/cls），附带 visible/enabled/editable/selected/checked/parentClickable；
 * 4. 新增 /a11y_click 与 /click 端点，为 WebView / 独立虚拟屏提供控件树 ACTION_CLICK 与 UiAutomation.injectInputEvent 双重兜底。
 */
public class VsUiInstr extends Instrumentation {
    private static final String TAG = "VsUiInstr";
    private static final int MAX_WALK_DEPTH = 42;
    private static final int MAX_NODES = 600;

    private Bundle mArgs;
    private int mAll = -1, mWins = -1;
    private String mErr;
    private final Object mUaLock = new Object();
    private volatile boolean mServiceConfigured = false;
    private static volatile Method sSetDisplayIdMethod;

    @Override public void onCreate(Bundle arguments) {
        mArgs = arguments;
        super.onCreate(arguments);
        start();
    }

    @Override public void onStart() {
        Bundle a = mArgs;
        try {
            String watch = a == null ? null : a.getString("watch");
            if ("1".equals(watch) || "true".equals(watch)) {
                loop();
                return;
            }
            int display = -1;
            String ds = a == null ? null : a.getString("display");
            if (ds != null && !ds.isEmpty()) display = Integer.parseInt(ds.trim());
            String out = a == null ? null : a.getString("out");
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("display", display);
            JSONArray ns = collect(display);
            o.put("nodes", ns);
            o.put("all", mAll);
            o.put("wins", mWins);
            if (mErr != null) o.put("err", mErr);
            String text = o.toString();
            if (out == null || out.isEmpty()) out = getContext().getFilesDir() + "/nodes.json";
            writeText(out, text);
            finish(0, null);
        } catch (Throwable t) {
            try {
                String out = a == null ? null : a.getString("out");
                if (out == null || out.isEmpty()) out = getContext().getFilesDir() + "/nodes.json";
                writeText(out, "{\"ok\":false,\"error\":\"" + String.valueOf(t).replace("\"", "'") + "\"}");
            } catch (Throwable ignore) { }
            finish(1, null);
        }
    }

    private void writeText(String path, String text) throws Exception {
        File f = new File(path);
        File p = f.getParentFile();
        if (p != null && !p.exists()) p.mkdirs();
        FileOutputStream fos = new FileOutputStream(f);
        fos.write(text.getBytes("UTF-8"));
        fos.close();
    }

    private UiAutomation ensureUiAutomation() {
        UiAutomation ua = getUiAutomation();
        if (ua != null && !mServiceConfigured) {
            try {
                AccessibilityServiceInfo info = ua.getServiceInfo();
                if (info == null) info = new AccessibilityServiceInfo();
                info.eventTypes = AccessibilityEvent.TYPES_ALL_MASK;
                info.feedbackType = AccessibilityServiceInfo.FEEDBACK_ALL_MASK;
                info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                        | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                        | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
                ua.setServiceInfo(info);
                mServiceConfigured = true;
            } catch (Throwable t) {
                Log.w(TAG, "setServiceInfo err: " + t);
            }
        }
        return ua;
    }

    private List<AccessibilityWindowInfo> windowsForDisplay(UiAutomation ua, int display) {
        SparseArray<List<AccessibilityWindowInfo>> all = ua.getWindowsOnAllDisplays();
        mAll = all == null ? -2 : all.size();
        List<AccessibilityWindowInfo> wins = null;
        if (display >= 0) {
            if (all != null) wins = all.get(display);
        } else {
            wins = ua.getWindows();
        }
        mWins = wins == null ? -2 : wins.size();
        return wins;
    }

    private JSONArray collect(int display) {
        JSONArray out = new JSONArray();
        synchronized (mUaLock) {
            try {
                UiAutomation ua = ensureUiAutomation();
                if (ua == null) return out;
                List<AccessibilityWindowInfo> wins = windowsForDisplay(ua, display);
                if (wins != null) {
                    collectFromWindows(wins, out, true);
                    // 兜底：部分应用（如微信）或独立虚拟屏上根/容器节点可能误报 isVisibleToUser=false，
                    // 若首轮仅抓到 <= 2 个节点，则放宽 visible 过滤（仍严格校验屏幕内有效 bounds > 2x2）重新采集。
                    if (out.length() <= 2) {
                        JSONArray fallback = new JSONArray();
                        collectFromWindows(wins, fallback, false);
                        if (fallback.length() > out.length()) out = fallback;
                    }
                }
                if ((display == 0 || display < 0) && out.length() <= 2) {
                    AccessibilityNodeInfo activeRoot = ua.getRootInActiveWindow();
                    if (activeRoot != null) {
                        try {
                            JSONArray ar = new JSONArray();
                            walk(activeRoot, ar, 0, false, false);
                            if (ar.length() > out.length()) out = ar;
                        } finally {
                            try { activeRoot.recycle(); } catch (Throwable ignore) { }
                        }
                    }
                }
            } catch (Throwable t) {
                mErr = String.valueOf(t);
                Log.w(TAG, "collect(" + display + ") err: " + t);
            }
        }
        return out;
    }

    private void collectFromWindows(List<AccessibilityWindowInfo> wins, JSONArray out, boolean visibleOnly) {
        for (AccessibilityWindowInfo w : wins) {
            if (w == null) continue;
            AccessibilityNodeInfo root = w.getRoot();
            if (root == null) continue;
            try {
                walk(root, out, 0, false, visibleOnly);
            } finally {
                try { root.recycle(); } catch (Throwable ignore) { }
            }
            if (out.length() >= MAX_NODES) break;
        }
    }

    private JSONArray collectFocused(int display) {
        JSONArray out = new JSONArray();
        synchronized (mUaLock) {
            try {
                UiAutomation ua = ensureUiAutomation();
                if (ua == null) return out;
                SparseArray<List<AccessibilityWindowInfo>> all = ua.getWindowsOnAllDisplays();
                if (all == null) return out;
                List<AccessibilityWindowInfo> wins = all.get(display);
                if (wins == null) return out;
                for (AccessibilityWindowInfo w : wins) {
                    if (w == null || !w.isFocused()) continue;
                    AccessibilityNodeInfo root = w.getRoot();
                    if (root == null) continue;
                    try {
                        CharSequence pkg = root.getPackageName();
                        if (pkg == null || !pkg.toString().startsWith("com.stepos.ailauncher")) continue;
                        walk(root, out, 0, false, true);
                    } finally {
                        try { root.recycle(); } catch (Throwable ignore) { }
                    }
                }
            } catch (Throwable ignore) { }
        }
        return out;
    }

    private void walk(AccessibilityNodeInfo n, JSONArray out, int depth, boolean ancestorClickable, boolean visibleOnly) {
        if (n == null || depth > MAX_WALK_DEPTH || out.length() >= MAX_NODES) return;
        try {
            if (visibleOnly && !n.isVisibleToUser()) return;
            Rect r = new Rect();
            n.getBoundsInScreen(r);
            int bw = r.width();
            int bh = r.height();
            boolean validBounds = bw > 2 && bh > 2 && r.right > 0 && r.bottom > 0;

            CharSequence tc = n.getText();
            CharSequence dc = n.getContentDescription();
            String txt = tc == null ? "" : tc.toString().trim();
            String desc = dc == null ? "" : dc.toString().trim();
            String id = n.getViewIdResourceName();
            boolean clickable = n.isClickable();
            boolean editable = n.isEditable();
            boolean checkable = n.isCheckable();
            boolean enabled = n.isEnabled();
            boolean effClickable = clickable || ancestorClickable;

            boolean hasLabel = txt.length() > 0 || desc.length() > 0;
            boolean usefulControl = !hasLabel && (clickable || editable || checkable) && enabled
                    && ((id != null && !id.isEmpty()) || (bw >= 24 && bh >= 24 && bw <= 420 && bh <= 420));

            if (validBounds && (hasLabel || usefulControl)) {
                JSONObject o = new JSONObject();
                o.put("text", txt);
                o.put("desc", desc);
                if (id != null && !id.isEmpty()) o.put("id", id);
                o.put("cls", String.valueOf(n.getClassName()));
                o.put("clickable", clickable);
                if (effClickable && !clickable) o.put("parentClickable", true);
                o.put("enabled", enabled);
                if (editable) o.put("editable", true);
                if (n.isPassword()) o.put("password", true);
                if (n.isFocused()) o.put("focused", true);
                if (n.isSelected()) o.put("selected", true);
                if (n.isChecked()) o.put("checked", true);
                JSONArray b = new JSONArray();
                b.put(r.left); b.put(r.top); b.put(r.right); b.put(r.bottom);
                o.put("bounds", b);
                out.put(o);
            }

            int c = n.getChildCount();
            boolean nextAncClick = clickable || (ancestorClickable && depth < 3);
            for (int i = 0; i < c && out.length() < MAX_NODES; i++) {
                AccessibilityNodeInfo ch = n.getChild(i);
                if (ch != null) {
                    try { walk(ch, out, depth + 1, nextAncClick, visibleOnly); }
                    finally { try { ch.recycle(); } catch (Throwable ignore) { } }
                }
            }
        } catch (Throwable ignore) { }
    }

    /** 通过无障碍树直接找到包含 (x,y) 或匹配 text 的最内层可点击节点并执行 ACTION_CLICK。 */
    private JSONObject performA11yClick(int display, int x, int y, String text) {
        JSONObject res = new JSONObject();
        synchronized (mUaLock) {
            try {
                UiAutomation ua = ensureUiAutomation();
                if (ua == null) {
                    res.put("ok", false); res.put("error", "no UiAutomation"); return res;
                }
                List<AccessibilityWindowInfo> wins = windowsForDisplay(ua, display);
                if (wins == null || wins.isEmpty()) {
                    res.put("ok", false); res.put("error", "no windows on display " + display); return res;
                }
                AccessibilityNodeInfo[] best = new AccessibilityNodeInfo[1];
                int[] bestScore = new int[]{Integer.MIN_VALUE};
                Rect[] bestRect = new Rect[1];
                for (int pass = 0; pass < 2 && best[0] == null; pass++) {
                    boolean visOnly = (pass == 0);
                    for (AccessibilityWindowInfo w : wins) {
                        if (w == null) continue;
                        AccessibilityNodeInfo root = w.getRoot();
                        if (root == null) continue;
                        findClickCandidate(root, x, y, text == null ? "" : text.trim(), 0, visOnly, best, bestScore, bestRect);
                        if (root != best[0]) {
                            try { root.recycle(); } catch (Throwable ignore) { }
                        }
                    }
                }
                if (best[0] == null) {
                    res.put("ok", false); res.put("error", "no matching a11y node"); return res;
                }
                AccessibilityNodeInfo target = best[0];
                AccessibilityNodeInfo cur = target;
                boolean clicked = false;
                String clickedCls = String.valueOf(cur.getClassName());
                for (int hop = 0; hop < 4 && cur != null; hop++) {
                    if (cur.isClickable() && cur.isEnabled()) {
                        clicked = cur.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                        clickedCls = String.valueOf(cur.getClassName());
                        if (clicked) break;
                    }
                    AccessibilityNodeInfo parent = cur.getParent();
                    if (cur != target) { try { cur.recycle(); } catch (Throwable ignore) { } }
                    cur = parent;
                }
                if (cur != null && cur != target) { try { cur.recycle(); } catch (Throwable ignore) { } }
                if (!clicked) {
                    clicked = target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                }
                try { target.recycle(); } catch (Throwable ignore) { }
                res.put("ok", clicked);
                res.put("method", "a11y_click");
                res.put("cls", clickedCls);
                if (bestRect[0] != null) {
                    JSONArray b = new JSONArray();
                    b.put(bestRect[0].left); b.put(bestRect[0].top); b.put(bestRect[0].right); b.put(bestRect[0].bottom);
                    res.put("bounds", b);
                }
                return res;
            } catch (Throwable t) {
                try { res.put("ok", false); res.put("error", String.valueOf(t)); } catch (Throwable ignore) { }
                return res;
            }
        }
    }

    private void findClickCandidate(AccessibilityNodeInfo n, int x, int y, String wantText, int depth,
                                    boolean visibleOnly,
                                    AccessibilityNodeInfo[] best, int[] bestScore, Rect[] bestRect) {
        if (n == null || depth > MAX_WALK_DEPTH || (visibleOnly && !n.isVisibleToUser())) return;
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        if (r.width() <= 2 || r.height() <= 2 || r.right <= 0 || r.bottom <= 0) return;

        boolean hasPt = x >= 0 && y >= 0;
        boolean containsPt = hasPt && r.contains(x, y);
        String txt = n.getText() == null ? "" : n.getText().toString().trim();
        String desc = n.getContentDescription() == null ? "" : n.getContentDescription().toString().trim();
        boolean textMatch = !wantText.isEmpty() && (txt.equals(wantText) || desc.equals(wantText)
                || txt.contains(wantText) || desc.contains(wantText));

        if (containsPt || textMatch) {
            int score = 0;
            if (containsPt) score += 60;
            if (textMatch) {
                score += (txt.equals(wantText) || desc.equals(wantText)) ? 90 : 50;
            }
            if (n.isClickable()) score += 30;
            if (n.isEnabled()) score += 10;
            // Prefer tighter (smaller area) inner widgets when point hits multiple nested views
            long area = (long) r.width() * (long) r.height();
            if (area > 0) score -= (int) Math.min(45, area / 40000L);
            if (score > bestScore[0]) {
                if (best[0] != null) { try { best[0].recycle(); } catch (Throwable ignore) { } }
                best[0] = AccessibilityNodeInfo.obtain(n);
                bestScore[0] = score;
                bestRect[0] = new Rect(r);
            }
        }
        int c = n.getChildCount();
        for (int i = 0; i < c; i++) {
            AccessibilityNodeInfo ch = n.getChild(i);
            if (ch != null) {
                try { findClickCandidate(ch, x, y, wantText, depth + 1, visibleOnly, best, bestScore, bestRect); }
                finally { try { ch.recycle(); } catch (Throwable ignore) { } }
            }
        }
    }

    /** 通过无障碍 ACTION_SET_TEXT 直接向焦点（或首个可编辑）输入框写入 UTF-8 文本（支持中文/符号，不污染剪贴板）。 */
    private JSONObject performSetText(int display, String text) {
        JSONObject res = new JSONObject();
        synchronized (mUaLock) {
            AccessibilityNodeInfo best = null;
            try {
                UiAutomation ua = ensureUiAutomation();
                if (ua == null) { res.put("ok", false); res.put("error", "no UiAutomation"); return res; }
                List<AccessibilityWindowInfo> wins = windowsForDisplay(ua, display);
                if (wins == null || wins.isEmpty()) { res.put("ok", false); res.put("error", "no windows on display " + display); return res; }
                AccessibilityNodeInfo[] holder = new AccessibilityNodeInfo[1];
                int[] bestScore = new int[]{-1};
                for (int pass = 0; pass < 2 && holder[0] == null; pass++) {
                    boolean visOnly = (pass == 0);
                    for (AccessibilityWindowInfo w : wins) {
                        if (w == null) continue;
                        AccessibilityNodeInfo root = w.getRoot();
                        if (root == null) continue;
                        try {
                            findEditableCandidate(root, 0, visOnly, holder, bestScore);
                        } finally {
                            try { root.recycle(); } catch (Throwable ignore) { }
                        }
                    }
                }
                if ((display == 0 || display < 0) && holder[0] == null) {
                    AccessibilityNodeInfo activeRoot = ua.getRootInActiveWindow();
                    if (activeRoot != null) {
                        try { findEditableCandidate(activeRoot, 0, false, holder, bestScore); }
                        finally { try { activeRoot.recycle(); } catch (Throwable ignore) { } }
                    }
                }
                best = holder[0];
                if (best == null) {
                    res.put("ok", false);
                    res.put("error", "no editable node on display " + display);
                    return res;
                }
                Bundle args = new Bundle();
                args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text == null ? "" : text);
                boolean ok = best.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
                res.put("ok", ok);
                res.put("method", "a11y_set_text");
                res.put("displayId", display);
                res.put("id", best.getViewIdResourceName() == null ? "" : best.getViewIdResourceName());
                return res;
            } catch (Throwable t) {
                try { res.put("ok", false); res.put("error", String.valueOf(t)); } catch (Throwable ignore) { }
                return res;
            } finally {
                if (best != null) try { best.recycle(); } catch (Throwable ignore) { }
            }
        }
    }

    private void findEditableCandidate(AccessibilityNodeInfo n, int depth, boolean visibleOnly,
                                       AccessibilityNodeInfo[] best, int[] bestScore) {
        if (n == null || depth > MAX_WALK_DEPTH || (visibleOnly && !n.isVisibleToUser())) return;
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        if (r.width() > 2 && r.height() > 2 && r.right > 0 && r.bottom > 0 && n.isEditable() && n.isEnabled()) {
            int score = 10;
            if (n.isFocused()) score += 100;
            if (n.isAccessibilityFocused()) score += 40;
            String cls = String.valueOf(n.getClassName());
            if (cls.contains("EditText")) score += 20;
            if (score > bestScore[0]) {
                if (best[0] != null) try { best[0].recycle(); } catch (Throwable ignore) { }
                best[0] = AccessibilityNodeInfo.obtain(n);
                bestScore[0] = score;
            }
        }
        int c = n.getChildCount();
        for (int i = 0; i < c; i++) {
            AccessibilityNodeInfo ch = n.getChild(i);
            if (ch != null) {
                try { findEditableCandidate(ch, depth + 1, visibleOnly, best, bestScore); }
                finally { try { ch.recycle(); } catch (Throwable ignore) { } }
            }
        }
    }

    /** 通过 UiAutomation.injectInputEvent 向指定 displayId 注入真实触摸点击（绕开部分 input -d 丢事件问题）。 */
    private JSONObject performInjectClick(int display, int x, int y) {
        JSONObject res = new JSONObject();
        synchronized (mUaLock) {
            MotionEvent down = null;
            MotionEvent up = null;
            try {
                UiAutomation ua = ensureUiAutomation();
                if (ua == null) { res.put("ok", false); res.put("error", "no UiAutomation"); return res; }
                long t0 = SystemClock.uptimeMillis();
                down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, (float) x, (float) y, 0);
                down.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                if (display >= 0) setEventDisplayId(down, display);
                boolean ok1 = ua.injectInputEvent(down, true);
                SystemClock.sleep(45L);
                long t1 = SystemClock.uptimeMillis();
                up = MotionEvent.obtain(t0, t1, MotionEvent.ACTION_UP, (float) x, (float) y, 0);
                up.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                if (display >= 0) setEventDisplayId(up, display);
                boolean ok2 = ua.injectInputEvent(up, true);
                res.put("ok", ok1 && ok2);
                res.put("method", "inject_touch");
                res.put("displayId", display);
                res.put("x", x);
                res.put("y", y);
                return res;
            } catch (Throwable t) {
                try { res.put("ok", false); res.put("error", String.valueOf(t)); } catch (Throwable ignore) { }
                return res;
            } finally {
                if (down != null) try { down.recycle(); } catch (Throwable ignore) { }
                if (up != null) try { up.recycle(); } catch (Throwable ignore) { }
            }
        }
    }

    private static void setEventDisplayId(MotionEvent ev, int displayId) {
        try {
            Method m = sSetDisplayIdMethod;
            if (m == null) {
                m = MotionEvent.class.getMethod("setDisplayId", int.class);
                m.setAccessible(true);
                sSetDisplayIdMethod = m;
            }
            m.invoke(ev, Integer.valueOf(displayId));
        } catch (Throwable ignore) { }
    }

    // ---------------- watch mode: poll main display chat texts + HTTP server on :9300 ----------------

    private void loop() throws Exception {
        try {
            Thread t = new Thread(new Runnable() { @Override public void run() { serve(); } }, "vsui-http");
            t.setDaemon(true);
            t.start();
        } catch (Throwable ignore) { }
        Set<String> seen = new HashSet<String>();
        int loops = 0;
        String cmdArg = mArgs == null ? null : mArgs.getString("cmd");
        boolean postCmd = "1".equals(cmdArg);
        while (true) {
            loops++;
            try {
                if (!postCmd) {
                    try { Thread.sleep(1500); } catch (InterruptedException e) { return; }
                    continue;
                }
                JSONArray nodes = collectFocused(0);
                if (loops % 20 == 0) Log.i(TAG, "watch nodes=" + nodes.length() + " token=" + readToken().length());
                for (int i = 0; i < nodes.length(); i++) {
                    JSONObject o = nodes.getJSONObject(i);
                    String t = o.optString("text", "");
                    if (t.length() < 2) continue;
                    if (!looksLikeCommand(t)) continue;
                    if (seen.contains(t)) continue;
                    seen.add(t);
                    if (seen.size() > 200) seen.clear();
                    String token = readToken();
                    String u = "http://127.0.0.1:9100/vs/cmd?text=" + URLEncoder.encode(t, "UTF-8");
                    HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
                    c.setConnectTimeout(1500);
                    c.setReadTimeout(5000);
                    c.setRequestProperty("X-Amoo-Vs", token);
                    int code = c.getResponseCode();
                    Log.i(TAG, "post cmd=" + t + " code=" + code);
                    c.disconnect();
                }
            } catch (Throwable te) { Log.w(TAG, "loop err " + te); }
            try { Thread.sleep(800); } catch (InterruptedException e) { return; }
        }
    }

    private void serve() {
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            ServerSocket ss = new ServerSocket(9300, 16, InetAddress.getByName("127.0.0.1"));
            while (true) {
                final Socket s = ss.accept();
                pool.execute(new Runnable() {
                    @Override public void run() {
                        handleHttp(s);
                    }
                });
            }
        } catch (Throwable t) {
            Log.e(TAG, "serve fatal: " + t);
        } finally {
            pool.shutdownNow();
        }
    }

    private void handleHttp(Socket s) {
        try {
            s.setSoTimeout(8000);
            BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8"));
            String line = r.readLine();
            if (line == null) return;
            String target = "/";
            int sp1 = line.indexOf(' ');
            if (sp1 > 0) {
                int sp2 = line.indexOf(' ', sp1 + 1);
                target = sp2 > sp1 ? line.substring(sp1 + 1, sp2) : line.substring(sp1 + 1);
            }
            int qi = target.indexOf('?');
            String path = qi < 0 ? target : target.substring(0, qi);
            Map<String, String> q = parseQuery(qi < 0 ? "" : target.substring(qi + 1));

            int display = parseInt(q.get("display"), -1);
            JSONObject o;
            if ("/a11y_click".equals(path)) {
                int x = parseInt(q.get("x"), -1);
                int y = parseInt(q.get("y"), -1);
                String text = decode(q.get("text"));
                o = performA11yClick(display, x, y, text);
            } else if ("/click".equals(path)) {
                int x = parseInt(q.get("x"), -1);
                int y = parseInt(q.get("y"), -1);
                o = performInjectClick(display, x, y);
            } else if ("/set_text".equals(path)) {
                String text = decode(q.get("text"));
                o = performSetText(display, text);
            } else {
                o = new JSONObject();
                o.put("ok", true);
                o.put("display", display);
                o.put("nodes", collect(display));
            }
            byte[] b = o.toString().getBytes("UTF-8");
            OutputStream out = s.getOutputStream();
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: "
                    + b.length + "\r\nConnection: close\r\n\r\n").getBytes("UTF-8"));
            out.write(b);
            out.flush();
        } catch (Throwable ignore) {
        } finally {
            try { s.close(); } catch (Throwable ignore) { }
        }
    }

    private static Map<String, String> parseQuery(String qs) {
        Map<String, String> m = new HashMap<String, String>();
        if (qs == null || qs.isEmpty()) return m;
        for (String kv : qs.split("&")) {
            int i = kv.indexOf('=');
            if (i < 0) m.put(kv, "");
            else m.put(kv.substring(0, i), kv.substring(i + 1));
        }
        return m;
    }

    private static int parseInt(String s, int def) {
        if (s == null || s.isEmpty()) return def;
        try { return Integer.parseInt(s.trim()); } catch (Throwable ignore) { return def; }
    }

    private static String decode(String s) {
        if (s == null) return "";
        try { return URLDecoder.decode(s, "UTF-8"); } catch (Throwable ignore) { return s; }
    }

    private String readToken() {
        try {
            File f = new File("/data/local/tmp/amoo_vs_token");
            if (!f.exists()) return "";
            FileInputStream fis = new FileInputStream(f);
            byte[] b = new byte[(int) f.length()];
            int n = fis.read(b);
            fis.close();
            if (n <= 0) return "";
            return new String(b, 0, n, "UTF-8").trim();
        } catch (Throwable t) { return ""; }
    }

    static boolean looksLikeCommand(String t) {
        try {
            if (t == null) return false;
            if (t.contains("虚拟屏")) return true;
            String s = t.trim();
            if (s.equals("关于") || s.equals("开启") || s.equals("开始") || s.equals("打开") || s.equals("输入")) return false;
            if (s.length() > 16) return false;
            if (s.startsWith("vs ") || s.startsWith("vs:")) return true;
            String c = s.replaceFirst("^(在|请|帮我|把|给我|用|来|我|你)+", "").trim();
            String low = c.toLowerCase();
            return c.startsWith("打开") || c.startsWith("开") || c.startsWith("点") || c.startsWith("输入")
                    || c.startsWith("看") || c.startsWith("截图") || c.startsWith("关")
                    || c.startsWith("打") || c.startsWith("写")
                    || low.startsWith("open ") || low.startsWith("tap ") || low.startsWith("click ")
                    || low.startsWith("type ") || low.startsWith("see") || low.startsWith("close");
        } catch (Throwable ignore) { return false; }
    }
}
