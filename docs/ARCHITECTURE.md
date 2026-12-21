# Amoo-LSP Technical Architecture

## 1. High-Level Overview

```text
┌─────────────────────────────────────────────────────────────────────────┐
│  com.stepos.ailauncher (Amoo) — Hooked by com.lead.amoo.Hook (LSPosed)  │
│  ├─ ChatGate + RouteThinkGate   (dynamic auto vs custom model routing,  │
│  │                               official thinking injection, crash fix) │
│  ├─ ThinkUiGate + ToolUiGate    (native icon, collapse/expand guards)   │
│  ├─ InputUi + UiStyle           (Obsidian Glass pill & bottom sheet)    │
│  └─ AbilityGate / McpClient     (optional com.stepos.ability bridge)    │
└───────────────────────────────┬─────────────────────────────────────────┘
                                │ HTTP/SSE (127.0.0.1:9100) + ContentProvider
┌───────────────────────────────▼─────────────────────────────────────────┐
│  com.lead.amoo (Module Process — VsService, specialUse ForegroundSvc)   │
│  ├─ VsServer      (loopback HTTP router: /v1/*, /v3/*, /vs/*)           │
│  ├─ ChatRelay     (Coze SSE <-> OpenAI tool loop, 64K ctx compaction,   │
│  │                 vision 0.1–0.9 ruler, multipart uploads, step logs)  │
│  ├─ VsScreen      (1..4 VirtualDisplay slots + ImageReader frame pump)  │
│  ├─ KbStore       (sandboxed Markdown/binary KB at /storage/emulated/0/LLM)│
│  ├─ FloatWin      (draggable floating preview & slot switcher)          │
│  └─ TaskPushEngine(screen-off headless task runner + notifications)     │
└───────────────────────────────┬─────────────────────────────────────────┘
                                │ HTTP (127.0.0.1:9300)
┌───────────────────────────────▼─────────────────────────────────────────┐
│  com.lead.vsui (Instrumentation UiAutomation Helper)                    │
│  └─ VsUiInstr     (cross-display accessibility tree JSON dump)          │
└─────────────────────────────────────────────────────────────────────────┘
```

## 2. LSPosed Hook Compatibility Rule

LSPosed 2.2.2+ (API 102) relocates and obfuscates parts of `XposedHelpers`. To remain resilient across LSPosed builds, `Amoo-LSP` relies exclusively on:
- `XposedBridge.log(String)`
- `XposedBridge.hookMethod(Member, XC_MethodHook)`
- Standard Java reflection (`Class.forName`, `getDeclaredMethod`, `getDeclaredField`, `getDeclaredConstructor`)

All hooks are guarded with `try/catch (Throwable)` and idempotent `installed` flags so target app updates degrade gracefully without crashing the host process.

## 3. Coze-Compatible Local Relay (`ChatRelay`)

Exposed by `VsServer` on `127.0.0.1:9100`:

| Endpoint | Purpose |
|---|---|
| `POST /v1/conversation/create` | Allocates a fresh `agent:main:<UUID>` per conversation (strict session isolation) |
| `POST /v1/files/upload` | Binary-safe `multipart/form-data` upload (up to 20 MB), cached locally and mirrored to `/storage/emulated/0/LLM/uploads/` |
| `GET /v1/bots/{bot_id}` | Returns relay bot metadata |
| `POST /v3/chat` | Streams Coze-compatible SSE frames (`conversation.chat.*`, `conversation.message.delta`, `function_call`, `tool_response`, `conversation.message.completed`) |
| `POST /v1/.../feedback` | Acknowledges message feedback (`{"code":0}`) |

### Context Window & Auto-Compaction
- Default target budget: **64K tokens (`65536`)**, configurable via `SettingsActivity` or the chat bottom sheet (`16K` / `32K` / `64K` / `128K`).
- Automatically clamped to `modelMaxContextTokens(model)` and dynamically updated if an upstream API returns HTTP 400 with a `maximum context length` / `context_length_exceeded` limit.
- **Session compaction**: Summarizes older conversation turns while retaining recent turns verbatim.
- **Tool-loop compaction**: Keeps only the latest 2 vision screenshots live (replacing older base64 payloads with text notes), truncates older verbose tool outputs, and folds middle rounds without ever separating an `assistant(tool_calls)` message from its matching `tool` responses.
- **SSE batching**: Coalesces reasoning chunks (360 chars / 900 ms) and answer deltas (48 chars / 140 ms) to prevent flooding Amoo's native typewriter render queue during long multi-step runs.

## 4. Virtual Display Control Plane (`VsServer`, `X-Amoo-Vs` Auth)

All `/vs/*` endpoints bind to `127.0.0.1` and require header `X-Amoo-Vs: <token>`.

| Endpoint | Description |
|---|---|
| `/vs/ping` | Health check, port, active slot count |
| `/vs/list` / `/vs/status` | Inspect active virtual displays (`slot=1..4`) and running tasks |
| `/vs/create` / `/vs/switch` / `/vs/close` | Create, switch, or destroy virtual display slots |
| `/vs/launch` / `/vs/tap` / `/vs/swipe` / `/vs/type` / `/vs/key` | Control apps inside a target virtual display slot |
| `/vs/see` / `/vs/nodes` / `/vs/snapshot` | Capture live frame PNG and/or accessibility node tree |
| `/vs/kb/*` | Direct KB operations (`list`, `read`, `write`, `append`, `edit`, `search`, `delete`) |
| `/vs/history/clear` / `/vs/uploads/list` | Manage relay session history and upload index |
| `/vs/task/push` / `/vs/task/status` | Queue and monitor headless screen-off AI tasks |

## 5. Personalized Knowledge Base (`/storage/emulated/0/LLM/`)

`KbStore` enforces strict relative-path normalization (`..` traversal and NUL bytes rejected) and returns `kb_root`, `rel_path`, and `abs_path` on every call:

- `INDEX.md`, `RULES.md` — directory index & agent guidelines
- `me/` — user profile & preferences
- `memory/` — long-term facts & daily notes
- `apps/` — per-app navigation knowledge (e.g. `apps/<app>.md`)
- `skills/` — reusable workflows
- `tasks/` — task definitions & execution logs
- `uploads/` — user-uploaded files & images (`YYYY-MM-DD_<id>_<name>`)
- `scratch/` — temporary workspace files
