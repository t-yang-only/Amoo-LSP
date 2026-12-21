# Amoo-LSP

**Amoo-LSP** (`com.lead.amoo`, v0.3) is a zero-dependency Android Java 8 LSPosed module (plus its companion `com.lead.vsui` accessibility inspector) for enhancing StepOS **Amoo** (`com.stepos.ailauncher`) on rooted Android 16 / StepX Neo devices.

> **Disclaimer**: For educational, research, and personal device customization purposes only on devices you own and authorize. Do not use on unauthorized devices or in violation of applicable laws or terms of service.

---

## Key Features (v0.3)

### 1. Dynamic Model Routing & Native Thinking Controls
- **Zero-restart live switching**: Selecting `auto` routes natively through official `AgentBusClient`; selecting any custom model routes through `ThirdPartClient` → local Coze-compatible SSE relay (`ChatRelay`) → any OpenAI-compatible upstream API (`/v1/chat/completions`, `/v1/models`).
- **5-level reasoning effort**: `即时 (follow)` · `标准 (low)` · `高 (medium)` · `极高 (high)` · `Max (max / xhigh)` — wired to both official `ClawChannelAgentBusBinding#O` (`params.thinking`) and third-party OpenAI `reasoning_effort` (with graceful downgrade on HTTP 400).
- **Image model filtering**: `ModelApi.isImageModel` automatically keeps image/video generation models out of the chat model list.

### 2. Unified Obsidian Glass UI & Reliable Step Folding
- **Native-matched chat pill & bottom sheet** (`UiStyle`, `InputUi`, `SettingsActivity`): Pure neutral dark Obsidian Glass palette (`#0E0E10` / `#141416`), flush full-width bottom sheet with zero backdrop bleed-through, monochrome glass controls, and quick toggles for chat model, reasoning effort, context budget, image generation, and web search.
- **Unified official thinking visuals** (`ThinkUiGate`): Replaces legacy DeepSeek atom icons with Amoo's native thinking icon, eliminates duplicate thinking headers during streaming, and defaults thinking traces to collapsed.
- **Step expand/collapse reliability** (`ThinkUiGate`, `ToolUiGate`): Fixes asynchronous collapse race conditions in `ReceiveTextViewHolder`, expands `CotFoldView` (`已完成 Ns ›`) and `ToolExecuteGroupView` (`已执行 N 个步骤 ›`) touch targets, adds a bottom `收起过程 ∧` shortcut for long multi-step traces, and unlocks single-step parameter/result detail inspection (`x1`).

### 3. Strict Context Isolation, 64K Context Adaptation & Auto-Compaction
- **Zero cross-session bleed**: `/v1/conversation/create` generates a unique `agent:main:<UUID>` per chat, drops legacy shared keys, and isolates per-conversation history & summaries.
- **Unified 64K target window**: Defaults to `65536` tokens (`K_CTX_TOKENS`), automatically caps to each model's maximum context window (plus runtime learning from HTTP 400 `maximum context length` errors), and performs structured compaction + old-screenshot pruning while preserving valid `assistant(tool_calls)` / `tool` message pairing.

