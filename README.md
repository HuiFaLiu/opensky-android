<div align="center">

<img src="docs/assets/sora-v8-hero.jpg" alt="Sora Android" width="100%" />

<br />

# Sora

**原生安卓多模态 GUI 智能体 · 纯 Kotlin 单 APK · 免电脑 · 免 Root · 免 GMS**

[![Release](https://img.shields.io/badge/Release-v8.0.0-0A84FF?style=for-the-badge)](https://github.com/HuiFaLiu/opensky-android/releases/tag/v8.0.0)
[![Android](https://img.shields.io/badge/Android-8.0%2B-30D158?style=for-the-badge&logo=android&logoColor=white)](#安装与使用)
[![Kotlin](https://img.shields.io/badge/Kotlin-100%25-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white)](#本地构建与测试)
[![Zero GMS](https://img.shields.io/badge/ROM-Zero--GMS-5E5CE6?style=for-the-badge)](#国产系统权限说明)
[![Tests](https://img.shields.io/badge/Tests-669%20Passed-248A3D?style=for-the-badge)](#运行测试)

[下载 APK](https://github.com/HuiFaLiu/opensky-android/releases/tag/v8.0.0) · [核心能力](#核心能力) · [安装与使用](#安装与使用) · [系统架构](#系统架构) · [本地构建](#本地构建与测试)

</div>

---

**Sora** 是一款开源的纯原生安卓 GUI 智能体（包名 `app.opensky.android`）。通过语音或文字下达指令，即可基于当前屏幕画面与无障碍控件树跨应用完成多步操作。

整个项目以纯 Kotlin 打包为单个 APK，不依赖电脑 ADB 桥接、不需要 Root 权限、也不依赖 Google 移动服务（GMS），兼容原生 Android 及 **HyperOS / HarmonyOS / ColorOS / OriginOS** 等主流国产系统。

---

## 界面预览

<div align="center">
  <img src="docs/assets/sora-v37-ux-showcase.jpg" alt="Sora Dual-Theme Liquid Glass UI Showcase" width="100%" />
</div>

支持浅色 / 深色系统主题自动跟随，悬浮交互采用不遮挡正文的状态栏单行灵动岛、可拖拽侧边条与防输入法遮挡的底部输入抽屉：

<div align="center">
  <img src="docs/assets/sora-v8-overlay.svg" alt="Sora v8.0 Overlay and Edge Voice UI Anatomy" width="100%" />
</div>

---

## 核心能力

- **跨应用视觉理解与多步手势执行**：内置通义百炼（Qwen）、Gemini、OpenAI、DeepSeek 及自定义 OpenAI 兼容接口配置；本地快捷指令、工作流与 MCP 工具优先零模型直达，复杂任务支持单轮多步语义连招、双指多点触控缩放（`PINCH`）与计数类任务进度追踪。
- **人工优先，随时接管**：执行过程中只要手指触碰屏幕，即刻让权暂停并停止截屏；进入密码输入框、支付页或隐私黑名单应用时立即隐藏全部浮窗；手动处理完后点击恢复或说“继续”即可从断点续跑。
- **全双工语音与端侧离线声纹**：支持实时双色流式字幕、硬件回声消除、播报音频焦点礼让与插话急停/中途改口/排队续接；`fullNeuralVad` 默认风味内嵌 `sherpa-onnx`、`SenseVoice-Small int8`、`3D-Speaker CAM++` 与 `Silero VAD v5`，支持端侧离线识别与三区自适应声纹门控（零音频上传），可在设置页一键切换或重置声纹。
- **端侧加密个人记忆**：自动记住用户的显式偏好与约束，通过 Android Keystore + AES-256-GCM 仅保存在本机，写入前过滤敏感隐私与屏幕注入内容；可在「偏好」页随时查看、置顶、一键遗忘或脱敏导出。
- **国产系统与灵动岛适配**：适配多厂商居中/侧边挖孔屏状态栏单行灵动岛及小米 HyperOS 4.0 原生超级岛实时动作进展播报；默认零 Root 无障碍执行，亦可选切换 Shizuku 后端。

---

## 安装与使用

### 1. 下载安装

前往 **[Releases](https://github.com/HuiFaLiu/opensky-android/releases/tag/v8.0.0)** 下载最新 APK（`Sora-v8.0.0-fullNeuralVad-arm64-debug.apk`，`arm64-v8a`，约 310.7 MB，已内嵌端侧离线语音与声纹模型），支持 Android 8.0（API 26）及以上设备。

> 应用保持 `app.opensky.android` 包名不变，老版本直接覆盖安装不会丢失已授予的系统权限。

### 2. 开启所需权限

首次打开首页按提示开启以下 3 项权限（全部授予后引导栏自动隐藏）：

1. **悬浮窗权限**：显示顶部状态栏灵动岛、侧边快捷条与底部输入栏；
2. **无障碍服务**：读取界面控件、执行手势操作与截屏；
3. **麦克风权限**：语音输入与执行中语音打断。

<details>
<summary><a id="国产系统权限说明"></a><b>国产系统权限说明（HyperOS / HarmonyOS / ColorOS / OriginOS / Android 13+）</b></summary>

- **无障碍开关灰色（受限设置）**：前往系统「设置 → 应用管理 → Sora → 右上角菜单 → 允许受限设置」，验证锁屏密码后再返回开启无障碍服务。
- **小米 HyperOS**：建议开启「自启动」并将省电策略设为「无限制」；如需使用原生超级岛实时通知，请开启通知权限。
- **HarmonyOS / ColorOS / OriginOS**：建议在后台任务卡片加锁，避免多步执行期间被系统清理。

</details>

### 3. 配置模型 API Key

打开 **「设置」** 标签页：
1. 选择模型预设（如通义百炼 Qwen 视觉模型、Gemini、OpenAI 或自定义兼容地址）；
2. 填入你的 API Key（仅保存在本机，不经过任何第三方中转服务）；
3. 点击「测试」确认连通。

### 4. 日常使用

- **发起任务**：在首页点击「启动」后，通过侧边快捷条呼出语音或键盘输入指令；
- **接管与续跑**：执行中随时直接操作手机即可暂停让权；处理完登录、验证码或选规格后，点绿色播放键或直接说「继续」即可接着执行；
- **个人记忆与隐私**：在「偏好」页可管理长期记忆（置顶 / 一键遗忘 / 脱敏导出）、配置隐私应用黑名单以及创建快捷工作流。

---

## 系统架构

Sora 采用 `:core`（纯 JVM 领域引擎，无 Android SDK 依赖）与 `:app`（Android 运行时、无障碍/Shizuku 后端、悬浮层与 Compose UI）双模块解耦设计，便于核心状态机与策略在 JVM 上高速完成回归与对抗评测。

### 1. 分层架构总览

<div align="center">
  <img src="docs/assets/sora-v8-architecture.svg" alt="Sora v8.0 Layered Architecture" width="100%" />
</div>

### 2. 端到端执行与全双工回滚管线

结合 T0 应用预启、四级协议优先路由、API 34+ 零闪烁截屏（含空白过渡帧自动重抓）、SSE Step-0 投机早发以及运行时守卫，在低延迟与稳定性之间取得平衡：

<div align="center">
  <img src="docs/assets/sora-v8-sequence.svg" alt="Sora v8.0 End-to-End Execution and Full-Duplex Voice Pipeline" width="100%" />
</div>

#### 自适应感知档位（`AdaptiveTiering`）

| 档位 | 适用场景 | 截图长边（SoM / 无 SoM） | JPEG 质量 | 节点 / 控件上限 | 思考模式 |
| --- | --- | --- | ---: | ---: | --- |
| **`FAST`** | 常规清晰原生界面 | `640px` / `560px` | 65% | `160` / `32` | 关闭 |
| **`DETAILED`** | 控件密集、截断、WebView/Canvas 或放大轮次 | `960px` / `800px` | 76% | `320` / `48` | 轻量 |
| **`RECOVERY`** | 连续无响应停滞、震荡循环、失败或核验驳回 | `1080px` / `960px` | 82% | `420` / `64` | 开启 |

### 3. 端侧个人记忆安全架构

<div align="center">
  <img src="docs/assets/sora-v8-memory.svg" alt="Sora v8.0 On-Device Memory, Replay and Privacy Architecture" width="100%" />
</div>

---

## 本地构建与测试

### 环境要求

- **JDK 17**
- **Android SDK**：`compileSdk = 34` / `targetSdk = 34` / `minSdk = 26`

### 目录结构

```text
opensky-android/
├── core/                                   # 纯 JVM 核心模块（65 个 Kotlin 文件，零 Android 依赖）
│   ├── src/main/kotlin/app/opensky/core/   # 状态机、风控/陈旧/完成守卫、任务账本、情景记忆、声纹门控、全双工路由与检索
│   └── src/test/kotlin/app/opensky/core/   # 429 项核心单测、PII Fuzz、双语召回与回归基准
├── app/                                    # Android 运行时与 UI（58 个 Kotlin 文件）
│   ├── src/main/kotlin/app/opensky/android/
│   │   ├── agent/                          # 路由、MCP、观察/执行管线、SoraLog、任务轨迹录制与 ZIP 导出
│   │   ├── memory/                         # MemoryStore (AndroidKeystore + AES-256-GCM) 与回放缓存加密持久化
│   │   ├── net/                            # AdaptiveHttpTransport 与 ProviderCacheAdapter
│   │   ├── backend/                        # NativeA11yBackend / ShizukuActionBackend
│   │   ├── overlay/                        # OverlayWindowHost、灵动岛、侧边条与可展开结果抽屉
│   │   ├── ui/                             # Compose 3-Tab 界面、Memory Inspector、端侧语音设置与诊断面板
│   │   └── voice/                          # AudioCaptureHub、StreamingAsrClient、VAD 与焦点路由
│   ├── src/fullNeuralVad/                  # 默认风味（arm64-v8a）：sherpa-onnx + SenseVoice int8 + CAM++ + Silero VAD v5
│   ├── src/cloudOnly/                      # 轻量风味：纯云端流式识别 + 本地能量门限
│   └── src/test/kotlin/app/opensky/android/# 240 项 Robolectric + MockWebServer 端到端单测
├── scripts/download_edge_voice_models.py   # 拉取端侧 ONNX 模型与 sherpa-onnx AAR 的复现脚本
├── tools/realeval20/                       # 真机评测脚本与 SoraLog 分析工具
└── docs/assets/                            # README 视觉资源与架构图
```

### 编译 APK

```bash
# 拉取端侧离线语音依赖与模型（仅构建 fullNeuralVad 变体时需要）
python3 scripts/download_edge_voice_models.py

# 默认风味 Debug APK（arm64-v8a，含端侧离线 ASR/声纹/VAD）
./gradlew :app:assembleFullNeuralVadDebug

# 轻量风味 Debug APK
./gradlew :app:assembleCloudOnlyDebug

# Release 构建（开启 R8 混淆、资源裁剪与 arm64-v8a / 16KB 页对齐）
./gradlew :app:assembleFullNeuralVadRelease
```

### 运行测试

所有 669 项测试均可离线运行，不依赖真机或外部 API：

```bash
./gradlew :core:test :app:testFullNeuralVadDebugUnitTest
```

### 调试与扩展

- **结构化日志与轨迹导出**：连接 ADB 可运行 `adb logcat -s SoraLog` 查看单行脱敏遥测；也可在应用诊断页一键导出脱敏后的任务轨迹 ZIP 包用于排查。
- **MCP 工具接入**：在「设置 → 高级 → MCP Servers JSON」中填入 JSON-RPC 2.0 服务配置即可启用外部工具直调。
- **Shizuku 后端**：设备授权 Shizuku 后，可在高级设置中切换为 `ShizukuActionBackend`。

---

## 隐私与安全

- **本地加密存储**：API Key、个人记忆与快捷指令仅存储在本地设备；个人记忆库默认使用 Android Keystore + AES-256-GCM 加密。
- **敏感场景保护**：进入密码框、支付页或隐私黑名单应用时强制禁止截屏、卸载全部浮窗，并拦截记忆写入。
- **高危操作确认**：支付、删除、发送等操作需经风控确认后才会执行。

---

## 反馈与贡献

欢迎提交 Issue 或 Pull Request。反馈真机问题时，建议附上设备型号、系统版本以及诊断页导出的脱敏日志。
