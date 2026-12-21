# Opensky 浮光（`opensky-android`）v2.9 → v3.0.0 推进进度看板

> **最后更新**：2026-12-21  
> **当前阶段**：`Stage 0 — 架构调研与方案定稿已完成，待启动 v2.9.0 编码`  
> **当前代码基线**：`main` 分支（已顺序归档 `v2.5.0 → v2.6.0 → v2.7.0 → v2.8.0`，尚未开始代码改造）  
> **总设计蓝图**：[opensky_v3_0_master_blueprint.md](./opensky_v3_0_master_blueprint.md)  
> **历史审阅基线**：[opensky_v2_5_to_v2_8_architecture_review.md](./opensky_v2_5_to_v2_8_architecture_review.md)

---

## 1. 已拍板的核心架构决策（ADR）

以下 3 项关键工程决策已确认，后续所有迭代严格按此执行：

| 决策编号 | 议题 | 最终拍板结论 |
| :---: | :--- | :--- |
| **ADR-01** | **APK 构建风味与 16KB 页对齐体积策略** | 严格启用 `packaging.jniLibs.useLegacyPackaging = false`（满足 Android 15/16 16KB 页对齐）：<br>• **`v2.9.0`** 保持轻量零增重底座（纯 Kotlin 能量/ZCR VAD + OkHttp WSS 流式 ASR，Release APK **≤ 12 MB**）；<br>• **`v3.0.0`** 提供双构建风味：`cloudOnly`（**≤ 12 MB**）与 `fullNeuralVad`（内置 `arm64-v8a` `sherpa-onnx` + `silero_vad.onnx`，16KB 未压缩对齐总计 **≤ 34 MB**）；<br>• **`v3.1.0`** 离线流式 ASR 权重按需下载至 `getExternalFilesDir(null)`（APK +0 MB，空闲 90s 自动 `release()`）。 |
| **ADR-02** | **Android 工具链与 API 36 升级节奏** | 分两阶段平滑迁移，避免阻断止血：<br>• **`v2.9.0`** 维持现有 `AGP 8.4.2 / Kotlin 1.9.24 / compileSdk 34`，专注 P0 缺陷修复、3 层零闪烁 UI、人机优先仲裁与 WSS 流式语音；<br>• **`v3.0.0`** 统一升级至 `AGP ≥ 8.9.0 / Gradle ≥ 8.9 / Kotlin 2.0+ (Compose Plugin) / compileSdk & targetSdk 36`，解锁 Android 16 原生 `Notification.ProgressStyle` 实时动态（`FLAG_PROMOTED_ONGOING`）。 |
| **ADR-03** | **Git 仓库演进与分支策略** | `main` 分支完整保留 `v2.5.0 → v2.6.0 → v2.7.0 → v2.8.0` 连续提交历史与版本 Tag，并托管本规划目录 `docs/v3-planning/`；正式编码阶段基于 `main` 拉出 `feat/v2.9-human-first-stream` 分支推进，不直接污染 `main`。 |

---

## 2. 总体里程碑进度

| 阶段 | 目标与范围 | 状态 | 关键产物 / 分支 |
| :--- | :--- | :---: | :--- |
| **Stage 0：基线归档与 v3.0 方案定稿** | 推送 `v2.5→v2.8` 历史至 GitHub；完成代码深度审计、4 路多视角行业/论文/系谱/UX 调研、v3.0 总蓝图与 Android 系统对抗终审 | **✅ 已完成** | `main` (`v2.5.0`..`v2.8.0` Tags) + `docs/v3-planning/` |
| **Stage 1：`v2.9.0-human-first-stream`** | 关闭全部 v2.8 P0 竞态/假完成缺陷；落地「用户操作永远优先」仲裁；单麦中枢 + WSS 流式 ASR + AEC 自动降级；3 层零闪烁 UI 与 `OverlayService` 拆解 | **⬜ 待启动** | `feat/v2.9-human-first-stream`（待创建） |
| **Stage 2：`v3.0.0-true-pipeline`** | 升级 AGP 8.9+/Kotlin 2.0+/API 36 + Live Updates；`StreamGuard` 真流式管线化执行；真生产 KV-Cache + 视觉缩略图；混合感知 + `waitForUiQuiet`；双风味 `Silero VAD`；`MainActivity` 重构与 7 项对抗基准 | **⬜ 未开始** | `feat/v3.0-true-pipeline`（规划中） |
| **Stage 3：`v3.1.0-protocol-evolution`** | 离线流式 ASR 按需下载包；通用用户自配 MCP Client 快车道；可选 Tier-2 Shizuku `ActionBackend`；跨任务在线 Tips/Shortcuts 演化 | **⬜ 未开始** | `feat/v3.1-protocol-evolution`（规划中） |

