package com.lead.amoo;

import android.content.Context;

import com.stepos.mcp.sdk.EchoMcpService;

import java.util.ArrayList;
import java.util.List;

/** McpDemo 端到端（离线）：真实 McpDemo + McpClient + McpAbility 会话 + 自回包的假 MCP 服务。 */
public final class McpDemoHarness {

    static int pass = 0;
    static int fail = 0;

    static void check(String name, boolean ok, String detail) {
        if (ok) { pass++; System.out.println("ASSERT " + name + " PASS"); }
        else { fail++; System.out.println("ASSERT " + name + " FAIL  " + detail); }
    }

    static final class Collector implements McpDemo.Ui {
        final List<String> lines = new ArrayList<String>();

        @Override public void status(String s) {
            lines.add(s);
            System.out.println("[STATUS] " + s);
        }

        boolean has(String needle) {
            for (String l : lines) if (l.contains(needle)) return true;
            return false;
        }
    }

    static java.util.List<String> realToolNames(String[] args) throws Exception {
        java.util.List<String> out = new java.util.ArrayList<String>();
        String path = args.length > 0 ? args[0] : "tools/ability-mcp-tools.json";
        String text = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(path)), java.nio.charset.StandardCharsets.UTF_8);
        int i = 0;
        while (true) {
            int k = text.indexOf("\"name\"", i);
            if (k < 0) break;
            int q1 = text.indexOf('"', k + 6);
            int q2 = q1 < 0 ? -1 : text.indexOf('"', q1 + 1);
            if (q1 < 0 || q2 < 0) break;
            String nm = text.substring(q1 + 1, q2);
            if (nm.startsWith("mdi_")) out.add(nm);
            i = q2 + 1;
        }
        return out;
    }
    public static void main(String[] args) throws Throwable {
        ClassLoader cl = McpDemoHarness.class.getClassLoader();
        EchoMcpService fake = new EchoMcpService();
        for (String nm : realToolNames(args)) fake.toolNames.add(nm);
        McpAbility.installForTest(fake, cl);
        check("session_ready", McpAbility.isReady(), "not ready");

        // 1) 带包名：create → open_app → capture
        Collector ui = new Collector();
        McpDemo.run(new Context(), ui, "com.android.settings");
        check("tools_count_status", ui.has("MCP 工具 19 个"), "lines=" + ui.lines);
        check("ready_before_tools", ui.has("MCP 已初始化"), "lines=" + ui.lines);
        check("create_done", ui.has("mdi_task_create 完成"), "lines=" + ui.lines);
        check("openapp_done", ui.has("mdi_open_app 完成"), "lines=" + ui.lines);
        check("capture_done", ui.has("MCP 截图"), "lines=" + ui.lines);
        check("frames_sequence", fake.log.toString().startsWith("initialize;notifications/initialized;tools/list;tools/call;tools/call;tools/call"),
                "log=" + fake.log);

        // 2) 不带包名：create → capture（跳过 open_app）
        Collector ui2 = new Collector();
        fake.log.setLength(0);
        McpDemo.run(new Context(), ui2, null);
        check("no_openapp_without_pkg", !ui2.has("mdi_open_app 完成") && !fake.log.toString().contains("mdi_open_app"), "lines=" + ui2.lines);
        check("capture_without_pkg", ui2.has("MCP 截图"), "lines=" + ui2.lines);
        check("frames_without_pkg", fake.log.toString().startsWith("initialize;notifications/initialized;tools/list;tools/call;tools/call"),
                "log=" + fake.log);


        // 4) 工具回 isError：链应在该步停下（不再继续 capture）
        Collector ui3 = new Collector();
        fake.log.setLength(0);
        fake.failTool = "mdi_task_create";
        fake.errorReply = false;
        McpDemo.run(new Context(), ui3, null);
        check("fail_tool_status", ui3.has("mdi_task_create 失败"), "lines=" + ui3.lines);
        check("fail_stops_chain", !ui3.has("MCP 截图"), "lines=" + ui3.lines);
        check("fail_no_capture_frame", !fake.log.toString().contains("mdi_capture"),
                "log=" + fake.log);

        // 5) JSON-RPC error：走错误通道，不进工具结果
        Collector ui4 = new Collector();
        fake.failTool = null;
        fake.errorReply = true;
        fake.log.setLength(0);
        McpDemo.run(new Context(), ui4, null);
        check("error_channel_status", ui4.has("MCP 错误"), "lines=" + ui4.lines);
        fake.errorReply = false;

        // 5b) 延迟回包：initialize 未回之前，除 initialize 外一帧都不许发
        fake.errorReply = false;
        fake.deferReplies = true;
        fake.log.setLength(0);
        Collector ui6 = new Collector();
        McpDemo.run(new Context(), ui6, null);
        check("defer_only_initialize", fake.log.toString().equals("initialize;"), "log=" + fake.log);
        check("defer_no_tools_yet", !ui6.has("MCP 工具"), "lines=" + ui6.lines);
        fake.flushOne();
        check("defer_after_init_frames", fake.log.toString().startsWith("initialize;notifications/initialized;tools/list;"), "log=" + fake.log);
        int guard = 0;
        while (fake.flushOne()) { if (++guard > 20) break; }
        check("defer_completes_chain", ui6.has("MCP 截图"), "lines=" + ui6.lines);
        fake.deferReplies = false;
        // 6) 未就绪：给出提示、不发帧
        McpAbility.clearForTest();
        Collector ui5 = new Collector();
        fake.log.setLength(0);
        McpDemo.run(new Context(), ui5, null);
        check("not_ready_tip", ui5.has("MCP 未就绪"), "lines=" + ui5.lines);
        check("not_ready_no_frames", fake.log.length() == 0, "log=" + fake.log);

        System.out.println("RESULT pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }
}
