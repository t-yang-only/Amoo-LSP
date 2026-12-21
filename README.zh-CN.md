<div align="center">

<img src="docs/images/banner.svg" alt="Amoo-LSP v0.3 — Obsidian Glass LSPosed 增强套件" width="100%" />

<br />

[![Release v0.3](https://img.shields.io/badge/release-v0.3-F29E84?style=flat-square&logo=github&logoColor=white)](https://github.com/t-yang-only/Amoo-LSP/releases/tag/v0.3)
[![Android](https://img.shields.io/badge/Android-11--16%20(API%2030--36)-3DDC84?style=flat-square&logo=android&logoColor=white)](#安装与-lsposed-配置)
[![Java 8](https://img.shields.io/badge/Java-8%20Zero--Gradle-F7C97E?style=flat-square&logo=openjdk&logoColor=111113)](#环境与构建)
[![Offline Suite](https://img.shields.io/badge/verify-21%2F21%20passing-7EE2A8?style=flat-square&logo=checkmarx&logoColor=111113)](#离线验证套件)
[![License: MIT](https://img.shields.io/badge/license-MIT-B6B6C2?style=flat-square)](LICENSE)

<p><a href="README.md">English</a> &nbsp;|&nbsp; <b>简体中文</b></p>

<p>
  面向 StepOS <b>Amoo</b>（<code>com.stepos.ailauncher</code>）的<b>零外部依赖 LSPosed 增强套件</b>（Android 16 / StepX Neo）。<br/>
  动态模型调度 · 5 档推理强度 · AI 审批护栏 · 视觉+无障碍双通道看屏 · 最多 4 路解耦虚屏
</p>

[核心亮点](#-核心亮点) ·
[界面预览](#-界面预览) ·
[架构概览](#-架构概览) ·
[审计统计](#-统计与溯源审计) ·
[适用范围](#-适用范围与兼容性) ·
[实测案例](#-实测功能案例) ·
[构建与验证](#-环境与构建) ·
[安装配置](#-安装与-lsposed-配置) ·
[Releases](https://github.com/t-yang-only/Amoo-LSP/releases/tag/v0.3) ·
[**English**](README.md)

</div>

> [!WARNING]
> **免责声明**：Amoo-LSP 仅供**学习研究与自有授权设备的个性化定制**使用。本项目与 StepOS、Amoo、OpenAI、Tavily 或任何第三方应用厂商**无隶属、赞助或授权关系**。严禁用于未授权设备、自动化滥用或违反当地法律法规与服务条款的场景。发往第三方 API（对话、AI 审批、视觉识别、生图、联网搜索）的数据（含屏幕截图、提示词、命令与本地脚本正文）将离开本机并受你自配置供应商约束；请自行承担 API 费用、数据出境合规及涉及他人个人信息时的知情同意责任。请勿依赖自动化执行支付、转账或敏感账号登录，关键操作请务必人工复核。

---

## ✨ 核心亮点

<table>
  <tr>
    <td width="33%" valign="top">
      <h4>🔀 动态模型调度</h4>
      无需重启即可在官方 <code>auto</code> 与任意 OpenAI 兼容 API 间实时切换。支持 5 档推理强度（<code>即时 → Max</code>）并自动过滤生图/视频模型。
    </td>
    <td width="33%" valign="top">
      <h4>🛡️ 四级权限与 AI 审批</h4>
      直接在模型面板控制编辑、界面操作与非 Root 命令权限。可选 <b>AI 只审批</b> 模式，将完整命令、脚本正文与用户意图交给你的自定义 AI 审核。
    </td>
    <td width="33%" valign="top">
      <h4>📊 审计与 Token 统计</h4>
      捕获真实 API <code>usage</code>（输入 / 输出 / 思考 / 缓存），统计行为成功率、高频命令词，并保留 30 天脱敏 JSONL 溯源日志。
    </td>
  </tr>
  <tr>
    <td width="33%" valign="top">
      <h4>👁️ 视觉 + 无障碍双通道</h4>
      内置按需启停的 <code>VsUiDaemon</code>（无需单独装 VsUi.apk），与<b>你自配置的 OpenAI 兼容视觉 API</b>（带 <code>0.1–0.9</code> 坐标标尺）并行融合，提升点击与中文输入成功率。
    </td>
    <td width="33%" valign="top">
      <h4>🖥️ 最多 4 路解耦虚屏</h4>
      支持多任务并行后台虚屏操作，具备前台同应用冲突避让与自动回收、真屏接管填表后台迁移、密码/未授权支付自动暂停等待。
    </td>
    <td width="33%" valign="top">
      <h4>🧊 统一 Obsidian Glass UI</h4>
      原生融合暗黑玻璃底部面板（<code>#0E0E10</code> / <code>#141416</code>）、稳定步骤折叠、统一思考视觉、严格 UUID 会话隔离与 64K 自动上下文压缩。
    </td>
  </tr>
</table>

---

## 📱 界面预览

<div align="center">
  <img src="docs/images/showcase-hero.png" alt="Amoo-LSP 设置主页、统一控制面板与审计总览" width="100%" />
  <br />
  <sub>
    <i>实机脱敏截图（已裁去状态栏、时间、通知图标及全部 PNG 元数据）。</i><br />
    <b>左：</b>Obsidian Glass 设置主页 &nbsp;·&nbsp;
    <b>中：</b>模型、推理强度与权限控制面板 &nbsp;·&nbsp;
    <b>右：</b>统计与溯源总览
  </sub>
</div>

---

## 🏗 架构概览

```mermaid
flowchart LR
    subgraph App["com.stepos.ailauncher (Hook 目标)"]
        UI["Obsidian Glass 输入胶囊与<br/>底部面板 (InputUi / UiStyle)"]
        Auto["官方 auto<br/>(AgentBusClient)"]
        Relay["第三方中继<br/>(ThirdPartClient → ChatRelay)"]
        Ask["原生 ask_user 选项卡片<br/>(AskUserGate / Overlay)"]
    end

    subgraph Guard["安全与可观测性"]
        Perm["四级 PermissionGate<br/>+ AiReviewer"]
        Audit["AuditStore + AuditActivity<br/>(行为 / Token / JSONL)"]
    end

    subgraph CP["本机回环控制面 (127.0.0.1:9100)"]
        Srv["VsServer (X-Amoo-Vs 令牌)<br/>零轮询休眠 VsService"]
        FS["FsTools 与非 Root sys_cmd<br/>(/storage/emulated/0 沙盒)"]
        Dual["双通道看屏引擎<br/>(VsUiDaemon + VisionEye*)"]
        VD["最多 4 路虚屏<br/>(真屏迁移与冲突避让)"]
        KB["KbStore (/LLM/) · vs_draw · vs_search"]
    end

    UI --> Auto
    UI --> Relay
    Auto -->|"stepclaw.exec / MCP"| Srv
    Relay --> Srv
    Relay -->|"OpenAI 兼容 SSE"| Upstream["自定义 LLM API"]
    Dual -.->|"标尺 JPEG (你的 API)"| Upstream
    Srv --> Perm
    Perm --> Audit
    Perm --> FS
    Perm --> Dual
    Perm --> VD
    Perm --> KB
    Srv -.-> Ask
```

<sub><i>* <b>为什么视觉双通道走你自己的 API？</b>官方 <code>auto</code> 的视觉仅限官方内部使用，并未向 <code>stepclaw.exec</code> 纯文本自定义工具通道开放图片回传。因此 <code>VisionEye</code> 调用<b>你配置的第三方 OpenAI 兼容 API</b>（<code>base_url</code> / <code>api_key</code>），将画面识别为结构化文字与 <code>(fx, fy)</code> 坐标后与无障碍树融合返回（计入审计 <code>purpose=vision_eye</code>）。常规控件树丰富的页面仅走无障碍树，不消耗你的视觉 Token；未配置第三方 API 时自动回退为纯 <code>a11y</code>。</i></sub>

---

## 📊 统计与溯源审计

内置 4 标签页 Obsidian Glass 仪表盘（`AuditActivity`），完整记录每轮对话、工具行为、命令审批结果与 Token 消耗，支持一键导出至 `/storage/emulated/0/LLM/audit/`。

<div align="center">
  <img src="docs/images/showcase-audit.png" alt="Amoo-LSP 审计总览、Token 分析与命令行为统计" width="100%" />
  <br />
  <sub>
    <b>总览：</b>对话路由与审批决策分布 &nbsp;·&nbsp;
    <b>Token：</b>按用途与模型统计输入 / 输出 / 思考 / 缓存 &nbsp;·&nbsp;
    <b>命令与行为：</b>执行结果、高频命令词与平均耗时
  </sub>
</div>

### 四级权限控制

| 模式 | 行为说明 |
| :--- | :--- |
| **请求批准 (`ask`)** | 任何未批准的编辑、界面操作或命令执行前都会弹窗请求确认。 |
| **接受编辑 (`accept_edits`)** | 自动放行文件与知识库编辑；界面操作、删除及命令仍需确认。 |
| **替我批准 (`auto_review`，默认)** | 支持在 **本地规则** 与 **我的 AI 审批**（含官方 `auto` 旁的 **AI 只审批**）间切换。脱敏后的完整命令/脚本正文与用户意图会交给你的审批 AI 判定 `ALLOW` / `DENY` / `ASK_USER`（不确定或超时时降级弹出人工悬浮审批卡）。 |
| **完全访问 (`full_access`)** | 编辑与命令不再弹窗确认；但**防提权**（`su`、`ksud`、`magisk`、`sudo`）与**核心目录保护**底线始终强制生效。 |

---

## 🎯 适用范围与兼容性

| 项目 | 支持范围 | 不支持 / 超出范围 |
| :--- | :--- | :--- |
| **目标应用** | StepOS **Amoo**（`com.stepos.ailauncher`） | 其他 AI 助手或非 StepOS 启动器 |
| **系统与环境** | 已 Root 的 **Android 11–16**（API 30–36），基于 **StepX Neo / Android 16** + LSPosed（API 93+）实测 | 未 Root 设备、无 LSPosed 的原厂系统 |
| **模型与视觉 API** | 官方 `auto` + 任意 **OpenAI 兼容** `/v1/chat/completions` 与 `/v1/models` 接口（自备 Key） | 未做代理转换的非 OpenAI 私有协议 |
| **权限边界** | 本地文件操作严格沙盒在 `/storage/emulated/0`；`sys_cmd` 固定以非 Root（`untrusted_app`）运行 | 提权（`su` / `ksud` / `magisk` / `sudo`）、写 `/system`、绕过密码/支付门控 |
| **部署方式** | 个人自有授权设备、本机回环控制面（`127.0.0.1:9100`） | 多用户公网托管或无鉴权远程控制 |

---

## 🧪 实测功能案例

| 场景 | 验证效果 | 关键实现 |
| :--- | :--- | :--- |
| **官方 `auto` + AI 只审批** | 官方 `auto` 通过 `stepclaw.exec` 调用 `fs_*` / `sys_cmd` / `vs_*` 等工具，同时由你指定的自定义 AI 独立审核完整命令与脚本并留存审计判定（`ALLOW` / `DENY` / `ASK_USER`）。 | `OfficialAutoBridge`, `AiReviewer`, `AuditStore` |
| **稀疏控件树页面（WebView / 自绘界面）** | 并行执行 `VsUi.dump` 与 `VisionEye`（带 `0.1–0.9` 标尺截图发往你的自定义视觉 API），融合输出 `src: "both" \| "a11y" \| "vision"`，解决自绘页误判空白与点不准问题。 | `VisionEye`, `VsUiDaemon`, `VsCmd` |
| **同应用虚屏冲突避让与自动回收** | 虚屏运行某个 App 时，若你在主屏打开同一 App，模块礼貌避让并弹出悬浮提示，不抢屏；当你返回桌面后自动将任务回收至虚屏继续执行（`conflictRecovered=true`）。 | `VsScreen.resolveVirtualConflict`, `FloatWin` |
| **真屏接管填表与后台无缝迁移** | 显式接管物理主屏 `displayId=0` 进行原子 `ACTION_SET_TEXT` 填表；若中途切走或回桌面，自动迁入备用虚屏持续完成（`migratedToVirtual=true`）。 | `vs_attach_real`, `RealScreenPolicy` |
| **密码 / 未授权支付暂停等待** | 检测到缺乏完整授权（动词+金额+方式）的最终支付按钮或密码/验证码输入框时，自动切回真屏并亮起呼吸 `!` 角标，直到你点击 `已完成，继续`。 | `vs_wait_user`, `UserWaitGate`, `FloatWin` |
| **免虚屏本地文件与非 Root 命令** | 直接在 `/storage/emulated/0` 内列目录、读写、搜索、移动文件（零虚屏、零 `su`），所有提权指令均被硬拦截。 | `FsTools`, `SuExec#runUnprivileged` |
| **行为、Token 与命令溯源审计** | 精确记录输入/输出/思考/缓存 Token、路由次数、高频命令词与 30 天脱敏 JSONL 日志，支持检索、筛选与一键导出。 | `AuditStore`, `AuditActivity` |
| **零轮询休眠与灵活关闭虚屏** | 开机或启动 Amoo 自动拉起本地控制面，空闲 15s 后降下常驻通知并退出 `VsUiDaemon`（0 轮询唤醒）；关闭任务时可自由选择 `仅关虚屏` 或 `关闭并杀进程`。 | `VsService`, `BootReceiver`, `FreezeHook` |

---

## 🔍 v0.3 功能详览

<details open>
<summary><b>1. 动态模型调度与原生思考控制</b></summary>

- **零重启实时切换**：选 `auto` 走官方 `AgentBusClient`；选第三方模型走 `ThirdPartClient` → 本地 Coze 兼容 SSE 中继（`ChatRelay`）→ 任意 OpenAI 兼容上游接口。
- **5 档推理强度**：`即时 (follow)` · `标准 (low)` · `高 (medium)` · `极高 (high)` · `Max (max / xhigh)` —— 同时接入官方 `params.thinking` 与第三方 `reasoning_effort`（HTTP 400 自动降级）。
- **生图模型自动过滤**：`ModelApi.isImageModel` 自动将生图/视频模型排除出对话模型列表。

</details>

<details>
<summary><b>2. 统一 Obsidian Glass UI 与步骤折叠修复</b></summary>

- 原生风格底部面板（`UiStyle` / `InputUi` / `SettingsActivity`），纯中性暗黑玻璃配色（`#0E0E10` / `#141416`），无透底重影。
- `ThinkUiGate` / `ToolUiGate` 统一思考图标、去除流式重复标题、默认折叠思考过程、修复异步折叠竞态并增大点击热区，支持长步骤底部 `收起过程 ∧` 与单步参数/结果详情查看。

</details>

<details>
<summary><b>3. 严格会话隔离、64K 上下文自适应与自动压缩</b></summary>

- `/v1/conversation/create` 为每个会话生成独立 `agent:main:<UUID>`，彻底避免串台。
- 默认 `65536` tokens（64K），自动适配模型上限并从 HTTP 400 报错动态学习窗口大小，接近预算约 72% 时执行结构化摘要压缩与旧截图清理。

</details>

<details>
<summary><b>4. 官方 <code>auto</code> 桥接、双通道看屏与原生交互选项</b></summary>

- `OfficialAutoBridge` 在 `stepclaw-exec` 私有目录（`0600`/`0700`）布置 `uid=1000` 专用桥接脚本，官方 `auto` 可直接调用 `fs_*`、`sys_cmd`、`kb_*`、`vs_*`、`ask_user`、`vs_draw`、`vs_search` 并展示简洁中文步骤名。
- `ask_user` 反射 Amoo 原生底部选择卡片（后台自动降级 Obsidian Glass 悬浮卡），用户选择后无缝回传同一轮工具循环继续执行。
- 内置按需启停的 `VsUiDaemon`（`eventTypes=0`，空闲 45s 自动退出），**无需再单独安装 `VsUi.apk`**。

</details>

<details>
<summary><b>5. 稳定性防护与客户端审计开关</b></summary>

- 同步 `ImageReader` 销毁与帧拷贝（防 SIGSEGV）、`SuExec` 严格超时与 512KB 输出上限、有界线程池、反射缓存、Android 14+ `specialUse` 前台服务 + `onTimeout()`、`CozeClient` 取消崩溃保护。
- 保留可选的客户端内容审核与敏感词改写开关（`Hook`）。

</details>

---

## 📁 仓库结构

```text
Amoo-LSP/
├── AndroidManifest.xml       # 模块清单 (com.lead.amoo, v0.3, minSdk 30, targetSdk 36)
├── build.ps1                 # 零 Gradle 构建脚本 (JDK 17 + Android SDK)
├── assets/xposed_init        # LSPosed 入口 (com.lead.amoo.Hook)
├── res/                      # 图标、MCP 工具定义与 XML 资源
├── src/                      # 纯 Java 8 源码 + Xposed API 桩
├── vsui/                     # 可选旧版无障碍辅助包（现已内置 VsUiDaemon）
├── docs/
│   ├── images/               # 矢量横幅与脱敏实机截图
│   ├── ARCHITECTURE.md       # 架构、Hook、Coze 中继与本地 API 说明
│   └── MCP-CONTRACT.md       # Ability MCP 19 工具契约
├── harness/                  # AbilityGate 离线测试（35 用例 + 4 变异测试）
├── harness-chat/             # ChatGate、Coze Seam 与 MCP 离线测试
├── harness-v03/              # 核心离线单元测试（覆盖 19 个真实生产类）
└── tools/                    # 守卫脚本、Coze shim 与统一 verify.ps1
```

---

## 🔧 环境与构建

无需 Gradle 或任何 Maven 外网依赖，直接使用 JDK 17（`--release 8`）与 Android SDK Build-Tools（`d8`、`aapt2`、`zipalign`、`apksigner`）构建：

- **JDK 17+**（`JAVA_HOME` 或 `javac` 在 `PATH` 中）
- **Android SDK**（包含 `platforms/android-36/android.jar` 与 `build-tools/36.0.0+`）
- **Python 3.10+**（用于 Coze shim 与协议测试）
- **Windows PowerShell 5.1+**（或 PowerShell 7+）

```powershell
# 1. 构建 Amoo LSP 主模块 -> build\AmooLsp.apk
powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1

# 2. （可选）构建旧版 VsUi 辅助包 -> vsui\build\VsUi.apk
powershell -NoProfile -ExecutionPolicy Bypass -File .\vsui\build.ps1
```

> 若本地无 `debug.keystore`，`build.ps1` 会自动生成（已忽略提交）；也可通过 `-Keystore` 或环境变量 `AMOO_KEYSTORE` / `AMOO_KS_PASS` / `AMOO_KEY_PASS` 使用自定义签名。

---

## ✅ 离线验证套件

无需连接手机或联网，一键跑完结构守卫、隐私守卫、变异测试与真实生产类单元测试：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\verify.ps1 -SelfTest
```

如果是新克隆仓库并使用新生成的调试证书构建，请附加 `-AllowAnyCert`：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\verify.ps1 -SelfTest -AllowAnyCert
```

---

## 📲 安装与 LSPosed 配置

预编译 APK 与 SHA-256 校验和可在 [Releases](https://github.com/t-yang-only/Amoo-LSP/releases/tag/v0.3) 页面下载。

```bash
# 安装主模块（AmooLsp.apk 已内置 VsUiDaemon）
adb install -r build/AmooLsp.apk

# （可选）仅在需要旧版辅助包时安装
adb install -r vsui/build/VsUi.apk

# 在 LSPosed 管理器中启用模块，勾选作用域后重启或强停 com.stepos.ailauncher
# 打开 Amoo LSP 设置界面
adb shell am start -n com.lead.amoo/com.lead.amoo.SettingsActivity
```

### LSPosed 作用域说明
- **`com.stepos.ailauncher`**（*必选*）：模型调度、思考/工具 UI 统一、输入胶囊与底部面板、崩溃保护与审核开关。
- **`android`（系统框架）**（*可选，需重启*）：`FreezeHook` —— 熄屏时保持虚屏解锁/解耦，防止后台任务被冻结。
- **`com.stepos.ability`**（*可选*）：`AbilityGate` —— 解锁 `persist.stepx.guiagent=1` 实验能力桥接。

---

## 🔒 安全、免责与素材声明

- **无担保声明**：本软件按「原样（as is）」提供，不附带任何明示或暗示的担保（详见 [MIT 许可证](LICENSE)）。
- **无隶属声明**：本项目为独立开源社区项目，与 StepOS、Amoo 及文中为说明兼容性而提及的任何第三方应用或 API 厂商均无隶属、合作或官方授权关系。
- **数据出域与条款责任**：请自行遵守当地法律法规、个人信息保护与数据出境合规要求（尤其截图/文件可能包含他人信息时）、第三方应用服务条款（自动化操作可能触发账号风控或封禁）以及 API 计费规则。请勿依赖本工具自动完成支付、转账或敏感登录。
- **严禁提交秘密**：切勿向仓库提交 API Key、令牌、锁屏密码或 `.keystore` 文件。
- **仅限本机回环**：`VsServer` 仅监听 `127.0.0.1`（`9100–9109`），所有 `/vs/*` 接口均校验设备独立的 `X-Amoo-Vs` 令牌。
- **跨进程配置提供器**：`ConfigProvider`（`com.lead.amoo.config`）需导出以供目标进程跨进程读取配置，请仅安装在个人可信设备上。
- **素材版权说明**：`docs/images/banner.svg`、`docs/images/icon.png`（由 `res/` 图标生成）及脱敏实机展示截图均为本仓库原创/自制素材，随项目一并按 [MIT 许可证](LICENSE) 发布。

---

<div align="center">
  <sub>基于 <a href="LICENSE">MIT License</a> 开源 · 仅供个人设备个性化定制与研究</sub>
</div>
