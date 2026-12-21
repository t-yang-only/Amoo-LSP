<div align="center">

<img src="docs/images/banner.svg" alt="Amoo-LSP v0.3 — Obsidian Glass LSPosed Enhancement Suite" width="100%" />

<br />

[![Release v0.3](https://img.shields.io/badge/release-v0.3-F29E84?style=flat-square&logo=github&logoColor=white)](https://github.com/t-yang-only/Amoo-LSP/releases/tag/v0.3)
[![Android](https://img.shields.io/badge/Android-11--16%20(API%2030--36)-3DDC84?style=flat-square&logo=android&logoColor=white)](#installation--lsposed-setup)
[![Java 8](https://img.shields.io/badge/Java-8%20Zero--Gradle-F7C97E?style=flat-square&logo=openjdk&logoColor=111113)](#prerequisites--building)
[![Offline Suite](https://img.shields.io/badge/verify-21%2F21%20passing-7EE2A8?style=flat-square&logo=checkmarx&logoColor=111113)](#offline-verification-suite)
[![License: MIT](https://img.shields.io/badge/license-MIT-B6B6C2?style=flat-square)](LICENSE)

<p><b>English</b> &nbsp;|&nbsp; <a href="README.zh-CN.md">简体中文</a></p>

<p>
  <b>Zero-dependency LSPosed enhancement suite</b> for StepOS <b>Amoo</b> (<code>com.stepos.ailauncher</code>) on rooted Android 16 / StepX Neo devices.<br/>
  Dynamic model routing · 5-level thinking controls · AI approval guard · Dual-channel Vision+A11y · Decoupled virtual displays
</p>

[Highlights](#-highlights) ·
[Screenshots](#-interface-showcase) ·
[Architecture](#-architecture) ·
[Observability](#-audit--observability) ·
[Build](#-prerequisites--building) ·
[Verify](#-offline-verification-suite) ·
[Install](#-installation--lsposed-setup) ·
[Releases](https://github.com/t-yang-only/Amoo-LSP/releases/tag/v0.3) ·
[**简体中文**](README.zh-CN.md)

</div>

> [!WARNING]
> **Disclaimer**: Amoo-LSP is provided strictly for **educational, research, and personal device customization** on devices you own and authorize. This project is **not affiliated with, endorsed by, or authorized by** StepOS, Amoo, OpenAI, Tavily, or any third-party app vendor. Do not use it on unauthorized devices, for automated abuse, or in violation of applicable laws or terms of service. Data sent to third-party endpoints (chat, AI reviewer, vision inspection, image generation, search) — including screenshots, prompts, commands, and local script bodies — leaves your device and is governed by your own provider (you are responsible for API costs, cross-border data compliance, and obtaining consent for any third-party personal data). Avoid using automation for payments, transfers, or sensitive account logins, and always verify critical actions manually.

---

## ✨ Highlights

<table>
  <tr>
    <td width="33%" valign="top">
      <h4>🔀 Dynamic Model Routing</h4>
      Switch live between official <code>auto</code> and any OpenAI-compatible API without restarting. Includes 5-level reasoning effort (<code>即时 → Max</code>) and automatic image/video model filtering.
    </td>
    <td width="33%" valign="top">
      <h4>🛡️ 4-Tier Permission & AI Reviewer</h4>
      Control edits, UI actions, and unprivileged commands right from the model panel. Optional <b>AI 只审批</b> inspects full scripts, commands, and intent before allowing execution.
    </td>
    <td width="33%" valign="top">
      <h4>📊 Audit & Token Analytics</h4>
      Real API <code>usage</code> tracking (prompt / completion / reasoning / cached), behavior success rates, top command binaries, and 30-day secret-redacted JSONL trace logs.
    </td>
  </tr>
  <tr>
    <td width="33%" valign="top">
      <h4>👁️ Dual-Channel Vision + A11y</h4>
      Runs bundled on-demand <code>VsUiDaemon</code> (zero separate APK needed) and gridded <code>0.1–0.9</code> screenshot analysis via <b>your own configured OpenAI-compatible vision API</b> in parallel, fusing both channels for reliable clicking & UTF-8 input.
    </td>
    <td width="33%" valign="top">
      <h4>🖥️ Up to 4 Virtual Displays</h4>
      Background tasks run on decoupled virtual displays with foreground conflict yield & auto-recovery, real-screen form takeover, and sensitive payment/password wait gates.
    </td>
    <td width="33%" valign="top">
      <h4>🧊 Unified Obsidian Glass UI</h4>
      Native-matched dark glass bottom sheet (<code>#0E0E10</code> / <code>#141416</code>), reliable step folding, unified thinking visuals, strict UUID context isolation, and 64K auto-compaction.
    </td>
  </tr>
</table>

---

## 📱 Interface Showcase

<div align="center">
  <img src="docs/images/showcase-hero.png" alt="Amoo-LSP Settings Dashboard, Control Sheet, and Audit Overview" width="100%" />
  <br />
  <sub>
    <i>Real on-device captures (sanitized: status bar, timestamps, and metadata stripped).</i><br />
    <b>Left:</b> Obsidian Glass Settings Dashboard &nbsp;·&nbsp;
    <b>Center:</b> Unified Model, Thinking &amp; Permission Sheet &nbsp;·&nbsp;
    <b>Right:</b> Audit &amp; Trace Overview
  </sub>
</div>

---

## 🏗 Architecture

```mermaid
flowchart LR
    subgraph App["com.stepos.ailauncher (Hooked)"]
        UI["Obsidian Glass Input Pill &amp;<br/>Bottom Sheet (InputUi / UiStyle)"]
        Auto["Official auto<br/>(AgentBusClient)"]
        Relay["Custom Relay<br/>(ThirdPartClient → ChatRelay)"]
        Ask["Native ask_user Card<br/>(AskUserGate / Overlay)"]
    end

    subgraph Guard["Safety &amp; Observability"]
        Perm["4-Tier PermissionGate<br/>+ AiReviewer"]
        Audit["AuditStore + AuditActivity<br/>(Behavior / Token / JSONL)"]
    end

    subgraph CP["On-Device Control Plane (127.0.0.1:9100)"]
        Srv["VsServer (X-Amoo-Vs Token)<br/>Zero-Polling VsService"]
        FS["FsTools &amp; Unprivileged sys_cmd<br/>(/storage/emulated/0 sandbox)"]
        Dual["Dual-Channel Screen Engine<br/>(VsUiDaemon + VisionEye*)"]
        VD["Up to 4 Virtual Displays<br/>(Real-Screen Migration &amp; Yield)"]
        KB["KbStore (/LLM/) · vs_draw · vs_search"]
    end

    UI --> Auto
    UI --> Relay
    Auto -->|"stepclaw.exec / MCP"| Srv
    Relay --> Srv
    Relay -->|"OpenAI-compatible SSE"| Upstream["Custom LLM API"]
    Dual -.->|"Gridded JPEG (your API)"| Upstream
    Srv --> Perm
    Perm --> Audit
    Perm --> FS
    Perm --> Dual
    Perm --> VD
    Perm --> KB
    Srv -.-> Ask
```

<sub><i>* <code>VisionEye</code> calls <b>your own configured third-party OpenAI-compatible API</b> (<code>base_url</code> / <code>api_key</code>), not the official <code>auto</code> multimodal channel. Token usage is tracked under <code>purpose=vision_eye</code>; if no custom API is configured, it gracefully falls back to the accessibility tree (<code>a11y</code>).</i></sub>

---

## 📊 Audit & Observability

Built-in 4-tab Obsidian Glass dashboard (`AuditActivity`) tracks every turn, tool action, command verdict, and token budget with one-tap export to `/storage/emulated/0/LLM/audit/`.

<div align="center">
  <img src="docs/images/showcase-audit.png" alt="Amoo-LSP Audit Overview, Token Analytics, and Command & Behavior Stats" width="100%" />
  <br />
  <sub>
    <b>Overview:</b> Route &amp; approval decision breakdown &nbsp;·&nbsp;
    <b>Token:</b> Prompt / Completion / Reasoning / Cached by purpose &amp; model &nbsp;·&nbsp;
    <b>Commands &amp; Behavior:</b> Exec verdicts, top binaries &amp; latency
  </sub>
</div>

### 4-Tier Permission Control

| Mode | Behavior |
| :--- | :--- |
| **请求批准 (`ask`)** | Prompts before any unapproved edit, UI action, or command. |
| **接受编辑 (`accept_edits`)** | Auto-approves file & KB edits; prompts on UI actions, deletions, and commands. |
| **替我批准 (`auto_review`, default)** | Switch between **本地规则** and **我的 AI 审批** (including **AI 只审批** alongside official `auto`). Sends full redacted command/script payloads and intent to your reviewer model (`ALLOW` / `DENY` / `ASK_USER` fail-safe card). |
| **完全访问 (`full_access`)** | Never prompts before edits or commands. Hard privilege-escalation (`su`, `ksud`, `magisk`, `sudo`) and protected-directory blocks **always** stay enforced. |

---

## 🔍 Feature Breakdown (v0.3)

<details open>
<summary><b>1. Dynamic Model Routing &amp; Native Thinking Controls</b></summary>

- **Zero-restart live switching**: Selecting `auto` routes natively through official `AgentBusClient`; selecting any custom model routes through `ThirdPartClient` → local Coze-compatible SSE relay (`ChatRelay`) → any OpenAI-compatible upstream API (`/v1/chat/completions`, `/v1/models`).
- **5-level reasoning effort**: `即时 (follow)` · `标准 (low)` · `高 (medium)` · `极高 (high)` · `Max (max / xhigh)` — wired to both official `ClawChannelAgentBusBinding#O` (`params.thinking`) and third-party OpenAI `reasoning_effort` (with graceful downgrade on HTTP 400).
- **Image model filtering**: `ModelApi.isImageModel` automatically keeps image/video generation models out of the chat model list.

</details>

<details>
<summary><b>2. Unified Obsidian Glass UI &amp; Reliable Step Folding</b></summary>

- **Native-matched chat pill &amp; bottom sheet** (`UiStyle`, `InputUi`, `SettingsActivity`): Pure neutral dark Obsidian Glass palette (`#0E0E10` / `#141416`), flush full-width bottom sheet with zero backdrop bleed-through, monochrome glass controls, and quick toggles for chat model, reasoning effort, context budget, image generation, and web search.
- **Unified official thinking visuals** (`ThinkUiGate`): Replaces legacy DeepSeek atom icons with Amoo's native thinking icon, eliminates duplicate thinking headers during streaming, and defaults thinking traces to collapsed.
- **Step expand/collapse reliability** (`ThinkUiGate`, `ToolUiGate`): Fixes asynchronous collapse race conditions in `ReceiveTextViewHolder`, expands `CotFoldView` (`已完成 Ns ›`) and `ToolExecuteGroupView` (`已执行 N 个步骤 ›`) touch targets, adds a bottom `收起过程 ∧` shortcut for long multi-step traces, and unlocks single-step parameter/result detail inspection (`x1`).

</details>

<details>
<summary><b>3. Strict Context Isolation, 64K Context Adaptation &amp; Auto-Compaction</b></summary>

- **Zero cross-session bleed**: `/v1/conversation/create` generates a unique `agent:main:<UUID>` per chat, drops legacy shared keys, and isolates per-conversation history &amp; summaries.
- **Unified 64K target window**: Defaults to `65536` tokens (`K_CTX_TOKENS`), automatically caps to each model's maximum context window (plus runtime learning from HTTP 400 `maximum context length` errors), and performs structured compaction + old-screenshot pruning while preserving valid `assistant(tool_calls)` / `tool` message pairing.

</details>

<details>
<summary><b>4. Non-Root Direct File Tools, AI Reviewer &amp; Audit Logs</b></summary>

- **Zero-virtual-screen local file management** (`FsTools`, `SuExec#runUnprivileged`): `fs_list`, `fs_move`, `fs_copy`, `fs_mkdir`, `fs_delete`, `fs_read`, `fs_write`, `fs_search` execute via pure Java File I/O strictly sandboxed inside `/storage/emulated/0` (no virtual display, no `com.stepos.filemanager`, no `su`), while `sys_cmd` runs strictly unprivileged (`untrusted_app` SELinux context) and hard-blocks privilege escalation (`su`, `ksud`, `magisk`, `sudo`) and system-partition access.
- **Complete-payload AI review** (`AiReviewer`): Sends full shell commands, referenced local script bodies inside `/storage/emulated/0`, file write contents, tool arguments, and originating user intent (with secrets redacted) to your configured AI reviewer for `ALLOW` / `DENY` / `ASK_USER` decisions with fail-safe escalation to a live Obsidian Glass floating approval card.
- **Traceable daily JSONL audit logs** (`AuditStore`, `AuditActivity`, `/vs/audit/*`): 30-day retention (`events-YYYY-MM-DD.jsonl`) with secret redaction, full script/command bodies, AI reviewer verdicts/reasons, token counts, search/type filters, and one-tap export to `/storage/emulated/0/LLM/audit/`.

</details>

<details>
<summary><b>5. Official <code>auto</code> Bridge, Dual-Signal Clicking &amp; In-Chat Options</b></summary>

- **Official `auto` bridge** (`OfficialAutoBridge`, `RouteThinkGate`, `AbilityBusBridge`, `AbilityGate`, `VsServer`, `ToolUiGate`): Wire-injects a concise device-tool guide once per official `auto` session (without mutating the visible user chat bubble) and provisions a private `uid=1000`-only (`0600`/`0700`) bridge inside `stepclaw-exec` so official `auto` invokes all custom tools (`fs_*`, `sys_cmd`, `kb_*`, `vs_*`, `ask_user`, `vs_draw`, `vs_search`) through loopback `/vs/tool` with compact screen nodes and clean Chinese step labels.
- **Native in-chat interactive choice card (`ask_user`)** (`AskUserBridge`, `AskUserGate`, `AskUserOverlay`): Reflects Amoo's native choice card directly above the input bar (with an Obsidian Glass overlay fallback when backgrounded) and feeds selections back into the same active tool loop.
- **Synchronous Vision + Accessibility Dual-Channel &amp; Bundled `VsUiDaemon`** (`VisionEye`, `VsUiDaemon`, `VsUi`, `VsCmd`, `VsScreen`): Self-contained on-demand accessibility daemon (`eventTypes=0`, 45s idle auto-exit — **no separate `VsUi.apk` installation required**; legacy `com.lead.vsui` kept only as an optional fallback). Fuses Accessibility tree + gridded `0.1–0.9` Vision AI (`src: "both" | "a11y" | "vision"`) in parallel with `(fx, fy)` disambiguation, multi-tier click fallbacks, and UTF-8 `ACTION_SET_TEXT` input.

</details>

<details>
<summary><b>6. Real-Screen Form Takeover, Payment Gate &amp; Virtual-Display Lifecycle</b></summary>

- **Real-screen takeover, background migration &amp; conflict yield** (`vs_attach_real`, `VsScreen`, `RealScreenPolicy`, `VsCmd`): Takes over `displayId=0` for direct form filling and auto-migrates to a standby virtual display if you leave the app (`migratedToVirtual=true`). When you open the same app on the main screen during a VD task, `VsScreen.resolveVirtualConflict` yields politely, shows a floating conflict badge, and reclaims it once you return Home (`conflictRecovered=true`).
- **Password / incomplete payment wait gate** (`vs_wait_user`, `UserWaitGate`, `FloatWin`): Automatically intercepts final payment buttons (`立即支付` / `确认支付` / `确认付款` / `确认转账` / `免密支付`) without complete authorization and pauses on password/PIN/OTP fields with a pulsing `!` attention badge until you tap `已完成，继续`.
- **Flexible VD close (`kill_app`)**: Both `vs_close(kill_app?)` and the floating window let you choose `仅关虚屏` or `关闭并杀进程` (core system packages protected).
- **Zero-polling power lifecycle &amp; standalone auto-start** (`VsService`, `BootReceiver`, `FreezeHook`): Silent loopback control plane (`127.0.0.1:9100`, `X-Amoo-Vs` token) with zero PC/ADB dependency. Drops foreground notification after 15s idle, exits `VsUiDaemon`, and parks on `ACTIVITY_LOCK.wait()` (0 idle polling wakeups/day).
- **Knowledge base, custom image gen &amp; Tavily search**: Sandboxed `/storage/emulated/0/LLM/` (`me/`, `memory/`, `apps/`, `skills/`, `tasks/`, `uploads/`, `scratch/`) plus non-destructive toggles for `vs_draw` and `vs_search`.

</details>

<details>
<summary><b>7. Stability &amp; Audit Controls</b></summary>

- **Crash &amp; ANR guards**: Synchronized `ImageReader` teardown/frame copy; strict timeouts &amp; 512KB caps in `SuExec`; bounded thread pools in `VsServer` / `VsUiInstr`; cached reflection off hot UI paths; `FOREGROUND_SERVICE_SPECIAL_USE` + `onTimeout()`; `RouteThinkGate#hookCozeCancelCrashGuard` for OkHttp `EventSource` cancel crashes.
- **Client-side audit &amp; query-rewrite toggles** (`Hook`): Optional switches for client-side content audit and sensitive-term query rewriting.

</details>

---

## 🎯 Scope & Compatibility

| Item | Supported | Not Supported / Out of Scope |
| :--- | :--- | :--- |
| **Target App** | StepOS **Amoo** (`com.stepos.ailauncher`) | Unrelated AI assistants or non-StepOS launchers |
| **OS &amp; Root** | Rooted **Android 11–16** (API 30–36), tested on **StepX Neo / Android 16** with LSPosed (API 93+) | Non-rooted devices, unpatched stock ROMs without LSPosed |
| **Model &amp; Vision API** | Official `auto` + any **OpenAI-compatible** `/v1/chat/completions` &amp; `/v1/models` endpoint (bring your own key) | Proprietary non-OpenAI wire protocols without a proxy/shim |
| **Privileges** | Local file ops strictly sandboxed to `/storage/emulated/0`; `sys_cmd` runs unprivileged (`untrusted_app`) | Root escalation (`su`, `ksud`, `magisk`, `sudo`), `/system` writes, bypassing payment/password gates |
| **Deployment** | Personal, authorized devices with local loopback control plane (`127.0.0.1:9100`) | Multi-user public hosting or remote unauthenticated control |

---

## 🧪 Tested Feature Cases

| Scenario | What Was Verified | Key Mechanism |
| :--- | :--- | :--- |
| **Official `auto` + AI Reviewer (`AI 只审批`)** | Official `auto` executes device tools (`fs_*`, `sys_cmd`, `vs_*`) via `stepclaw.exec` while a separate custom AI audits full commands/scripts and logs verdicts (`ALLOW` / `DENY` / `ASK_USER`). | `OfficialAutoBridge`, `AiReviewer`, `AuditStore` |
| **Sparse-Tree Apps (WebView / Custom-Drawn UI)** | Parallel `VsUi.dump` + `VisionEye` (gridded `0.1–0.9` screenshot sent to your custom vision API) fuses `src: "both" \| "a11y" \| "vision"` elements for reliable tap &amp; UTF-8 input. | `VisionEye`, `VsUiDaemon`, `VsCmd` |
| **Same-App Conflict Yield &amp; Auto-Recovery** | Opening the same app on physical display 0 while a VD slot runs yields politely with a floating badge, then automatically reclaims it back to the virtual display once you press Home (`conflictRecovered=true`). | `VsScreen.resolveVirtualConflict`, `FloatWin` |
| **Real-Screen Form Takeover &amp; Migration** | Fills forms directly on `displayId=0` using atomic `ACTION_SET_TEXT`, and migrates the task to a standby virtual display seamlessly if the user leaves the app (`migratedToVirtual=true`). | `vs_attach_real`, `RealScreenPolicy` |
| **Payment &amp; Password Wait Gate** | Intercepts final payment buttons when authorization is incomplete and pauses on password/PIN/OTP fields with a pulsing `!` attention badge until user taps `已完成，继续`. | `vs_wait_user`, `UserWaitGate`, `FloatWin` |
| **Zero-VD Local File &amp; Unprivileged Shell** | Lists, reads, writes, searches, and moves files under `/storage/emulated/0` without spawning any virtual display or `su`; privilege-escalation commands are hard-blocked. | `FsTools`, `SuExec#runUnprivileged` |
| **Audit &amp; Token Observability** | Captures real API `usage` (prompt / completion / reasoning / cached), route counts, top command binaries, and 30-day secret-redacted JSONL trace logs with one-tap export. | `AuditStore`, `AuditActivity` |
| **Zero-Polling Idle Lifecycle &amp; Flexible Close** | Auto-starts on boot/Amoo launch, releases `VsUiDaemon` after idle, parks with 0 polling wakeups/day, and supports both `仅关虚屏` and `关闭并杀进程` per task. | `VsService`, `BootReceiver`, `FreezeHook` |

---

## 📁 Repository Structure

```text
Amoo-LSP/
├── AndroidManifest.xml       # Module manifest (com.lead.amoo, v0.3, minSdk 30, targetSdk 36)
├── build.ps1                 # Portable zero-Gradle build script (JDK 17 + Android SDK)
├── assets/xposed_init        # LSPosed entry class (com.lead.amoo.Hook)
├── res/                      # Launcher icons, MCP tool schemas, XML resources
├── src/                      # Pure Android framework Java 8 source + Xposed API stubs
├── vsui/                     # Optional legacy companion UiAutomation APK (VsUiDaemon is bundled)
├── docs/
│   ├── images/               # Banner SVG & sanitized UI showcase screenshots
│   ├── ARCHITECTURE.md       # Hooks, Coze relay, VD HTTP API, KB conventions
│   └── MCP-CONTRACT.md       # Ability MCP 19-tool schema contract
├── harness/                  # AbilityGate offline JVM harness (35 cases + 4 mutation tests)
├── harness-chat/             # ChatGate, Coze Seam, MCP offline JVM harnesses
├── harness-v03/              # Core offline JVM unit tests (19 real production classes)
└── tools/                    # Offline guards, Coze shim, fake-adb tests, unified verify.ps1
```

---

## 🔧 Prerequisites & Building

No Gradle wrapper or external Maven downloads are required — the project compiles directly with JDK 17 (`--release 8`) and standard Android SDK Build-Tools (`d8`, `aapt2`, `zipalign`, `apksigner`).

- **JDK 17+** (`JAVA_HOME` or `javac` on `PATH`)
- **Android SDK** (`ANDROID_HOME` or `ANDROID_SDK_ROOT` with `platforms/android-36/android.jar` and `build-tools/36.0.0`+)
- **Python 3.10+** (for local Coze shim &amp; seam tests)
- **Windows PowerShell 5.1+** (or PowerShell 7+)

```powershell
# 1. Build Amoo LSP module -> build\AmooLsp.apk
powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1

# 2. (Optional) Build legacy companion VsUi helper -> vsui\build\VsUi.apk
powershell -NoProfile -ExecutionPolicy Bypass -File .\vsui\build.ps1
```

> `build.ps1` automatically generates a local `debug.keystore` if none exists (git-ignored). To sign with your own keystore, pass `-Keystore <path>` or set `AMOO_KEYSTORE`, `AMOO_KS_PASS`, and `AMOO_KEY_PASS`.

---

## ✅ Offline Verification Suite

Run the complete offline test, guard, mutation, and privacy-safety suite (no phone or network required):

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\verify.ps1 -SelfTest
```

For fresh builds signed with a newly generated debug keystore (e.g., CI or new clone), pass `-AllowAnyCert`:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\verify.ps1 -SelfTest -AllowAnyCert
```

| Suite | Coverage |
| :--- | :--- |
| **Structural &amp; Privacy Guards** | `doc-code-guard`, `mcp-schema-guard` (5-mutation selftest), `xposed-manifest-guard`, `apk-package-guard`, `apk-signer-guard`, `public-safety-guard` |
| **AbilityGate &amp; ChatGate Harnesses** | `harness/run-gate-harness.ps1` (35 + 4 mutations), `run-chat-harness.ps1` (14 + 1 mutation), `run-seam.ps1` (14), MCP shape/ability/demo (54) |
| **v0.3 Core Unit Suite** | `harness-v03/run-v03-core.ps1` — 19 real production classes covering conflict yield/reclaim, `AiReviewer`, `AuditStore`, `VisionEye` fusion, `OfficialAutoBridge`, `RealScreenPolicy`, `UserWaitGate`, `AskUserGate`, `FsTools`, `PermissionGate`, `ChatRelay` |
| **Protocol &amp; CLI Contracts** | `test-coze-shim` (14), `test-coze-sse` (9), `test-dev-check` (20), `test-device-day` (31), `test-shared-lib` (13) |

---

## 📲 Installation & LSPosed Setup

Prebuilt APKs with verified SHA-256 checksums are available on the [Releases](https://github.com/t-yang-only/Amoo-LSP/releases/tag/v0.3) page.

```bash
# Install main module (VsUiDaemon is already bundled inside AmooLsp.apk)
adb install -r build/AmooLsp.apk

# (Optional) Legacy companion helper only if needed
adb install -r vsui/build/VsUi.apk

# Enable in LSPosed Manager (Scope: com.stepos.ailauncher, system framework, com.stepos.ability)
# Reboot or force-stop com.stepos.ailauncher to apply hooks.

# Launch Amoo LSP Settings UI
adb shell am start -n com.lead.amoo/com.lead.amoo.SettingsActivity
```

### LSPosed Scope Notes
- **`com.stepos.ailauncher`** *(required)*: Chat routing, thinking/tool UI unification, input pill &amp; bottom sheet, crash guard, audit toggles.
- **`android` (System Framework)** *(optional, requires reboot)*: `FreezeHook` — keeps virtual displays unlocked/decoupled when the main screen turns off and prevents background freezing during headless tasks.
- **`com.stepos.ability`** *(optional)*: `AbilityGate` — unlocks `persist.stepx.guiagent=1` experimental capability bridge.

---

## 🔒 Security, Disclaimer & Attribution

- **No warranty**: This software is provided *"as is"*, without warranty of any kind, express or implied (see [MIT License](LICENSE)).
- **No affiliation**: Amoo-LSP is an independent community project with no affiliation, sponsorship, or authorization from StepOS, Amoo, or any third-party app/API vendor mentioned for technical compatibility.
- **Data egress &amp; ToS responsibility**: You are solely responsible for complying with local laws, data-protection / cross-border transfer rules (especially when screenshots or files contain third-party personal info), app terms of service (automation may trigger account risk controls or bans), and API billing. Avoid automating payments, transfers, or sensitive logins.
- **No secrets in repo**: Never commit API keys, tokens, lockscreen PINs, or `.keystore` files.
- **Local-only control plane**: `VsServer` binds strictly to `127.0.0.1` (`9100–9109`), and all `/vs/*` endpoints require the per-device `X-Amoo-Vs` header token.
- **Cross-process config provider**: `ConfigProvider` (`com.lead.amoo.config`) is exported so the hooked target process can query settings across process boundaries; only install on personal trusted devices.
- **Asset attribution**: `docs/images/banner.svg`, `docs/images/icon.png` (derived from `res/`), and sanitized UI showcase screenshots are original assets created for this repository and released under the [MIT License](LICENSE).

---

<div align="center">
  <sub>Released under the <a href="LICENSE">MIT License</a> · Built for personal device customization</sub>
</div>
