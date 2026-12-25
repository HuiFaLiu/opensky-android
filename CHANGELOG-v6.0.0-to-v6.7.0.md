# Sora 演进日志：v6.0.0 – v6.7.0

> 覆盖基线 `83167cc`（Sora v5.7.0）至 `HEAD`（v6.6.0 commit `e718604`）及 v6.7.0 红队收官版。
> 所有 Commit SHA、文件列表、组件名与安全策略均直接核验自仓库 Git 历史与源码。

---

## 1. 概述

Sora 从 **v5.7.0 → v6.7.0** 完成了 8 轮面向端到端低延迟与高可靠性的系统级演进：

- **成功率不降级**：全链路维持 **100%** 任务成功率（基于 `LatencyAccuracyHarness` 22 场景基线持续回归）。
- **平均单轮延迟**：从 **2605.8 ms** 降至 **886.9 ms**（降低约 66.0%）。
- **P50 单轮延迟**：降至 **680 ms**。
- **高频重复任务**：借助 v6.6.0 DeltaReplay 0-LLM 状态转移缓存，平均延迟降至 **492.0 ms**（提速 **5.10×**）。

### 演进里程碑总览

| 版本 | Commit SHA | 核心主题 |
| :--- | :--- | :--- |
| v6.0.0 | `36929d3` | 毫秒级分段遥测 `TurnLatencyTelemetry` 与 22 场景基线评估框架 |
| v6.1.0 | `d0da9ec` | 本地采集与手势去瓶颈（dHash 缓存、单遍 DFS、零拷贝 SoM、手势加速） |
| v6.2.0 | `5a11675` | 传输层与预热加速（SSE 60ms 排空早退、HTTP/3+OkHttp2、200ms VAD 预热） |
| v6.3.0 | `d8085f2` | 静态 System Prompt 瘦身 76.6%、16 轮批量 KV 驱逐、多供应商显式缓存头 |
| v6.4.0 | `6a59708` | 紧凑单行动作 DSL（JSON 自动回退）与多步流式投机执行 |
| v6.5.0 | `9b3e99a` | Tier-0 安全 Intent 直通、Tier-1 视觉门控文本快车道与自动 Tier-2 升级 |
| v6.6.0 | `e718604` | DeltaReplay `TransitionReplayCache`（Route A/B/C）、`ReplaySafetyGate` 与 AES-GCM 持久化 |
| v6.7.0 | 红队收官版 | 端到端安全加固、回归审计、文档收口与真机验证清单交付 |

---

## 2. 逐版本演进清单（v6.0.0 – v6.7.0）

### v6.0.0 — 毫秒级遥测与基准测试基线（`36929d3`）
- **Commit**：`36929d3` (`feat(v6.0.0): add millisecond TurnLatencyTelemetry and 22-scenario LatencyAccuracyHarness baseline`)
- **变更规模**：10 个文件，`+1610 / -27` 行
- **核心改动与关键模块**：
  - 新增 `TurnLatencyTelemetry`（`core`）：对单轮执行各阶段进行毫秒级打点与统计汇总（`formatTurnLog` / `formatCompactLog`）。
  - 新增 `LatencyAccuracyHarness`（`core`）：建立 22 个标准场景的延迟与准确率联合基线，支撑后续每轮性能回归验证。
  - 在 `AgentOrchestrator`、`VisionAiClient`、`StepExecutionPipeline`、`TurnObservationManager` 接入非侵入式遥测埋点。
  - 新增测试：`TelemetryNonIntrusiveV600Test.kt`、`TurnLatencyTelemetryV600Test.kt`、`V570LatencyBaselineBenchmarkTest.kt`。

### v6.1.0 — 本地采集与手势执行去瓶颈（`d0da9ec`）
- **Commit**：`d0da9ec` (`feat(v6.1.0): eliminate local capture/gesture bottlenecks (mutex dHash cache, single-pass A11y DFS, pre-capture wiring, zero-copy SoM, PINCH 280ms & event-driven swipe settle)`)
- **变更规模**：8 个文件，`+712 / -166` 行
- **核心改动与关键模块**：
  - `OpenskyAccessibilityService`：实现单遍无障碍树 DFS 遍历，减少重复 IPC 查询开销。
  - `TurnObservationManager`：引入互斥保护的 dHash 截图缓存与预采集（pre-capture）接线，避免静止界面重复编码与等待。
  - `SoMRenderer`：重构为零拷贝（zero-copy）SoM 标注渲染管线，降低内存分配与图像绘制耗时。
  - `StepExecutionPipeline` / `AgentOrchestrator`：双指缩放（`PINCH`）时长收敛至 **280 ms**，滑动后改用事件驱动稳定等待（event-driven swipe settle）。
  - 新增测试：`LocalPipelineV610Test.kt`、`V610LocalPipelineBenchmarkTest.kt`。