---

## 3. Stage 1（`v2.9.0-human-first-stream`）任务拆解清单

> 供协作者认领（保持 `AGP 8.4.2 / Kotlin 1.9.24 / compileSdk 34`）。详细接口与设计见蓝图对应章节。

### 3.1 P0 生产缺陷止血（对应审计报告 `B-01..B-08`）
- [ ] **修复二次语音打断误判「任务完成」**（`AgentOrchestrator.kt`：将 `pendingBargeInHint` 提前至 `steps.isEmpty()` 之前并改为显式 `PlanOutcome.InterruptedByBargeIn`）— *Owner: 待认领*
- [ ] **修复 `stopAll()` 未取消 `activePlanJob` 与流回调漏校验 `sessionId`**（`AgentOrchestrator.kt`）— *Owner: 待认领*
- [ ] **修复 `runAgentCommand` 串行化竞态**（`OverlayService.kt`：改为 `cancelAndJoin` + `taskToken` 防旧 `finally` 误杀新监听）— *Owner: 待认领*
- [ ] **修复 `VoiceOutputManager` Utterance ID 竞态与 `onStop` 缺失**（`VoiceOutputManager.kt`）— *Owner: 待认领*
- [ ] **清理 Gemini 3 处 URL `?key=` 泄漏并统一改用 `x-goog-api-key` Header**（`VisionAiClient.kt`）— *Owner: 待认领*
- [ ] **修复 `OpenskyAccessibilityService` 多线程节点遍历异常隔离、`HardwareBuffer` 提前释放与粘贴异步校验**（`OpenskyAccessibilityService.kt`）— *Owner: 待认领*

### 3.2 「用户操作永远优先」人机仲裁（蓝图 §4）
- [ ] **实现 `:core/HumanPriorityArbiter.kt`**（`epochId` 锁、4 信号融合、禁止使用 `FLAG_REQUEST_TOUCH_EXPLORATION_MODE`、`onOwnOverlayTouchDown` 单帧防自干扰）— *Owner: 待认领*
- [ ] **接入 `AgentActionLease` 与无障碍人工交互事件监听**（`OpenskyAccessibilityService.kt` + `opensky_accessibility_config.xml`）— *Owner: 待认领*
- [ ] **落地 0ms 隐私/安全壁垒全清窗（`FLAG_WINDOW_IS_OBSCURED == 0` 且 `FLAG_WINDOW_IS_PARTIALLY_OBSCURED == 0`）**与 `[HUMAN_INTERVENED_RESUME]` 恢复同步 — *Owner: 待认领*
- [ ] **落地豆包/SAEP 2026 风险优雅降级**（`<20ms` `FLAG_SECURE` / `accessibilityDataSensitive` / 连续 2 次静默丢弃点击 → 立即交权人工）— *Owner: 待认领*

