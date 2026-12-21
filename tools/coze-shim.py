"""最小 Coze 兼容端点（自建，只依赖标准库）。

用途：给 ChatGate 的三个 hook 提供本地可指的目标，验证 Amoo 的 Coze 适配器能拿到
「逐字出字」的 SSE。协议范围见 docs/AMOO-方案-虚拟屏_安装_API.md §17.3 / §22。

端点：
  POST /v3/chat                         SSE，7 帧（created → in_progress → 3×delta → completed → chat.completed）
  POST /v3/chat/submit_tool_outputs    SSE，同上但文案不同（工具回调后的续写）
  POST /v1/conversation/create         JSON {"data":{"id":"cv-local"}}
  GET  /v1/bots/{bot_id}?is_published  JSON 机器人信息
  POST /v1/conversations/{cid}/messages/{mid}/feedback  JSON {"code":0}
  POST /v1/files/upload                501（附件暂不支持）

Authorization 任意值都接受（本地调试用）。默认监听 127.0.0.1:18081。
"""

import json
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

DEFAULT_ANSWER = "你好，我是本地 Coze 兼容端点。"
TOOL_ANSWER = "工具结果已收到，继续回答。"
CONVERSATION_ID = "cv-local"
BOT_ID = "bot-local"
FRAME_DELAY_S = 0.06  # 每帧间隔，制造可观察的增量到达


def sse_frames(chat_id, conversation_id, answer):
    """按客户端期望的事件名生成 SSE 帧（event: 名 / data: JSON）。"""
    base = {"id": chat_id, "conversation_id": conversation_id, "bot_id": BOT_ID}
    frames = []

    def add(event, payload):
        frames.append((event, dict(base, **payload)))

    add("conversation.chat.created", {"status": "created"})
    add("conversation.chat.in_progress", {"status": "in_progress"})
    # 三段增量：末段与 message.completed 的 content 一致
    third = len(answer) // 3
    parts = [answer[:third], answer[third:third * 2], answer[third * 2:]]
    for p in parts:
        add("conversation.message.delta",
            {"id": "msg-1", "role": "assistant", "type": "answer", "content": p})
    add("conversation.message.completed",
        {"id": "msg-1", "role": "assistant", "type": "answer",
         "content": answer, "content_type": "text"})
    add("conversation.chat.completed",
        {"status": "completed",
         "usage": {"token_count": len(answer), "output_count": len(answer), "input_count": 0}})
    return frames


def render_sse(frames):
    """每帧带 id:（客户端回调的 eventId 来自这一行），空行分隔。"""
    out = []
    for idx, (event, payload) in enumerate(frames, 1):
        out.append("id: " + str(idx))
        out.append("event: " + event)
        out.append("data: " + json.dumps(payload, ensure_ascii=False))
        out.append("")
    return ("\n".join(out) + "\n").encode("utf-8")


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        sys.stderr.write("[shim] " + (fmt % args) + "\n")

    def _json(self, code, obj):
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _sse(self, frames):
        """逐帧 chunked flush：客户端能按到达顺序看到增量（不是一次性灌完）。"""
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Transfer-Encoding", "chunked")
        self.send_header("Connection", "close")
        self.end_headers()
        try:
            for idx, (event, payload) in enumerate(frames, 1):
                frame = ("id: %d\nevent: %s\ndata: %s\n\n" % (
                    idx, event, json.dumps(payload, ensure_ascii=False))).encode("utf-8")
                self.wfile.write(b"%X\r\n" % len(frame) + frame + b"\r\n")
                self.wfile.flush()
                time.sleep(FRAME_DELAY_S)
            self.wfile.write(b"0\r\n\r\n")
            self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError):
            pass

    def _drain_body(self):
        n = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(n) if n > 0 else b""

    def _read_json(self):
        raw = self._drain_body()
        if not raw:
            return {}
        try:
            return json.loads(raw.decode("utf-8") or "{}")
        except Exception:
            return {}

    def do_GET(self):
        path = self.path.split("?")[0]
        if path.startswith("/v1/bots/"):
            bot = path.rsplit("/", 1)[-1]
            self._json(200, {"code": 0, "data": {
                "bot_id": bot or BOT_ID,
                "name": "本地 Coze 兼容端点",
                "description": "self-hosted shim for Amoo",
                "icon_url": "",
            }})
            return
        if path == "/health":
            self._json(200, {"ok": True})
            return
        self._json(404, {"code": -1, "msg": "not found"})

    def do_POST(self):
        path = self.path.split("?")[0]
        if path == "/v3/chat":
            body = self._read_json()
            cid = body.get("conversation_id") or CONVERSATION_ID
            self._sse(sse_frames("chat-local", cid, DEFAULT_ANSWER))
            return
        if path == "/v3/chat/submit_tool_outputs":
            body = self._read_json()
            cid = body.get("conversation_id") or CONVERSATION_ID
            self._sse(sse_frames("chat-local-2", cid, TOOL_ANSWER))
            return
        if path == "/v1/conversation/create":
            self._drain_body()
            self._json(200, {"code": 0, "data": {"id": CONVERSATION_ID, "created_at": 0}})
            return
        if "/messages/" in path and path.endswith("/feedback"):
            self._drain_body()
            self._json(200, {"code": 0})
            return
        if path == "/v1/files/upload":
            self._drain_body()
            self._json(501, {"code": -1, "msg": "upload not supported"})
            return
        self._drain_body()
        self._json(404, {"code": -1, "msg": "not found"})


def main():
    port = 18081
    if len(sys.argv) > 1:
        port = int(sys.argv[1])
    srv = ThreadingHTTPServer(("127.0.0.1", port), Handler)
    sys.stderr.write("[shim] listening on http://127.0.0.1:%d/\n" % port)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