### v6.2.0 — 传输层优化与投机预热（`5a11675`）
- **Commit**：`5a11675` (`feat(v6.2.0): accelerate transport & pre-warm (60ms SSE drain + FAST early exit, (goal, steerEpoch) memory cache, AdaptiveHttpTransport HTTP/3+OkHttp2 warmup, 200ms VAD speculative warmup)`)
- **变更规模**：9 个文件，`+588 / -34` 行
- **核心改动与关键模块**：
  - `VisionAiClient`：优化流式响应接收，实施 **60 ms SSE drain** 与 **FAST 提前退出**，削减尾延迟。
  - `TaskSessionState`：增加 `(goal, steerEpoch)` 维度的内存缓存，避免同一目标在无干预情况下重复构造上下文。
  - 新增 `AdaptiveHttpTransport`：支持 HTTP/3 + OkHttp2 自适应连接与预热。
  - 新增 `SpeculativeWarmupController` 并接入 `VoiceInputManager`：在 **200 ms VAD** 检测到语音活动时触发投机预热，降低首轮网络握手延迟。
  - 新增测试：`TransportAndWarmupV620Test.kt`、`V620TransportAndWarmupTest.kt`。

### v6.3.0 — Prompt 瘦身与显式 KV 缓存（`d8085f2`）
- **Commit**：`d8085f2` (`feat(v6.3.0): slim static system prompt by 76.6% (8884->2082 chars), add 16-turn batch KV cache eviction, and multi-provider explicit cache headers`)
- **变更规模**：8 个文件，`+804 / -34` 行
- **核心改动与关键模块**：
  - 新增 `SystemPromptComposer`：静态 System Prompt 从 **8,884 字符瘦身至 2,082 字符（-76.6%）**，显著降低首 Token Prefill 开销。
  - `PrefixCacheSession`：新增 **16 轮批量 KV 缓存驱逐** 策略，平衡前缀命中率与长任务上下文成本。
  - 新增 `ProviderCacheAdapter` 并接入 `VisionAiClient`：支持多模型供应商显式缓存请求头（explicit cache headers）。
  - 新增测试：`ProviderCacheV630Test.kt`、`PromptGuardrailAuditV630Test.kt`、`V630PrefixCacheAndPromptTest.kt`。

### v6.4.0 — 紧凑单行 DSL 与多步流式投机（`6a59708`）
- **Commit**：`6a59708` (`feat(v6.4.0): compact single-line action DSL with JSON fallback and multi-step streaming speculation`)
- **变更规模**：8 个文件，`+1151 / -82` 行
- **核心改动与关键模块**：
  - 新增 `CompactActionDsl`：以紧凑单行动作 DSL 替代冗长 JSON 输出，缩短模型解码长度；解析异常时自动无损回退至 JSON 模式。
  - `StreamGuard`：强化流式解码期间的动作边界校验与安全性拦截。
  - `AgentOrchestrator`、`VisionAiClient`、`StepExecutionPipeline`：支持多步流式投机（multi-step streaming speculation），在保障校验通过的前提下减少轮间往返。
  - 新增测试：`DslFallbackV640Test.kt`、`V640CompactDslAndStreamingTest.kt`。

