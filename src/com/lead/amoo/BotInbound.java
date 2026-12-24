package com.lead.amoo;

import org.json.JSONObject;

/**
 * Pure inbound boundary for third-party Bot messages.
 *
 * Owner decision: the Bot integration is ONLY a convenient remote message channel
 * ("只做连接远程的便捷消息方式，只是连接不参与命令这些"). Remote bot text is opaque display/notification
 * data: it is never parsed as a local command, never fed into device control, local tool calls or
 * local Agent orchestration, and never triggers any local side effect.
 *
 * This class deliberately contains no parser, dispatcher or executor: the only thing it decides is
 * whether an inbound bridge event is a passive display event ("message"/"ask") or is ignored.
 * Anything else (including future event types such as "command"/"tool_call"/"action") is dropped.
 */
final class BotInbound {
    static final String DISPLAY_ONLY = "display_only";
    static final String IGNORE = "ignore";
    static final String BOUNDARY = "remote-message-only:display/notify;no-local-commands/tools/agents";

    private BotInbound() { }

    /** True only for passive message/ask events; every other event type is ignored by the store. */
    static boolean isDisplayOnlyEvent(JSONObject ev) {
        if (ev == null) return false;
        String type = ev.optString("type", "message");
        return "message".equals(type) || "ask".equals(type);
    }

    /** Pure classification used by tests and logs: "display_only" or "ignore". */
    static String disposition(JSONObject ev) {
        return isDisplayOnlyEvent(ev) ? DISPLAY_ONLY : IGNORE;
    }

    /** Remote text is always display-only regardless of how directive-like it looks. */
    static String textDisposition(String text) {
        return DISPLAY_ONLY;
    }

    static String boundary() {
        return BOUNDARY;
    }
}
