<div align="center">

<img src="./docs/assets/opensky-v3-hero.jpg" alt="Opensky 浮光 v3.0 Hero Banner" width="100%" />

# ✦ Opensky 浮光（`opensky-android`）

**纯 Kotlin 单 APK 原生 Android 全双工多模态 GUI 智能体**  
*「L2 辅助驾驶级」人机协同 · 零 GMS 国产 ROM 友好 · 人类操作 `<50ms` 绝对优先*

<p>
  <img src="https://img.shields.io/badge/Kotlin-100%25_Native-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin" />
  <img src="https://img.shields.io/badge/Android-API_26--36-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android" />
  <img src="https://img.shields.io/badge/GMS-Zero_Dependency-38BDF8?style=flat-square" alt="Zero GMS" />
  <img src="https://img.shields.io/badge/Main_Branch-v2.8.0_Stable-4FE0B0?style=flat-square" alt="v2.8.0" />
  <img src="https://img.shields.io/badge/Architecture-v3.0_Blueprint_Frozen-818CF8?style=flat-square" alt="v3.0 Blueprint" />
  <img src="https://img.shields.io/badge/16KB_Page_Aligned-Ready-F59E0B?style=flat-square" alt="16KB Page Aligned" />
</p>

<p>
  <a href="#-为什么是-opensky-浮光">核心理念</a> ·
  <a href="#-v30-总体架构">系统架构</a> ·
  <a href="#-3-层零闪烁-ui-与人机优先仲裁">UI 与人机优先</a> ·
  <a href="#-全双工流式语音与管线化执行">流式全双工引擎</a> ·
  <a href="#-生态横向对比">横向对比</a> ·
  <a href="#-快速构建与上手">快速构建</a> ·
  <a href="./docs/v3-planning/PROGRESS.md">推进进度看板</a>
</p>

</div>

> [!NOTE]
> **仓库当前状态**：`main` 分支已按版本完整归档可编译运行的 `v2.5.0 → v2.8.0` 源码基线（附 Git Tags）。**v3.0 总体架构蓝图、4 路行业/学术/UX 专项调研与推进看板已终审定稿**，托管于 [`docs/v3-planning/`](./docs/v3-planning/README.md)，即将基于 `main` 拉出 `feat/v2.9-human-first-stream` 分支分两轮落地重构。

---

## ✦ 为什么是 Opensky 浮光？

传统移动端 GUI Agent 普遍面临四个死结：**依赖电脑 ADB / Python 后端**、**国产免 GMS 手机语音不可用**、**串行回合制卡顿（4–6 秒/步）**，以及最致命的——**执行期与用户抢夺手机控制权、被超级 App 风控拦死**。

Opensky 浮光围绕 **4 条不可妥协的工程铁律**，重新定义原生安卓 Agent：

| 工程铁律 | 核心落地机制 |
| :--- | :--- |
| **1. 纯 Kotlin 单 APK 原生形态** | 零 Python 后端、零 Electron 壳、零 PC ADB 桥接；默认 100% 免 Root（`AccessibilityService` + 悬浮窗），可选 Tier-2 Shizuku 极客后端；严格兼容 Android 15/16 **16KB 页对齐**（`cloudOnly` ≤ 12 MB / `fullNeuralVad` ≤ 34 MB）。 |
| **2. 零 GMS 国产 ROM 全兼容** | 深度适配 **HyperOS / HarmonyOS（AOSP 兼容层）/ ColorOS / OriginOS**；内置纯 OkHttp WebSocket 实时流式 ASR（大陆直连百炼 `fun-asr-realtime` / OpenAI Realtime / Gemini Live），不依赖 Google 语音服务。 |
| **3. 人类操作永远高于 Agent** | 引入 **L2 辅助驾驶级人机仲裁**——手指一碰屏幕或切出 App，Agent 在 **`<50ms` 内立刻交权挂起**；遇到 `FLAG_SECURE` / 密码 / 支付界面 **0ms 摘除全部覆盖窗**（彻底规避 `FLAG_WINDOW_IS_OBSCURED` 拦截与隐私截屏）。 |
| **4. 严格零按 App 硬编码** | 拒绝针对少数 App 写死私有 Scheme 或坐标拟合；全部沉淀为通用 **协议快车道（标准 Intent / 通用 MCP）→ 混合感知（无障碍树 + 按需 SoM 视觉）→ 风险感知优雅降级** 能力。 |