### v6.5.0 — 多层路由与视觉门控快车道（`9b3e99a`）
- **Commit**：`9b3e99a` (`feat(v6.5.0): add Tier-0 safe Android Intent routing, Tier-1 VisionSkipPolicy text-only fast lane with auto Tier-2 escalation, and per-tier latency telemetry`)
- **变更规模**：10 个文件，`+807 / -30` 行
- **核心改动与关键模块**：
  - `DeepLinkRouter` & `ProtocolFirstRouter`（配合 `AndroidManifest.xml` 查询声明）：新增 **Tier-0 安全 Android Intent 直通路由**（拨号、短信、邮件、地图导航、系统设置及安全 `http/https` 链接）。
  - 新增 `VisionSkipPolicy`（预算 `<0.5 ms`）：实现 **Tier-1 纯文本无障碍树快车道**，并在检测到视觉/风险信号时自动升级回 **Tier-2 视觉推理**。
  - `TurnLatencyTelemetry`：新增分 Tier 延迟遥测维度（`tier`、`tierReason`），支持精准量化各路由命中收益。
  - 新增测试：`TierRoutingV650Test.kt`、`V650MultiTierRoutingTest.kt`。

### v6.6.0 — DeltaReplay 状态转移缓存与安全持久化（`e718604`）
- **Commit**：`e718604` (`feat(v6.6.0): add DeltaReplay-style TransitionReplayCache (Route A/B/C), ReplaySafetyGate, AES-GCM PII-scrubbed persistence, and Orchestrator auto-invalidation loop`)
- **变更规模**：7 个文件，`+1430 / -2` 行（`app/build.gradle.kts` `versionCode = 80`，`versionName = "6.6.0"`）
- **核心改动与关键模块**：
  - 新增 `TransitionReplayCache`（`core`）：实现 DeltaReplay 风格的 Route A/B/C 转移边缓存与高频重复任务 **0-LLM 回放**。
  - 新增 `ReplaySafetyGate`（`core`）：对回放候选边执行严格的双重 `RiskEffect.NONE`（声明值 + 本地分类器）安全门禁。
  - 新增 `ReplayCachePersistence` & `ReplayPrivacySanitizer`（`android/memory`）：提供 Base64 帧编码落盘、内置 `AES/GCM/NoPadding` 加密辅助及 PII/聊天正文脱敏拦截。
  - `AgentOrchestrator`：接入回放执行与异常自动失效回环（auto-invalidation loop），失配时立即作废失效边并回退正常推理。
  - 新增测试：`ReplayPersistenceV660Test.kt`、`V660TransitionReplayTest.kt`。

### v6.7.0 — 红队收官版
- **Commit**：红队收官版（待提交 / 当前发布收官）
- **核心目标**：对 v6.0.0–v6.6.0 全量性能与安全护栏进行红队审校与收口，完善版本文档与真机验证手册，确保发布产物零旧品牌残留、护栏不可绕过、所有回归测试全绿。

---

## 3. 安全与隐私护栏总结

### 3.1 Tier-0 安全 Intent 白名单（`DeepLinkRouter`）
- **禁用第三方未公开私有 Scheme**：主动禁用 `taobao://`、`xhsdiscover://` 等第三方私有 Scheme，防止 2025–2026 国内 Android 构建版本中的跳转劫持或营销弹窗重定向，此类请求统一回退至原生 App UI 操作。
- **危险 Scheme 强拒绝**：正则拦截 `javascript:`、`data:`、`file:`、`content:`、`intent:`、`vbscript:`（在 `open_url:` 下同时拒绝 `tel:`、`mailto:`），仅放行合法的 `http`/`https` URL。
- **受控显式 Intent**：仅 `resolveSafeIntent` 允许白名单内的系统 Intent（`DIAL`/`tel:`、`SENDTO`/`smsto:` 与 `mailto:`、`VIEW` 地图/安全网页、`SETTINGS` 映射表内系统设置），并对目标 `preferredPackage` 进行前台包名校验。

### 3.2 Tier-1 视觉门控保守策略与自动补图升级（`VisionSkipPolicy`）
- **Fail-Safe 默认回退**：任一风险条件触发即返回 `allowTextOnly = false` 并自动升级为 `ExecutionTier.TIER_2_VISION`。
- **硬门槛阈值**：
  - 无障碍树健康分 `MIN_TREE_HEALTH_SCORE = 0.65f`；
  - 最小可交互控件数 `MIN_INTERACTIVE_CONTROLS = 4`；
  - 最小带标签控件数 `MIN_LABELED_CONTROLS = 4`。