### 3.3 全双工真流式语音底座（蓝图 §5）
- [ ] **实现单麦状态机中枢 `AudioCaptureHub.kt`**（合并 3 套 `AudioRecord` 协程、API 29+ `isClientSilenced()` + 120 零帧抢麦自动重开、`DUPLEX_AEC` ↔ `MEDIA_SAFE` 运行时回声泄漏自动降级、两阶段 `FOREGROUND_SERVICE_MICROPHONE` 提权）— *Owner: 待认领*
- [ ] **实现 `StreamingAsrClient.kt`（纯 OkHttp WSS）**：优先接入 DashScope `fun-asr-realtime` 与 OpenAI Realtime，保留原 HTTP WAV 作为无 WSS 兜底 — *Owner: 待认领*
- [ ] **加固 `StreamingIntentGate`（否定前缀拦截，仅保留安全 `OPEN_APP` 抢跑）与 `BargeInController`（取消 `len >= 3` 无条件打断，改为强控制词 + 唤醒前缀两级门槛）** — *Owner: 待认领*
- [ ] **落地 `VoiceFocusRouter`**：支持 `ASK_USER` 语音直答自动提交、低危审批语音确认与高危（`PAY`/`DELETE`）强制手动点击 — *Owner: 待认领*

### 3.4 3 层零闪烁悬浮 UI 与 `OverlayService` 拆解（蓝图 §3）
- [ ] **拆解 2,577 行 `OverlayService.kt`**：抽离 `OverlayWindowHost`、`DynamicIslandController`、`CommandBarController`、`OverlayCardPresenter`、`OverlayCanvasView`、`VoiceWaveView` — *Owner: 待认领*
- [ ] **收拢 8 窗为 3 层**：`L1 AmbientCanvasLayer`（优先 `TYPE_ACCESSIBILITY_OVERLAY`，兜底 `alpha ≤ 0.78f` 防 Android 12+ `BLOCK_UNTRUSTED_TOUCHES`）+ `L2 ControlAnchorLayer`（顶岛 + 65% 高度单手拇指微胶囊）+ `L3 InteractiveSheetLayer`（互斥底部浮卡）— *Owner: 待认领*
- [ ] **实现零闪烁抓屏策略**：API 34+ `takeScreenshotOfWindow` 零隐藏抓屏 + API 30–33 `alpha = 0f` 保留点击热区 + `dispatchGesture` 临时透传 `alpha=0f + FLAG_NOT_TOUCHABLE` + API 分级限频（API 33+ `350ms` / API 30–32 `1050ms`）— *Owner: 待认领*
- [ ] **修复录音 UX 硬伤**：双色实时流式字幕（稳定白字 + 未定稿青字）与声纹共存、语音派发后立即清空输入框、时间轴增加「暂停接管 / 语音或文字插话 / 停止」— *Owner: 待认领*

---

## 4. Stage 2（`v3.0.0-true-pipeline`）任务拆解清单

- [ ] **工具链升级**：`AGP ≥ 8.9.0` + `Gradle ≥ 8.9` + `Kotlin 2.0+` + Compose Compiler Plugin + `compileSdk = 36` / `targetSdk = 36`；接入 Android 16 `Notification.ProgressStyle` + `FLAG_PROMOTED_ONGOING` 双岛联动 — *Owner: 待认领*
- [ ] **打通真生产 KV-Cache（`PrefixCacheSession v3`）**：删除 `VisionAiClient` 的 `.takeLast(6)`、实施 Strict Append-Only 文本轨迹 + 尾部瞬态图像槽、瞬态 `noop` 探针不入库、`[INTERRUPTED_BY_USER]` 无损提交、接入真实 `cached_tokens` 遥测；Gemini 切换 `:streamGenerateContent?alt=sse`；修复 SSE 提前 `break` 杀连接池问题 — *Owner: 待认领*
- [ ] **安全流式管线化执行器（`StreamGuard (attempt, offset)`）**：完善 `SseStreamAssembler` 全字段步骤解析，允许安全第 1 步（`OPEN_APP` / 无风险 `CLICK_NUMBER` / 非提交 `TYPE`）边吐边执行，页跳/包变自动丢弃后续流式坐标步 — *Owner: 待认领*
- [ ] **混合感知与事件驱动盯屏**：Tree Health Score 自动升档 + 繁忙动画屏抑制 + 接通死代码 `waitForUiQuiet()` + 思考期窗口稳定后异步预抓控件树 + `VisualMemoryBuffer` 真正存入轻缩略图 — *Owner: 待认领*
- [ ] **双构建风味落地**：配置 `cloudOnly`（≤ 12 MB）与 `fullNeuralVad`（`arm64-v8a` `sherpa-onnx` + `Silero VAD` ≤ 34 MB，16KB 页对齐校验）— *Owner: 待认领*
- [ ] **重构 `MainActivity.kt` & 清理全部死代码**：拆为 3 Tab + `MainSettingsViewModel`，移除冗余保存按钮、合并 `ModelPreset`/`ProviderPreset`、新增实时遥测诊断条；清除 `SessionGuard` 废弃历史、`historyLogs`、8 个死 Scheme 分支与 40+ 行 `APP_ALIASES` — *Owner: 待认领*
- [ ] **升级防自嗨基准套件**：让 Benchmark 直接驱动真实核心状态机，新增 7 项对抗用例（`Adv-01..Adv-07`）— *Owner: 待认领*

