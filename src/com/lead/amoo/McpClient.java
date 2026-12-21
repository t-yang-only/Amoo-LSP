package com.lead.amoo;

/**
 * 最小 MCP 客户端（纯逻辑，不依赖 Android/WMS）。
 *
 * 职责：按 MCP 的 JSON-RPC 顺序发 initialize → notifications/initialized → tools/list → tools/call，
 * 并解析回来的 result（工具清单 / 调用结果）。真正的传输（AIDL register/request/onSuccess）由调用方注入。
 *
 * 设计依据见 docs/AMOO-方案-虚拟屏_安装_API.md §30–§32：
 *  · 服务：com.stepos.taskrobot.ability.TaskRobotMCPService（action com.stepos.mcp.sdk.TOOLS_SERVICE）
 *  · binder：com.stepos.mcp.sdk.IMCPBinderService（register/request/unregister），回调 onSuccess/onFailure
 */
import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;

final class McpClient {

    /** 传输注入点：把一条 JSON-RPC 报文交给 IMCPBinderService#request。 */
    interface Sink {
        void send(String payload);
    }

    /** 结果回调（在 MCP 客户端语义层，不是 AIDL 层）。 */
    interface Listener {
        /** initialize 回包已到（无 error）——后续帧（notifications/initialized、tools/list）应在这之后再发。 */
        default void onReady() { }

        void onTools(int count, String rawResult);

        void onToolResult(String tool, boolean isError, String rawResult);

        void onError(String message);
    }

    private final Sink sink;
    private final Listener listener;
    private final java.util.concurrent.atomic.AtomicInteger nextSeq = new java.util.concurrent.atomic.AtomicInteger(1);
    private boolean initialized;
    private volatile int pendingToolsListId = -1;
    private final Map<Integer, String> pendingCalls = new ConcurrentHashMap<Integer, String>();

    McpClient(Sink sink, Listener listener) {
        this.sink = sink;
        this.listener = listener;
    }

    int initialize(String clientName, String version) {
        int id = nextSeq.getAndIncrement();
        send("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"initialize\",\"params\":{"
                + "\"protocolVersion\":\"2024-11-05\",\"capabilities\":{},"
                + "\"clientInfo\":{\"name\":\"" + esc(clientName) + "\",\"version\":\"" + esc(version) + "\"}}}");
        return id;
    }

    void notificationsInitialized() {
        send("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
    }

    int toolsList() {
        int id = nextSeq.getAndIncrement();
        pendingToolsListId = id;
        send("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"tools/list\",\"params\":{}}");
        return id;
    }

    int toolsCall(String tool, String argsJson, int id) {
        pendingCalls.put(id, tool);
        send("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"tools/call\",\"params\":{"
                + "\"name\":\"" + esc(tool) + "\",\"arguments\":" + (argsJson == null ? "{}" : argsJson) + "}}");
        return id;
    }

    /** 收到一条回包（AIDL onSuccess 的内容）时调用。 */
    void onIncoming(String payload) {
        if (payload == null || payload.length() < 12 || !payload.contains("\"jsonrpc\"")) {
            listener.onError("malformed payload");
            return;
        }
        int id = intField(payload, "\"id\"");
        if (payload.contains("\"error\"")) {
            listener.onError(payload);
            return;
        }
        if (id >= 0 && id == pendingToolsListId) {
            pendingToolsListId = -1;
            int count = countOf(payload, "\"name\":\"mdi_");
            listener.onTools(count, payload);
            return;
        }
        if (id >= 0 && pendingCalls.containsKey(id)) {
            String tool = pendingCalls.remove(id);
            boolean isError = payload.contains("\"isError\":true");
            listener.onToolResult(tool, isError, payload);
            return;
        }
        if (payload.contains("\"content\"") || payload.contains("\"isError\"")) {
            boolean isError = payload.contains("\"isError\":true");
            listener.onToolResult(toolOf(payload), isError, payload);
            return;
        }
        // initialize 的回包：只要没 error 就算握手成功
        if (!initialized) {
            initialized = true;
            listener.onReady();
        }
    }

    /** 传输层失败（AIDL onFailure）也走同一条错误通道。 */
    void onError(String message) {
        listener.onError(message);
    }

    boolean isInitialized() {
        return initialized;
    }

    private void send(String payload) {
        try {
            sink.send(payload);
        } catch (Throwable t) {
            listener.onError(String.valueOf(t));
        }
    }

    /** 取第一个 "text":"..." 的文本（最小反转义，不是通用 JSON 解析）。 */
    static String textOf(String payload) {
        if (payload == null) return "";
        int i = payload.indexOf("\"text\":\"");
        if (i < 0) return "";
        int p = i + 8;
        StringBuilder sb = new StringBuilder();
        while (p < payload.length()) {
            char c = payload.charAt(p++);
            if (c == (char) 92 && p < payload.length()) { sb.append(payload.charAt(p++)); continue; }
            if (c == (char) 34) break;
            sb.append(c);
        }
        return sb.toString();
    }

    private static String toolOf(String payload) {
        int i = payload.indexOf("\"name\":\"mdi_");
        if (i < 0) return "";
        int s = i + 8;
        int e = payload.indexOf('"', s);
        return e > s ? payload.substring(s, e) : "";
    }

    private static int intField(String payload, String key) {
        int i = payload.indexOf(key);
        if (i < 0) return -1;
        i = payload.indexOf(':', i + key.length());
        if (i < 0) return -1;
        StringBuilder sb = new StringBuilder();
        for (int p = i + 1; p < payload.length(); p++) {
            char c = payload.charAt(p);
            if (c == ' ' || c == '\t') continue;
            if (c >= '0' && c <= '9') sb.append(c);
            else break;
        }
        return sb.length() == 0 ? -1 : Integer.parseInt(sb.toString());
    }

    private static int countOf(String s, String needle) {
        int n = 0;
        int i = 0;
        while ((i = s.indexOf(needle, i)) >= 0) { n++; i += needle.length(); }
        return n;
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