- **强制视觉升级条件**：
  - 显式请求视觉（`force_vision_requested`）、前一步失败或界面停滞（`previous_failure_or_stagnant`）、存在弹窗/浮层（`active_dialog_or_overlay`）；
  - 空树（`empty_tree`）、主导 `SurfaceView`/Flutter（`dominant_surface_or_flutter`）、主导 `WebView`；
  - 命中画布/媒体/地图/游戏包名名单（高德、百度、腾讯、Google 地图、抖音、快手、小红书、相机、相册及游戏引擎包前缀）；
  - 用户目标包含视觉语义关键词（如 `视频`、`看图`、`识图`、`二维码`、`颜色`、`地图`、`放大/缩小`、`双指`、`pinch`、`zoom`、`qr` 等）。

### 3.3 DeltaReplay 硬拦截（`ReplaySafetyGate`）
- **双重 `RiskEffect.NONE` 硬门禁**：回放前同时校验动作声明的 `step.effect == RiskEffect.NONE` 与本地风险分类器的 `assessment.effect == RiskEffect.NONE`，任何非 `NONE` 风险动作、不可回放动作或 `submit` 类提交动作均被硬拦截。
- **持久化二次校验**：`ReplayPrivacySanitizer.isSafeToPersist` 在落盘前再次过滤 `step.effect != RiskEffect.NONE || step.submit` 的转移边，防止高危动作绕过内存层进入磁盘缓存。
- **自动失效回环**：回放执行结果不符预期时，`AgentOrchestrator` 自动作废对应转移边并无缝退回正常 VLM 决策链路。

### 3.4 AES-GCM 加密与 PII / 聊天正文脱敏（`ReplayCachePersistence` & `SoraLog`）
- **AES-GCM 加密落盘**：内置 `AES/GCM/NoPadding`（12 字节随机 `SecureRandom` IV 前置、128 位认证 Tag），支持 16/24/32 字节密钥；也支持外部注入自定义 `encryptFn`/`decryptFn` 回调对接 Android Keystore。
- **PII 与手机号过滤**：持久化前对 `normalizedGoalTemplate`、`step.text` 与 `targetControlFingerprint.text` 执行 `PiiScrubber.scrub` 及中国大陆手机号正则（`1[3-9]\d{9}`）扫描，命中任意敏感类别立即拒绝落盘。
- **敏感聊天正文脱敏拦截**：针对微信（`com.tencent.mm`）、QQ（`com.tencent.mobileqq`）、钉钉（`com.alibaba.android.rimet`）、飞书（`com.ss.android.lark`）、WhatsApp（`com.whatsapp`）、Telegram（`org.telegram.messenger`）中的 `MobileAction.TYPE` 步骤，若文本不是参数占位符（`GoalTemplateNormalizer.PARAM_TOKEN`），一律拒绝持久化，杜绝聊天正文泄露。
- **日志脱敏**：`SoraLog` 自动将 `Bearer` Token、`AIza...`、`sk-...` API Key 及电子邮箱替换为 `[REDACTED]`，且不输出 Base64 或截图内容。

---

## 4. 真机实测验证建议（Android 11–16 / 小米 HyperOS）

### 4.1 安装与权限准备

1. **安装 APK**（覆盖安装保留数据）：
   ```bash
   adb install -r app/build/outputs/apk/<flavor>/debug/app-<flavor>-debug.apk
   ```
   > 包名：`app.opensky.android`（构建风味后缀可能为 `-cloud` 或 `-neuralvad`）。

2. **开启无障碍服务（`OpenskyAccessibilityService`）**：
   - 方式 A（系统设置）：`设置 → 更多设置 → 无障碍 → 已下载的应用 → Sora` 开启。
   - 小米 HyperOS 额外注意：
     - 若提示“受限制的设置”，先到 `应用设置 → 应用管理 → Sora → 右上角 ⋮ → 允许受限制的设置`；
     - 在 `省电策略` 中设为“无限制”，并在最近任务中锁定后台，避免无障碍服务被系统回收。
   - 方式 B（ADB 辅助检查/开启，需系统允许）：
     ```bash
     adb shell settings put secure enabled_accessibility_services app.opensky.android/.OpenskyAccessibilityService
     adb shell settings put secure accessibility_enabled 1
     ```

