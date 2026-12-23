package com.lead.amoo;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Local control plane for multi-virtual-display, direct local filesystem/CLI tools,
 * headless task push, KB read/write, official-auto tool bridge (/vs/tool), and Coze relay.
 * Bound strictly to 127.0.0.1 with bounded thread pool and socket timeouts for long-term stability.
 */
final class VsServer {
    private static final String TAG = "AmooLsp:VSS";
    private static final AtomicBoolean STARTED = new AtomicBoolean(false);
    private static final Object READY_LOCK = new Object();
    private static volatile String token = "";
    private static volatile int port = 0;

    static int portNo() { return port; }
    static String tokenValue() { return token; }
    static boolean isListening() { return port > 0; }

    static void install(final Context appCtx) {
        ensureRunning(appCtx, 0L);
    }

    /**
     * 静默拉起本地 127.0.0.1:9100 控制面（可等待至端口绑定就绪，典型耗时 <30ms）。
     * 直接读取本进程 SharedPreferences，避免在 ConfigProvider 中触发递归 Binder 调用。
     */
    static boolean ensureRunning(final Context appCtx, long waitMs) {
        if (port > 0) return true;
        if (appCtx == null) return false;
        final Context ctx = appCtx.getApplicationContext() != null ? appCtx.getApplicationContext() : appCtx;
        try {
            JSONObject cfg = Store.toJson(Store.prefs(ctx));
            if (!"true".equals(cfg.optString(Store.K_VS_SERVER, "false"))) {
                Log.i(TAG, "disabled (设置 → 虚拟屏 → 启用本机控制面)");
                return false;
            }
        } catch (Throwable ignore) { }

        if (STARTED.compareAndSet(false, true)) {
            Thread t = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        token = ensureToken(ctx);
                        Log.i(TAG, "starting local control plane (zero-poll standby)");
                        serve(ctx);
                    } finally {
                        port = 0;
                        STARTED.set(false);
                        synchronized (READY_LOCK) { READY_LOCK.notifyAll(); }
                    }
                }
            }, "amoo-vs-server");
            t.setDaemon(true);
            t.start();
        }
        if (waitMs > 0L) {
            long deadline = android.os.SystemClock.uptimeMillis() + waitMs;
            synchronized (READY_LOCK) {
                while (port <= 0 && STARTED.get()) {
                    long rem = deadline - android.os.SystemClock.uptimeMillis();
                    if (rem <= 0L) break;
                    try { READY_LOCK.wait(Math.min(rem, 150L)); } catch (InterruptedException ie) { break; }
                }
            }
        }
        return port > 0;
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

    private static void serve(final Context ctx) {
        ServerSocket ss = null;
        for (int p = 9100; p <= 9109 && ss == null; p++) {
            try {
                ServerSocket cand = new ServerSocket();
                cand.setReuseAddress(true);
                cand.bind(new java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), p), 32);
                ss = cand;
                port = p;
            } catch (Throwable ignore) { ss = null; }
        }
        if (ss == null) {
            Log.i(TAG, "no free port 9100-9109");
            return;
        }
        synchronized (READY_LOCK) { READY_LOCK.notifyAll(); }
        Log.i(TAG, "listening 127.0.0.1:" + port);
        final int boundPort = port;
        final String boundToken = token;
        Thread prov = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    // Android 15/16 blocks outbound HTTPS for cached UIDs (netpolicy APP_BACKGROUND) when
                    // VsService demotes to zero-poll standby; whitelisting lifts the socket firewall without
                    // keeping any foreground notification or polling loop alive.
                    SuExec.run("dumpsys deviceidle whitelist +com.lead.amoo >/dev/null 2>&1; "
                            + "cmd appops set com.lead.amoo RUN_IN_BACKGROUND allow >/dev/null 2>&1; "
                            + "cmd appops set com.lead.amoo RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1", 4000L);
                } catch (Throwable ignore) { }
                try {
                    OfficialAutoBridge.provisionOpenClawBridge(boundPort, boundToken);
                } catch (Throwable ignore) { }
            }
        }, "amoo-bridge-prov");
        prov.setDaemon(true);
        prov.start();
        final AtomicInteger seq = new AtomicInteger(1);
        ExecutorService pool = new ThreadPoolExecutor(
                4, 24, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(64),
                new ThreadFactory() {
                    @Override public Thread newThread(Runnable r) {
                        Thread th = new Thread(r, "amoo-vss-" + seq.getAndIncrement());
                        th.setDaemon(true);
                        return th;
                    }
                },
                new ThreadPoolExecutor.CallerRunsPolicy());
        while (true) {
            try {
                final Socket s = ss.accept();
                pool.execute(new Runnable() {
                    @Override public void run() { handle(ctx, s); }
                });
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
            s.setSoTimeout(30000);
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

            String relayPath = stripAuthorizedRelayPath(path, headers);
            if (relayPath != null) {
                if (relayPath.isEmpty()) {
                    respond(s, 403, "{\"ok\":false,\"error\":\"本地中继鉴权失败：缺少或错误的 X-Amoo-Vs 或路径令牌\"}");
                    return;
                }
                if (isPost && relayPath.endsWith("/v1/files/upload")) {
                    s.setSoTimeout(60000);
                    byte[] raw = readRawBody(in, headers, 20 * 1024 * 1024);
                    ChatRelay.Reply rep = ChatRelay.handleFileUpload(ctx, headers, raw);
                    respondRaw(s, rep.code, rep.type, rep.body);
                    return;
                }
                String body = isPost ? readBody(in, headers) : "";
                if (relayPath.endsWith("/v3/chat") || relayPath.endsWith("/v3/chat/submit_tool_outputs")) {
                    s.setSoTimeout(0); // SSE streaming may run for several minutes during multi-step tool loops
                    ChatRelay.handleChat(ctx, s.getOutputStream(), body, query);
                } else {
                    ChatRelay.Reply rep = ChatRelay.route(ctx, isPost ? "POST" : "GET", relayPath, query, body);
                    respondRaw(s, rep.code, rep.type, rep.body);
                }
                return;
            }
            String body = isPost ? readBody(in, headers) : "";
            if (!isGet && !isPost) { respond(s, 400, "{\"ok\":false,\"error\":\"仅支持 GET/POST\"}"); return; }
            String got = headers.get("x-amoo-vs");
            if (!isValidToken(got)) {
                respond(s, 403, "{\"ok\":false,\"error\":\"本地服务鉴权失败：缺少或错误的 X-Amoo-Vs（该接口仅供 Amoo 内的调用方）\"}");
                return;
            }
            Map<String, String> p = parseQuery(query);
            JSONObject jb = null;
            if (body != null && !body.trim().isEmpty() && body.trim().startsWith("{")) {
                try { jb = new JSONObject(body); } catch (Throwable ignore) { }
            }
            if ("/vs/tool".equals(path)) {
                boolean isDraw = jb != null && "vs_draw".equals(arg(p, jb, "name"));
                boolean isCmp = jb != null && "shop_compare".equals(arg(p, jb, "name"));
                s.setSoTimeout(isDraw ? 310000 : (isCmp ? 200000 : 180000));
            } else if ("/vs/shop/compare".equals(path)) {
                s.setSoTimeout(200000);
            }
            respond(s, 200, route(ctx, path, p, jb));
        } catch (Throwable t) {
            try { respond(s, 500, "{\"ok\":false,\"error\":\"服务异常: " + VsScreen.esc(String.valueOf(t)) + "\"}"); } catch (Throwable ignore) { }
        } finally {
            try { s.close(); } catch (Throwable ignore) { }
        }
    }

    private static boolean isValidToken(String got) {
        if (got == null || token == null || token.isEmpty()) return false;
        try {
            return java.security.MessageDigest.isEqual(
                    got.getBytes("UTF-8"), token.getBytes("UTF-8"));
        } catch (Throwable ignore) {
            return false;
        }
    }

    /**
     * Authorizes /v1/* and /v3/* Coze-compatible relay endpoints using either the X-Amoo-Vs header
     * or a /r/&lt;token&gt;/ path prefix. Returns:
     *   - null: not a relay request
     *   - "":   relay request with missing/invalid credentials (caller must return HTTP 403)
     *   - normalized path (starting with /v1/ or /v3/): authorized
     */
    static String stripAuthorizedRelayPath(String path, Map<String, String> headers) {
        if (path == null) return null;
        if (path.startsWith("/r/")) {
            int next = path.indexOf('/', 3);
            if (next <= 3) return "";
            String pathTok = path.substring(3, next);
            String rest = path.substring(next);
            if (!rest.startsWith("/v3/") && !rest.startsWith("/v1/")) return "";
            return isValidToken(pathTok) ? rest : "";
        }
        if (path.startsWith("/v3/") || path.startsWith("/v1/")) {
            String hdrTok = headers != null ? headers.get("x-amoo-vs") : null;
            return isValidToken(hdrTok) ? path : "";
        }
        return null;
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

    private interface DirectExec {
        String run();
    }

    /**
     * Direct /vs/* endpoints that invoke privileged tools must obey the same PermissionGate policy
     * and always write the same AuditStore action log as in-chat tool calls (denied, failed or ok).
     */
    private static String runGatedDirect(Context ctx, String toolName, String argsJson, DirectExec exec) {
        long t0 = SystemClock.uptimeMillis();
        String scriptBody = toolName;
        try { scriptBody = AiReviewer.extractExecutionScript(toolName, argsJson); } catch (Throwable ignore) { }
        String denied;
        try {
            denied = PermissionGate.checkOrPrompt(ctx, toolName, argsJson, "", "vs-direct", "vs_direct");
        } catch (Throwable gateErr) {
            // fail-closed: a broken gate must never let privileged tools run unaudited
            denied = "{\"ok\":false,\"denied\":true,\"error\":\"权限门禁异常，已拒绝执行："
                    + VsScreen.esc(String.valueOf(gateErr)) + "\"}";
        }
        if (denied != null) {
            AuditStore.recordAction(ctx, "vs_direct", "vs-direct", "vs_direct", toolName, argsJson,
                    scriptBody, "", false, 1, SystemClock.uptimeMillis() - t0, cut(denied, 300));
            return denied;
        }
        boolean ok = false;
        int exitCode = 0;
        String out;
        try {
            out = exec.run();
            ok = out != null && !out.contains("\"ok\":false");
            try {
                JSONObject oj = new JSONObject(out == null ? "{}" : out);
                exitCode = oj.optInt("exitCode", ok ? 0 : 1);
            } catch (Throwable ignore) {
                exitCode = ok ? 0 : 1;
            }
        } catch (Throwable t) {
            out = "{\"ok\":false,\"error\":\"" + VsScreen.esc(String.valueOf(t)) + "\"}";
            exitCode = 1;
        }
        try {
            AuditStore.recordAction(ctx, "vs_direct", "vs-direct", "vs_direct", toolName, argsJson,
                    scriptBody, "", ok, exitCode, SystemClock.uptimeMillis() - t0, cut(out, 300));
        } catch (Throwable ignore) { }
        return out;
    }

    private static String cut(String s, int n) {
        if (s == null) return "";
        return s.length() > n ? s.substring(0, n) + "..." : s;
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

    private static double argDouble(Map<String, String> p, JSONObject jb, String k, double def) {
        if (jb != null && jb.has(k) && !jb.isNull(k)) {
            try { return Double.parseDouble(String.valueOf(jb.opt(k)).trim()); } catch (Throwable ignore) { }
        }
        String v = p.get(k);
        if (v == null || v.isEmpty()) return def;
        try { return Double.parseDouble(v.trim()); } catch (Throwable ignore) { return def; }
    }

    private static boolean hasArg(Map<String, String> p, JSONObject jb, String k) {
        if (jb != null && jb.has(k) && !jb.isNull(k)) return true;
        String v = p.get(k);
        return v != null && !v.isEmpty();
    }

    private static boolean argBool(Map<String, String> p, JSONObject jb, String k, boolean def) {
        if (jb != null && jb.has(k)) return jb.optBoolean(k, def);
        String v = p.get(k);
        if (v == null || v.isEmpty()) return def;
        return "1".equals(v) || "true".equalsIgnoreCase(v);
    }

    private static String route(Context ctx, String path, Map<String, String> p, JSONObject jb) {
        int slot = argInt(p, jb, "slot", 0);
        if ("/vs/ping".equals(path)) return "{\"ok\":true,\"server\":true,\"build\":\"amoo-vs-0.4\",\"port\":" + port + ",\"slots\":" + VsScreen.slotCount() + "}";
        if ("/vs/status".equals(path)) return VsScreen.status(slot);
        if ("/vs/list".equals(path)) return VsScreen.listJson();
        if ("/vs/apps".equals(path)) return VsCmd.listApps(ctx, arg(p, jb, "query"));

        // Unified tool dispatch + schema export for official auto bridge & VsMcpService
        if ("/vs/tools".equals(path)) return ChatRelay.exportToolsCatalogJson(ctx);
        if ("/vs/tool".equals(path)) {
            String name = arg(p, jb, "name");
            String argsStr = "{}";
            if (jb != null && jb.has("arguments") && !jb.isNull("arguments")) {
                Object aObj = jb.opt("arguments");
                argsStr = aObj instanceof String ? (String) aObj : String.valueOf(aObj);
            } else if (arg(p, jb, "args") != null) {
                argsStr = arg(p, jb, "args");
            }
            String toolNm = name == null ? "" : name.trim();
            boolean compact = argBool(p, jb, "compact", false);
            String uPrompt = arg(p, jb, "user_prompt");
            String sid = arg(p, jb, "session_id");
            String routeTag = arg(p, jb, "route");
            if (uPrompt == null || uPrompt.trim().isEmpty()) uPrompt = AuditStore.lastOfficialPrompt();
            if (sid == null || sid.trim().isEmpty()) sid = AuditStore.lastOfficialSessionId();
            if (routeTag == null || routeTag.trim().isEmpty()) routeTag = "official_auto";
            String rawOut = ChatRelay.execTool(ctx, toolNm, argsStr, uPrompt, sid, routeTag);
            return compact ? formatCompactToolResponse(ctx, toolNm, argsStr, rawOut, routeTag, sid) : rawOut;
        }

        // ---- 行为统计 / Token 统计 / 命令统计 / 详细溯源日志 API ----
        if ("/vs/audit/summary".equals(path)) return AuditStore.summaryJson(ctx);
        if ("/vs/audit/logs".equals(path)) {
            return AuditStore.queryLogsJson(ctx, arg(p, jb, "type"), arg(p, jb, "q"),
                    arg(p, jb, "date"), argInt(p, jb, "limit", 80));
        }
        if ("/vs/audit/event".equals(path)) return AuditStore.recordExternalEvent(ctx, jb);
        if ("/vs/audit/export".equals(path)) return AuditStore.exportToStorage(ctx);
        if ("/vs/audit/clear".equals(path)) return AuditStore.clearAll(ctx);

        // ---- Direct Local Filesystem & System CLI Tools (Zero Virtual Display!) ----
        if ("/vs/fs/list".equals(path)) return FsTools.list(arg(p, jb, "path"), argBool(p, jb, "recursive", false), argInt(p, jb, "max_depth", 2), argInt(p, jb, "limit", 120));
        if ("/vs/fs/move".equals(path)) {
            final String fFrom = arg(p, jb, "from"), fTo = arg(p, jb, "to");
            final boolean fOw = argBool(p, jb, "overwrite", false);
            JSONObject oa = new JSONObject(); try { oa.put("from", fFrom); oa.put("to", fTo); } catch (Throwable ignore) { }
            return runGatedDirect(ctx, "fs_move", oa.toString(), new DirectExec() { @Override public String run() { return FsTools.move(ctx, fFrom, fTo, fOw); } });
        }
        if ("/vs/fs/copy".equals(path)) {
            final String fFrom = arg(p, jb, "from"), fTo = arg(p, jb, "to");
            final boolean fOw = argBool(p, jb, "overwrite", false);
            JSONObject oa = new JSONObject(); try { oa.put("from", fFrom); oa.put("to", fTo); } catch (Throwable ignore) { }
            return runGatedDirect(ctx, "fs_copy", oa.toString(), new DirectExec() { @Override public String run() { return FsTools.copy(ctx, fFrom, fTo, fOw); } });
        }
        if ("/vs/fs/mkdir".equals(path)) {
            final String fPath = arg(p, jb, "path");
            JSONObject oa = new JSONObject(); try { oa.put("path", fPath); } catch (Throwable ignore) { }
            return runGatedDirect(ctx, "fs_mkdir", oa.toString(), new DirectExec() { @Override public String run() { return FsTools.mkdir(fPath); } });
        }
        if ("/vs/fs/delete".equals(path)) {
            final String fPath = arg(p, jb, "path"); final boolean fRec = argBool(p, jb, "recursive", false);
            JSONObject oa = new JSONObject(); try { oa.put("path", fPath); oa.put("recursive", fRec); } catch (Throwable ignore) { }
            return runGatedDirect(ctx, "fs_delete", oa.toString(), new DirectExec() { @Override public String run() { return FsTools.delete(ctx, fPath, fRec); } });
        }
        if ("/vs/fs/read".equals(path)) return FsTools.read(arg(p, jb, "path"), argInt(p, jb, "max_chars", 32000));
        if ("/vs/fs/write".equals(path)) {
            final String fPath = arg(p, jb, "path"), fContent = arg(p, jb, "content"); final boolean fApp = argBool(p, jb, "append", false);
            JSONObject oa = new JSONObject(); try { oa.put("path", fPath); } catch (Throwable ignore) { }
            return runGatedDirect(ctx, "fs_write", oa.toString(), new DirectExec() { @Override public String run() { return FsTools.write(ctx, fPath, fContent, fApp); } });
        }
        if ("/vs/fs/search".equals(path)) return FsTools.search(arg(p, jb, "query"), arg(p, jb, "dir"), arg(p, jb, "type"), argInt(p, jb, "max_results", 40));
        if ("/vs/sys/cmd".equals(path)) {
            String cmd = arg(p, jb, "cmd");
            int tmo = argInt(p, jb, "timeout_sec", 20);
            JSONObject oa = new JSONObject();
            try {
                oa.put("cmd", cmd);
                oa.put("timeout_sec", tmo);
            } catch (Throwable ignore) { }
            return runGatedDirect(ctx, "sys_cmd", oa.toString(), new DirectExec() {
                @Override public String run() { return FsTools.sysCmd(ctx, cmd, tmo); }
            });
        }
        if ("/vs/net/capture".equals(path)) {
            String capArgs = jb != null ? jb.toString() : "{}";
            if (jb == null && !p.isEmpty()) {
                try {
                    JSONObject o = new JSONObject();
                    for (Map.Entry<String, String> e : p.entrySet()) o.put(e.getKey(), decode(e.getValue()));
                    capArgs = o.toString();
                } catch (Throwable ignore) { }
            }
            final String fCapArgs = capArgs;
            return runGatedDirect(ctx, "net_capture", fCapArgs, new DirectExec() {
                @Override public String run() { return NetCapture.execute(ctx, fCapArgs); }
            });
        }
        if ("/vs/shop/search".equals(path)) {
            String shopArgs = jb != null ? jb.toString() : "{}";
            if (jb == null && !p.isEmpty()) {
                try {
                    JSONObject o = new JSONObject();
                    for (Map.Entry<String, String> e : p.entrySet()) o.put(e.getKey(), decode(e.getValue()));
                    shopArgs = o.toString();
                } catch (Throwable ignore) { }
            }
            final String fShopArgs = shopArgs;
            return runGatedDirect(ctx, "shop_search", fShopArgs, new DirectExec() {
                @Override public String run() { return ShopSearch.execute(ctx, fShopArgs, ChatRelay.latestUploadedImagePath()); }
            });
        }
        if ("/vs/shop/compare".equals(path)) {
            String cmpArgs = jb != null ? jb.toString() : "{}";
            if (jb == null && !p.isEmpty()) {
                try {
                    JSONObject o = new JSONObject();
                    for (Map.Entry<String, String> e : p.entrySet()) o.put(e.getKey(), decode(e.getValue()));
                    cmpArgs = o.toString();
                } catch (Throwable ignore) { }
            }
            final String fCmpArgs = cmpArgs;
            final String fCid = arg(p, jb, "cid");
            return runGatedDirect(ctx, "shop_compare", fCmpArgs, new DirectExec() {
                @Override public String run() { return ShopCompare.execute(ctx, fCmpArgs, ChatRelay.latestUploadedImagePath(), fCid); }
            });
        }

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
            String text = arg(p, jb, "text"), desc = arg(p, jb, "desc");
            boolean hasFx = hasArg(p, jb, "fx") && hasArg(p, jb, "fy");
            boolean hasXy = hasArg(p, jb, "x") && hasArg(p, jb, "y");
            return VsCmd.dualTap(ctx, slot, text, desc,
                    hasFx, argDouble(p, jb, "fx", -1), argDouble(p, jb, "fy", -1),
                    hasXy, argInt(p, jb, "x", -1), argInt(p, jb, "y", -1));
        }
        if ("/vs/nodes".equals(path)) {
            VsScreen.ensureSlotDisplaySynced(slot);
            VsScreen.ConflictOutcome co = VsScreen.resolveVirtualConflict(ctx, slot, 25000);
            if (co.blocked) return co.errorJson;
            int did = VsScreen.activeDisplay(slot);
            if (p.get("all") != null) did = -1;
            else if (p.get("d") != null) did = n(p, "d");
            return VsUi.dump(did);
        }
        if ("/vs/attach_real".equals(path)) {
            return VsScreen.attachRealScreen(ctx, slot, arg(p, jb, "app"));
        }
        if ("/vs/wait/status".equals(path)) return UserWaitGate.statusJson();
        if ("/vs/wait/resume".equals(path)) return UserWaitGate.resumeActive(false, arg(p, jb, "note"));
        if ("/vs/wait/cancel".equals(path)) return UserWaitGate.resumeActive(true, arg(p, jb, "note"));
        if ("/vs/ask/pending".equals(path)) return AskUserGate.pendingJson();
        if ("/vs/ask/ack".equals(path)) {
            return AskUserGate.onNativeAck(arg(p, jb, "requestId"),
                    argBool(p, jb, "shown", false), arg(p, jb, "error"));
        }
        if ("/vs/ask/reply".equals(path)) {
            org.json.JSONArray ans = jb != null ? jb.optJSONArray("answers") : null;
            if (ans == null) {
                String single = arg(p, jb, "answer");
                if (single != null && !single.isEmpty()) {
                    ans = new org.json.JSONArray();
                    ans.put(single);
                }
            }
            return AskUserGate.onReply(arg(p, jb, "requestId"), ans,
                    argBool(p, jb, "cancelled", false), arg(p, jb, "via"));
        }
        if ("/vs/snapshot".equals(path)) {
            int did = VsScreen.activeDisplay(slot);
            String n = VsUi.dump(did);
            String shot = VsScreen.see(ctx, slot);
            return "{\"ok\":true,\"slot\":" + (slot > 0 ? slot : VsScreen.activeSlotId())
                    + ",\"displayId\":" + did + ",\"nodes\":" + n + ",\"shot\":" + shot + "}";
        }
        if ("/vs/cmd".equals(path)) {
            final String text = arg(p, jb, "text");
            JSONObject oa = new JSONObject(); try { oa.put("cmd", text); } catch (Throwable ignore) { }
            return runGatedDirect(ctx, "vs_cmd", oa.toString(), new DirectExec() { @Override public String run() { return VsCmd.runOnSlot(ctx, slot, text == null ? "" : text); } });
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
            return VsScreen.type(ctx, slot, text == null ? "" : text, argBool(p, jb, "clear", false));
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
            Boolean killApp = hasArg(p, jb, "kill_app")
                    ? Boolean.valueOf(argBool(p, jb, "kill_app", false))
                    : null;
            return VsScreen.closeSlot(ctx, slot, all, killApp);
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
        if ("/vs/kb/delete".equals(path)) {
            final String fPath = arg(p, jb, "path"); final boolean fForce = argBool(p, jb, "force", false);
            JSONObject oa = new JSONObject(); try { oa.put("path", fPath); } catch (Throwable ignore) { }
            return runGatedDirect(ctx, "kb_delete", oa.toString(), new DirectExec() { @Override public String run() { return KbStore.delete(fPath, fForce); } });
        }
        if ("/vs/kb/init".equals(path)) return KbStore.ensureScaffold(ctx);
        if ("/vs/kb/bootstrap".equals(path)) return KbStore.buildBootstrapJson(ctx, argInt(p, jb, "max", 2200));
        if ("/vs/history/record".equals(path)) {
            return ChatRelay.recordCrossRouteMessage(ctx,
                    arg(p, jb, "cid"), arg(p, jb, "role"), arg(p, jb, "route"),
                    arg(p, jb, "msg_id"), arg(p, jb, "text"));
        }
        if ("/vs/history/handoff".equals(path)) {
            boolean commit = argBool(p, jb, "commit", false);
            return ChatRelay.buildOfficialHandoffJson(ctx, arg(p, jb, "cid"), commit);
        }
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
        try { return String.valueOf(VsCmd.normalizeCoordToPx(Double.parseDouble(frac), VsScreen.screenW(slot), null)); }
        catch (Throwable ignore) { return "0"; }
    }

    private static String pxY(int slot, String frac) {
        try { return String.valueOf(VsCmd.normalizeCoordToPx(Double.parseDouble(frac), VsScreen.screenH(slot), null)); }
        catch (Throwable ignore) { return "0"; }
    }

    private static String num(Map<String, String> p, String k) { return String.valueOf(n(p, k)); }

    /**
     * Post-processes /vs/tool responses when compact=true (used by official auto stepclaw.exec bridge):
     * runs synchronous dual-channel Accessibility + Vision recognition on vs_see (and auto-falls back
     * to Vision when Accessibility nodes are sparse/empty on apps like WeChat/WebView/Flutter).
     */
    private static String formatCompactToolResponse(Context ctx, String toolName, String argsJson,
                                                    String rawOut, String route, String sessionId) {
        if (rawOut == null || rawOut.isEmpty()) return rawOut;
        try {
            int slot = 0;
            String question = "";
            String targetHint = "";
            double argFx = -1.0, argFy = -1.0;
            try {
                if (argsJson != null && argsJson.trim().startsWith("{")) {
                    JSONObject a = new JSONObject(argsJson);
                    String sl = a.optString("slot", "").trim();
                    if (!sl.isEmpty()) slot = Integer.parseInt(sl);
                    question = a.optString("question", "").trim();
                    targetHint = a.optString("text", a.optString("desc", a.optString("app", a.optString("key", "")))).trim();
                    if (a.has("fx") && a.has("fy")) {
                        argFx = a.optDouble("fx", -1.0);
                        argFy = a.optDouble("fy", -1.0);
                    }
                }
            } catch (Throwable ignore) { }

            if ("vs_nodes".equals(toolName)) {
                int sw = VsScreen.screenW(slot) > 0 ? VsScreen.screenW(slot) : 1200;
                int sh = VsScreen.screenH(slot) > 0 ? VsScreen.screenH(slot) : 2670;
                int did = VsScreen.activeDisplay(slot);
                JSONObject compact = OfficialAutoBridge.compactNodesSummary(rawOut, sw, sh, 90);
                compact.put("slot", slot > 0 ? slot : VsScreen.activeSlotId());
                compact.put("displayId", did);
                compact.put("screenW", sw);
                compact.put("screenH", sh);
                ExploreTracker.updateBaseline(slot > 0 ? slot : VsScreen.activeSlotId(), ExploreTracker.analyzeDump(rawOut));
                JSONArray ns = compact.optJSONArray("nodes");
                if ((ns == null || ns.length() <= 4) && did >= 0) {
                    VisionEye.DualCapture dc = VisionEye.captureDual(ctx, slot, did, sw, sh, question, "", true, route, sessionId);
                    if (dc.vision != null) compact.put("vision", dc.vision);
                    if (dc.dualElements != null && dc.dualElements.length() > 0) compact.put("dual_elements", dc.dualElements);
                }
                return compact.toString();
            }

            boolean attachScreen = "vs_see".equals(toolName)
                    || "vs_open".equals(toolName)
                    || "vs_attach_real".equals(toolName)
                    || "vs_tap".equals(toolName)
                    || "vs_swipe".equals(toolName)
                    || "vs_type".equals(toolName)
                    || "vs_key".equals(toolName);
            if (!attachScreen) return rawOut;

            JSONObject res = new JSONObject(rawOut);
            if (!res.optBoolean("ok", false)) return rawOut;

            int effSlot = slot > 0 ? slot : VsScreen.activeSlotId();
            String beforeFp = ExploreTracker.getLastFingerprint(effSlot);

            if ("vs_open".equals(toolName) || "vs_attach_real".equals(toolName)) {
                try { Thread.sleep(1000L); } catch (InterruptedException ignore) { }
            } else if (!"vs_see".equals(toolName)) {
                try { Thread.sleep(350L); } catch (InterruptedException ignore) { }
            }

            VsScreen.ensureSlotDisplaySynced(slot);
            int did = VsScreen.activeDisplay(slot);
            if (did >= 0) {
                int sw = VsScreen.screenW(slot) > 0 ? VsScreen.screenW(slot) : 1200;
                int sh = VsScreen.screenH(slot) > 0 ? VsScreen.screenH(slot) : 2670;
                if (!"vs_see".equals(toolName)) {
                    int maxWait = ("vs_open".equals(toolName) || "vs_attach_real".equals(toolName)) ? 2400 : 1400;
                    ExploreTracker.ScreenState settled = ExploreTracker.waitForPageSettle(did, beforeFp, maxWait);
                    VsScreen.Slot sObj = VsScreen.getSlot(effSlot);
                    String pkgNow = (sObj != null && sObj.lastPkg != null) ? sObj.lastPkg : "";
                    ExploreTracker.DiffOutcome diff = ExploreTracker.recordAndEvaluate(
                            effSlot, pkgNow, toolName, targetHint, argFx, argFy, beforeFp, settled);
                    res.put("page_changed", diff.pageChanged);
                    res.put("stagnant_streak", diff.stagnantStreak);
                    if (!diff.weekHint.isEmpty()) res.put("week_hint", diff.weekHint);
                    if (!diff.recoveryHint.isEmpty()) res.put("recovery_hint", diff.recoveryHint);
                    if (diff.isTimetableLike) res.put("timetable_detected", true);
                }
                boolean alwaysVision = "vs_see".equals(toolName) || res.optBoolean("conflictRecovered", false);
                String existingPath = "vs_see".equals(toolName) ? res.optString("path", "") : "";
                VisionEye.DualCapture dc = VisionEye.captureDual(ctx, slot, did, sw, sh, question, existingPath, alwaysVision, route, sessionId);
                if (dc.screen != null) res.put("screen", dc.screen);
                if (dc.vision != null) res.put("vision", dc.vision);
                if (dc.dualElements != null && dc.dualElements.length() > 0) res.put("dual_elements", dc.dualElements);
                res.put("dual_channel", dc.visionRan ? "a11y+vision" : "a11y");
            }
            return res.toString();
        } catch (Throwable ignore) {
            return rawOut;
        }
    }
}
