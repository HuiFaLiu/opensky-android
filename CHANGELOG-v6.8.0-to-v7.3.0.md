# Sora 变更日志（v6.8.0 → v7.3.0）

**日期**：2026-12-25  
**范围**：`109eead..HEAD`（含最终发布版本 `v7.3.0`）  
**构建说明**：双 flavor 配置为 `cloudOnly`（`-cloud`）与 `fullNeuralVad`（`-neuralvad`，默认），`minSdk = 26`、`targetSdk = 34`、`useLegacyPackaging = false`（16KB 页面对齐）。

---

## 版本总览

| 版本 | `versionCode` | Commit | 变更规模 | 主题 |
| --- | :---: | :---: | --- | --- |
| `v6.8.0` | 82 | `de5135e` | 17 files, +1260 / -97 | P0 止血：零自让渡仲裁、HyperOS 悬浮窗回退、Keystore AES-256-GCM 持久化、SSE/StreamGuard 收口、全字段投机回滚、SR 提示词护栏 |
| `v6.9.0` | 83 | `862cf5f` | 12 files, +795 / -161 | 真 Tier-1 零截图、Tier-0 安全 Intent 路由、语音预热与麦克风抢占恢复 |
| `v7.0.0` | 84 | `cc97cfd` | 12 files, +660 / -70 | KV-Cache 请求头/前缀/淘汰对齐、32×32 分辨率对齐与 16KB 打包验证 |
| `v7.1.0` | 85 | `bbedcb1` | 11 files, +1415 / -135 | Decode 瘦身 A/B 架构、V-Droid 短编码器与 L1 影子回放评估框架 |
| `v7.2.0` | 86 | `1b78f0f` | 9 files, +1062 / -155 | 自适应稳定等待、忙屏动画抑制、按需原地 SoM 渲染与零副作用预检 |
| `v7.3.0` | 87 | *final release commit* | 发布收口 | 最终发布版本收口与真机 `Sora-RealEval-20` 验收准备 |

---

## 分版本变更明细

### v6.8.0（`versionCode = 82`）— Commit `de5135e`
- **人机仲裁止血**：加固 `HumanPriorityArbiter`，防止 Sora 自身动作触发误让渡（zero self-yield）。
- **HyperOS 悬浮窗回退**：新增 `HyperIslandNotifier.kt`，并更新 `OverlayService.kt` 与 `OverlayWindowHost.kt`，适配 HyperOS 悬浮窗/岛屿通知回退路径。
- **回放缓存加密持久化**：更新 `ReplayCachePersistence.kt` 与 `TransitionReplayCache.kt`，使用 Keystore AES-256-GCM 持久化回放缓存。
- **流式连接收口与全字段投机回滚**：更新 `VisionAiClient.kt`、`StepExecutionPipeline.kt`、`AgentOrchestrator.kt`，收口 StreamGuard/SSE 生命周期，补齐全字段投机不匹配回滚逻辑。
- **提示词护栏与遥测**：更新 `SystemPromptComposer.kt` 与 `TurnLatencyTelemetry.kt`；补充 `V680AppP0HardeningTest.kt`、`V680P0HardeningTest.kt` 等单元测试并同步现有测试。

### v6.9.0（`versionCode = 83`）— Commit `862cf5f`
- **真 Tier-1 零截图**：`TurnObservationManager.observe()` 拆分为 Stage A（单次 A11y DFS + `TreeHealthScorer` + `VisionSkipPolicy.evaluate`）与 Stage B（视觉截图），在 `allowTextOnly = true` 时真实跳过 `takeScreenJpeg`/SoM 渲染并如实记录 `captureRawMs = 0L`。
- **Tier-0 安全 Intent 与本地快指令**：`ProtocolFirstRouter` 与 `AgentOrchestrator` 接入白名单安全 Intent（`resolveSafeIntentDecision` / `launchSafeIntent`，失败即时回退）及 `LocalCommandRouter` 确定性 0-LLM 短指令（`FastVerbKind` / `matchFastVerb`），并加入单调 `sessionEpochCounter` 守卫。
- **语音预热与麦克风抢占恢复**：`VoiceInputManager` 与 `OverlayService` 接入 `onTrailingSilencePrewarm` / `onSpeechResumedDiscardPrewarm` 回调；`AudioCaptureHub` 与 `MicHijackRecoveryTracker` 强制单一 `VOICE_RECOGNITION` `AudioRecord` 所有者与硬件 AEC/NS（不切 `MODE_IN_COMMUNICATION`），支持 Android 10+ 120 零窗抢占自动指数退避恢复及媒体感知打断阈值（`-30` vs `-44 dBFS`）。
- **传输层诚实能力声明**：清理 `AdaptiveHttpTransport.kt` 中未引用的 HTTP/3 反射死代码，如实报告 HTTP/2（OkHttp）能力。
- **测试**：新增 `V690AppWiringTest.kt`、`V690TrueZeroCaptureAndVoiceTest.kt`。

