package com.lead.vsui;

import android.app.Instrumentation;
import android.util.Log;
import android.app.UiAutomation;
import android.graphics.Rect;
import android.os.Bundle;
import android.util.SparseArray;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.accessibilityservice.AccessibilityServiceInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLEncoder;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Root/instrumentation 控件树读取器（不依赖用户开启无障碍）。
 * 用法：
 *   am instrument -w -e display 12 -e out <path> com.lead.vsui/.VsUiInstr   // 一次性 dump
 *   am instrument -w -e watch 1 com.lead.vsui/.VsUiInstr                     // 轮询主屏聊天文本 -> 9100/vs/cmd
 */
public class VsUiInstr extends Instrumentation {
    private static final String TAG = "VsUiInstr";
    private Bundle mArgs;
    private int mAll = -1, mWins = -1;
    private String mErr;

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

    private JSONArray collect(int display) {
        JSONArray out = new JSONArray();
        try {
            UiAutomation ua = getUiAutomation();
            try {
                AccessibilityServiceInfo info = new AccessibilityServiceInfo();
                info.eventTypes = AccessibilityEvent.TYPES_ALL_MASK;
                info.feedbackType = AccessibilityServiceInfo.FEEDBACK_ALL_MASK;
                info.flags = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                        | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
                ua.setServiceInfo(info);
            } catch (Throwable ignore) { }
            SparseArray<List<AccessibilityWindowInfo>> all = ua.getWindowsOnAllDisplays();
            mAll = all == null ? -2 : all.size();
            List<AccessibilityWindowInfo> wins = null;
            if (display >= 0) {
                if (all != null) wins = all.get(display);
            } else {
                wins = ua.getWindows();
            }
            mWins = wins == null ? -2 : wins.size();
            if (wins == null) return out;
            for (AccessibilityWindowInfo w : wins) {
                if (w == null) continue;
                AccessibilityNodeInfo root = w.getRoot();
                if (root == null) continue;
                walk(root, out);
                root.recycle();
            }
        } catch (Throwable t) { mErr = String.valueOf(t); }
        return out;
    }

    /** 只取当前聚焦窗口（聊天页），避免把其它窗口的“关闭/开启/关于”误当口令。 */
    private JSONArray collectFocused(int display) {
        JSONArray out = new JSONArray();
        try {
            UiAutomation ua = getUiAutomation();
            SparseArray<List<AccessibilityWindowInfo>> all = ua.getWindowsOnAllDisplays();
            if (all == null) return out;
            List<AccessibilityWindowInfo> wins = all.get(display);
            if (wins == null) return out;
            for (AccessibilityWindowInfo w : wins) {
                if (w == null || !w.isFocused()) continue;
                AccessibilityNodeInfo root = w.getRoot();
                if (root == null) continue;
                CharSequence pkg = root.getPackageName();
                if (pkg == null || !pkg.toString().startsWith("com.stepos.ailauncher")) { root.recycle(); continue; }
                walk(root, out);
                root.recycle();
            }
        } catch (Throwable ignore) { }
        return out;
    }

    private void walk(AccessibilityNodeInfo n, JSONArray out) {
        if (n == null) return;
        try {
            CharSequence tc = n.getText();
            CharSequence dc = n.getContentDescription();
            String txt = tc == null ? "" : tc.toString();
            String desc = dc == null ? "" : dc.toString();
            if ((txt.length() > 0 || desc.length() > 0)) {
                Rect r = new Rect();
                n.getBoundsInScreen(r);
                JSONObject o = new JSONObject();
                o.put("text", txt);
                o.put("desc", desc);
                String id = n.getViewIdResourceName();
                if (id != null) o.put("id", id);
                o.put("cls", String.valueOf(n.getClassName()));
                o.put("clickable", n.isClickable());
                JSONArray b = new JSONArray();
                b.put(r.left); b.put(r.top); b.put(r.right); b.put(r.bottom);
                o.put("bounds", b);
                out.put(o);
            }
            int c = n.getChildCount();
            for (int i = 0; i < c; i++) {
                AccessibilityNodeInfo ch = n.getChild(i);
                if (ch != null) { walk(ch, out); ch.recycle(); }
            }
        } catch (Throwable ignore) { }
    }

    // ---------------- watch mode: poll main display chat texts, POST to module ----------------

    private void loop() throws Exception {
        try {
            Thread t = new Thread(new Runnable() { @Override public void run() { serve(); } });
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
                if (!postCmd) { try { Thread.sleep(800); } catch (InterruptedException e) { return; } continue; }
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

    /** 本地 HTTP：GET /dump?display=N → 节点 JSON（供模块 /vs/nodes 调用）。 */
    private void serve() {
        try {
            ServerSocket ss = new ServerSocket(9300, 8, java.net.InetAddress.getByName("127.0.0.1"));
            while (true) {
                final Socket s = ss.accept();
                new Thread(new Runnable() { @Override public void run() {
                    try {
                        BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8"));
                        String line = r.readLine();
                        int display = -1;
                        if (line != null) {
                            int q = line.indexOf("display=");
                            if (q >= 0) {
                                int e = q + 8;
                                while (e < line.length() && Character.isDigit(line.charAt(e))) e++;
                                try { display = Integer.parseInt(line.substring(q + 8, e)); } catch (Throwable ignore) { }
                            }
                        }
                        JSONObject o = new JSONObject();
                        o.put("ok", true);
                        o.put("display", display);
                        o.put("nodes", collect(display));
                        byte[] b = o.toString().getBytes("UTF-8");
                        OutputStream out = s.getOutputStream();
                        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: " + b.length + "\r\nConnection: close\r\n\r\n").getBytes("UTF-8"));
                        out.write(b);
                        out.flush();
                    } catch (Throwable ignore) { }
                    finally { try { s.close(); } catch (Throwable ignore) { } }
                } }).start();
            }
        } catch (Throwable ignore) { }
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
