package com.lead.amoo;

import com.stepos.agentframework.adapter.coze.CozeClient;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * 接缝探针：用真实的 ChatGate（编译进本装置）算出 Coze base，再对该 base 发一次
 * Coze 形状的 /v3/chat 请求，断言服务按帧返回。
 *
 * 证明的是「钩子给的地址 + 服务端应答」这一段接得上；不证明 ART 上 hook 生效。
 */
public final class SeamProbe {

    static int pass = 0;
    static int fail = 0;

    static void check(String name, boolean ok, String detail) {
        if (ok) { pass++; System.out.println("ASSERT " + name + " PASS"); }
        else { fail++; System.out.println("ASSERT " + name + " FAIL  " + detail); }
    }

    public static void main(String[] args) throws Throwable {
        String expectBase = args.length > 0 ? args[0] : "http://127.0.0.1:18082/";
        int expectEvents = 7;

        // 1) 打开路由，让 ChatGate 的第三段 hook 生效
        Hook.CFG.put(Store.K_CHAT_ROUTE, "true");
        Hook.CFG.put(Store.K_AGENT_TYPE, "third_part");
        Hook.CFG.put(Store.K_COZE_BASE, expectBase);
        ChatGate.install(SeamProbe.class.getClassLoader());

        String base = CozeClient.Companion.b();
        check("base_from_hook", base != null && base.equals(expectBase), "base=" + base);

        // 2) 按 CozeClient 的请求形状打一次 /v3/chat
        URL url = new URL(base + "v3/chat");
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(4000);
        c.setReadTimeout(8000);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Authorization", "Bearer local-test");
        String body = "{\"bot_id\":\"bot-local\",\"user_id\":\"u1\",\"stream\":true,"
                + "\"conversation_id\":\"cv-local\",\"additional_messages\":["
                + "{\"role\":\"user\",\"content_type\":\"text\",\"content\":\"hi\"}]}";
        OutputStream os = c.getOutputStream();
        os.write(body.getBytes(StandardCharsets.UTF_8));
        os.flush();
        os.close();

        int code = c.getResponseCode();
        check("http_200", code == 200, "code=" + code);
        String ct = String.valueOf(c.getContentType());
        check("content_type_sse", ct.contains("text/event-stream"), "ct=" + ct);
        String te = String.valueOf(c.getHeaderField("Transfer-Encoding"));
        check("chunked", te.toLowerCase().contains("chunked"), "te=" + te);

        StringBuilder sb = new StringBuilder();
        BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
        String line;
        while ((line = r.readLine()) != null) { sb.append(line).append('\n'); }
        r.close();
        String text = sb.toString();

        int events = countOf(text, "event: ");
        check("event_count", events == expectEvents, "events=" + events);
        check("first_event", text.contains("conversation.chat.created"), "缺 chat.created");

        // 顺序与内容：把 SSE 拆成事件序列（而不是只看首尾）
        java.util.List<String> evs = new java.util.ArrayList<String>();
        StringBuilder deltaText = new StringBuilder();
        int dataLines = 0;
        for (String ln : text.split("\n")) {
            if (ln.startsWith("event: ")) evs.add(ln.substring(7).trim());
            else if (ln.startsWith("data: ")) {
                dataLines++;
                if (!evs.isEmpty() && "conversation.message.delta".equals(evs.get(evs.size() - 1))) {
                    deltaText.append(contentOf(ln.substring(6)));
                }
            }
        }
        String[] expectSeq = {
                "conversation.chat.created", "conversation.chat.in_progress",
                "conversation.message.delta", "conversation.message.delta",
                "conversation.message.delta", "conversation.message.completed",
                "conversation.chat.completed"
        };
        boolean seqOk = evs.size() == expectSeq.length;
        if (seqOk) for (int i = 0; i < expectSeq.length; i++) if (!expectSeq[i].equals(evs.get(i))) seqOk = false;
        check("event_sequence", seqOk, "seq=" + evs);
        check("every_event_has_data", dataLines == expectSeq.length, "data=" + dataLines);
        check("delta_concat_answer", deltaText.toString().contains("本地 Coze 兼容端点"),
                "delta=" + deltaText);
        check("has_delta", countOf(text, "conversation.message.delta") == 3,
                "delta=" + countOf(text, "conversation.message.delta"));
        check("has_completed", text.contains("conversation.message.completed"), "缺 message.completed");
        check("last_event", text.trim().endsWith("}") && text.contains("conversation.chat.completed"),
                "缺 chat.completed");
        check("answer_text", text.contains("本地 Coze 兼容端点"), "未见到 answer 文案");
        check("conversation_echo", text.contains("\"conversation_id\": \"cv-local\"")
                || text.contains("\"conversation_id\":\"cv-local\""), "未回显 conversation_id");

        System.out.println("RESULT pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    /** 从一行 delta 的 JSON 里取 "content" 字符串值（够用即可，不追求通用解析）。 */
    static String contentOf(String json) {
        int k = json.indexOf("\"content\"");
        if (k < 0) return "";
        int q1 = json.indexOf((char) 34, k + 9);
        if (q1 < 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = q1 + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == (char) 92 && i + 1 < json.length()) { sb.append(json.charAt(++i)); continue; }
            if (c == (char) 34) break;
            sb.append(c);
        }
        return sb.toString();
    }

    static int countOf(String s, String needle) {
        int n = 0;
        int i = 0;
        while ((i = s.indexOf(needle, i)) >= 0) { n++; i += needle.length(); }
        return n;
    }
}
