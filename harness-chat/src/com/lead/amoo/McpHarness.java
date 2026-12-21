package com.lead.amoo;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * McpClient 的形状测试：不碰真实 AIDL，只验证 JSON-RPC 帧顺序/形状与结果解析。
 * 工具清单直接取自 tools/ability-mcp-tools.json（与平台 schema 同源）。
 */
public final class McpHarness {

    static int pass = 0;
    static int fail = 0;

    static void check(String name, boolean ok, String detail) {
        if (ok) { pass++; System.out.println("ASSERT " + name + " PASS"); }
        else { fail++; System.out.println("ASSERT " + name + " FAIL  " + detail); }
    }

    public static void main(String[] args) throws Throwable {
        String schemaPath = args.length > 0 ? args[0]
                : "tools/ability-mcp-tools.json";
        String schema = new String(Files.readAllBytes(Paths.get(schemaPath)), StandardCharsets.UTF_8);

        List<String> names = new ArrayList<String>();
        Matcher m = Pattern.compile("\"name\"\\s*:\\s*\"(mdi_[a-z_]+)\"").matcher(schema);
        while (m.find()) names.add(m.group(1));
        check("schema_tools_19", names.size() == 19, "names=" + names.size());

        final List<String> sent = new ArrayList<String>();
        final List<String> events = new ArrayList<String>();

        McpClient client = new McpClient(new McpClient.Sink() {
            public void send(String payload) { sent.add(payload); }
        }, new McpClient.Listener() {
            public void onTools(int count, String raw) { events.add("tools:" + count); }
            public void onToolResult(String tool, boolean isError, String raw) {
                events.add("result:" + tool + ":" + isError);
            }
            public void onError(String message) { events.add("error:" + message); }
        });

        // 1) 握手帧
        client.initialize("amoo-lsp", "0.3");
        check("initialize_frame", sent.size() == 1 && sent.get(0).contains("\"method\":\"initialize\"")
                && sent.get(0).contains("\"protocolVersion\""), sent.isEmpty() ? "no frame" : sent.get(0));

        // 2) 服务端回 initialize 结果 → 客户端进入已初始化态，并发 initialized 通知
        client.onIncoming("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"protocolVersion\":\"2024-11-05\","
                + "\"serverInfo\":{\"name\":\"taskrobot\",\"version\":\"1\"}}}");
        check("initialized_state", client.isInitialized(), "not initialized");
        client.notificationsInitialized();
        check("initialized_notification", sent.size() == 2
                && sent.get(1).contains("notifications/initialized"), "sent=" + sent.size());

        // 3) tools/list
        int listId = client.toolsList();
        String listFrame = sent.get(sent.size() - 1);
        check("tools_list_frame", listFrame.contains("\"method\":\"tools/list\""), listFrame);

        // 4) 服务端按真实 schema 回 19 个工具
        StringBuilder tools = new StringBuilder("{\"jsonrpc\":\"2.0\",\"id\":")
                .append(listId).append(",\"result\":{\"tools\":[");
        for (int i = 0; i < names.size(); i++) {
            if (i > 0) tools.append(',');
            tools.append("{\"name\":\"").append(names.get(i)).append("\",\"inputSchema\":{\"type\":\"object\"}}");
        }
        tools.append("]}}");
        client.onIncoming(tools.toString());
        check("tools_parsed", events.contains("tools:19"), "events=" + events);

        // 5) tools/call：参数形状 + 结果解析
        int callId = client.toolsCall("mdi_task_create", "{\"reuse\":true}", 10);
        String callFrame = sent.get(sent.size() - 1);
        check("call_frame_name", callFrame.contains("\"name\":\"mdi_task_create\""), callFrame);
        check("call_frame_args", callFrame.contains("\"arguments\":{\"reuse\":true}"), callFrame);
        client.onIncoming("{\"jsonrpc\":\"2.0\",\"id\":" + callId + ",\"result\":{\"content\":[{\"type\":\"text\","
                + "\"text\":\"{\\\"displayId\\\":3}\"}],\"isError\":false}}");
        check("call_result_parsed", events.contains("result:mdi_task_create:false"), "events=" + events);

        // 6) 返回错误帧要进 onError
        client.onIncoming("{\"jsonrpc\":\"2.0\",\"id\":99,\"error\":{\"code\":-32601,\"message\":\"no such tool\"}}");
        check("error_frame", events.contains("error:{\"jsonrpc\":\"2.0\",\"id\":99,\"error\":{\"code\":-32601,"
                + "\"message\":\"no such tool\"}}"), "events=" + events);

        // 7) 新客户端：构造后一帧都不发、未初始化；onReady 只在 initialize 回包后触发一次
        final int[] freshSent = {0};
        final int[] ready = {0};
        McpClient fresh = new McpClient(new McpClient.Sink() {
            public void send(String payload) { freshSent[0]++; }
        }, new McpClient.Listener() {
            public void onReady() { ready[0]++; }
            public void onTools(int c, String r) { }
            public void onToolResult(String t, boolean e, String r) { }
            public void onError(String m) { }
        });
        check("fresh_no_frames", freshSent[0] == 0, "sent=" + freshSent[0]);
        check("fresh_not_initialized", !fresh.isInitialized(), "fresh 客户端初始就是 initialized");
        fresh.initialize("amoo-lsp", "0.3");
        check("init_sends_one_frame", freshSent[0] == 1, "sent=" + freshSent[0]);
        fresh.onIncoming("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"protocolVersion\":\"2024-11-05\","
                + "\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"t\",\"version\":\"1\"}}}");
        check("ready_once", ready[0] == 1, "ready=" + ready[0]);
        check("init_no_extra_frames", freshSent[0] == 1, "sent=" + freshSent[0]);
        fresh.onIncoming("{\"jsonrpc\":\"2.0\",\"id\":9,\"error\":{\"code\":-1,\"message\":\"x\"}}");
        check("ready_not_twice", ready[0] == 1, "ready=" + ready[0]);

        check("textOf_inner", McpClient.textOf("{\"content\":[{\"type\":\"text\",\"text\":\"{\\\"displayId\\\":3}\"}]}").contains("displayId"), "no displayId");
        check("textOf_none", McpClient.textOf("{\"result\":{}}").length() == 0, "textOf should be empty");
        // 8) 畸形回包：不得抛异常，也不得被当成握手成功
        final int[] robErr = {0};
        final int[] robReady = {0};
        McpClient rob = new McpClient(new McpClient.Sink() {
            public void send(String payload) { }
        }, new McpClient.Listener() {
            public void onReady() { robReady[0]++; }
            public void onTools(int c, String r) { }
            public void onToolResult(String t, boolean e, String r) { }
            public void onError(String m) { robErr[0]++; }
        });
        rob.onIncoming(null);
        rob.onIncoming("");
        rob.onIncoming("not json at all!!");
        rob.onIncoming("{\"id\":}");
        check("rob_malformed_errors", robErr[0] == 4, "err=" + robErr[0]);
        check("rob_malformed_not_ready", !rob.isInitialized() && robReady[0] == 0,
                "ready=" + robReady[0]);
        StringBuilder huge = new StringBuilder("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}");
        while (huge.length() < 1024 * 1024) huge.append(' ');
        rob.onIncoming(huge.toString());
        check("rob_huge_no_crash", rob.isInitialized(), "huge payload 未被当作合法回包");

        // 9) 同一 id 两次调用：后一次覆盖前一次，不崩、只回一条
        final int[] dupGot = {0};
        McpClient dup = new McpClient(new McpClient.Sink() {
            public void send(String payload) { }
        }, new McpClient.Listener() {
            public void onReady() { }
            public void onTools(int c, String r) { }
            public void onToolResult(String t, boolean e, String r) { dupGot[0]++; }
            public void onError(String m) { }
        });
        dup.toolsCall("mdi_capture", "{}", 7);
        dup.toolsCall("mdi_snapshot", "{}", 7);
        dup.onIncoming("{\"jsonrpc\":\"2.0\",\"id\":7,\"result\":{\"content\":[],\"isError\":false}}");
        check("dup_id_single_result", dupGot[0] == 1, "got=" + dupGot[0]);

        // 10) 并发：4 线程发帧、4 线程回包，全部结果都要送达且不抛
        final java.util.concurrent.atomic.AtomicInteger concGot =
                new java.util.concurrent.atomic.AtomicInteger();
        McpClient conc = new McpClient(new McpClient.Sink() {
            public void send(String payload) { }
        }, new McpClient.Listener() {
            public void onReady() { }
            public void onTools(int c, String r) { }
            public void onToolResult(String t, boolean e, String r) { concGot.incrementAndGet(); }
            public void onError(String m) { }
        });
        final Throwable[] concErr = {null};
        Thread[] senders = new Thread[4];
        for (int i = 0; i < 4; i++) {
            final int id = 200 + i;
            senders[i] = new Thread(new Runnable() {
                public void run() {
                    try { conc.toolsCall("mdi_capture", "{}", id); }
                    catch (Throwable t) { concErr[0] = t; }
                }
            });
            senders[i].start();
        }
        for (Thread th : senders) th.join();
        Thread[] receivers = new Thread[4];
        for (int i = 0; i < 4; i++) {
            final int id = 200 + i;
            receivers[i] = new Thread(new Runnable() {
                public void run() {
                    try {
                        conc.onIncoming("{\"jsonrpc\":\"2.0\",\"id\":" + id
                                + ",\"result\":{\"content\":[],\"isError\":false}}");
                    } catch (Throwable t) { concErr[0] = t; }
                }
            });
            receivers[i].start();
        }
        for (Thread th : receivers) th.join();
        check("concurrent_all_results", concGot.get() == 4, "got=" + concGot.get());
        check("concurrent_no_error", concErr[0] == null, "err=" + concErr[0]);
        System.out.println("RESULT pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }
}