### 4. Non-Root Direct File Tools & 4-Tier Permission Control
- **Zero-virtual-screen local file management** (`FsTools`, `SuExec#runUnprivileged`): `fs_list`, `fs_move`, `fs_copy`, `fs_mkdir`, `fs_delete`, `fs_read`, `fs_write`, `fs_search` execute via pure Java File I/O strictly sandboxed inside `/storage/emulated/0` (no virtual display, no `com.stepos.filemanager`, no `su`), while `sys_cmd` runs strictly unprivileged (`untrusted_app` SELinux context) and hard-blocks any privilege escalation (`su`, `ksud`, `magisk`, `sudo`) or system-partition access.
- **4-level permission control in the model switcher panel** (`PermissionGate`, `PermissionDialog`, `InputUi`, `SettingsActivity`):
  - **请求批准 (`ask`)**: Prompt before any unapproved edit, UI action, or command.
  - **接受编辑 (`accept_edits`)**: Auto-approve file & KB edits; prompt on UI actions, deletions, and commands.
  - **替我批准 (`auto_review`, default)**: Supports switching between **本地规则** and **我的 AI 审批** (`AiReviewer`, including "AI 只审批" mode when main chat uses official `auto`). In AI review mode, the complete execution payload — full shell commands, referenced local script file bodies inside `/storage/emulated/0`, file write contents, tool arguments, and originating user intent (with secrets redacted) — is sent to your configured custom AI to return `ALLOW` / `DENY` / `ASK_USER` (fail-safe escalation to the live Obsidian Glass floating approval card with the AI's reason on uncertainty or error).
  - **完全访问 (`full_access`)**: Never prompt before edits or commands (hard privilege-escalation & protected-directory blocks remain enforced).
- **Behavior, Token & Command Statistics + Traceable Audit Logs** (`AuditStore`, `AuditActivity`, `/vs/audit/*`):
  - **Behavior stats**: Turn counts by route (`official_auto`, `custom_relay`, `slash_cmd`, `headless`), action totals/success rate/latency, category & per-tool rankings, and approval decision breakdown (`ai_allow` / `ai_deny` / `ai_escalate` / `user_*` / `hard_block`).
  - **Token stats**: Real API `usage` capture (`stream_options: {"include_usage": true}` + non-streaming `usage` for prompt / completion / reasoning / cached tokens) with automatic estimation fallback, broken down by Today / All-time, per model, and per purpose (`chat`, `ai_reviewer`, `vision_eye`, `compaction`, `official_auto`).
  - **Command & script stats**: Tracks executed commands, exit codes, top command binaries (`by_bin`), AI/user approval verdicts, and hard blocks.
  - **Traceable daily JSONL audit logs**: Appends secret-redacted events (`events-YYYY-MM-DD.jsonl`, 30-day retention) with full script/command bodies, AI reviewer verdicts/reasons, token counts, and timestamps; includes a 4-tab Obsidian Glass dashboard (`AuditActivity`) with search, type filters, full-detail inspection, and one-tap export to `/storage/emulated/0/LLM/audit/`.

### 5. Official `auto` Mode Custom Tools, Dual-Signal Clicking & In-Chat Interactive Options
- **Official `auto` bridge** (`OfficialAutoBridge`, `RouteThinkGate`, `AbilityBusBridge`, `AbilityGate`, `VsServer`, `ToolUiGate`): Wire-injects a concise device-tool guide once per official `auto` session (without mutating the visible user chat bubble) and provisions a private `uid=1000`-only (`0600`/`0700`) bridge inside the local `stepclaw-exec` workspace so official `auto` invokes all custom tools (`fs_*`, `sys_cmd`, `kb_*`, `vs_*`, `ask_user`, `vs_draw`, `vs_search`) through loopback `/vs/tool` with token-efficient compact screen nodes and clean Chinese step labels; also preserves `AbilityBusBridge` hooks (`AbilityListExecutor` / `AbilityCallExecutor`) and instant local slash commands (`/fs`, `/sys`, `/kb`, `/vs`, `/cmd`, `/tool`, `/tools`) directly in `auto` mode.
- **Native in-chat interactive choice card (`ask_user`, without ending the conversation)** (`AskUserBridge`, `AskUserGate`, `AskUserOverlay`): Reflects Amoo's official native `BaseInputView#bf` / `FloatingCardController#u1` + `com.stepos.ailauncher.chat.view.P` choice card directly above Amoo's input bar when Amoo is in foreground (with a seamless Obsidian Glass overlay choice sheet + floating badge fallback when Amoo is backgrounded). Once the user taps an option, the result returns straight to the active tool loop so the agent continues the exact same turn seamlessly.
- **Synchronous Vision + Accessibility Dual-Channel & Bundled Zero-Idle UI Daemon** (`VisionEye`, `VsUiDaemon`, `VsUi`, `VsCmd`, `VsScreen`): Bundles a self-contained on-demand accessibility daemon (`VsUiDaemon`, launched via `app_process` + `uiautomator.jar` with `eventTypes=0` and 45s idle auto-disconnect/exit — **no separate `VsUi.apk` installation required**; legacy `com.lead.vsui` kept only as an optional fallback). Runs Accessibility tree capture (`VsUi.dump` with two-pass visibility fallback for WeChat/virtual displays) and gridded `0.1–0.9` screenshot Visual AI analysis (`VisionEye`) **in parallel**, fusing both channels (`src: "both" | "a11y" | "vision"`) on `vs_see` and auto-triggering vision whenever accessibility nodes are sparse/empty (`<= 4` nodes); scores multi-candidate matches with `(fx, fy)` proximity disambiguation (`dual_snap` vs `vision_override`), normalizes fraction/percentage/pixel coordinates cleanly, falls back across `input -d tap` -> `UiAutomation.injectInputEvent` (`/click`) -> `ACTION_CLICK` (`/a11y_click`), and inputs UTF-8 Chinese/symbols directly via `UiAutomation` `ACTION_SET_TEXT` (`/set_text`).

### 6. Real-Screen Form Takeover, Sensitive Wait Gate & Flexible Virtual-Display Lifecycle
- **Real-screen takeover, background-to-virtual migration & foreground app conflict yield/recovery** (`vs_attach_real`, `VsScreen`, `RealScreenPolicy`, `VsCmd`): Explicitly takes over physical `displayId=0` for direct form filling (`ACTION_SET_TEXT` atomic field replacement on both ASCII & UTF-8) while pre-allocating a standby virtual display slot; if the user switches to Home or any other app mid-task, `VsScreen` automatically moves the form app onto the standby virtual display (`migratedToVirtual=true`) and keeps running uninterrupted. Conversely, if the user opens the **same app** (e.g., WeChat) on physical display 0 while a virtual display slot is operating it, `VsScreen.resolveVirtualConflict` politely **yields without yanking** the user's screen, displays a floating conflict badge, automatically reclaims the app back to its virtual display the instant the user presses Home/leaves (`conflictRecovered=true` + auto dual-channel screen refresh), or gracefully interrupts with structured `conflict=true` if the user stays active beyond the wait window. Atomic slot creation (`TaskPushEngine` + `VsScreen.createSlot`) and serialized clipboard fallback guarantee zero interference across concurrent multi-VD tasks (e.g., Alipay on Slot 1 + WeChat on Slot 2).
- **Password / incomplete payment wait gate + floating icon attention badge** (`vs_wait_user`, `UserWaitGate`, `FloatWin`): Automatically intercepts final payment buttons (`立即支付` / `确认支付` / `确认付款` / `确认转账` / `免密支付`) whenever the user's request omits complete payment authorization (explicit verb + exact amount + payment method), and pauses on focused password/PIN/OTP fields (`node.isPassword()` / password hints). Automatically pulls the target page to real screen, lights up a pulsing amber/coral `!` attention badge + compact reminder pill beside the borderless floating icon, and resumes seamlessly when the user taps `已完成，继续`.
- **Flexible virtual-display close (`kill_app` keep vs kill + always close display & float icon)** (`VsScreen`, `FloatWin`, `SettingsActivity`, `Store.K_CLOSE_KILL_APP`): Both the AI tool (`vs_close(kill_app?)`) and the expanded floating window (`关闭` -> `仅关虚屏` / `关闭并杀进程`) let you freely decide whether to keep the app process alive or `force-stop` it (protected system/launcher packages are never killed) while **always** releasing the virtual display and hiding the floating icon cleanly.
- **Up to 4 decoupled virtual displays + zero-polling power lifecycle & standalone boot/Amoo auto-start** (`VsScreen`, `VsService`, `VsServer`, `ConfigProvider`, `BootReceiver`, `FreezeHook`, `FloatWin`): Opening Amoo, sending a message, opening Settings, or booting the phone automatically wakes the silent loopback control plane (`127.0.0.1:9100`, token-gated via `X-Amoo-Vs`) with zero PC/ADB dependency. While idle (0 virtual displays), `VsService` drops its foreground notification after 15s, shuts down `VsUiDaemon` to release `UiAutomation`, and parks on `ACTIVITY_LOCK.wait()` (0 idle polling wakeups/day); it promotes dynamically to an Android 14+ `specialUse` foreground service only while virtual displays, attention prompts, or headless screen-off tasks (`TaskPushEngine` / `TaskPushReceiver`) are actively running.
- **Real vision + 0.1–0.9 coordinate grid ruler**: `vs_see` attaches JPEG screenshots overlaid in-memory with a normalized `0.1–0.9` coordinate ruler so vision-capable models can accurately click WebView elements via `vs_tap(fx, fy)` even when absent from the accessibility tree (with automatic text-only fallback for non-vision models).
- **Personalized knowledge base & binary uploads** (`KbStore`, `/v1/files/upload`): Sandboxed under `/storage/emulated/0/LLM/` (`me/`, `memory/`, `apps/`, `skills/`, `tasks/`, `uploads/`, `scratch/`) with path-traversal protection and explicit `kb_root` / `rel_path` / `abs_path` responses.
- **Custom image generation & Tavily web search** (`vs_draw`, `vs_search`): Non-destructive toggles to switch between custom APIs and official defaults without losing keys; live Tavily availability (including `topic` / `search_depth` / `include_answer`) is advertised accurately in both official `auto` (with multi-turn Tavily hint support) and custom relay prompts.

### 7. Stability & Audit Controls
- **Crash & ANR guards**: `VsScreen` synchronizes `ImageReader` teardown/frame copy (preventing native SIGSEGV); `SuExec` bounds every subprocess with strict timeouts & 512KB output caps; `VsServer` & `VsUiInstr` enforce bounded thread pools and socket timeouts; `ToolUiGate` & `ThinkUiGate` cache reflection lookups off the hot UI path; `VsService` uses `FOREGROUND_SERVICE_SPECIAL_USE` + `onTimeout()`; `RouteThinkGate#hookCozeCancelCrashGuard` prevents `CozeClient$b#c` crashes on unreadable OkHttp `EventSource` response bodies (`lf.h`).
- **Client-side audit & query-rewrite toggles** (`Hook`): Optional switches to bypass client-side content audit and sensitive-term query rewriting.

---

## Repository Structure

```text
Amoo-LSP/
├── AndroidManifest.xml       # Module manifest (com.lead.amoo, v0.3, minSdk 30, targetSdk 36)
├── build.ps1                 # Portable zero-Gradle build script (JDK 17 + Android SDK)
├── assets/xposed_init        # LSPosed entry class (com.lead.amoo.Hook)
├── res/                      # Launcher icons, MCP tool schemas, XML resources
├── src/                      # Pure Android framework Java 8 source + Xposed API stubs
├── vsui/                     # Optional legacy companion UiAutomation APK (bundled VsUiDaemon inside AmooLsp.apk is now primary)
├── docs/
│   ├── ARCHITECTURE.md       # Architecture, hooks, Coze relay, VD HTTP API, KB conventions
│   └── MCP-CONTRACT.md       # Ability MCP 19-tool schema contract
├── harness/                  # AbilityGate offline JVM harness (35 cases + 4 mutation tests)
├── harness-chat/             # ChatGate, Coze Seam, MCP Shape/Ability/Demo offline JVM harnesses
├── harness-v03/              # Core offline JVM unit tests (142 assertions on 19 real classes)
└── tools/                    # Offline guards, Coze shim, fake-adb tests, unified verify.ps1
```

---

## Prerequisites & Building

No Gradle wrapper or external Maven downloads are required — the project compiles directly with JDK 17 (`--release 8`) and standard Android SDK Build-Tools (`d8`, `aapt2`, `zipalign`, `apksigner`).

### Environment Requirements
- **JDK 17+** (`JAVA_HOME` or `javac` on `PATH`)
- **Android SDK** (`ANDROID_HOME` or `ANDROID_SDK_ROOT` with `platforms/android-36/android.jar` and `build-tools/36.0.0` or newer)
- **Python 3.10+** (for local Coze shim & seam tests)
- **Windows PowerShell 5.1+** (or PowerShell 7+)

### Build APKs

```powershell
# 1. Build Amoo LSP module -> build\AmooLsp.apk
powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1

# 2. Build companion VsUi accessibility helper -> vsui\build\VsUi.apk
powershell -NoProfile -ExecutionPolicy Bypass -File .\vsui\build.ps1
```

> `build.ps1` automatically generates a local `debug.keystore` if none exists (git-ignored). To sign with your own keystore, pass `-Keystore <path>` or set `AMOO_KEYSTORE`, `AMOO_KS_PASS`, and `AMOO_KEY_PASS`.

---

## Offline Verification Suite

Run the complete offline test, guard, mutation, and privacy-safety suite (no phone or network required):

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\verify.ps1 -SelfTest
```

For fresh builds signed with a newly generated debug keystore (e.g., CI or new clone), pass `-AllowAnyCert`:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\verify.ps1 -SelfTest -AllowAnyCert
```

Included offline verification gates:
- **Structural & Package Guards**: `doc-code-guard` (+ selftest), `mcp-schema-guard` (+ 5-mutation selftest), `xposed-manifest-guard` (+ selftest), `apk-package-guard`, `apk-signer-guard`, `public-safety-guard`
- **JVM Harnesses against Real Production Classes**:
  - `harness/run-gate-harness.ps1`: `AbilityGate` (35 assertions + 4 mutation tests)
  - `harness-chat/run-chat-harness.ps1`: `ChatGate` (14 assertions + 1 mutation test + key-drift check)
  - `harness-chat/run-seam.ps1`: `ChatGate` → local Coze HTTP/SSE seam (14 assertions)
  - `harness-chat/run-mcp-shape.ps1`, `run-mcp-ability.ps1`, `run-mcp-demo.ps1`: MCP JSON-RPC & binder bridge (54 assertions)
  - `harness-v03/run-v03-core.ps1`: 19 real production classes (`Store`, `RouteThinkGate`, `ModelApi`, `KbStore`, `SuExec`, `FsTools`, `AuditStore`, `AiReviewer`, `VisionEye`, `PermissionGate`, `RealScreenPolicy`, `UserWaitGate`, `AskUserGate`, `VsUi`, `VsCmd`, `AbilityGate`, `AbilityBusBridge`, `OfficialAutoBridge`, `ChatRelay` — 137 assertions covering virtual-vs-real same-app conflict yield/reclaim policy (including zero-steal pre-launch guard & display-0 visibility detection), `AiReviewer` script-body extraction/redaction/decision parsing, `AuditStore` behavior/token/command aggregation/JSONL querying/export, `VisionEye` dual-channel a11y+vision fusion, official `auto` `stepclaw.exec` tool-bridge guide injection, compact reading-order screen nodes & Chinese step labels, real-screen background-to-virtual migration, optional `kill_app` close policy & core-package protection, incomplete payment & password field detection, `ask_user` choice parsing & continuation envelope, non-root file sandboxing, privilege-escalation blocking, 4-tier permission policies, dual-signal node/vision scoring, coordinate normalization, DSML leaked tool-call recovery, 64K context adaptation, loop compaction, UUID isolation, and multipart uploads)
- **Protocol & CLI Contract Tests**: `test-coze-shim` (14), `test-coze-sse` (9), `test-dev-check` (20), `test-device-day` (31), `test-shared-lib` (13)

---

## Installation & LSPosed Setup (On-Device)

```bash
# Install module and companion VsUi helper
adb install -r build/AmooLsp.apk
adb install -r vsui/build/VsUi.apk

# Enable in LSPosed Manager (Scope: com.stepos.ailauncher, system framework, com.stepos.ability)
# Then reboot or force-stop com.stepos.ailauncher to apply hooks.

# Open Amoo LSP Settings UI
adb shell am start -n com.lead.amoo/com.lead.amoo.SettingsActivity
```

### LSPosed Scope Notes
- **`com.stepos.ailauncher`** *(required)*: Chat routing, thinking/tool UI unification, input pill & bottom sheet, crash guard, audit toggles.
- **`android` (System Framework)** *(optional, requires reboot)*: `FreezeHook` — keeps virtual displays unlocked/decoupled when the main screen turns off and prevents background freezing during headless tasks.
- **`com.stepos.ability`** *(optional)*: `AbilityGate` — unlocks `persist.stepx.guiagent=1` experimental capability bridge.

---

## Security Notes

- Never commit API keys, tokens, lockscreen PINs, or `.keystore` files.
- `VsServer` binds strictly to `127.0.0.1` (`9100–9109`), and all `/vs/*` control-plane endpoints require the per-device `X-Amoo-Vs` header token.
- `ConfigProvider` (`com.lead.amoo.config`) is exported so the hooked target process can query settings across process boundaries; only install on personal trusted devices.

---

## License

[MIT License](LICENSE)
