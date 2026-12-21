package com.lead.amoo;

import android.content.Context;

/**
 * MCP 演示链：建任务（自动绑虚拟屏）→（可选）开应用 → 截图。
 *
 * 只由实验面板触发，默认不参与任何正常流程。每一步只打状态，不弹窗。
 */
final class McpDemo {

    interface Ui {
        void status(String s);
    }

    private final Ui ui;
    private McpClient client;
    private int seq = 100;
    private String packageName;
    private String taskName = "amoo-lsp";

    private McpDemo(Ui ui) {
        this.ui = ui;
    }

    /** 面板打开时调一次：绑服务（异步）。 */
    static void bind(Context ctx, Ui ui) {
        McpAbility.bind(ctx);
        ui.status("MCP 绑定中…（" + McpAbility.ACTION + "）");
    }

    /** 跑一遍：建任务 →（pkg 非空时）开应用 → 截图。 */
    static McpDemo run(Context ctx, Ui ui, String pkg) {
        McpDemo demo = new McpDemo(ui);
        demo.packageName = pkg;
        if (!McpAbility.isReady()) {
            McpAbility.bind(ctx);
            ui.status("MCP 未就绪：已发起绑定，等 1–2 秒再点一次");
            return demo;
        }
        demo.client = McpAbility.client(demo.listener());
        if (demo.client == null) {
            ui.status("MCP 未就绪（session 为空）");
            return demo;
        }
        ui.status("MCP 握手…");
        demo.client.initialize("amoo-lsp", "0.3");
        return demo;
    }

    private McpClient.Listener listener() {
        return new McpClient.Listener() {
            @Override public void onReady() {
                ui.status("MCP 已初始化");
                if (client == null) return;
                client.notificationsInitialized();
                client.toolsList();
            }

            @Override public void onTools(int count, String raw) {
                ui.status("MCP 工具 " + count + " 个");
                call("mdi_task_create", McpArgs.taskCreate(taskName));
            }

            @Override public void onToolResult(String tool, boolean isError, String raw) {
                ui.status(tool + (isError ? " 失败" : " 完成") + " " + brief(raw));
                if (isError) return;
                if ("mdi_task_create".equals(tool)) {
                    if (packageName != null && packageName.length() > 0) {
                        call("mdi_open_app", McpArgs.openApp(packageName, taskName));
                    } else {
                        capture();
                    }
                } else if ("mdi_open_app".equals(tool)) {
                    capture();
                } else if ("mdi_capture".equals(tool)) {
                    ui.status("MCP 截图 " + brief(raw));
                }
            }

            @Override public void onError(String message) {
                ui.status("MCP 错误：" + brief(message));
            }
        };
    }

    private void capture() {
        call("mdi_capture", McpArgs.capture(taskName));
    }

    private void call(String tool, String argsJson) {
        if (client == null) return;
        client.toolsCall(tool, argsJson, seq++);
    }

    private static String brief(String s) {
        if (s == null) return "null";
        return s.length() <= 160 ? s : s.substring(0, 160) + " …(" + s.length() + ")";
    }
}
