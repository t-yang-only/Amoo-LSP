package com.stepos.mcp.sdk;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * harness 替身：一个会「自己回包」的 MCP 传输端。
 * request 里识别 method/tool，然后同步把结果推给 lastCallback（等价于真实服务端回调）。
 */
public class EchoMcpService extends IMCPBinderService {

    private static final Pattern METHOD = Pattern.compile("\"method\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern TOOL = Pattern.compile("\"name\"\\s*:\\s*\"(mdi_[a-z_]+)\"");
    private static final Pattern ID = Pattern.compile("\"id\"\\s*:\\s*(\\d+)");

    public final StringBuilder log = new StringBuilder();
    /** 真实工具名（由 harness 从 ability-mcp-tools.json 灌入）；为空时退回占位名。 */
    public final java.util.List<String> toolNames = new java.util.ArrayList<String>();
    /** 让指定工具回 isError:true（用于验失败分支）。 */
    public String failTool;
    /** 让 tools/call 回 JSON-RPC error（用于验错误通道）。 */
    public boolean errorReply;
    /** true = 回包先排队，由 flushOne() 逐条推回（模拟真实 AIDL 异步回调）。 */
    public boolean deferReplies;
    public final java.util.List<String> queued = new java.util.ArrayList<String>();

    @Override
    public void request(String sessionId, String payload) {
        super.request(sessionId, payload);
        Matcher mi = METHOD.matcher(payload);
        String method = mi.find() ? mi.group(1) : "?";
        Matcher mId = ID.matcher(payload);
        String id = mId.find() ? mId.group(1) : "0";
        log.append(method).append(';');

        String reply;
        if ("initialize".equals(method)) {
            reply = "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"protocolVersion\":\"2024-11-05\","
                    + "\"capabilities\":{\"tools\":{}},"
                    + "\"serverInfo\":{\"name\":\"taskrobot\",\"version\":\"1\"}}}";
        } else if ("tools/list".equals(method)) {
            StringBuilder sb = new StringBuilder("{\"jsonrpc\":\"2.0\",\"id\":").append(id)
                    .append(",\"result\":{\"tools\":[");
            int n = toolNames.isEmpty() ? 19 : toolNames.size();
            for (int i = 0; i < n; i++) {
                if (i > 0) sb.append(',');
                String nm = toolNames.isEmpty() ? ("mdi_tool_" + i) : toolNames.get(i);
                sb.append("{\"name\":\"").append(nm).append("\"}");
            }
            reply = sb.append("]}}").toString();
        } else if ("tools/call".equals(method)) {
            Matcher mt = TOOL.matcher(payload);
            String tool = mt.find() ? mt.group(1) : "?";
            String text;
            if ("mdi_task_create".equals(tool)) text = "{\\\"displayId\\\":3}";
            else if ("mdi_open_app".equals(tool)) text = "{\\\"displayId\\\":3,\\\"packageName\\\":\\\"ok\\\"}";
            else if ("mdi_capture".equals(tool)) text = "{\\\"format\\\":\\\"png\\\",\\\"base64\\\":\\\"AAAA\\\"}";
            else text = "{}";
            boolean fail = failTool != null && failTool.equals(tool);
            if (errorReply) {
                reply = "{\"jsonrpc\":\"2.0\",\"id\":" + id
                        + ",\"error\":{\"code\":-32000,\"message\":\"harness error for " + tool + "\"}}";
            } else if (fail) {
                reply = "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"content\":[],\"isError\":true}}";
            } else {
                reply = "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"content\":[{\"type\":\"text\","
                        + "\"text\":\"" + text + "\"}],\"isError\":false}}";
            }
        } else {
            reply = "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{}}";
        }
        if (deferReplies) {
            queued.add(reply);
            return;
        }
        deliver(reply);
    }

    /** 推一条排队中的回包；空则返回 false。 */
    public boolean flushOne() {
        if (queued.isEmpty()) return false;
        deliver(queued.remove(0));
        return true;
    }

    private void deliver(String reply) {
        Object cb = lastCallback;
        if (cb instanceof IMCPBinderCallback) {
            ((IMCPBinderCallback) cb).onSuccess(reply);
        }
    }
}