---

## 5. Stage 3（`v3.1.0-protocol-evolution`）前瞻清单

- [ ] 离线流式 ASR 模型按需下载器（`streaming-zipformer-zh-14M` ~25 MB / `paraformer-bilingual` ~226 MB，`getExternalFilesDir(null)` + 90s 空闲释放）
- [ ] 通用协议快车道：用户自配 MCP Client + 标准 Android Intent + Android 16 `AppFunctions` 适配层
- [ ] 可选 Tier-2 Shizuku `ActionBackend`（免无障碍回收、无障碍受限机型增强输入）
- [ ] 零硬编码跨任务 Tips 与前置条件校验 Shortcuts 在线演化

---

## 6. 真机验收红线（QA Release Gates）

| 验收指标 | `v2.9.0` 红线 | `v3.0.0` 目标 | 验证方式 |
| :--- | :---: | :---: | :--- |
| **WSS 流式 ASR 首字延迟（TTFT）** | ≤ 380 ms | ≤ 250 ms | 真机日志埋点（HyperOS / ColorOS） |
| **人类触控/切屏让权响应** | ≤ 80 ms | **≤ 50 ms** | 屏幕录制帧级测量 + 0 私密页截屏 |
| **支付/银行接管遮挡校验** | `OBSCURED == 0` | `OBSCURED == 0` 且 `PARTIALLY_OBSCURED == 0` | 实测支付宝/银行安全控件可正常点击 |
| **单步 VLM 端到端耗时（P50 / P90）** | ≤ 1.3s / 2.6s | ≤ 0.9s / 1.8s | 20 任务真机无拟合盲测 |
| **真实云端 KV-Cache 命中率（≥5步）** | ≥ 35% | ≥ 55% | 读取 API 返回 `cached_tokens` |
| **Release APK 体积（16KB 对齐）** | `cloudOnly` ≤ 12 MB | `cloudOnly` ≤ 12 MB / `fullNeuralVad` ≤ 34 MB | `./gradlew assembleRelease` + `zipalign` |
| **20 任务跨 App 盲测成功率（SR）** | ≥ 75% | ≥ 85% | 覆盖购物/导航/系统设置/文档/社交通用场景 |
| **稳定性与内存** | 0 抢麦死锁 / 0 Crash | PSS < 150 MB / 连续 10 轮 0 Crash | Android Profiler + LeakCanary |

---

## 7. 变更日志（Progress Log）

- **2026-12-21**：完成 `v2.5.0 → v2.8.0` GitHub 历史归档与 Tag 标记；完成 `v2.5→v2.8` 全量源码审阅、4 路多视角调研与 `v3.0` 总蓝图终审签核；确认 ADR-01 / ADR-02 / ADR-03 并建立 `docs/v3-planning/` 协作者共享文档包。