---

## 🏗 v3.0 总体架构

Opensky 采用严格的 **纯 JVM 核心层（`:core`，零 Android SDK 依赖）** 与 **原生安卓驱动/交互层（`:app`）** 双模块分层，确保核心状态机、前缀缓存、风控与对抗基准可在纯 JVM 毫秒级确定性验证。

```mermaid
flowchart TB
    subgraph L_UI["交互与人机优先层 (:app · Pure Views + Compose Settings)"]
        L1["L1 AmbientCanvasLayer<br/>外圈极光氛围光 · 指针环 · SoM 编号<br/>(优先 TYPE_ACCESSIBILITY_OVERLAY)"]
        L2["L2 ControlAnchorLayer<br/>顶部挖孔灵动岛 · 65% 高度单手拇指胶囊"]
        L3["L3 InteractiveSheetLayer<br/>底部互斥浮卡：流式字幕 / 时间轴 / 澄清 / 审批 / 摘要"]
        HPA["HumanPriorityArbiter (< 50ms 让权)<br/>4 信号融合 · epochId 锁 · 0ms 安全全清窗"]
    end

    subgraph L_VOICE["全双工流式语音层 (:app)"]
        HUB["AudioCaptureHub (全局单 AudioRecord 中枢)<br/>16kHz PCM16 · 抢麦自动重开 · 回声泄漏降级"]
        VAD["本地端点检测<br/>Energy-ZCR (v2.9) / Silero VAD ONNX (v3.0)"]
        ASR["StreamingAsrClient (纯 OkHttp WSS)<br/>DashScope fun-asr-realtime / OpenAI / 离线 SPI"]
        VFR["VoiceFocusRouter + VoiceOutputManager<br/>里程碑播报 · 硬件 AEC 抢话 · ASK_USER 语音直答"]
    end

    subgraph L_CORE["纯 JVM 智能体内核 (:core · 零 Android 依赖)"]
        PROTO["Protocol-First 路由器<br/>本地零 Token 直达 / 标准 Intent / 通用 MCP Client"]
        CACHE["PrefixCacheSession v3 (真 KV-Cache)<br/>Append-Only 文本前缀 · 尾部瞬态图像槽 · 85%→50% 压缩"]
        PIPE["StreamGuard (attempt, offset)<br/>安全流式管线化执行 · 截断无损提交"]
        PERC["Hybrid Perception & Guards<br/>Tree Health Score · StaleFrameGuard · ActionGuard · RiskClassifier"]
    end

    subgraph L_SYS["原生 Android 驱动层 (:app)"]
        ACC["OpenskyAccessibilityService<br/>API 34+ takeScreenshotOfWindow (零闪烁)<br/>ScreenMutationTracker · waitForUiQuiet · 3 级输入级联"]
        B2["ActionBackend 抽象<br/>Tier 1 零 Root 无障碍 (默认) | Tier 2 可选 Shizuku"]
        LIVE["系统实时动态同步<br/>Android 16 Notification.ProgressStyle / 小米超级岛"]
    end

    HUB --> VAD --> ASR --> VFR
    VFR --> PROTO
    HPA <--> L1
    HPA <--> L2
    HPA <--> L3
    HPA -.->|瞬时取消/挂起| PIPE
    PROTO -->|长尾复杂任务| CACHE --> PIPE
    PERC <--> PIPE
    PIPE --> B2 --> ACC
    ACC -->|无障碍事件 & 零闪烁帧| PERC
    ACC -->|人工触控信号| HPA
    L2 <--> LIVE
```

---

## 🎨 3 层零闪烁 UI 与「人机优先」仲裁

<div align="center">
  <img src="./docs/assets/opensky-v3-ux-showcase.jpg" alt="Opensky 浮光 v3.0 三态交互概念图" width="100%" />
  <br />
  <sub><b>左：流式聆听双色字幕浮卡</b> · <b>中：极光外框 + 顶岛 + 右下拇指单手微胶囊</b> · <b>右：人类接管 0 遮挡瞬时让权</b></sub>
</div>