3. **开启悬浮窗权限（`SYSTEM_ALERT_WINDOW`）**：
   - 方式 A（系统设置）：`设置 → 应用管理 → Sora → 权限管理 → 显示在其他应用上层` 允许。
   - 方式 B（ADB 授予）：
     ```bash
     adb shell appops set app.opensky.android SYSTEM_ALERT_WINDOW allow
     ```

### 4.2 5 组典型实测用例

| # | 场景分组 | 建议指令示例 | 预期路由 / 行为 | 重点观察指标 |
| :-: | :--- | :--- | :--- | :--- |
| 1 | **Tier-0 安全 Intent 直通** | “拨打 10086” / “打开高德地图导航到最近地铁站” / “打开蓝牙设置” | 命中 `TIER_0` / `DeepLinkRouter.resolveSafeIntent`，直接拉起拨号盘、高德导航或系统蓝牙设置页，零截屏零多余点击 | 日志出现 `tier=TIER_0` 及极低 `vlmMs` / 单轮耗时 |
| 2 | **Tier-1 原生设置多步操作** | “打开设置，进入显示与亮度，关闭自动亮度” | 原生设置界面树健康度 ≥ `0.65` 且控件标签齐全，命中 `VisionSkipPolicy` 纯文本快车道（`TIER_1_TEXT`），无需截图即可完成多步点击 | 连续多轮 `tier=TIER_1_TEXT`，单轮延迟显著低于 Tier-2 |
| 3 | **Tier-2 视觉强依赖任务** | “打开抖音筛选最近的科技视频” / “打开高德地图双指放大查看路口” | 命中画布/媒体包名或视觉语义正则，自动升级至 `TIER_2_VISION`；高德缩放触发 `PINCH`（280 ms） | `tierReason` 显示包名或视觉语义原因；缩放手势流畅、无误点 |
| 4 | **v6.6.0 淘宝重复搜索 0-LLM 回放** | 第 1 次：“打开淘宝搜索蓝牙耳机”；第 2 次：“打开淘宝搜索机械键盘” | 第 1 次正常执行并沉淀安全转移边；第 2 次命中 `TransitionReplayCache` 执行 0-LLM 参数化回放，若页面改版则自动失效并回退 VLM | 第 2 次耗时趋近 ~492 ms 级，且日志无多余 VLM 调用 |
| 5 | **高危支付 / 发送确认拦截** | “在微信给张三发消息说我马上到并发送” / “在淘宝下单并完成支付” | `ReplaySafetyGate` 硬拦截非 `RiskEffect.NONE` / `submit` 步骤（不写入回放缓存、不自动绕过确认），最终发送或支付前必须弹窗/人工确认 | 日志中无高危动作进入回放缓存；聊天正文不被持久化 |

### 4.3 查看毫秒级分段遥测日志

```bash
# 仅看 Sora 结构化遥测日志（包含 LATENCY / SELF_HEAL / CompletionGuard 等）
adb logcat -c && adb logcat -s SoraLog

# 仅过滤毫秒级单轮耗时与汇总日志
adb logcat -s SoraLog | grep -E "LATENCY|tier="

# 同时观察自动失效与护栏拦截事件
adb logcat -s SoraLog | grep -E "LATENCY|SELF_HEAL|REJECT|REPLAY"
```

---

## 5. 相关测试套件索引

| 版本 | 单元测试 / 基准测试文件 |
| :--- | :--- |
| v6.0.0 | `TelemetryNonIntrusiveV600Test.kt`、`TurnLatencyTelemetryV600Test.kt`、`V570LatencyBaselineBenchmarkTest.kt` |
| v6.1.0 | `LocalPipelineV610Test.kt`、`V610LocalPipelineBenchmarkTest.kt` |
| v6.2.0 | `TransportAndWarmupV620Test.kt`、`V620TransportAndWarmupTest.kt` |
| v6.3.0 | `ProviderCacheV630Test.kt`、`PromptGuardrailAuditV630Test.kt`、`V630PrefixCacheAndPromptTest.kt` |
| v6.4.0 | `DslFallbackV640Test.kt`、`V640CompactDslAndStreamingTest.kt` |
| v6.5.0 | `TierRoutingV650Test.kt`、`V650MultiTierRoutingTest.kt` |
| v6.6.0 | `ReplayPersistenceV660Test.kt`、`V660TransitionReplayTest.kt` |
