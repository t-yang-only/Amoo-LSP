package com.lead.amoo;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.UiAutomation;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.SparseArray;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Self-contained on-demand UI accessibility daemon bundled directly inside AmooLsp.apk
 * (launched via `app_process` with CLASSPATH=AmooLsp.apk:/system/framework/uiautomator.jar).
 *
 * Eliminates the separate VsUi.apk dependency AND prevents 24/7 battery drain:
 * - Configures UiAutomation with eventTypes=0 (zero continuous AccessibilityEvent IPC stream);
 * - Exposes lightweight /ping (never touches UiAutomation) and /shutdown;
 * - Automatically disconnects UiAutomation and exits after idle timeout (default 45s) with
 *   zero active requests -> 0 MB RAM, 0 Accessibility IPC, 0 CPU wakeups while idle.
 */
public final class VsUiDaemon {
    private static final int PORT = 9300;
    private static final int MAX_WALK_DEPTH = 42;
    private static final int MAX_NODES = 600;
    static final long DEFAULT_IDLE_MS = 45000L;

    private final Object uaLock = new Object();
    private final AtomicBoolean stopping = new AtomicBoolean(false);
    private final AtomicInteger activeReqs = new AtomicInteger(0);
    private volatile long lastActivityMs = SystemClock.uptimeMillis();
    private volatile long idleTimeoutMs = DEFAULT_IDLE_MS;

    private Object shellWrapper;
    private HandlerThread fallbackThread;
    private UiAutomation uiAutomation;
    private volatile ServerSocket serverSocket;
    private volatile int lastAll = -1;
    private volatile int lastWins = -1;
    private volatile String lastErr;

    private static volatile Method sSetDisplayIdMethod;
    private static volatile Method sKeySetDisplayIdMethod;

    private volatile String authToken = "";