### 彻底解决 v2.8 的 5 大真机交互痛点
1. **8 窗割裂 → 3 层内聚**：将原 2,577 行 `OverlayService.kt` 拆解为 `L1 AmbientCanvas`、`L2 ControlAnchor`、`L3 InteractiveSheet`，任务完成不再 4 层弹窗同时轰炸。
2. **真·零闪烁抓屏**：Android 14+（API 34+）采用 `takeScreenshotOfWindow(targetWindowId)` 直抓目标应用窗口，悬浮窗 **0ms 隐藏、0 闪烁**；Android 11–13 回退至 `alpha = 0f`（绝不用 `View.INVISIBLE`），**确保停止/暂停按钮在抓屏瞬间也不会在指尖消失**。
3. **单手拇指热区可达**：除了顶部挖孔灵动岛（负责余光扫视），在屏幕右侧约 65% 高度停靠一枚极小半透明 **单手拇指微胶囊**，大屏单手随时一键暂停、接管或插话转向。
4. **流式双色字幕 + 语音直答**：录音时声纹与实时转写共存（已定稿白字 + 实时预测青字 + 抢跑撤销徽章）；当 `ASK_USER` 追问弹出时，`VoiceFocusRouter` 将语音输入直连澄清卡，自然开口即可回复并继续执行。
5. **Android 12+ 反劫持与安全合规**：L1 全屏层优先挂载 `TYPE_ACCESSIBILITY_OVERLAY`（兜底 `alpha ≤ 0.78f` 避免触发 `BLOCK_UNTRUSTED_TOUCHES`）；遇到支付/银行/密码壁垒时 **0ms 摘除全部覆盖窗**，严格满足 `FLAG_WINDOW_IS_OBSCURED == 0` 与 `FLAG_WINDOW_IS_PARTIALLY_OBSCURED == 0`。

### 7 态人机协同状态机

```mermaid
stateDiagram-v2
    [*] --> IDLE_ISLAND
    IDLE_ISLAND --> LISTENING_STREAM: 点击胶囊 / 唤醒词 / 快捷磁贴
    LISTENING_STREAM --> AGENT_ACTIVE: 指令确认 (或安全 OPEN_APP 抢跑)
    LISTENING_STREAM --> IDLE_ISLAND: 取消 / 超时无语音

    AGENT_ACTIVE --> HUMAN_YIELDED: 手指触控 / 音量下键 / 切出 App / FLAG_SECURE (< 50ms)
    AGENT_ACTIVE --> NEED_INPUT_CLARIFY: 模型发起 ASK_USER 追问
    AGENT_ACTIVE --> HIGH_RISK_APPROVAL: RiskClassifier 命中 PAY / DELETE / SEND
    AGENT_ACTIVE --> COMPLETED_TOAST: 验证目标达成 (DONE)

    NEED_INPUT_CLARIFY --> AGENT_ACTIVE: 语音直答 / 点击快捷选项 / 文字回复
    HIGH_RISK_APPROVAL --> AGENT_ACTIVE: 明确授权 (PAY/DELETE 强制手动点击)
    HIGH_RISK_APPROVAL --> IDLE_ISLAND: 拒绝 / 24s 超时 (超时绝不等于同意)

    HUMAN_YIELDED --> AGENT_ACTIVE: 点击「继续」或说「浮光，继续」(注入重同步上下文)
    HUMAN_YIELDED --> IDLE_ISLAND: 结束任务 / 挂起超时

    COMPLETED_TOAST --> IDLE_ISLAND: 轻提示自动收起 (保留 10s 免唤醒追问窗)
```

---

## ⚡ 全双工流式语音与管线化执行

告别 `v2.8` 的「每 640ms 重传整段 WAV（5.8× 流量放大）」与「SSE 等整包结束才点第 1 步」，v3.0 将语音采集、增量转写、安全抢跑、真前缀缓存、流式管线化执行与事件驱动盯屏拉通为一条低延迟流水线：

