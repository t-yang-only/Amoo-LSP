package com.lead.amoo;

/**
 * MCP 调用的参数构造集中点。
 *
 * 为什么要单独一个类：守卫（tools\mcp-schema-guard.ps1）需要从「工具名 → 参数构造方法 → 键集合」
 * 逐项对表，而现场拼字符串散在 McpDemo 里无法结构化校验。这里每个方法只产出一个工具的
 * arguments JSON，键与值类型都保持字面可读。
 */
final class McpArgs {

    private McpArgs() { }

    /** mdi_task_create：taskName 可选、reuse 布尔（默认 true）。 */
    static String taskCreate(String name) {
        return "{\"taskName\":\"" + esc(name) + "\",\"reuse\":true}";
    }

    /** mdi_open_app：packageName 必填，taskName 指在哪个任务的虚拟屏里打开。 */
    static String openApp(String pkg, String name) {
        return "{\"packageName\":\"" + esc(pkg) + "\",\"taskName\":\"" + esc(name) + "\"}";
    }

    /** mdi_capture：把 taskName 指到目标任务。 */
    static String capture(String name) {
        return "{\"taskName\":\"" + esc(name) + "\"}";
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