### v7.0.0（`versionCode = 84`）— Commit `cc97cfd`
- **Provider KV-Cache 对齐**：`ProviderCacheAdapter` 将 DashScope/Qwen 从 `prompt_cache_key` 切换为系统块 `cache_control: ephemeral`，解析 `prompt_tokens_details.cached_tokens` 与 Gemini `usageMetadata`，并在会话级锁定 Gemini `thinkingBudget`（使用独立的 `:recovery` 缓存桶）。
- **稳定前缀与会话键**：`VisionAiClient` 与 `SystemPromptComposer` 将 `userGoal.hashCode()` 替换为不可变会话 UUID 缓存键，会话级锁定 `enable_thinking`，将 `STATIC_CORE_SYSTEM_PROMPT` 稳定在 `1,046` 估算 tokens（高于 `1,024` KV-Cache 阈值），动态规则后置。
- **前缀淘汰策略**：`PrefixCacheSession` 与 `AgentOrchestrator` 将 `DEFAULT_SYSTEM_PROMPT_TOKENS` 提升至 `1,120`，新增 `discardPendingEphemeral()` 隔离瞬态 `noop` 探测，并在实质性回合接入 `recordTurnAndMaybeBatchEvict()`。
- **32×32 分辨率对齐与编码格式**：`TurnObservationManager` 为 `RECALL_SCREEN` 生成真实 32×32 对齐低分辨率 `thumbnailBase64`，将 `FAST`/`DETAILED`/`RECOVERY` 档位对齐至 Qwen3-VL 32×32 patch 倍数，新增可配置 `ImageEncodingFormat`（`JPEG` / `WEBP_LOSSY`）。
- **打包验证**：`app/build.gradle.kts` 升至 `versionCode = 84` / `versionName = "7.0.0"`，确认 `useLegacyPackaging = false`（16KB 页面对齐）与双 flavor APK 体积预算；新增 `V700ProviderCacheAndBuildTest.kt`、`V700KvCacheAndAlignmentTest.kt`。

### v7.1.0（`versionCode = 85`）— Commit `bbedcb1`
- **Decode 瘦身 A/B 架构**：更新 `VisionAiClient.kt`、`PrefsStore.kt`、`AgentOrchestrator.kt`、`SystemPromptComposer.kt` 与 `TurnLatencyTelemetry.kt`，支持解码输出精简与 A/B 模式切换及熔断监控。
- **V-Droid 短编码器与紧凑动作 DSL**：新增 `CandidateActionCoder.kt` 与 `CompactActionDsl.kt`，缩短动作输出表示并收敛候选动作编码。
- **L1 影子回放评估框架**：新增 `ShadowReplayEvaluator.kt`，支撑离线/影子回放评估；补充 `V710VisionSchemaAndPrefsTest.kt`、`V710DecodeAbAndCircuitBreakerTest.kt`。

### v7.2.0（`versionCode = 86`）— Commit `1b78f0f`
- **自适应稳定等待与忙屏动画抑制**：扩展 `StaleFrameGuard.kt`，并在 `TurnObservationManager.kt` 与 `OpenskyAccessibilityService.kt` 中联动动态稳定等待与忙屏动画抑制，减少无意义重采。
- **按需原地 SoM 渲染**：重构 `SoMRenderer.kt`，仅在视觉回合按需执行原地标注渲染。
- **零副作用预检**：更新 `StepExecutionPipeline.kt` 与 `AgentOrchestrator.kt`，在执行前进行零副作用预检；新增 `V720PerceptionSettleAndPrecheckTest.kt`、`V720StaleFrameAnimationSuppressionTest.kt`。

