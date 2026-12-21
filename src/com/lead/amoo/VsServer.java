package com.lead.amoo;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONObject;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Local control plane for multi-virtual-display, headless task push, KB read/write, and Coze relay.
 * Bound strictly to 127.0.0.1 and gated by X-Amoo-Vs token for /vs/* endpoints.
 */
final class VsServer {
    private static final String TAG = "AmooLsp:VSS";
    private static final AtomicBoolean STARTED = new AtomicBoolean(false);
    private static volatile String token = "";
    private static int port = 0;

    static int portNo() { return port; }
    static String tokenValue() { return token; }
    static boolean isListening() { return port > 0; }

    static void install(final Context appCtx) {
        if (!STARTED.compareAndSet(false, true)) return;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                final Context ctx = appCtx;
                JSONObject cfg = CfgClient.get(ctx);
                if (!"true".equals(cfg.optString(Store.K_VS_SERVER, "false"))) {
                    Log.i(TAG, "disabled (设置 → 虚拟屏 → 启用本机控制面)");
                    return;
                }
                token = ensureToken(ctx);
                try {
                    new ProcessBuilder("su", "-c", "echo '" + token + "' > /data/local/tmp/amoo_vs_token && chmod 644 /data/local/tmp/amoo_vs_token").start();
                } catch (Throwable ignore) { }
                Log.i(TAG, "token=" + token);
                serve(ctx);
            }
        }, "amoo-vs-server");
        t.setDaemon(true);
        t.start();
    }

    private static String ensureToken(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences("amoo_vs", Context.MODE_PRIVATE);
        String t = sp.getString("token", "");
        if (t == null || t.length() < 16) {
            t = Long.toHexString(Double.doubleToLongBits(Math.random())) + Long.toHexString(System.nanoTime());
            sp.edit().putString("token", t).commit();
        }
        return t;
    }

    private static void serve(Context ctx) {
        ServerSocket ss = null;
        for (int p = 9100; p <= 9109 && ss == null; p++) {
            try {
                ss = new ServerSocket(p, 16, InetAddress.getByName("127.0.0.1"));
                port = p;
            } catch (Throwable ignore) { ss = null; }
        }
        if (ss == null) { Log.i(TAG, "no free port 9100-9109"); return; }
        Log.i(TAG, "listening 127.0.0.1:" + port);
        while (true) {
            try {
                final Socket s = ss.accept();
                Thread h = new Thread(new Runnable() {
                    @Override public void run() { handle(ctx, s); }
                });
                h.setDaemon(true);
                h.start();
            } catch (Throwable t) {
                Log.i(TAG, "accept failed " + t);
                try { Thread.sleep(300L); } catch (InterruptedException ignored) { }
            }
        }
    }

    private static byte[] readRawBody(java.io.InputStream in, Map<String, String> headers, int maxBytes) throws java.io.IOException {
        int len = 0;
        String cl = headers.get("content-length");
        if (cl != null) { try { len = Integer.parseInt(cl.trim()); } catch (Throwable ignore) { } }
        if (len <= 0) return new byte[0];
        int cap = Math.min(len, maxBytes);
        byte[] buf = new byte[cap];
        int off = 0;
        while (off < cap) {
            int k = in.read(buf, off, cap - off);
            if (k < 0) break;
            off += k;
        }
        if (off == cap) return buf;
        byte[] out = new byte[off];
        System.arraycopy(buf, 0, out, 0, off);
        return out;
    }

    private static String readBody(java.io.InputStream in, Map<String, String> headers) throws java.io.IOException {
        byte[] raw = readRawBody(in, headers, 4 * 1024 * 1024);
        return raw.length == 0 ? "" : new String(raw, "UTF-8");
    }

    private static void handle(Context ctx, Socket s) {
        try {
            java.io.InputStream in = s.getInputStream();
            String line = readLine(in);
            if (line == null) return;
            Map<String, String> headers = new HashMap<String, String>();
            String hl;
            while ((hl = readLine(in)) != null && !hl.isEmpty()) {
                int i = hl.indexOf(':');
                if (i > 0) headers.put(hl.substring(0, i).trim().toLowerCase(), hl.substring(i + 1).trim());
            }
            boolean isPost = line.startsWith("POST ");
            boolean isGet = line.startsWith("GET ");
            String target = line.substring(line.indexOf(' ') + 1).trim();
            if (target.indexOf(' ') > 0) target = target.substring(0, target.indexOf(' '));
            int q = target.indexOf('?');
            String path = q < 0 ? target : target.substring(0, q);
            String query = q < 0 ? "" : target.substring(q + 1);

            if (path.startsWith("/v3/") || path.startsWith("/v1/")) {
                if (isPost && path.endsWith("/v1/files/upload")) {
                    byte[] raw = readRawBody(in, headers, 20 * 1024 * 1024);
                    ChatRelay.Reply rep = ChatRelay.handleFileUpload(ctx, headers, raw);
                    respondRaw(s, rep.code, rep.type, rep.body);
                    return;
                }
                String body = isPost ? readBody(in, headers) : "";
                if (path.endsWith("/v3/chat") || path.endsWith("/v3/chat/submit_tool_outputs")) {
                    ChatRelay.handleChat(ctx, s.getOutputStream(), body, query);
                } else {
                    ChatRelay.Reply rep = ChatRelay.route(ctx, isPost ? "POST" : "GET", path, query, body);
                    respondRaw(s, rep.code, rep.type, rep.body);
                }
                return;
            }
            String body = isPost ? readBody(in, headers) : "";
            if (!isGet && !isPost) { respond(s, 400, "{\"ok\":false,\"error\":\"仅支持 GET/POST\"}"); return; }
            String got = headers.get("x-amoo-vs");
            if (got == null || !got.equals(token)) {
                respond(s, 403, "{\"ok\":false,\"error\":\"本地服务鉴权失败：缺少或错误的 X-Amoo-Vs（该接口仅供 Amoo 内的调用方）\"}");
                return;
            }
            Map<String, String> p = parseQuery(query);
            JSONObject jb = null;
            if (body != null && !body.trim().isEmpty() && body.trim().startsWith("{")) {
                try { jb = new JSONObject(body); } catch (Throwable ignore) { }
            }
            respond(s, 200, route(ctx, path, p, jb));
        } catch (Throwable t) {
            try { respond(s, 500, "{\"ok\":false,\"error\":\"服务异常: " + VsScreen.esc(String.valueOf(t)) + "\"}"); } catch (Throwable ignore) { }
        } finally {
            try { s.close(); } catch (Throwable ignore) { }
        }
    }

    private static String readLine(java.io.InputStream in) throws java.io.IOException {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
        }
        if (c < 0 && b.size() == 0) return null;
        return new String(b.toByteArray(), "UTF-8");
    }

    private static void respondRaw(Socket s, int code, String type, String body) throws java.io.IOException {
        byte[] b = body.getBytes("UTF-8");
        OutputStream o = s.getOutputStream();
        String status = code == 200 ? "OK" : (code == 404 ? "Not Found" : (code == 501 ? "Not Implemented" : "Error"));
        String head = "HTTP/1.1 " + code + " " + status + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + b.length + "\r\nConnection: close\r\n\r\n";
        o.write(head.getBytes("UTF-8"));
        o.write(b);
        o.flush();
    }

    private static String arg(Map<String, String> p, JSONObject jb, String k) {
        if (jb != null && jb.has(k) && !jb.isNull(k)) return jb.optString(k, "");
        String v = p.get(k);
        return v == null ? null : decode(v);
    }

    private static int argInt(Map<String, String> p, JSONObject jb, String k, int def) {
        if (jb != null && jb.has(k)) {
            try { return jb.optInt(k, def); } catch (Throwable ignore) { }
        }
        String v = p.get(k);
        if (v == null || v.isEmpty()) return def;
        try { return Integer.parseInt(v.trim()); } catch (Throwable ignore) { return def; }
    }

    private static boolean argBool(Map<String, String> p, JSONObject jb, String k, boolean def) {
        if (jb != null && jb.has(k)) return jb.optBoolean(k, def);
        String v = p.get(k);
        if (v == null || v.isEmpty()) return def;
        return "1".equals(v) || "true".equalsIgnoreCase(v);
    }

    private static String route(Context ctx, String path, Map<String, String> p, JSONObject jb) {
        int slot = argInt(p, jb, "slot", 0);
        if ("/vs/ping".equals(path)) return "{\"ok\":true,\"server\":true,\"build\":\"amoo-vs-0.3\",\"port\":" + port + ",\"slots\":" + VsScreen.slotCount() + "}";
        if ("/vs/status".equals(path)) return VsScreen.status(slot);
        if ("/vs/list".equals(path)) return VsScreen.listJson();
        if ("/vs/create".equals(path)) {
            boolean forceNew = argBool(p, jb, "new", false);
            return VsScreen.createSlot(ctx, slot, forceNew, argInt(p, jb, "w", 0), argInt(p, jb, "h", 0), argInt(p, jb, "d", 0));
        }
        if ("/vs/switch".equals(path)) {
            return VsScreen.switchSlot(slot, argInt(p, jb, "displayId", -1));
        }
        if ("/vs/launch".equals(path)) return VsScreen.launch(ctx, slot, arg(p, jb, "pkg"));
        if ("/vs/see".equals(path)) return VsScreen.see(ctx, slot);
        if ("/vs/tap".equals(path)) {
            String fx = p.get("fx"), fy = p.get("fy");
            if (fx != null && fy != null) return VsScreen.inputSlot(slot, "tap", pxX(slot, fx), pxY(slot, fy));
            if (p.get("x") != null && p.get("y") != null) return VsScreen.inputSlot(slot, "tap", num(p, "x"), num(p, "y"));
            String text = arg(p, jb, "text"), desc = arg(p, jb, "desc");
            if (text != null || desc != null) {
                int[] b = VsUi.find(VsScreen.activeDisplay(slot),
                        text == null ? "" : text, desc == null ? "" : desc);
                if (b == null) return "{\"ok\":false,\"error\":\"找不到控件: "
                        + VsScreen.esc(text == null ? desc : text) + "\"}";
                int cx = (b[0] + b[2]) / 2, cy = (b[1] + b[3]) / 2;
                return VsScreen.inputSlot(slot, "tap", String.valueOf(cx), String.valueOf(cy));
            }
            return "{\"ok\":false,\"error\":\"需要 fx/fy、x/y 或 text/desc\"}";
        }
        if ("/vs/nodes".equals(path)) {
            int did = VsScreen.activeDisplay(slot);
            if (p.get("all") != null) did = -1;
            else if (p.get("d") != null) did = n(p, "d");
            return VsUi.dump(did);
        }
        if ("/vs/snapshot".equals(path)) {
            int did = VsScreen.activeDisplay(slot);
            String n = VsUi.dump(did);
            String shot = VsScreen.see(ctx, slot);
            return "{\"ok\":true,\"slot\":" + (slot > 0 ? slot : VsScreen.activeSlotId())
                    + ",\"displayId\":" + did + ",\"nodes\":" + n + ",\"shot\":" + shot + "}";
        }
        if ("/vs/cmd".equals(path)) {
            String text = arg(p, jb, "text");
            return VsCmd.runOnSlot(ctx, slot, text == null ? "" : text);
        }
        if ("/vs/swipe".equals(path)) {
            VsScreen.settleRefresh(slot);
            String fx1 = p.get("fx1"), fy1 = p.get("fy1"), fx2 = p.get("fx2"), fy2 = p.get("fy2");
            String dur = p.get("dur") == null ? "300" : p.get("dur");
            if (fx1 != null && fy1 != null && fx2 != null && fy2 != null) {
                return VsScreen.inputSlot(slot, "swipe", pxX(slot, fx1), pxY(slot, fy1), pxX(slot, fx2), pxY(slot, fy2), dur);
            }
            return VsScreen.inputSlot(slot, "swipe", num(p, "x1"), num(p, "y1"), num(p, "x2"), num(p, "y2"), dur);
        }
        if ("/vs/to_real".equals(path)) return VsScreen.moveTask(VsScreen.displayId(slot), 0);
        if ("/vs/to_virtual".equals(path)) return VsScreen.moveTask(0, VsScreen.displayId(slot));
        if ("/vs/pulled".equals(path)) {
            return "{\"ok\":true,\"pulled\":" + VsScreen.pulled + ",\"pkg\":\"" + VsScreen.esc(VsScreen.pulledPkg == null ? "" : VsScreen.pulledPkg) + "\"}";
        }
        if ("/vs/float".equals(path)) {
            String a = p.get("on");
            if ("0".equals(a)) { FloatWin.force(false); return "{\"ok\":true,\"shown\":false}"; }
            if ("1".equals(a)) { FloatWin.force(true); FloatWin.show(ctx); return "{\"ok\":true,\"requested\":true}"; }
            if ("big".equals(a)) { FloatWin.toggle(); return "{\"ok\":true}"; }
            return "{\"ok\":true,\"shown\":" + FloatWin.isShown() + "}";
        }
        if ("/vs/key".equals(path)) return VsScreen.inputSlot(slot, "keyevent", num(p, "keycode"));
        if ("/vs/type".equals(path)) {
            String text = arg(p, jb, "text");
            return VsScreen.type(ctx, slot, text == null ? "" : text);
        }
        if ("/vs/pinch".equals(path)) {
            int cx = n(p, "cx") > 0 ? n(p, "cx") : VsScreen.screenW(slot) / 2;
            int cy = n(p, "cy") > 0 ? n(p, "cy") : VsScreen.screenH(slot) / 2;
            int spread = n(p, "spread") > 0 ? n(p, "spread") : 200;
            int dur = n(p, "dur") > 0 ? n(p, "dur") : 400;
            return VsScreen.pinch(slot, cx, cy, spread, dur);
        }
        if ("/vs/close".equals(path)) {
            boolean all = argBool(p, jb, "all", false);
            return VsScreen.closeSlot(slot, all);
        }

        // ---- 熄屏后台任务推送 API ----
        if ("/vs/task/push".equals(path)) {
            String title = arg(p, jb, "title");
            String task = arg(p, jb, "task");
            String app = arg(p, jb, "app");
            String mode = arg(p, jb, "mode");
            boolean notify = argBool(p, jb, "notify", true);
            boolean autoClose = argBool(p, jb, "auto_close", false);
            boolean sync = argBool(p, jb, "sync", false);
            return TaskPushEngine.push(ctx, title, task, app, mode, slot, notify, autoClose, sync);
        }
        if ("/vs/task/status".equals(path)) return TaskPushEngine.statusJson(arg(p, jb, "id"));
        if ("/vs/task/list".equals(path)) return TaskPushEngine.listJson();

        // ---- 个性化知识库自由读写 API (/storage/emulated/0/LLM/) ----
        if ("/vs/kb/list".equals(path)) return KbStore.list(arg(p, jb, "dir"), argBool(p, jb, "recursive", true));
        if ("/vs/kb/read".equals(path)) return KbStore.read(arg(p, jb, "path"));
        if ("/vs/kb/write".equals(path)) return KbStore.write(arg(p, jb, "path"), arg(p, jb, "content"));
        if ("/vs/kb/append".equals(path)) return KbStore.append(arg(p, jb, "path"), arg(p, jb, "content"));
        if ("/vs/kb/edit".equals(path)) return KbStore.edit(arg(p, jb, "path"), arg(p, jb, "target"), arg(p, jb, "replacement"));
        if ("/vs/kb/search".equals(path)) return KbStore.search(arg(p, jb, "query"), arg(p, jb, "dir"));
        if ("/vs/kb/mkdir".equals(path)) return KbStore.mkdir(arg(p, jb, "path"));
        if ("/vs/kb/move".equals(path)) return KbStore.move(arg(p, jb, "from"), arg(p, jb, "to"));
        if ("/vs/kb/delete".equals(path)) return KbStore.delete(arg(p, jb, "path"), argBool(p, jb, "force", false));
        if ("/vs/history/clear".equals(path)) return ChatRelay.clearHistoryJson(ctx, arg(p, jb, "cid"));
        if ("/vs/uploads/list".equals(path)) return ChatRelay.listUploadsJson(ctx);

        return "{\"ok\":false,\"error\":\"未知路径 " + VsScreen.esc(path) + "\"}";
    }

    private static void respond(Socket s, int code, String body) throws java.io.IOException {
        byte[] b = body.getBytes("UTF-8");
        OutputStream o = s.getOutputStream();
        String head = "HTTP/1.1 " + code + (code == 200 ? " OK" : " ERR") + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + b.length + "\r\nConnection: close\r\n\r\n";
        o.write(head.getBytes("UTF-8"));
        o.write(b);
        o.flush();
    }

    private static Map<String, String> parseQuery(String q) {
        Map<String, String> m = new HashMap<String, String>();
        if (q == null || q.isEmpty()) return m;
        for (String kv : q.split("&")) {
            int i = kv.indexOf('=');
            if (i < 0) { m.put(kv, ""); continue; }
            m.put(kv.substring(0, i), kv.substring(i + 1));
        }
        return m;
    }

    private static String decode(String s) {
        try { return URLDecoder.decode(s, "UTF-8"); } catch (Throwable ignore) { return s; }
    }

    private static int n(Map<String, String> p, String k) {
        String v = p.get(k);
        if (v == null || v.isEmpty()) return 0;
        try { return Integer.parseInt(v); } catch (Throwable ignore) { return 0; }
    }

    private static String pxX(int slot, String frac) {
        try { return String.valueOf((int) (Math.min(1f, Math.max(0f, Float.parseFloat(frac))) * VsScreen.screenW(slot))); }
        catch (Throwable ignore) { return "0"; }
    }

    private static String pxY(int slot, String frac) {
        try { return String.valueOf((int) (Math.min(1f, Math.max(0f, Float.parseFloat(frac))) * VsScreen.screenH(slot))); }
        catch (Throwable ignore) { return "0"; }
    }

    private static String num(Map<String, String> p, String k) { return String.valueOf(n(p, k)); }
}
