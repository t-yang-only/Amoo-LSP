package com.lead.amoo;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure text helpers shared by the bot UI and the official-auto display gate.
 *
 * Official auto injects a wire-only capability guide / knowledge-base bootstrap / cross-model
 * handoff / turn hints into the outbound chat.send text so the cloud model can discover the
 * local phone tools. Some cloud deployments echo that augmented user text back in chat.history
 * and live session.message events, which would otherwise show the raw &lt;amoo_*&gt; blocks in
 * the visible user bubble. stripInjected() removes every injected block before display.
 *
 * No Android dependency so the offline JVM harness can cover it directly.
 */
final class BotText {
    private BotText() { }

    /** Markers injected into the outbound user content by OfficialAutoBridge / KbStore / ChatRelay. */
    static final String[] INJECTED_TAGS = new String[]{
            "amoo_device_tools",
            "amoo_kb_bootstrap",
            "amoo_context_handoff",
            "amoo_tavily_ready",
            "amoo_draw_ready"
    };

    private static final Pattern PAIRED = Pattern.compile(
            "<(amoo_(?:device_tools|kb_bootstrap|context_handoff|tavily_ready|draw_ready))(?:\\s[^>]*)?>"
                    + "[\\s\\S]*?</\\1>");

    /** Unclosed opening tag (e.g. cloud truncated the echoed message): drop from the tag to the end. */
    private static final Pattern OPEN_TAIL = Pattern.compile(
            "<(amoo_(?:device_tools|kb_bootstrap|context_handoff|tavily_ready|draw_ready))(?:\\s[^>]*)?>"
                    + "[\\s\\S]*$");

    /** Quick check whether a string carries any injected marker (cheap contains, no regex). */
    static boolean hasInjected(String text) {
        if (text == null || text.isEmpty()) return false;
        for (String tag : INJECTED_TAGS) {
            if (text.contains("<" + tag)) return true;
        }
        return false;
    }

    /**
     * Removes every injected &lt;amoo_*&gt; block from display text, preserving the user's own
     * content (including internal newlines). Returns the input unchanged when nothing matches.
     */
    static String stripInjected(String text) {
        if (text == null || text.isEmpty() || !hasInjected(text)) return text == null ? "" : text;
        String out = text;
        for (int pass = 0; pass < 8; pass++) {
            String next = PAIRED.matcher(out).replaceAll("");
            if (next.equals(out)) break;
            out = next;
        }
        // Any remaining unclosed opening marker (truncated echo) is dropped to the end.
        Matcher tail = OPEN_TAIL.matcher(out);
        if (tail.find()) out = out.substring(0, tail.start());
        // Trim only the blank lines left behind at the join boundary; keep user text intact.
        out = out.replaceAll("[ \\t]+\\n", "\n");
        int start = 0;
        int end = out.length();
        while (start < end && Character.isWhitespace(out.charAt(start))) start++;
        while (end > start && Character.isWhitespace(out.charAt(end - 1))) end--;
        return out.substring(start, end);
    }
}