```mermaid
sequenceDiagram
    autonumber
    actor User as 用户
    participant Hub as AudioCaptureHub (单麦+AEC)
    participant ASR as WSS 流式 ASR (100ms PCM)
    participant Gate as StreamingIntentGate
    participant Brain as PrefixCache v3 + VLM SSE
    participant Pipe as StreamGuard 管线执行器
    participant Phone as Android 无障碍 / 屏幕

    User->>Hub: 开口说话「帮我打开高德地图查去机场…」
    Hub->>ASR: 每 100ms 推 3200B PCM16 (1× 流量)
    ASR-->>Gate: 220ms 实时增量字幕 (稳定+预测双色)
    Gate->>Pipe: 命中安全可逆 OPEN_APP (否定前缀已过滤)
    Pipe->>Phone: 并行提前启动高德地图 (与说话重叠省 ~1s)

    User->>ASR: 说完句尾 (VAD 瞬时截断)
    Brain->>Brain: 组装 Append-Only 文本前缀 + 尾部单帧图
    Brain-->>Pipe: SSE 流式吐出第 1 步闭合 JSON (Risk=NONE)
    Note over Pipe,Phone: 不等整包结束！校验 StaleFrameGuard + (attempt, offset)
    Pipe->>Phone: 边生成边执行第 1 步，同时后台继续接收流式尾包
    Phone-->>Pipe: AccessibilityEvent 驱动 waitForUiQuiet (零轮询)

    alt 用户中途抢话「等等，改成去火车站」或手指触屏
        User->>Hub: 语音打断 / 物理触控 (< 50ms)
        Hub->>Brain: 立即 cancel() 在途 SSE Call
        Brain->>Brain: 提交已执行步 + [INTERRUPTED_BY_USER] 保护 KV-Cache
        Brain->>Pipe: 保留历史记忆，无缝转向重规划
    end
```

### 核心引擎升级亮点（`v2.8 → v3.0.0`）

| 模块 | `v2.8` 现状瓶颈 | `v3.0` 架构方案 | 预期核心收益 |
| :--- | :--- | :--- | :--- |
| **流式语音 ASR** | 累计整段 WAV 定时 HTTP 重传（5.8× 计费）；三协程抢麦竞态 | 全局单 `AudioRecord` **`AudioCaptureHub`** + 纯 OkHttp WSS（DashScope `fun-asr-realtime` 等）+ 回声泄漏自动降级 | 首字延迟 **≤ 250ms**、流量/ASR 成本降 **80%+**、0 抢麦死锁 |
| **前缀 KV-Cache** | `VisionAiClient` `.takeLast(6)` 每轮滑窗致云端缓存率 ≈ 0% | **`PrefixCacheSession v3`**：删除滑窗，Strict Append-Only 文本轨迹 + 尾部瞬态图像槽 + `noop` 不入库 + 真 `cached_tokens` 统计 | 5 步+长任务真实云端缓存命中率 **≥ 55%**，等效 Token 成本大幅下降 |
| **流式任务执行** | `StreamingStepExtractor` 仅做 UI 预览；Gemini 未开流式 | **`StreamGuard (attempt, offset)`** 安全管线化执行（仅 `RiskEffect.NONE` 非终态）+ Gemini `:streamGenerateContent?alt=sse` | 单步 P50 耗时压至 **≤ 0.9s**，动作与尾包生成并行折叠 |
| **感知与防风控** | 固定盲轮询 `waitForUiSettle`；死代码 `waitForUiQuiet`；硬编码 40+ App 别名 | **Tree Health Score** 混合感知 + 繁忙动画屏抑制 + 事件驱动 `waitForUiQuiet` + `<20ms` `FLAG_SECURE`/敏感树优雅交权 + 通用 Intent/MCP 快车道 | 零按 App 硬编码，大幅降低国产 ROM 截屏限流与账号风控风险 |

---

## 📊 生态横向对比

