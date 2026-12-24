<div align="center">

<img src="docs/assets/sora-v37-hero.jpg" alt="Sora Android v3.7.0 Hero Banner" width="100%" />

<br />

# Sora Android

**原生安卓全双工多模态 GUI 智能体 · 纯 Kotlin 单 APK · 免电脑 · 免 Root · 免 GMS**

[![Release](https://img.shields.io/badge/Release-v5.0.1-0A84FF?style=for-the-badge)](https://github.com/HuiFaLiu/opensky-android/releases/tag/v5.0.1)
[![Android](https://img.shields.io/badge/Android-8.0%2B%20(API%2026--34%2B)-30D158?style=for-the-badge&logo=android&logoColor=white)](#快速上手普通用户)
[![Kotlin](https://img.shields.io/badge/Kotlin-100%25%20Pure-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white)](#开发者指南)
[![Zero GMS](https://img.shields.io/badge/Chinese%20ROM-Zero--GMS%20Ready-5E5CE6?style=for-the-badge)](#国产系统权限说明)
[![Tests](https://img.shields.io/badge/Offline%20Tests-367%2F367%20Pass-248A3D?style=for-the-badge)](#运行测试与闭环评测)

[立即下载 APK](https://github.com/HuiFaLiu/opensky-android/releases/tag/v5.0.1) · [v5.0.1 更新要点](#v501-个人记忆与全双工核心迭代) · [快速上手](#快速上手普通用户) · [核心特性](#核心特性) · [系统架构](#系统架构与工作原理) · [开发者构建](#开发者指南)

</div>

---

## 什么是 Sora？

**Sora**（包名保留 `app.opensky.android`，老版本覆盖安装零权限丢失）是一款开源的**纯原生安卓 GUI 智能体**。你只需用自然语言说话或打字，Sora 就能像坐在副驾的智能助手一样看懂当前手机屏幕、跨应用完成多步操作——同时把**最高控制权始终留给人类**：手指一碰屏幕即刻让权，进入密码与支付页面瞬间撤除浮窗，说完“继续”即可从断点无缝接力。

无需电脑 ADB 桥接、无需 Root 权限、无需 Google 移动服务（GMS），全面适配 **HyperOS / HarmonyOS / ColorOS / OriginOS** 及原生 Android 设备。

---

## 界面与悬浮交互预览

<div align="center">
  <img src="docs/assets/sora-v37-ux-showcase.jpg" alt="Sora v3.7.0 Apple Liquid Glass Dual-Theme UI Showcase" width="100%" />
</div>

Sora v5.0.1 采用 **Apple Liquid Glass 磨砂玻璃视觉语言**，自动跟随系统浅色 / 深色主题，并构建了适配 **HyperOS 4.0 原生超级岛及多 OEM 挖孔屏** 的状态栏单行灵动岛与三层原子悬浮窗体系（含 120fps GPU 过渡、敏感设置页适配、空闲自动收拢与主界面智能避让）：

<div align="center">
  <img src="docs/assets/sora-overlay-layers.svg" alt="Sora v3.7.0 Three-Layer Atomic Overlay Anatomy" width="100%" />
</div>

---

## 核心特性

- **纯 Kotlin 单 APK，零外部依赖**：无需 PC、无需 Python 后端、默认无需 Root（同时可选接入 Shizuku 增强后端），安装即用。
- **「人工优先」随时接管与断点续接**：
  - 任务执行期间，只要你的手指触碰屏幕，Sora 在 `<50ms` 内自动让权暂停并停止截屏；
  - 遇到隐私黑名单应用或密码/支付界面，`0ms` 瞬间卸载全部浮窗；
  - 手动处理完后，点击侧边绿色恢复键或直接语音/键盘说**「继续 / 接着做」**，携带完整步骤历史无缝续跑。
- **全双工语音交互、语义断句与在线增量改口**：
  - 单持有者音频总线 + 硬件回声消除（`DUPLEX_AEC`）+ `AudioPlaybackCallback` 媒体播放门控 + 零盲区麦克风切换（Zero-Deaf-Window Handoff），外放播报期间亦可随时自然插话；
  - 内置端侧意图门控（`IntentGatePolicy` / `OnDeviceIntentClassifier`）抑制环境音与闲聊误触发，搭配**自适应端点断句**（`AdaptiveEndpointPolicy`）、**口误自修复缓冲**（`SelfRepairBuffer`）与**语义轮次检测 SPI**（`SemanticTurnDetector`）；
  - 执行过程中支持**增量目标修订**（直接口头改口/补充条件而不必推倒重来）、**可逆动作日志回滚**（`ActionJournal`）与精简**增量微反馈**（`DeltaFeedbackFormatter`）。

---

## v5.0.1 个人记忆与全双工核心迭代

`v4.4.0 → v5.0.1` 连续完成全双工语音可控性与 **Personal Agent 长期记忆安全闭环** 多轮演进（主源码扩展至 **99 个 Kotlin 文件**，离线测试跃升至 **367 项**）：

| 版本 | 核心演进内容 |
| --- | --- |
| **`v4.5.0–v4.8.0`** | **全双工语音与可逆执行**：端侧意图门控与真实 SNR 估测、自适应端点断句与口误自修复缓冲、执行期增量目标修订与原子 Epoch 围栏、`ActionJournal` 可逆动作日志与 `DeltaFeedbackFormatter` 增量微反馈 |
| **`v4.9.0`** | **个人记忆地基与防投毒防线**：新增 `PiiScrubber`（全角归一化 + 7 类高危隐私硬拦截）、`MemoryGraph`（双时间线图谱 + 信任分层防降级覆盖 + 级联遗忘）、`MemoryWriteGate`（四重防屏幕提示词注入闸门）、`PreferenceExtractor` 及 `MemoryStore`（AndroidKeystore + AES-256-GCM 端侧加密落盘） |
| **`v5.0.0–v5.0.1`** | **混合召回、KV 缓存安全注入、全链路接线与 Memory Inspector UI**：零 NDK `MemoryRetriever`（CJK Bigram + BM25 + RRF SPI）、`MemoryFormatter`（Segment 2 确定性稳定画像 + Segment 4 无截断 `redactForPrompt` 动态尾）、进程级 `MemoryStore.shared` 单例与 `StateFlow` 实时同步、隐私黑名单实时前台包名传递、`VoiceInputManager` 全双工端点与口误自修复接线及「偏好」页**个人记忆库管理面板** |
- **多模型自由切换 + 零盲点低延迟流式管线**：
  - 内置 **通义百炼（Qwen）/ Gemini / OpenAI / DeepSeek / 任意 OpenAI 兼容接口** 预设，填入自己的 API Key 即可使用；
  - 结合 **T0 零 Token 应用预启**、**四级协议优先路由**（断点续接 → 快捷指令宏 → MCP 工具 → 本地指令 → 视觉闭环）、**`<14KB` 空白过渡帧自动重抓**、**三级自适应感知**与 **SSE Step-0 投机早发**，兼顾速度、准确率与 Token 成本。
- **五重运行时守卫 + 系统弹窗自愈，防死循环防误支付**：
  - 内置帧陈旧与动态页面稳态守卫（`StaleFrameGuard` ±24 稳态校验）、无效点击与震荡检测（`ActionGuard`）、多实体问答结果与两阶段伪完成拦截（`CompletionGuard`）、8 级高危风控审批（`RiskClassifier`）、异步弹窗识别（`PopupSafetyClassifier`）以及 ANR / 崩溃 / 权限墙确定性检测（`SystemDialogDetector`）。
- **跨应用记忆保留 + 任务轨迹录制与脱敏导出**：
  - `TaskMemory` 保护关键跨应用计算与查询事实不易被驱逐；`TaskTraceRecorder` + `TaskTraceExporter` 支持实时录制任务轨迹并一键导出脱敏 ZIP；`SoraLog` 提供 `adb logcat -s SoraLog` 单行结构化遥测与 200 行环形诊断缓存，自动脱敏 API Key、OTP 与卡号。

---

## 快速上手（普通用户）

### 1. 下载与安装

前往 **[GitHub Releases (v5.0.1)](https://github.com/HuiFaLiu/opensky-android/releases/tag/v5.0.1)** 下载 `Sora-v5.0.1-fullNeuralVad-debug.apk` 并安装到安卓手机（Android 8.0 及以上）。

> **平滑升级提示**：应用保留 `app.opensky.android` 包名，从早期版本直接覆盖安装不会丢失已授予的无障碍、悬浮窗与麦克风权限。

### 2. 授予 3 项核心权限

打开 Sora 首页，按引导卡片依次开启以下 3 项权限（全部授权后引导栏会自动隐藏）：

1. **悬浮窗权限**：用于展示顶部挖孔灵动岛、侧边单手胶囊与底部语音/键盘栏；
2. **无障碍服务**：用于读取界面控件树、执行点击/滑动与安全截屏；
3. **麦克风权限**：用于流式语音输入与语音打断。

<details>
<summary><b>国产系统权限说明（HyperOS / HarmonyOS / ColorOS / OriginOS / Android 13+）</b></summary>

- **“受限设置”导致无障碍开关灰色无法开启**：进入系统「设置 → 应用管理 → Sora → 右上角更多菜单 → 允许受限设置」，验证锁屏密码后再返回无障碍页面开启。
- **小米 HyperOS**：建议同时开启「自启动」并将省电策略设为「无限制」，避免后台执行多步任务时被系统清理；如使用超级岛实时通知，请允许通知权限。
- **华为 HarmonyOS / OPPO ColorOS / vivo OriginOS**：建议在多任务界面锁定 Sora 卡片，并关闭后台冻结限制。

</details>

### 3. 配置模型 API Key

切换到 **「设置」** 标签页：
1. 选择你常用的模型服务商预设（推荐**通义百炼 Qwen 视觉模型**、**Gemini** 或 **OpenAI / 自定义兼容接口**）；
2. 填入你的 API Key（仅加密/本地保存在你的设备中，绝不上传至任何第三方中转服务器）；
3. 点击「测试连通性」确认通过。

### 4. 开始使用

- 点击首页「启动」后，屏幕顶部居中挖孔正下方会出现**灵动岛**，屏幕右侧 65% 高度会出现可上下拖拽的**单手双键胶囊**；
- **待机状态**：点胶囊上键语音下达指令，点下键弹出键盘打字（自动避让输入法，绝不遮挡）；
- **执行状态**：点胶囊上键暂停、下键停止；随时直接触摸屏幕即可瞬间接管；
- **暂停/让权状态**：处理完登录、验证码或选规格后，点绿色播放键或直接说**「继续」**即可接力完成剩余步骤；
- **偏好与隐私**：在「偏好」页可填写个人习惯（如“少辣、优先选高评分”）、配置**隐私应用黑名单**，或保存常用**快捷指令（Workflow）**。

---

## 系统架构与工作原理

### 1. 系统架构蓝图（v4.4.0 · C4 Component View）

Sora 将全部状态机、风控守卫、流式解析、感知分级、任务记忆与闭环评测逻辑下沉至无 Android SDK 依赖的纯 JVM `:core` 模块（33 个 Kotlin 文件），`:app`（49 个 Kotlin 文件）专注系统权限、无障碍/Shizuku 双后端、HyperOS 4.0 超级岛与三层悬浮窗、任务轨迹存储及 Compose UI：

<div align="center">
  <img src="docs/assets/sora_v440_architecture.png" alt="Sora v4.4.0 System Architecture Blueprint (C4 Component View)" width="100%" />
  <br />
  <sub><a href="docs/assets/sora_v440_architecture.svg">查看无损矢量原图 (SVG)</a></sub>
</div>

### 2. 端到端任务执行时序图（v4.4.0 · UML 2.5.1）

从语音/文本触发、`T0` 零 Token 应用预启、`<14KB` 空白过渡帧防误抓、SSE 流式与 Step-0 投机早发并行派发、到 `StaleFrameGuard` 稳态校验与 `HumanPriorityArbiter` 任意时刻抢占让权的完整端到端执行链路：

<div align="center">
  <img src="docs/assets/sora_v440_sequence.png" alt="Sora v4.4.0 End-to-End Task Execution UML 2.5.1 Sequence Diagram" width="100%" />
  <br />
  <sub><a href="docs/assets/sora_v440_sequence.svg">查看无损矢量原图 (SVG)</a></sub>
</div>

#### 三级自适应感知策略（`AdaptiveTiering`）

| 档位 | 适用场景 | 截图长边（SoM / 无 SoM） | JPEG 质量 | 节点 / 控件上限 | 云端思考模式 |
| --- | --- | --- | ---: | ---: | --- |
| **`FAST`** | 常规清晰原生界面 | `640px` / `560px` | 65% | `160` / `32` | 关闭（极速首步） |
| **`DETAILED`** | 控件密集、截断、WebView/Canvas 或放大轮次 | `960px` / `800px` | 76% | `320` / `48` | 轻量思考 |
| **`RECOVERY`** | 连续无响应停滞、震荡循环、失败或核验驳回 | `1080px` / `960px` | 82% | `420` / `64` | 开启深度思考 |

### 3. 「人工优先」协作状态机与全双工语音

<div align="center">
  <img src="docs/assets/sora-human-first-flow.svg" alt="Sora v3.7.0 Human-First State Machine and Full-Duplex Voice" width="100%" />
</div>

---

## 开发者指南

### 环境要求

- **JDK 17**
- **Android SDK**：`compileSdk = 34` / `targetSdk = 34` / `minSdk = 26`
- **Gradle Wrapper**：项目内置 `./gradlew`

### 项目目录结构

```text
opensky-android/
├── core/                                   # 纯 JVM 核心引擎（47 个 Kotlin 文件，零 Android 依赖）
│   ├── src/main/kotlin/app/opensky/core/   # Protocol, HumanPriorityArbiter, Five Guards,
│   │                                       # PiiScrubber, MemoryGraph, MemoryWriteGate, PreferenceExtractor,
│   │                                       # MemoryRetriever, MemoryFormatter, ActionJournal, SemanticTurnDetector,
│   │                                       # SystemDialogDetector, IslandStatusSanitizer, TaskSessionState
│   └── src/test/kotlin/app/opensky/core/   # 256 项核心单测 + PII Fuzz + 双语召回基准 + 闭环/双工对抗仿真
├── app/                                    # Android 运行时与 UI（52 个 Kotlin 文件 + 12 矢量图标）
│   ├── src/main/kotlin/app/opensky/android/
│   │   ├── agent/                          # ProtocolFirstRouter, McpJsonRpcClient, TurnObservationManager,
│   │   │                                   # StepExecutionPipeline, StepDescriber, AgentTelemetryBus,
│   │   │                                   # SoraLog, TaskTraceRecorder/Store/Redactor/Exporter
│   │   ├── memory/                         # MemoryStore (AndroidKeystore + AES-256-GCM 端侧加密存储)
│   │   ├── backend/                        # ActionBackend, NativeA11yBackend, ShizukuActionBackend
│   │   ├── overlay/                        # OverlayWindowHost, AmbientCanvasLayer, ControlAnchorLayer,
│   │   │                                   # InteractiveSheetLayer, OverlayMotion, VoiceWaveView, OverlayUiState
│   │   ├── ui/                             # Liquid Glass Tokens/UiKit, Home/Skills(Memory Inspector)/Settings
│   │   ├── voice/                          # AudioCaptureHub, StreamingAsrClient, VadEngine, VoiceFocusRouter,
│   │   │                                   # OnDeviceIntentClassifier, OnDeviceModelManager
│   │   └── *.kt                            # AgentOrchestrator, VisionAiClient, OpenskyAccessibilityService,
│   │                                       # OverlayService, CutoutDetector, HyperIslandNotifier, PrefsStore
│   ├── src/fullNeuralVad/                  # 默认风味：支持端侧 ONNX 神经 VAD + 能量回退
│   ├── src/cloudOnly/                      # 轻量风味：云端识别 + 本地能量门限
│   └── src/test/kotlin/app/opensky/android/# 111 项 Robolectric + MockWebServer 端到端与记忆/全双工集成单测
└── docs/assets/                            # README 视觉横幅、C4 架构蓝图与 UML 2.5.1 时序图
```

### 构建风味与编译命令

Sora 提供两个构建风味（`vad` dimension）：

| 风味 | 说明 | Debug APK 编译命令 |
| --- | --- | --- |
| **`fullNeuralVad`**（默认） | 支持端侧 ONNX 神经 VAD（自动回退能量/过零率门限） | `./gradlew :app:assembleFullNeuralVadDebug` |
| **`cloudOnly`** | 轻量纯云端流式 + 能量门限，包体更精简 | `./gradlew :app:assembleCloudOnlyDebug` |

Release 构建默认开启 R8 代码压缩、资源裁剪与 `arm64-v8a` ABI 精简（`jniLibs.useLegacyPackaging = false`，支持 16KB 页对齐）：

```bash
# 编译默认风味 Debug APK
./gradlew :app:assembleFullNeuralVadDebug

# 编译 Release APK（需配置签名）
./gradlew :app:assembleFullNeuralVadRelease
```

### 运行测试与闭环评测

全部 367 项测试（`:core:test` 256 项 + `:app:testFullNeuralVadDebugUnitTest` 111 项）均可在本地离线毫秒/秒级运行，无需连接真机或外网模型：

```bash
# 运行全部核心单测、22 场景闭环对抗仿真、SSE 模糊测试与 App 端到端单测
./gradlew :core:test :app:testFullNeuralVadDebugUnitTest
```

### 扩展能力：MCP 工具与 Shizuku 后端

- **MCP（Model Context Protocol）**：在「设置 → 高级 → MCP Servers JSON」中填入兼容 JSON-RPC 2.0 的服务端配置，Sora 会在视觉规划前优先通过协议直调工具。
- **Shizuku 可选后端**：默认 100% 零 Root 原生无障碍运行；如设备已安装并授权 Shizuku，可在高级设置切换 `ShizukuActionBackend`。

---

## 隐私与安全声明

- **本地优先存储**：API Key、个人偏好与快捷指令仅存储在你的本机设备中。
- **隐私零截屏保护**：在隐私黑名单应用、密码输入框或人工让权暂停状态下，Sora 强制禁止截屏并瞬间撤除浮窗。
- **高危操作必经确认**：支付、删除、发送等高风险动作受 8 级风控分类器保护，未获你明确批准不会执行。

---

## 参与贡献与开源协议

欢迎提交 Issue 反馈真机兼容性问题（请附上机型、ROM 版本与「设置 → 高级 → 诊断」中的关键日志，注意隐去 API Key），也欢迎提交 Pull Request 共同完善通用安卓 GUI 感知与交互体验。

本项目遵循开源协议发布，详见仓库内代码与提交历史。