### v7.3.0（`versionCode = 87`）— Final release commit（发布收口）
- 本版本为 `v6.8.0`–`v7.3.0` 周期的最终发布收口版本（目标版本号 `versionCode = 87` / `versionName = "7.3.0"`，实际 commit hash 以最终发布提交为准）。
- 当前工作区包含 `PrefsStore.kt`、`ShizukuActionBackend.kt`、`AdaptiveHttpTransport.kt` 等最终收口改动（待统一提交并打 tag）。
- 重点交付目标：冻结核心链路变更，输出本变更日志与小米 14 / HyperOS 4.0 真机 `Sora-RealEval-20` 验收手册。

---

## 验证状态声明（严格区分 L0 与真机实测）

> **诚实性声明**：本文档及历史提交均**不**将任何离线合成公式、估算值或模拟耗时宣称为真机延迟。所有端到端耗时、首字延迟、帧稳定性与成功率指标，必须以真机 `Sora-RealEval-20` 采集到的 `SoraLog` 日志为准。

### L0 离线 JVM 单元测试验证（已记录于历史提交）
- `v6.9.0`（`862cf5f`）：纯 JVM 单元测试 **576/576 通过**（见提交说明）。
- `v7.0.0`（`cc97cfd`）：`:core` 与 `:app` 纯 JVM 单元测试 **585/585 通过**（见提交说明）。
- `v7.1.0`（`bbedcb1`）、`v7.2.0`（`1b78f0f`）：均随提交附带对应 JVM 单元测试用例（`V710*`、`V720*`），本轮文档生成按约束未执行 `./gradlew`。
- L0 覆盖范围：状态机、路由条件、KV-Cache 请求体结构与淘汰逻辑、32×32 分辨率对齐、短编码器、动画抑制与预检逻辑的确定性验证。

### 待执行真机 `Sora-RealEval-20` 实测（尚未完成）
- 以下指标**均待真机实测确认，当前无实测数值**：
  - 端到端单步延迟（含 A11y 采集、截图、SoM 渲染、网络往返、动作执行与稳定等待）
  - 真实 DashScope / Gemini KV-Cache 命中率（`cached_tokens`）
  - Tier-1 零截图与 Tier-0 安全 Intent 的真实触发占比
  - 小米 14 / HyperOS 4.0 下的悬浮窗稳定性、麦克风抢占恢复与后台保活表现
  - `Sora-RealEval-20` 20 条真机任务的一次成功率与回滚率

---

## 小米 14 / HyperOS 4.0 真机 `Sora-RealEval-20` 验收操作手册

### 1. 安装待测 APK
确认设备已开启 USB 调试并连接（`adb devices` 可见）：

```bash
adb install -r Sora-v7.3.0-fullNeuralVad-debug.apk
```

安装后在手机上手动授予以下权限（HyperOS 4.0 需特别确认）：
- 无障碍服务（Accessibility）：允许 Sora 无障碍服务
- 显示在其他应用上层（悬浮窗）与通知权限
- 麦克风权限（`VOICE_RECOGNITION` 路径）
- 电池策略建议设为「无限制」以避免评估过程中被系统杀后台

### 2. 检查系统动画缩放为 `1.0`
避免因动画倍率被修改导致稳定等待与帧超时结论失真：

```bash
adb shell settings get global window_animation_scale
adb shell settings get global transition_animation_scale
adb shell settings get global animator_duration_scale
```

预期三项输出均为 `1.0`。若非 `1.0`，可执行以下命令恢复后复查：

```bash
adb shell settings put global window_animation_scale 1.0
adb shell settings put global transition_animation_scale 1.0
adb shell settings put global animator_duration_scale 1.0
```

### 3. 清空并抓取 `SoraLog` 日志
开始执行 `Sora-RealEval-20` 用例前清空缓冲区并实时落盘：

```bash
adb logcat -c && adb logcat -v time -s SoraLog | tee sora_realeval20.log
```

全部 20 条用例执行完毕后按 `Ctrl+C` 停止采集，确认 `sora_realeval20.log` 非空。

### 4. 运行 Python 分析脚本生成报告
使用仓库内分析脚本输出 Markdown 汇总报告：

```bash
python3 tools/realeval20/analyze_soralog.py --input sora_realeval20.log --format markdown
```

> 备注：截至本文件编写时，仓库 `tools/realeval20/` 目录尚未合入，请确认最终发布提交中已包含 `tools/realeval20/analyze_soralog.py` 后执行上述命令。