| 维度 | **Opensky 浮光 v3.0** | OpenAI Skydive | MiniSkydive-Android | Freefall v0.3 | 手机 OEM 系统 Agent |
| :--- | :---: | :---: | :---: | :---: | :---: |
| **运行形态** | **纯 Kotlin 单 APK**（免 Root） | 闭源桌面客户端 | Kotlin APK（纯像素） | Swift + Python 双进程 | 深度绑定自家 ROM 私有权限 |
| **安装包体积** | **≤ 12 MB** (`cloudOnly`)<br>**≤ 34 MB** (`fullNeuralVad`, 16KB 对齐) | 闭源桌面 | 263.4 MB（内置 SenseVoice） | ~140 MB | 系统预装（不可跨品牌） |
| **零 GMS 国产机** | **100% 原生支持** | 不支持移动端 | 需自配大模型 | 仅 macOS | 仅限单品牌旗舰机 |
| **感知与定位** | **无障碍树 + 按需 SoM 视觉 + 局部放大** | 连续 H.264 视频流 | 纯像素点击（无无障碍树） | 4 级混合 + 动画抑制 | 系统私有 View 树 / Intent |
| **典型运行成本** | **~$0.02–$0.20 / hr**（按需 + 真 KV-Cache） | 极高周配额 | 低–中（按需调用） | 中（含云端安全裁决） | 厂商补贴 / 闭源 |
| **人机优先与风控** | **`<50ms` 触控让权 + 0ms 支付全清窗 + 本地硬风控** | 句中停顿易误触发 | 缺少硬安全确认弹窗 | 云端 +400ms 安全审批 | 厂商私有通道 / 2026 面临 SAEP 博弈 |

---

## 🚀 快速构建与上手

> 当前 `main` 分支对应可运行的 **`v2.8.0-duplex-stream`** 工程基线；`v2.9 → v3.0.0` 将在此基础上平滑演进。

### 1. 环境要求与构建

- **JDK 17** + **Android SDK**（当前 `v2.8` 为 `compileSdk 34 / AGP 8.4.2 / Kotlin 1.9.24`；`v3.0.0` 将按 [ADR-02](./docs/v3-planning/PROGRESS.md) 升级至 `AGP ≥ 8.9.0 / Kotlin 2.0+ / API 36`）

```bash
# 克隆仓库
git clone https://github.com/HuiFaLiu/opensky-android.git
cd opensky-android

# 运行 :core 纯 JVM 单元测试与 20 项基准回归
./gradlew :core:test

# 构建 Debug APK
./gradlew :app:assembleDebug
```

### 2. 零 GMS 模型与语音配置

安装 APK 后在首页完成无障碍、悬浮窗与麦克风授权，在「模型与设置」任选其一填入 API Key 即可开箱使用（严禁将真实 Key 提交至仓库）：

- **阿里百炼 DashScope（大陆直连推荐）**：同 Key 同时驱动多模态视觉规划与免 GMS 云端语音识别
- **Google Gemini**：原生视觉推理 + 可选 Gemini Live 双向实时语音
- **OpenAI / OpenRouter / DeepSeek / 局域网 Ollama**：兼容标准 OpenAI Chat Completions + Tool Calling 协议
- **纯本地零模型模式**：留空 API Key 仍可使用 `LocalCommandRouter`（音量/亮度/导航/打开应用/屏幕编号点击/快捷工作流，0 截屏 0 Token）

<details>
<summary><b>📂 点击展开：仓库模块结构与文档索引</b></summary>

```text
opensky-android/
├── core/                                    # 纯 JVM Kotlin 模块（零 Android SDK 依赖）
│   └── src/main/kotlin/app/opensky/core/
│       ├── Protocol.kt                      # 统一动作与模型协议定义
│       ├── ControlNormalizer.kt             # 控件过滤、隐私脱敏、归一化坐标与目标优先排序
│       ├── AdaptiveTiering.kt               # FAST / DETAILED / RECOVERY 三档自适应感知策略
│       ├── PrefixCacheSession.kt            # 纯追加共享前缀 KV-Cache 与 85%→50% 本地压缩
│       ├── ActionGuard.kt & StaleFrameGuard.kt # 状态震荡/退回桌面/执行前陈旧帧守卫
│       ├── RiskClassifier.kt & PopupSafetyClassifier.kt # 7 级本地确定性风控与开屏广告安全分类
│       ├── StreamingIntentGate.kt & StreamingPartialStabilizer.kt & BargeInController.kt
│       ├── StreamingStepExtractor.kt & ScreenMutationTracker.kt & VisualMemoryBuffer.kt
│       └── AgentBenchmark.kt                # 纯 JVM 确定性评测引擎
├── app/                                     # Android 原生应用模块
│   └── src/main/kotlin/app/opensky/android/
│       ├── OpenskyAccessibilityService.kt   # 多窗口采集、SoM 标注截屏、事件追踪与手势执行
│       ├── AgentOrchestrator.kt             # 多轮自主规划主循环与安全审批编排
│       ├── VisionAiClient.kt                # 多协议 VLM SSE 流式客户端与云端 ASR
│       ├── VoiceInputManager.kt & VoiceOutputManager.kt & GeminiLiveClient.kt
│       ├── OverlayService.kt & AmbientGlowOverlay.kt & CutoutDetector.kt & HyperIslandNotifier.kt
│       └── MainActivity.kt & PrefsStore.kt & OemPermissionHelper.kt
└── docs/
    ├── assets/                              # README 高清视觉资源
    └── v3-planning/                         # ★ v3.0 协作者规划、调研与进度中心
        ├── README.md                        # 协作者阅读导览
        ├── PROGRESS.md                      # 已拍板 ADR、里程碑与可认领任务清单
        ├── opensky_v3_0_master_blueprint.md # 终审签核的 v3.0 总架构蓝图（757 行）
        ├── opensky_v2_5_to_v2_8_architecture_review.md # 代码深度审阅与 P0 缺陷审计
        ├── research/                        # 4 份独立深度调研报告（Skydive/OEM/论文/UX）
        └── handover/                        # v0.1 → v2.8 历史演进交接档案
```