    public static void main(String[] args) {
        long idleMs = DEFAULT_IDLE_MS;
        String token = "";
        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                if ("--idle-ms".equals(args[i]) && i + 1 < args.length) {
                    try {
                        long v = Long.parseLong(args[++i].trim());
                        if (v >= 5000L && v <= 600000L) idleMs = v;
                    } catch (Throwable ignore) { }
                } else if ("--token".equals(args[i]) && i + 1 < args.length) {
                    token = args[++i].trim();
                }
            }
        }
        VsUiDaemon daemon = new VsUiDaemon();
        daemon.idleTimeoutMs = idleMs;
        daemon.authToken = token == null ? "" : token;
        daemon.run();
    }

    private boolean authorized(Map<String, String> q) {
        // fail-closed: a daemon started without a token refuses every privileged endpoint
        if (authToken == null || authToken.isEmpty()) return false;
        String got = q.get("tok");
        if (got == null) got = "";
        try {
            return java.security.MessageDigest.isEqual(
                    got.getBytes("UTF-8"), authToken.getBytes("UTF-8"));
        } catch (Throwable ignore) {
            return false;
        }
    }

    private void run() {
        try {
            if (Looper.myLooper() == null) {
                try { Looper.prepareMainLooper(); } catch (Throwable ignore) { }
            }
            connectUiAutomation();
            startIdleReaper();
            serve();
        } catch (Throwable t) {
            System.err.println("VsUiDaemon fatal: " + t);
            t.printStackTrace(System.err);
        } finally {
            disconnectUiAutomation();
            System.exit(0);
        }
    }

    private void connectUiAutomation() throws Exception {
        synchronized (uaLock) {
            if (uiAutomation != null) return;
            UiAutomation ua = null;
            // Path 1: Direct android.app.UiAutomation + UiAutomationConnection (works cleanly on Android 11-16)
            try {
                Class<?> connCls = Class.forName("android.app.UiAutomationConnection");
                Object conn = connCls.getConstructor().newInstance();
                HandlerThread ht = new HandlerThread("amoo-vsui-ua");
                ht.start();
                fallbackThread = ht;
                Class<?> iConnCls = Class.forName("android.app.IUiAutomationConnection");
                Constructor<?> ctor = UiAutomation.class.getDeclaredConstructor(Looper.class, iConnCls);
                ctor.setAccessible(true);
                UiAutomation cand = (UiAutomation) ctor.newInstance(ht.getLooper(), conn);
                try {
                    Method connectM = UiAutomation.class.getDeclaredMethod("connect", int.class);
                    connectM.setAccessible(true);
                    connectM.invoke(cand, Integer.valueOf(0));
                } catch (NoSuchMethodException e) {
                    Method connectM = UiAutomation.class.getDeclaredMethod("connect");
                    connectM.setAccessible(true);
                    connectM.invoke(cand);
                }
                ua = cand;
            } catch (Throwable t) {
                System.err.println("VsUiDaemon direct connect fallback: " + t);
                if (fallbackThread != null) {
                    try { fallbackThread.quitSafely(); } catch (Throwable ignore) { }
                    fallbackThread = null;
                }
            }

            // Path 2: AOSP UiAutomationShellWrapper fallback (/system/framework/uiautomator.jar)
            if (ua == null) {
                Class<?> wCls = Class.forName("com.android.uiautomator.core.UiAutomationShellWrapper");
                Object w = wCls.getConstructor().newInstance();
                wCls.getMethod("connect").invoke(w);
                ua = (UiAutomation) wCls.getMethod("getUiAutomation").invoke(w);
                if (ua != null) {
                    shellWrapper = w;
                }
            }

            if (ua == null) throw new IllegalStateException("failed to connect UiAutomation");
            configureServiceInfo(ua);
            uiAutomation = ua;
            lastActivityMs = SystemClock.uptimeMillis();
        }
    }

    private void configureServiceInfo(UiAutomation ua) {
        try {
            AccessibilityServiceInfo info = ua.getServiceInfo();
            if (info == null) info = new AccessibilityServiceInfo();
            // eventTypes=0: we never subscribe to AccessibilityEvent stream, avoiding continuous IPC wakeups!
            info.eventTypes = 0;
            info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
            info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                    | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                    | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
            ua.setServiceInfo(info);
        } catch (Throwable t) {
            System.err.println("VsUiDaemon setServiceInfo err: " + t);
        }
    }

    private void disconnectUiAutomation() {
        synchronized (uaLock) {
            try {
                if (shellWrapper != null) {
                    shellWrapper.getClass().getMethod("disconnect").invoke(shellWrapper);
                } else if (uiAutomation != null) {
                    Method disc = UiAutomation.class.getDeclaredMethod("disconnect");
                    disc.setAccessible(true);
                    disc.invoke(uiAutomation);
                }
            } catch (Throwable ignore) { }
            shellWrapper = null;
            uiAutomation = null;
            if (fallbackThread != null) {
                try { fallbackThread.quitSafely(); } catch (Throwable ignore) { }
                fallbackThread = null;
            }
        }
    }

    private void startIdleReaper() {
        Thread reaper = new Thread(new Runnable() {
            @Override public void run() {
                while (!stopping.get()) {
                    try { Thread.sleep(10000L); } catch (InterruptedException e) { return; }
                    if (stopping.get()) return;
                    long idle = SystemClock.uptimeMillis() - lastActivityMs;
                    if (activeReqs.get() <= 0 && idle >= idleTimeoutMs) {
                        System.out.println("VsUiDaemon idle exit after " + idle + "ms");
                        triggerShutdown();
                        return;
                    }
                }
            }
        }, "amoo-vsui-idle");
        reaper.setDaemon(true);
        reaper.start();
    }

    private void triggerShutdown() {
        if (!stopping.compareAndSet(false, true)) return;
        try {
            ServerSocket ss = serverSocket;
            if (ss != null) ss.close();
        } catch (Throwable ignore) { }
    }

    private void serve() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(6);
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 16);
        serverSocket = ss;
        System.out.println("VsUiDaemon listening 127.0.0.1:" + PORT + " idleMs=" + idleTimeoutMs);
        try {
            while (!stopping.get()) {
                final Socket s;
                try {
                    s = ss.accept();
                } catch (Throwable acceptErr) {
                    if (stopping.get()) break;
                    throw acceptErr;
                }
                pool.execute(new Runnable() {
                    @Override public void run() { handleHttp(s); }
                });
            }
        } finally {
            try { ss.close(); } catch (Throwable ignore) { }
            pool.shutdownNow();
        }
    }

    private void handleHttp(Socket s) {
        boolean counted = false;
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

            if ("/ping".equals(path)) {
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("daemon", true);
                o.put("idleMs", Math.max(0L, SystemClock.uptimeMillis() - lastActivityMs));
                o.put("idleTimeoutMs", idleTimeoutMs);
                writeJson(s, o);
                return;
            }
            if (!"/ping".equals(path) && !authorized(q)) {
                JSONObject o = new JSONObject();
                o.put("ok", false);
                o.put("error", "unauthorized: missing or invalid X-Amoo-Vs token");
                writeJson(s, o);
                return;
            }
            if ("/shutdown".equals(path)) {
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("shuttingDown", true);
                writeJson(s, o);
                triggerShutdown();
                return;
            }

            activeReqs.incrementAndGet();
            counted = true;
            lastActivityMs = SystemClock.uptimeMillis();

            int display = parseInt(q.get("display"), -1);
            JSONObject o;
            if ("/a11y_click".equals(path)) {
                o = performA11yClick(display, parseInt(q.get("x"), -1), parseInt(q.get("y"), -1), decode(q.get("text")));
            } else if ("/click".equals(path)) {
                o = performInjectClick(display, parseInt(q.get("x"), -1), parseInt(q.get("y"), -1));
            } else if ("/swipe".equals(path)) {
                o = performInjectSwipe(display,
                        parseInt(q.get("x1"), 0), parseInt(q.get("y1"), 0),
                        parseInt(q.get("x2"), 0), parseInt(q.get("y2"), 0),
                        parseInt(q.get("dur"), 260));
            } else if ("/key".equals(path)) {
                o = performInjectKey(display, parseInt(q.get("keycode"), 4));
            } else if ("/set_text".equals(path)) {
                o = performSetText(display, decode(q.get("text")));
            } else {
                o = new JSONObject();
                o.put("ok", true);
                o.put("display", display);
                o.put("nodes", collect(display));
                o.put("all", lastAll);
                o.put("wins", lastWins);
                if (lastErr != null) o.put("err", lastErr);
            }
            lastActivityMs = SystemClock.uptimeMillis();
            writeJson(s, o);
        } catch (Throwable ignore) {
        } finally {
            if (counted) activeReqs.decrementAndGet();
            try { s.close(); } catch (Throwable ignore) { }
        }
    }

    private static void writeJson(Socket s, JSONObject o) throws Exception {
        byte[] b = o.toString().getBytes("UTF-8");
        OutputStream out = s.getOutputStream();
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: "
                + b.length + "\r\nConnection: close\r\n\r\n").getBytes("UTF-8"));
        out.write(b);
        out.flush();
    }

    private List<AccessibilityWindowInfo> windowsForDisplay(UiAutomation ua, int display) {
        SparseArray<List<AccessibilityWindowInfo>> all = ua.getWindowsOnAllDisplays();
        lastAll = all == null ? -2 : all.size();
        List<AccessibilityWindowInfo> wins = null;
        if (display >= 0) {
            if (all != null) wins = all.get(display);
        } else {
            wins = ua.getWindows();
        }
        lastWins = wins == null ? -2 : wins.size();
        return wins;
    }

    private JSONArray collect(int display) {
        JSONArray out = new JSONArray();
        lastErr = null;
        synchronized (uaLock) {
            try {
                if (uiAutomation == null) connectUiAutomation();
                UiAutomation ua = uiAutomation;
                if (ua == null) return out;
                List<AccessibilityWindowInfo> wins = windowsForDisplay(ua, display);
                if (wins != null) {
                    collectFromWindows(wins, out, true);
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
                lastErr = String.valueOf(t);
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

    private JSONObject performA11yClick(int display, int x, int y, String text) {
        JSONObject res = new JSONObject();
        synchronized (uaLock) {
            try {
                if (uiAutomation == null) connectUiAutomation();
                UiAutomation ua = uiAutomation;
                if (ua == null) { res.put("ok", false); res.put("error", "no UiAutomation"); return res; }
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
                if (!clicked) clicked = target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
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
            if (textMatch) score += (txt.equals(wantText) || desc.equals(wantText)) ? 90 : 50;
            if (n.isClickable()) score += 30;
            if (n.isEnabled()) score += 10;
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

    private JSONObject performSetText(int display, String text) {
        JSONObject res = new JSONObject();
        synchronized (uaLock) {
            AccessibilityNodeInfo best = null;
            try {
                if (uiAutomation == null) connectUiAutomation();
                UiAutomation ua = uiAutomation;
                if (ua == null) { res.put("ok", false); res.put("error", "no UiAutomation"); return res; }
                List<AccessibilityWindowInfo> wins = windowsForDisplay(ua, display);
                AccessibilityNodeInfo[] holder = new AccessibilityNodeInfo[1];
                int[] bestScore = new int[]{-1};
                if (wins != null && !wins.isEmpty()) {
                    for (int pass = 0; pass < 2 && holder[0] == null; pass++) {
                        boolean visOnly = (pass == 0);
                        for (AccessibilityWindowInfo w : wins) {
                            if (w == null) continue;
                            AccessibilityNodeInfo root = w.getRoot();
                            if (root == null) continue;
                            try { findEditableCandidate(root, 0, visOnly, holder, bestScore); }
                            finally { try { root.recycle(); } catch (Throwable ignore) { } }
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

    private JSONObject performInjectClick(int display, int x, int y) {
        JSONObject res = new JSONObject();
        synchronized (uaLock) {
            MotionEvent down = null;
            MotionEvent up = null;
            try {
                if (uiAutomation == null) connectUiAutomation();
                UiAutomation ua = uiAutomation;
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

    private JSONObject performInjectSwipe(int display, int x1, int y1, int x2, int y2, int durMs) {
        JSONObject res = new JSONObject();
        synchronized (uaLock) {
            MotionEvent down = null;
            MotionEvent move = null;
            MotionEvent up = null;
            try {
                if (uiAutomation == null) connectUiAutomation();
                UiAutomation ua = uiAutomation;
                if (ua == null) { res.put("ok", false); res.put("error", "no UiAutomation"); return res; }
                int dur = Math.max(80, Math.min(durMs, 2000));
                int steps = Math.max(6, Math.min(20, dur / 24));
                long stepDelay = Math.max(8L, dur / (long) steps);
                long t0 = SystemClock.uptimeMillis();
                down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, (float) x1, (float) y1, 0);
                down.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                if (display >= 0) setEventDisplayId(down, display);
                boolean ok = ua.injectInputEvent(down, true);
                for (int i = 1; i <= steps && ok; i++) {
                    SystemClock.sleep(stepDelay);
                    float f = i / (float) steps;
                    float cx = x1 + (x2 - x1) * f;
                    float cy = y1 + (y2 - y1) * f;
                    long ti = SystemClock.uptimeMillis();
                    if (move != null) { try { move.recycle(); } catch (Throwable ignore) { } }
                    move = MotionEvent.obtain(t0, ti, MotionEvent.ACTION_MOVE, cx, cy, 0);
                    move.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                    if (display >= 0) setEventDisplayId(move, display);
                    ok = ua.injectInputEvent(move, true);
                }
                long tEnd = SystemClock.uptimeMillis();
                up = MotionEvent.obtain(t0, tEnd, MotionEvent.ACTION_UP, (float) x2, (float) y2, 0);
                up.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                if (display >= 0) setEventDisplayId(up, display);
                boolean okUp = ua.injectInputEvent(up, true);
                res.put("ok", ok && okUp);
                res.put("method", "inject_swipe");
                res.put("displayId", display);
                return res;
            } catch (Throwable t) {
                try { res.put("ok", false); res.put("error", String.valueOf(t)); } catch (Throwable ignore) { }
                return res;
            } finally {
                if (down != null) try { down.recycle(); } catch (Throwable ignore) { }
                if (move != null) try { move.recycle(); } catch (Throwable ignore) { }
                if (up != null) try { up.recycle(); } catch (Throwable ignore) { }
            }
        }
    }

    private JSONObject performInjectKey(int display, int keyCode) {
        JSONObject res = new JSONObject();
        synchronized (uaLock) {
            try {
                if (uiAutomation == null) connectUiAutomation();
                UiAutomation ua = uiAutomation;
                if (ua == null) { res.put("ok", false); res.put("error", "no UiAutomation"); return res; }
                long t0 = SystemClock.uptimeMillis();
                android.view.KeyEvent kd = new android.view.KeyEvent(t0, t0, android.view.KeyEvent.ACTION_DOWN, keyCode, 0, 0,
                        android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
                if (display >= 0) setKeyDisplayId(kd, display);
                boolean ok1 = ua.injectInputEvent(kd, true);
                SystemClock.sleep(16L);
                long t1 = SystemClock.uptimeMillis();
                android.view.KeyEvent ku = new android.view.KeyEvent(t0, t1, android.view.KeyEvent.ACTION_UP, keyCode, 0, 0,
                        android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
                if (display >= 0) setKeyDisplayId(ku, display);
                boolean ok2 = ua.injectInputEvent(ku, true);
                res.put("ok", ok1 && ok2);
                res.put("method", "inject_key");
                res.put("displayId", display);
                res.put("keycode", keyCode);
                return res;
            } catch (Throwable t) {
                try { res.put("ok", false); res.put("error", String.valueOf(t)); } catch (Throwable ignore) { }
                return res;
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

    private static void setKeyDisplayId(android.view.KeyEvent ev, int displayId) {
        try {
            Method m = sKeySetDisplayIdMethod;
            if (m == null) {
                m = android.view.KeyEvent.class.getMethod("setDisplayId", int.class);
                m.setAccessible(true);
                sKeySetDisplayIdMethod = m;
            }
            m.invoke(ev, Integer.valueOf(displayId));
        } catch (Throwable ignore) { }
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
}
