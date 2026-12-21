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

### 4. Multi-Virtual-Display Automation, Vision Ruler & Personalized LLM KB
- **Up to 4 decoupled virtual displays** (`VsScreen`, `VsService` with Android 14+ `specialUse` FGS, `FreezeHook`, `FloatWin`): Headless screen-off task execution (`TaskPushEngine` / `TaskPushReceiver`), glitch-free slot switching, and local loopback control plane (`127.0.0.1:9100`, token-gated via `X-Amoo-Vs`).
- **Real vision + 0.1–0.9 coordinate grid ruler**: `vs_see` attaches JPEG screenshots overlaid in-memory with a normalized `0.1–0.9` coordinate ruler so vision-capable models can accurately click WebView elements via `vs_tap(fx, fy)` even when absent from the accessibility tree (with automatic text-only fallback for non-vision models).
- **Personalized knowledge base & binary uploads** (`KbStore`, `/v1/files/upload`): Sandboxed under `/storage/emulated/0/LLM/` (`me/`, `memory/`, `apps/`, `skills/`, `tasks/`, `uploads/`, `scratch/`) with path-traversal protection and explicit `kb_root` / `rel_path` / `abs_path` responses.
- **Custom image generation & Tavily web search** (`vs_draw`, `vs_search`): Non-destructive toggles to switch between custom APIs and official defaults without losing keys.

### 5. Stability & Audit Controls
- **Crash guards**: `VsService` uses `FOREGROUND_SERVICE_SPECIAL_USE` + `onTimeout()` to avoid Android 15/16 6-hour `dataSync` FGS crashes; `RouteThinkGate#hookCozeCancelCrashGuard` prevents `CozeClient$b#c` crashes on unreadable OkHttp `EventSource` response bodies (`lf.h`).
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
├── vsui/                     # Companion UiAutomation accessibility server (com.lead.vsui, port 9300)
├── docs/
│   ├── ARCHITECTURE.md       # Architecture, hooks, Coze relay, VD HTTP API, KB conventions
│   └── MCP-CONTRACT.md       # Ability MCP 19-tool schema contract
├── harness/                  # AbilityGate offline JVM harness (35 cases + 4 mutation tests)
├── harness-chat/             # ChatGate, Coze Seam, MCP Shape/Ability/Demo offline JVM harnesses
├── harness-v03/              # v0.3 Core offline JVM unit tests (49 assertions on real classes)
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
  - `harness-v03/run-v03-core.ps1`: `Store`, `RouteThinkGate`, `ModelApi`, `KbStore`, `ChatRelay` (49 assertions covering 64K context adaptation, error-regex cap learning, loop compaction, UUID isolation, step payloads, multipart uploads, and KB traversal protection)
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