</details>

---

## 🗺 路线图与真机验收目标

我们采用 **两轮核心重构 + 一轮协议扩展** 的务实演进节奏（完整任务拆解与认领状态请见 **[PROGRESS.md](./docs/v3-planning/PROGRESS.md)**）：

| 阶段 | 核心交付 | 关键真机验收红线 |
| :--- | :--- | :--- |
| **`v2.9.0-human-first-stream`** | 关闭 v2.8 全部 P0 竞态/假完成缺陷 · 落地 `HumanPriorityArbiter`（`<50ms` 触控让权 + 0ms 安全清窗）· 单麦 `AudioCaptureHub` + WSS 流式 ASR · 3 层零闪烁 UI 与 `OverlayService` 拆解 | ASR 首字 ≤ 380ms · 让权 ≤ 80ms · `cloudOnly` ≤ 12 MB · 0 抢麦死锁 |
| **`v3.0.0-true-pipeline`** | 升级 `AGP 8.9+ / Kotlin 2.0+ / API 36` + Android 16 Live Updates · `StreamGuard` 安全管线化执行 · `PrefixCacheSession v3` 真云端缓存 · 混合感知 + `waitForUiQuiet` · 双风味 `Silero VAD` · `MainActivity` 重构与 7 项对抗基准 | ASR 首字 **≤ 250ms** · 让权 **≤ 50ms** · 单步 P50 **≤ 0.9s** · 真缓存命中 **≥ 55%** · 20 任务真机盲测 SR **≥ 85%** |
| **`v3.1.0-protocol-evolution`** | 离线流式 ASR 按需下载包 · 通用用户自配 MCP Client 快车道 · 可选 Tier-2 Shizuku 后端 · 跨任务在线 Tips/Shortcuts 演化 | 核心 APK +0 MB · 高频意图 5–10× 加速 |

---

## 🤝 参与协作

欢迎 Android 系统工程师、多模态 Agent 研究者与交互设计师共同打造真正日常可用的开源安卓智能体：

1. **先读导览与蓝图**：[`docs/v3-planning/README.md`](./docs/v3-planning/README.md) → [`docs/v3-planning/opensky_v3_0_master_blueprint.md`](./docs/v3-planning/opensky_v3_0_master_blueprint.md)
2. **认领任务模块**：在 [`docs/v3-planning/PROGRESS.md`](./docs/v3-planning/PROGRESS.md) 查看 Stage 1（`v2.9.0`）待认领清单并开 Issue 讨论
3. **提交规范**：遵循 4 条工程铁律（零按 App 硬编码、零真实密钥入库、新增核心机制必配 `:core` 确定性测试与真机录屏验证）

---

## 🙏 致谢与灵感来源

本项目在演进与 v3.0 架构设计中深度参考并致敬了以下优秀开源项目与研究工作：
[`saadkamal/opensky`](https://github.com/saadkamal/opensky) · [`MiG-NJU/MiniSkydive`](https://github.com/MiG-NJU/MiniSkydive) · [`walidboulanouar/freefall`](https://github.com/walidboulanouar/freefall) · `DroidRun` · `Mobile-MCP` · `UI-TARS` · `Agent S2` · `MobileUse` · `GUI-KV` · `sherpa-onnx`
