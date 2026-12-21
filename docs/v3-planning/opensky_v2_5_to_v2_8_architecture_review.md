# Opensky 浮光（`opensky-android`）综合架构审阅与重构方案（`v2.5 → v2.8`）

> **审阅范围**：全量核读 `v2.5`–`v2.8` 四个源码包（`34 → 43` 个 `.kt` 文件，`591 KB → 753 KB`）及两份技术交接文档（[v0.1→v2.4 交接文档](./handover/v0.1_to_v2.4_technical_iteration_handover.md)、[v2.5→v2.8 交接文档](./handover/v2.5_to_v2.8_technical_iteration_handover.md)）。  
> **核心结论（不客套直说）**：`:core` 的工程分层意识与问题拆解方向是正确的，但在 `v2.7–v2.8` 快速追赶 MiniSkydive 的过程中出现了严重的**「`:core` 仿真闭环先行，`:app` 真机装配半成品/断链」**现象——**多项在 Benchmark 里贡献了亮眼数据的核心特性（前缀 KV-Cache 75% 折扣、`waitForUiQuiet` 零 Token 盯屏、`VisualMemoryBuffer` 视觉回溯、思考期打断转向）在真机 `:app` 链路中实际上要么是死代码、要么被截断失效、要么存在致命竞态**。同时，**UI 交互与「人机操作优先级」存在明显产品级硬伤**，直接导致真机体感“抢控制权、看不见流式字幕、点了按钮反直觉”。

---

## 一、纵向演进与代码健康度审计（`v2.5 → v2.8` Diff）

### 1.1 版本膨胀趋势与真实结构债

| 版本 | `.kt` 文件数 | 代码总量 | 关键单文件体积变化（`v2.5 → v2.8`） |
| :--- | :---: | :---: | :--- |
| `v2.5` | 34 | 591.4 KB | `OverlayService` 104.6 KB / `AgentOrchestrator` 57.8 KB / `MainActivity` 57.4 KB |
| `v2.6` | 35 | 618.2 KB | `+UiDiff.kt`；核心大文件继续原地堆叠 |
| `v2.7` | 38 | 689.2 KB | `+PrefixCacheSession` / `StaleFrameGuard` / `VisualMemoryBuffer`；`MainActivity` +4.2 KB |
| `v2.8` | 43 | 753.1 KB | `OverlayService` **112.6 KB (2,577 行)** / `AgentOrchestrator` **67.9 KB (1,361 行)** / `MainActivity` **61.6 KB (1,262 行)** / `OpenskyAccessibilityService` **57.7 KB (1,185 行)** / `VisionAiClient` **53.6 KB (1,074 行)** |

### 1.2 重复状态源（Split-Brain State）清单

1. **五套重叠的对话/历史/帧记忆源**
   - `SessionGuard.kt:9-11, 27-47`：保留了 `history: ArrayDeque<ChatExchange>(4)` 与 `lastFrameHash`，但经全量生产代码扫描，`recordExchange`、`recentHistory`、`clearHistory`、`isFrameUnchanged`、`resetFrameHash` 在 `:app` 中 **0 处调用**（100% 历史残留死代码），且自身还保留了重复别名（`isCurrent`=`isActive`、`nextSession`=`beginSession`、`currentId`=`currentToken`）。
   - `ConversationMemory.kt`（跨任务 12 轮对话） vs `PrefixCacheSession.kt`（单任务前缀消息） vs `TaskMemory.kt`（单任务 `notes` + `ledger`） vs `AgentOrchestrator.kt:441` 的 `historyLogs: MutableList<String>`：
     - **真实冲突点**：`VisionAiClient.kt:507-511` 写了 `if (memoryContext.isNotBlank()) append(memoryContext) else if (stepHistory.isNotEmpty()) append("Done: ...")`。因为 `TaskMemory.recordTurn()` 从第 1 轮起就有内容，`memoryContext` 在第 2 轮起永远非空，导致 **`AgentOrchestrator` 每轮费力维护并传入的 `historyLogs`（`stepHistory`）从第 2 轮起根本不会被拼进 Prompt**（仅 `zoom` 漏写了 `taskMemory.recordTurn` 时偶然生效）。
2. **`ActionGuard` vs `AgentOrchestrator` 状态分散**
   - `ActionGuard` 内部维护 `stagnantStreak`、`recentStates`、`recentSignatures`，但 `AgentOrchestrator.kt:462-464` 又外部维护了 `lastTurnFailed`、`loopDetected`、`unexpectedAppExit`、`consecutiveEmptyPlans`、`appNotFoundLastTurn`、`activeZoom`、`returnedFromZoom` 等 10+ 个分散局部变量；当 `ASK_USER` 恢复时（`AgentOrchestrator.kt:726-729`）必须手动逐个重置，极易遗漏（例如 `consecutiveEmptyPlans` 在 `barge-in` 分支就没重置，直接引发 P0 提前结束 Bug）。
3. **预设配置双份定义**
   - `Protocol.kt` 与 `PrefsStore.kt` 定义了 `ProviderPreset`，但 `MainActivity.kt:88` 导入了 `ProviderPreset` 却未使用，反而在 `MainActivity.kt:95` 又另写了一套 `data class ModelPreset` 与硬编码列表。

### 1.3 确认的死代码与半接入特性（全量静态扫描核验）

| 符号 / 模块 | 位置 | 实际状态 |
| :--- | :--- | :--- |
| `waitForUiQuiet()` | `OpenskyAccessibilityService.kt:182` | **生产 0 调用**。`AgentOrchestrator.waitForUiSettle()` 仍在做轮询 `fastUiFingerprint()`，交接文档宣称的「零轮询事件等待替代 LLM WAIT」未接通。 |
| `PrefixCacheSession.accountOutgoingTurn()` | `PrefixCacheSession.kt:72` | **仅 Benchmark 调用，`:app` 0 调用**。更严重的是生产真实 KV-Cache 已被破坏（见第三节 3.3）。 |
| `SessionGuard` 对话/帧哈希方法组 | `SessionGuard.kt:5,9,27-47` | **生产 0 调用**（`recordExchange`/`recentHistory`/`isFrameUnchanged`/`resetFrameHash`/`clearHistory`）。 |
| `taobao_search:` 等 8 个私有 Scheme 分支 | `AgentOrchestrator.kt:1095-1102` | **死代码**。`v2.3` 已在 `DeepLinkRouter.kt` 禁用第三方私有 Scheme，但 `describeStep()` 残留了 8 个 App 专属分支；同时 `OpenskyAccessibilityService.kt:85-131` 仍保留 40+ 行硬编码 `APP_ALIASES`。 |
| `lastProgressCard` | `OverlayService.kt:136, 1354` | **只写不读**。 |
| `ActionGuard.recordAndCheck()` | `ActionGuard.kt:215` | **仅单测调用**。 |
| `AgentOrchestrator.runWorkflowByName()` | `AgentOrchestrator.kt:217` | **生产 0 调用**（`MainActivity` 通过 `onQuickCommand("运行工作流 ...")` 走文本路由）。 |
| `VoiceInputManager.isStandbyActive()` | `VoiceInputManager.kt:72` | **生产 0 调用**。 |

### 1.4 三大巨型文件的低风险拆解边界

原则：**按「窗口/状态机/IO」职责垂直切分，保留对外入口类作为薄协调壳，零行为破坏**。

1. **`OverlayService.kt`（2,577 行 → 拆为 5 个内聚组件，`OverlayService` 缩至 ~350 行）**
   - `OverlayWindowHost`：统一管理 `WindowManager` 窗口增删、Cutout/Insets 配置与**统一的 `captureHide` 协调器**（彻底消除 8 个散落窗口各自管理 visibility 的竞态）。
   - `DynamicIslandController`：负责 `orbView` 形态变形（`IDLE / ACTIVE_STEP / PAUSED / RESULT_TOAST`）、挖孔避让动画与顶部交互。
   - `CommandBarController`：负责展开输入栏、**实时流式字幕区 + 波形共存**、快捷菜单与历史条。
   - `OverlayCardPresenter`：统一承载执行时间轴抽屉（增加「暂停接管 / 语音补充 / 停止」）、高危审批卡、澄清卡（接入语音直答）与完成浮卡（合并冗余视觉层）。
   - `OverlayCanvasView` & `VoiceWaveView`：移出至 `app/opensky/android/ui/overlay/` 独立文件。
2. **`AgentOrchestrator.kt`（1,361 行 → 拆为 4 个模块，主循环缩至 ~380 行）**
   - `TurnObservationManager`：统一封装开屏跳过、自适应档位感知、`Paired Capture`（SoM + 控件树）、思考期后台预抓帧与 `VisualMemoryBuffer`（补齐真实缩略图）。
   - `StepExecutionPipeline`：承载 `executeStep()`、`StaleFrameGuard`、**安全流式管线化执行器**与 `UiSettleCoordinator`（融合 `ScreenMutationTracker` 事件通知）。
   - `TaskSessionState`（数据类）：收拢单次任务所有易变状态（`taskMemory`, `prefixCache`, `actionGuard`, `tierController`, `visualMemory`, `zoom`, `pendingBargeIn`, `humanYielded`），杜绝重置遗漏。
   - `StepDescriber`：剥离 `describeStep()` 纯格式化映射（清理 8 个死 Scheme 分支）。
3. **`MainActivity.kt`（1,262 行 → 拆为 4 个文件）**
   - `MainSettingsViewModel`（或 `SettingsUiState` 状态持有者）：替代 25+ 个裸 `mutableStateOf`，统一 prefs 读写与 `OverlayService` 同步，**移除冗余的「保存并同步」按钮**（改为即时生效 + 轻提示）。
   - `HomeTabScreen.kt` / `SkillsAndPrefsTabScreen.kt`（把错放在设置页的「个性化指令」归位到此 Tab）/ `ModelAndIslandSettingsTabScreen.kt`（按「模型」「语音」「灵动岛与外观」「安全」拆成 4 张轻量卡片，告别 475 行单卡瀑布）。

---

## 二、重点深挖一：流式语音链路（当前最薄弱的环节之一）

### 2.1 现有实现的天花板与硬伤剖析

1. **「伪流式」HTTP WAV 全量重传的带宽与延迟黑洞**
   - `VoiceInputManager.kt:206-226`：说话满 440ms（22 帧）后，每 640ms（32 帧）调用 `pcmOut.toByteArray()` 将**从 t=0 至今的全部音频**重新打包 44B WAV + Base64（再膨胀 33%）发 HTTP POST；说完静音 520ms 后，`line 246` **强行 cancel 正在飞行的 `incrementalAsrJob`**，然后 `line 273` **从头再发一次全量 WAV HTTP POST**。
   - **量化恶化**：一次 6 秒指令会产生 ~9 次增量 POST + 1 次终态 POST，累计上传 **~35 秒等效音频（~1.5 MB Base64 JSON）**，计费与流量放大 **5.8×**；且每次说完还要承受 `520ms 静音判定 + 400–900ms 终态 HTTP RTT = 1.0–1.5s` 的硬延迟尾巴，**永远不可能接近 MiniSkydive 的 ~320ms 手感**。
2. **三套 `AudioRecord` 协程的硬件竞争与 ABA 状态踩踏（真机必现）**
   - **遗漏释放（P0）**：`VoiceInputManager.kt:716-742` 的 `stopAndAwaitRelease()` **完全漏掉了 `bargeInJob`**，`destroy()`（`line 744`）也未调用 `stopActiveTaskBargeInMonitor()`。任务期点「⚡ Live 实时」或手动点麦克风时，`bargeInJob` 仍占着硬件 `AudioRecord`，国产 ROM（HyperOS / ColorOS 隐私音频独占策略）会直接导致新 `AudioRecord` 初始化失败或静音。
   - **无同步切换竞态（P0）**：`start()`（`lines 82-84`）调用 `stopAlwaysReadyStandby()` 和 `stopActiveTaskBargeInMonitor()` 只是 fire-and-forget 的 `job.cancel()`，**没有 `join()`**；而 `rec.read()` 是 JNI 阻塞调用，取消不会立即打断，导致新协程与旧协程重叠持有两个 `AudioRecord` 实例。
   - **经典 ABA 踩踏（P0）**：`startCloudAudioRecord()` 的 `finally`（`line 293`）无条件执行 `listening.set(false); usingCloudRecorder = false`。快速连点停止→重开时，旧协程的 `finally` 会把新协程刚置为 `true` 的 `listening` 直接清零，瞬间杀死新录音。`standbyActive`（`line 596`）与 `bargeInActive`（`line 699`）存在一模一样的 ABA 竞态。
   - **录音线程内同步阻塞 HTTP（P1）**：`startAlwaysReadyStandby()`（`line 561`）和 `startActiveTaskBargeInMonitor()`（`line 682`）在 `rec.read()` 主循环里**同步 `await` 云端 HTTP ASR**。HTTP 请求耗时 0.8–2.0s 期间无人消费 `AudioRecord` 内核环形缓冲，既导致后续音频帧丢失，又让 Barge-In 在此期间完全失聪。
3. **`isTtsSpeaking()` 软件门控 + 缺失硬件 AEC 的双输局面**
   - `VoiceInputManager.kt:645` 用 `if (isTtsSpeaking()) { reset; continue }` 粗暴丢弃全部音频——导致 **AI 正在播报结果或追问时，用户根本无法开口抢话打断**（伪全双工）。
   - 极具讽刺意味的是：**同仓库的 `GeminiLiveClient.kt:295-304` 已经正确绑定了 `AcousticEchoCanceler` + `NoiseSuppressor`**，而 `VoiceInputManager.kt` 完全没有复用！
   - 此外，`VoiceOutputManager.kt:33-53, 136` 存在 **Utterance ID 竞态**：未覆写 `onStop(utteranceId, interrupted)`，也未校验回调的 `utteranceId == currentUtteranceId`。连续触发两次 `speak()` 时，第一句的延迟 `onDone/onError` 会把第二句正在播报的 `speaking` 误置为 `false`，直接引发回声自打断。
4. **语义门控与原生识别器的隐蔽缺陷**
   - `VoiceInputManager.kt:365-376`：`nativeSpeechStartMs` 在 `onResults` / `onError` / `onBeginningOfSpeech` 里**从未重置**。从第 2 轮语音开始 `elapsed` 变成几万毫秒，完全绕过 `StreamingPartialStabilizer` 的 350ms 防抖门槛。
   - `StreamingIntentGate.kt:42-45, 84-115`：**不检查否定前缀**。用户说「不要返回上一页」或「别往下滑」，`lower.contains("返回上一页")` 照样命中并**立刻误执行 `BACK` / `SCROLL`**！
   - `BargeInController.kt:62`：`if (hasExplicitSteerCue || raw.length >= 3) -> STEER_IN_PLACE`。任务执行期麦克风常开，**旁边电视/同事随口说 3 个字（如「吃饭了吗」）就会立刻取消正在思考的 VLM 并注入垃圾转向指令**，真实办公/家庭环境可用性极差。

### 2.2 架构选型对比：WebSocket 实时流式 ASR vs 按需下载端侧 `sherpa-onnx`

| 评估维度 | 方案 A：WebSocket 全双工实时流式 ASR<br>（DashScope Paraformer/Qwen-ASR Realtime + OpenAI Realtime + Gemini Live Audio-Only） | 方案 B：按需下载轻量端侧流式 ASR<br>（`sherpa-onnx` + Zipformer/Paraformer-Streaming int8） | 推荐结论：**双轨分层（A 为主力默认，B 为可选离线/极速插件）** |
| :--- | :--- | :--- | :--- |
| **APK 体积增量** | **~0 KB**（复用现有 OkHttp WebSocket） | SO 库 + 15–25MB（模型按需下载 ~45–80MB） | **方案 A 完美契合单 APK 轻量约束** |
| **首字/增量延迟** | **150–280ms**（每 100ms 推 3200B PCM，服务端实时吐字 + 服务端端点检测） | **80–160ms**（纯端侧零 RTT，断网可用） | 方案 A 已完全追平 MiniSkydive 体感；方案 B 适合强隐私/弱网极客 |
| **带宽与计费** | **1× 音频流**（比现行 WAV 重传省 **80%+ 带宽与成本**） | **0 云端 Token / 0 流量** | 方案 A 立竿见影解决 5.8× 重复计费 |
| **中文专有名词 / App 名准确率** | **极高**（支持热词/已安装 App 列表注入） | 中等（中英混读与生僻 App 名较弱） | 对 GUI Agent 来说 App 名/实体名准确率至关重要 |
| **国产 ROM 兼容性** | **100% 免 GMS**，复用用户已有百炼/Gemini/OpenAI Key | 100% 免 GMS，但低端机后台常驻 ONNX 推理耗电/发热明显 | `v2.9` 优先落地 **方案 A**；`v3.0` 预留 `StreamingAsrEngine` 接口支持外挂 `sherpa-onnx` |

### 2.3 重构目标：单 `AudioRecord` 状态机中枢 + 硬件 AEC/NS

**核心改造：彻底消灭 3 条各自开关 `AudioRecord` 的并发协程！** 改为全局唯一的 **`AudioCaptureHub`（单例采集管道 + 消费者模式切换）**：

```mermaid
flowchart LR
    MIC["唯一 AudioRecord\nVOICE_COMMUNICATION 16kHz PCM16\n+ AcousticEchoCanceler\n+ NoiseSuppressor\n+ AudioFocus/Route 监听"] --> HUB["AudioCaptureHub\n单协程只读循环 (20ms 帧)\nAtomicReference<CaptureMode>"]
    HUB -->|IDLE_OFF| STOP["真正释放硬件麦克风"]
    HUB -->|STANDBY_WAKE| VAD1["轻量本地 VAD + 环形缓冲\n(异步派发短句唤醒)"]
    HUB -->|ACTIVE_DICTATION| WS["WebSocket 流式 ASR\n(100ms 推 3200B PCM\n实时稳定/非稳定字幕)"]
    HUB -->|TASK_BARGE_IN| VAD2["高阈值人声 VAD + AEC\n(仅命中唤醒前缀/明确停止词\n才打断，防环境音误触)"]
    HUB -->|GEMINI_LIVE| LIVE["GeminiLiveClient 上行直通"]
    TTS["VoiceOutputManager\nUSAGE_VOICE_COMMUNICATION\n+ utteranceId 精确匹配"] -.->|系统 AEC 参考回声| MIC
```

**关键工程细节**：
1. **硬件 AEC 真生效前提**：Android 硬件 `AcousticEchoCanceler` 只有在 **录音源为 `VOICE_COMMUNICATION`** 且 **播报端（`VoiceOutputManager`）的 `AudioAttributes` 也使用 `USAGE_VOICE_COMMUNICATION`（或至少在带 AEC 的音频会话路由下通过 `AudioManager` 协调）** 时，HAL 才会将 TTS 扬声器输出作为回声参考信号抵消！仅靠录音端挂 `AEC` 而 TTS 走默认 `USAGE_MEDIA`，多数国产机 AEC 不会消除 TTS 回声。同时保留「软件降敏模式」兜底（AEC 不可用机型提高 Barge-In 阈值 1.8×，但不完全堵死，允许大声喊「浮光停」抢话）。
2. **彻底消除 ABA 与释放竞态**：所有模式切换经由 `Mutex` + 单调递增 `sessionEpoch: AtomicLong` 串行化，硬件 `AudioRecord` 只在一个固定协程内按 `CaptureMode` 生命周期打开/切换消费者/关闭；**`STANDBY ↔ DICTATION ↔ BARGE_IN` 切换实现 0ms 硬件无缝交接**，不再反复 `release()`/`new AudioRecord()`！
3. **防环境音误触的 Barge-In 策略**：`TASK_BARGE_IN` 状态下，去掉 `raw.length >= 3` 的无条件打断；改为 **两级门槛**：
   - 免唤醒词直达：仅限强控制词（`停 / 停下 / 别动 / 取消 / 别点 / 等等 / 返回`）且满足较高 SNR 能量门限；
   - 任意转向句：必须以唤醒词或指令前缀开头（如「浮光，换成……」「等等，改成……」），或用户主动轻点浮光胶囊触发手动插话。
4. **`StreamingIntentGate` 修复**：加入否定前缀拦截（`别 / 不要 / 不用 / 暂停 / 取消 / don't / not`），并将「提前执行」严格限制在 **仅 `OPEN_APP`**（最可逆、收益最大、误触代价最低），移除易误触发的半句 `BACK`/`SCROLL` 抢跑。

---

## 三、重点深挖二：流式任务执行链路（当前最薄弱的环节之二）

### 3.1 现有“伪流式”与底层断链拆解

1. **SSE 只预览不执行，且 `onStepPreview` 字段残缺**
   - `VisionAiClient.kt:853-870`：`SseStreamAssembler` 虽已接入 `StreamingStepExtractor`，但构造预览 `ActionStep` 时**丢弃了 `x2, y2, w, h, durationMs, options, effect, reason`**，且 `AgentOrchestrator.kt:616` 仅用来刷新一行状态字，仍等 `planDeferred.await()` 整包结束才开始校验与执行。
   - **Gemini 链路甚至完全没开流式**：`VisionAiClient.kt:690-750` 调用的是非流式 `:generateContent`，既无 `onStreamText` 也无 `onStepPreview`，且 `lines 249, 318, 700` 仍把 `?key=$key` 拼在 URL Query 中（违背 `v2.7` 的 `x-goog-api-key` 安全修复，易泄漏至代理/网络日志）。
2. **SSE 提前 `break` 破坏 OkHttp 连接池复用**
   - `VisionAiClient.kt:680-682`：遇到 `finish_reason == "tool_calls"` 直接 `break`，随后 `resp.use` 关闭未读完 `[DONE]` 的 chunked 流。在 HTTP/1.1 下 OkHttp 会判定流未耗尽而**直接丢弃底层 TCP/TLS Socket**，导致下一轮重新走完整 TCP + TLS 握手（白白增加 150–300ms 延迟）。修复：收到 `finish_reason` 后尝试非阻塞读完剩余极短尾部（设 80ms 超时或继续读至 `[DONE]`/EOF）再归还连接。
3. **生产环境 KV-Cache 实际命中率 ≈ 0%（重大隐蔽问题）**
   - `VisionAiClient.kt:559, 715` 对传入的 `conversationHistory` 执行 `takeLast(6)`！而 `PrefixCacheSession.toConversationTurns()` 每轮产 2 条消息（user + assistant）。这意味着**第 4 轮起每轮都在头部滑动删除最旧消息**，整条前缀 Hash 每轮全部失效！
   - 更致命的是，`AgentOrchestrator.kt:968` 塞进 `prefixCache` 的是 `"T$turn pkg=$beforePkg ui=..."`（假摘要），而真正发给模型的是 `buildTurnPrompt(...)` 的完整内容；且 `turnTokens` 被写死为 `120`（导致 `12800 * 0.85` 永远触发不了压缩）。**生产中 `PrefixCacheSession` 既没真正缓存命中，也没真正压缩过一次**。

### 3.2 升级方案一：安全流式管线化执行器（Pipelined Step Executor）

并非所有动作都适合边生成边执行。必须制定**铁律级白名单与状态一致性边界**：

| 动作类型 | 允许 SSE 中段管线化派发？ | 判定理由与安全边界 |
| :--- | :---: | :--- |
| `OPEN_APP`（位于第 1 步且 `effect == none`） | **允许（极高收益）** | 启动 App 耗时 400–1200ms，与模型剩余步骤/文本生成完美重叠；且无坐标依赖。 |
| `CLICK_NUMBER` / `TAP`（仅当 `RiskClassifier.assess` 为 `NONE` 且是批内第 1 步） | **有条件允许** | 仅当 `StaleFrameGuard` 通过（零突变）+ 目标非支付/删除/发送/提交 + 未被用户触控接管。注意：**若第 1 步已触发页面跳转（包名/窗口变更），流式后续坐标步必须立刻丢弃并重观测，不得盲点！** |
| `TYPE`（紧跟在已聚焦输入框后且 `submit == false`） | **允许** | 无提交副作用，但需严格按单协程 FIFO `Channel<ActionStep>` 顺序执行，不可与第 1 步并发。 |
| `TYPE(submit=true)` / `ASK_USER` / `DONE` / `ZOOM` / `RECALL_SCREEN` / 任何 `RiskEffect != NONE` | **严禁管线化** | 必须等整包 SSE 完整解析并做最终风控/终态确认。 |

**截断 / 陈旧帧 / Barge-In 并发时的回滚与一致协议**：
- 引入单轮 **`TurnExecutionChannel(capacity = UNLIMITED)`** 与 **`executedInStream: MutableList<ActionStep>`** 账本：
  - SSE 收到完整步骤 JSON（改用统一的 `GeminiLiveClient.parseStepsArray` 单对象解析，**保留完整字段含 `effect`**）→ 经 `PipelineEligibilityGate` 判定可抢跑 → 推入串行执行队列，边下载剩余 Token 边执行第 1 步。
  - **若 SSE 中途遭遇 `finish_reason == length` 截断或网络中断**：已成功执行的步骤保留在 `executedInStream` 并照常记入 `TaskMemory` 与 `PrefixCacheSession`（**禁止回滚重放已生效的点击**，而是带着已执行事实进入下一轮重观测）。
  - **若执行第 1 步期间收到 `Barge-In` 或 `HUMAN_TOUCH`**：立即 `cancel()` SSE `Call` + 清空队列中未执行的后续步骤 + 中断当前 `waitForUiSettle`，保证 0 残留幽灵点击。
  - **延迟收益**：在常见 2–3 步组合（如 `[click_number(搜索框), type("关键词")]` 或 `[open_app("高德地图")] + spokenReply`）中，可把最后 300–700ms 的生成尾部与动作执行/App 冷启动并行折叠。

### 3.3 升级方案二：思考期事件驱动后台预抓帧 + 真 `waitForUiQuiet`

1. **接通 `waitForUiQuiet()` 替换盲轮询**：
   - 将 `AgentOrchestrator.waitForUiSettle()` 改为**事件驱动挂起**（在 `ScreenMutationTracker` 中增加 `CompletableDeferred` 或 `MutableSharedFlow<MutationEvent>`），不再每 35ms 跨 Binder 调一次 `fastUiFingerprint()`；
   - 在每轮观测前，若 `screenWatcher` 检测到过去 250ms 内持续高频 `TYPE_WINDOW_CONTENT_CHANGED`（典型加载骨架屏/进度条）且当前页可交互控件数为 0，**先调用 `waitForUiQuiet(quietMs = 280, maxWaitMs = 1200)`**，让真机真正拥有 Benchmark 第 18 项宣称的零 Token 静默等待能力。
2. **思考期增量预热（不抢主线程、零额外截屏闪烁）**：
   - VLM 思考期间，若 `screenWatcher` 收到 `TYPE_WINDOW_STATE_CHANGED`（弹窗/切页）且静默 180ms 后稳定，后台先异步预抓一份**纯无障碍控件树 + `fastUiFingerprint`（零视觉闪烁，不触发 `withOverlayHiddenForCapture`！）**，存入 `PrewarmedUiSnapshot`。
   - VLM 返回时若 `StaleFrameGuard` 拦截，可**立即复用已预热的控件树**并只补抓一张图，将拦截恢复耗时从 ~400ms 压至 ~120ms。
3. **修复真机 KV-Cache**：
   - **删除 `VisionAiClient.kt:559, 715` 的 `.takeLast(6)`**；改由 `PrefixCacheSession` 唯一管理历史裁剪（只在跨越 85% 水位时一次性压缩至 50%，其余轮次严格只追加不动头部）；
   - 将真实发送给模型的紧凑文字历史（不含大 Base64 图）稳定追加到 `PrefixCacheSession`，并接入真实 Token 估算与 `accountOutgoingTurn()`，使系统提示 + 稳定前缀突破云端 1024-token 缓存阈值。

---

## 四、UI 交互逻辑缺陷与「用户操作 vs Agent 操作」优先级重构（重点新增维度）

你明确提到对 **UI 交互设计、流式语音输出执行交互、用户与 Agent 操作优先级** 不满意——逐行读完 `OverlayService.kt`（2,577 行）与 `MainActivity.kt`（1,262 行）后，问题非常具体，几乎每一条都是真机立刻能感受到的痛点：

### 4.1 已定位的 6 个直接伤体验的 UI 交互硬伤

1. **录音时流式字幕完全看不见（严重 UX Bug）**
   - `OverlayService.kt:1214-1220`：`setListeningVisual(true)` 把 `inputField.visibility` 设为 `View.INVISIBLE`，再把 `waveView` 盖在上面；而 `onPartial`（`line 178`）把流式识别结果写进了 **不可见的 `inputField`**！用户说话时只能看一条蓝线波浪，完全看不到系统听到了什么字，更看不到是否触发了半句抢跑。
   - **修复**：录音态改为上下/左右分区——左侧/底部紧凑微声纹指示器 + 主区域**实时流式字幕文本（稳定字白色 + 未定稿字半透明青色）** + 右侧抢跑状态徽章。
2. **语音结束后麦克风按钮“变异”成重发旧指令**
   - `OverlayService.kt:186`：`onFinalCommand` 执行 `inputField.setText(text)` 后从未清空输入框。下次用户展开浮光胶囊想点右侧按钮说话时，因为 `inputField.text` 非空（`line 420`），按钮变成了白色 `↑`，**一点直接重复执行上一条语音指令**！
   - **修复**：`runAgentCommand` 派发成功后立即清空 `inputField`（同时把最近指令留在历史条，不污染当前输入框）。
3. **8 个割裂悬浮窗 + 截屏时疯狂闪烁（停止按钮在指尖消失）**
   - 当前同时管理 `canvasView`、`barContainer`、`orbView`、`ambientGlow`、`stepTimelineView`、`floatingResultView`、`approvalView`、`clarifyView` 共 **8 个独立 `WindowManager` 窗口**。
   - `OverlayService.kt:1874-1919` 的 `withOverlayHiddenForCapture` 每轮截屏（最多每轮 2 次，Gemini Live 每 1.2s 一次！）把所有悬浮层全部 `INVISIBLE` 40ms + 截屏耗时（~200ms）。真机观感是**灵动岛、氛围光、时间轴每隔 1–2 秒就闪灭一次**，而且用户伸手去点 `■` 停止按钮时经常扑空误触到底层 App！
   - 同时 `withBarHiddenIfOverlapping`（`line 1853`）漏检了 `orbView` 和 `stepTimelineView`，导致点击屏幕顶部区域时 Agent 会误点到自己的灵动岛。
   - **修复**：
     - 窗口收敛为 **3 层**：① 全屏透传层（氛围光 + 指针环 + 编号徽章合并单窗）；② 灵动岛主态/胶囊窗；③ 底部/顶部单浮卡窗（同一时刻互斥展示时间轴 / 澄清 / 审批 / 完成摘要，**彻底杜绝任务完成时 4 层提示同时轰炸**）；
     - 截屏隐藏策略：**只在目标区域重叠或开启 SoM 时隐藏悬浮条**；对位于挖孔区且不遮挡应用内容的顶部灵动岛和极细边缘氛围光，**不需要每帧隐藏闪烁**（或仅对 `barContainer` / 展开抽屉做精准隐藏，且在截屏时改为 `alpha = 0f` 保留点击区域，不让停止按钮消失！）。
4. **单手不可达的紧急停止 + 任务中无法打字插话/暂停**
   - 执行态仅在屏幕最顶端的挖孔旁显示一个 `32dp` 停止图标（6.7 寸手机单手绝对够不到）；点开时间轴也只有「收起」和「停止」，**没有「暂停接管」与「文字插话转向」入口**。
5. **`ASK_USER` 追问 / 审批期间，用户开口回答被 Barge-In 吞掉**
   - `AgentOrchestrator.kt:705-706` 朗读追问后挂起在 `askUserClarification()`，此时 `bargeInMonitor` 仍在运行。用户自然开口回答「选冰美式大杯」，结果被送进 `steerRunningTask()` → 尝试取消为 `null` 的 `activePlanJob` → **澄清卡纹丝不动继续傻等 60 秒**！
   - **修复**：为 `OverlayService` 引入「当前交互焦点状态」——当 `clarifyView` 激活时，语音输入流直连 `clarifyView` 作为语音回复并自动提交；当 `approvalView` 激活且 `requireManualTap == false` 时支持「允许/取消」语音确认，高危（`PAY`/`DELETE`）强制手动点击并播报提示。
6. **TTS 语音输出体验割裂（非流式、只播终态、打断生硬）**
   - 当前只在任务最终 `DONE` 时用 Android 原生 `TextToSpeech` 整段朗读（最多截断 180 字），多步执行过程完全静默，且 `TextToSpeech` 在部分国产 ROM 上音色机械、初始化慢。
   - **改进**：支持「轻量关键里程碑语音播报」（仅在跨 App、遇到卡点升档、等待澄清/审批、任务完成时短句播报 ≤15 字），并把 `VoiceOutputManager` 抽象为接口，支持原生 TTS + 可选云端流式 TTS（如 DashScope CosyVoice/Qwen-TTS WebSocket 流式 PCM 播放），与 `AudioCaptureHub` 共享 `USAGE_VOICE_COMMUNICATION` 实现丝滑可抢话。

### 4.2 核心架构缺失：「用户操作永远高于 Agent 操作」优先级仲裁机制

**现状痛点**：当前系统里 **Agent 拥有最高霸权**——用户在 Agent 执行途中滑动屏幕、按返回键、回桌面看微信，Agent 毫无察觉，反而通过 `StaleFrameGuard` 截屏偷窥用户新切出的私密 App，或由 `ActionGuard` 误判为 `UNEXPECTED_APP_EXIT` 强行把旧 App 拉回前台与用户抢手机！

**必须落地的通用安卓「人机优先仲裁器」（`HumanPriorityArbiter`，零 App 写死）**：

```mermaid
stateDiagram-v2
    [*] --> IDLE
    IDLE --> AGENT_RUNNING: 用户下达指令
    AGENT_RUNNING --> HUMAN_YIELDED: 检测到非 Agent 窗口期的人工交互\n(点击/滚动/输入/主动切 App/按 Home)
    AGENT_RUNNING --> PAUSED_BY_USER: 用户点「暂停」或侧边微胶囊
    HUMAN_YIELDED --> AGENT_RUNNING: 用户点「继续任务」或说「继续」\n(先同步新画面，不覆盖用户修改)
    HUMAN_YIELDED --> IDLE: 15s 未恢复自动温和挂起 / 用户点「结束」
    PAUSED_BY_USER --> AGENT_RUNNING: 恢复 / 输入转向指令
    PAUSED_BY_USER --> IDLE: 结束任务
```

**纯无障碍原生实现（免 Root、免私密 API、全 ROM 通用）**：
1. **给 Agent 自身所有操作打时间窗口标签（`AgentActionWindow`）**：
   - 在 `OpenskyAccessibilityService` 中，每次 `clickNodeDirect`、`tapNormalized`、`swipeNormalized`、`typeText`、`openAppByName`、`runSystemAction` 执行前标记 `agentActingUntilMs = now + durationMs + 450L`（`OPEN_APP` 给 `1600L`）。
2. **在 `onAccessibilityEvent()` 中增量监听人工主动事件**：
   - 在 `opensky_accessibility_config.xml` 与 `onAccessibilityEvent()` 补充监听 `TYPE_VIEW_CLICKED`、`TYPE_VIEW_SCROLLED`、`TYPE_VIEW_TEXT_CHANGED`、`TYPE_TOUCH_INTERACTION_START`；
   - **当 `AgentOrchestrator` 处于 `RUNNING`（尤其是 VLM 思考期或等待期），且 `now > agentActingUntilMs` 时**：
     - 一旦收到 `TYPE_VIEW_CLICKED` / `TYPE_VIEW_TEXT_CHANGED` / `TYPE_TOUCH_INTERACTION_START` / 主动切入非目标包名（如回到桌面或打开通讯软件）→ **立即判定为「用户手动接管（`HUMAN_TAKEOVER`）」**！
3. **接管后的铁律行为（绝不与用户抢手）**：
   - **<50ms 立即取消在途 `activePlanJob` 与待执行手势**；
   - **立即进入 `HUMAN_YIELDED`（暂停让权态）**：**禁止截屏用户当前页面（保护隐私！）**，灵动岛变为琥珀色柔和提示「你已接管 · 点此继续 / 结束」（同时在屏幕右侧中下拇指热区浮现一个极小可拖动的 `⏸ / ▶` 随手控制胶囊，方便单手一键接管或继续）；
   - 用户手动帮 Agent 搞定验证码、滑动验证、挑选商品后，轻点「继续」或说「继续」，Agent 再从当前画面无缝续跑（并自动注入 `[HUMAN_INTERVENED_RESUME]` 告知 VLM 用户已手动调整界面）。

---

## 五、底层工程质量与并发/内存风险排查

以下均为**已核实到具体文件与行号的真实隐患**：

| 严重级别 | 文件与行号 | 真实风险描述 | 修复建议 |
| :---: | :--- | :--- | :--- |
| **P0（逻辑致命）** | `AgentOrchestrator.kt:629-635, 734-765, 790` | **二次语音打断误判为「任务完成」**：`activePlanJob?.cancel()` 被 `line 632` 转为 `AiPlanResult("", emptyList())`，随后先命中 `line 734 if (plan.steps.isEmpty())` 而绕过 `line 790` 的 `pendingBargeInHint` 检查！第 1 次打断触发假提示并把 `consecutiveEmptyPlans` 置 1；第 2 次打断直接落入 `line 750` 提前宣告「任务完成」终止任务。 | 在 `line 664`（`plan.steps.isEmpty()` 之前！）最优先检查 `pendingBargeInHint` 并 `continue`，同时不再把 barge-in 取消伪装成空 plan，应返回显式 `PlanOutcome.InterruptedByBargeIn`。 |
| **P0（竞态）** | `AgentOrchestrator.kt:178-192, 613-618` | **`stopAll()` 未取消 `activePlanJob`，且流回调未校验 `sessionId`**：用户停止任务后，48s SSE 仍在后台跑，持续通过 `onStreamText`/`onStepPreview` 把刚显示的「已停止当前任务」改回 `⚡ 即将：点击 #3`。 | `stopAll()` 显式调用 `activePlanJob?.cancel()`；所有 `onStreamText`/`onStepPreview` 回调首行检查 `if (!sessionGuard.isCurrent(sessionId)) return`。 |
| **P0（资源竞态）** | `VoiceInputManager.kt:82-84, 293, 596, 699, 716-755` | **`AudioRecord` 多协程抢麦 + ABA 状态覆盖 + `stopAndAwaitRelease`/`destroy` 遗漏 `bargeInJob`**。 | 按第二节收拢为单 `AudioRecord` 的 `AudioCaptureHub` + `sessionEpoch` 代际校验。 |
| **P0（竞态）** | `OverlayService.kt:1267-1289` | **新旧 `activeTaskJob` 的 `finally` 互相踩踏**：`runAgentCommand` 取消旧 job 后不 `join()` 就立刻启动新 job 的 `startActiveTaskBargeInMonitor()`，旧 job 的 `finally { stopActiveTaskBargeInMonitor() }` 晚一步执行，直接杀掉新任务的打断监听。 | 串行化任务启动（`prevJob?.cancelAndJoin()`）或按 `taskToken` 持有 Barge-In 订阅句柄。 |
| **P1（稳定性/崩溃）** | `OpenskyAccessibilityService.kt:224-289, 436-527` | **多线程遍历无障碍树缺少节点级异常隔离**：`orderedInteractiveRoots()` 与 `walk()` 在 `Dispatchers.Default` 上频繁调 `node.getChild(i)` / `getBoundsInScreen()`，在 WebView/窗口切换瞬间极易抛 `IllegalStateException` 或 `SecurityException` 导致整轮崩溃。 | 在 `walk()` 节点访问外层加轻量 `runCatching`；切勿跨轮长期在 `cachedNodes` 强引用旧 `AccessibilityNodeInfo`（按轮清空并在 `onDestroy` 释放）。 |
| **P1（内存峰值）** | `OpenskyAccessibilityService.kt:1052-1129` | **`HardwareBuffer` 锁持过久 + 单线程 `captureExecutor` 超时死锁风险**：`result.hardwareBuffer.close()` 放在 `finally`，在 JPEG 压缩和 Base64 编码全程锁着 SurfaceFlinger 显存缓冲；且 `withTimeoutOrNull(2200L)` 超时后若单线程卡死，后续所有截屏排队饿死。 | 在 `soft = hw.copy(...)` 完成后**立即** `hw.recycle()` + `result.hardwareBuffer.close()`；`captureExecutor` 改为有界 2 线程或超时后重置。 |
| **P1（真机兼容性）** | `OpenskyAccessibilityService.kt:612-654` | **`typeText` 剪贴板回退在 Android 10+/HyperOS 下易失效且弹隐私提示**：后台读 `cm.primaryClip` 常返回 `null` 导致无法还原剪贴板；`ACTION_PASTE` 后 0ms 立刻 `target.refresh()` 在微信/WebView 异步粘贴场景下会误判失败。 | 优先尝试 `ACTION_SET_TEXT`；回退粘贴后延迟 80–120ms 再 `refresh()` 校验；明确记录是否实际拿到旧剪贴板，避免覆盖。 |
| **P1（安全与流式）** | `VisionAiClient.kt:249, 318, 700, 680-686, 745` | **Gemini 3 处 URL 泄漏 API Key**；`callGeminiNative` 读 body 不可取消且无流式；SSE 提前 `break` 导致 OkHttp 杀连接不复用。 | 全部改用 `x-goog-api-key` Header，切到 `:streamGenerateContent?alt=sse` 复用 `readSseStreamCancellable`，并对正常结束做快速尾部排空以保活连接池。 |
| **P1（回声自打断）** | `VoiceOutputManager.kt:33-53, 136-146` | **Utterance ID 未比对 + 缺 `onStop` 回调**：连播两句 TTS 时，前一句回调把当前 `speaking` 误置为 `false`。 | 维护 `@Volatile var activeUtteranceId: String?`，仅当回调 `utteranceId == activeUtteranceId` 时才重置 `speaking = false`，并覆写 `onStop`。 |

---

## 六、Benchmark 真实度与防自嗨审阅（`AgentBenchmark.kt` & `OpenskyBenchmarkTest.kt`）

当前的 20 项纯 JVM 回归测试（`100% SR`、`EffTok/Succ -41.6%`、`CacheHit 51.6%`）作为**确定性逻辑回归护栏**很有价值，但如果拿来代表真机能力，存在 **5 处明显的“防自嗨”偏差**：

1. **测的不是生产代码（最大失真）**：
   - `AgentBenchmarkRunner` 自己重写了一遍循环逻辑，而不是驱动 `AgentOrchestrator` 的可测试核心！结果导致：
     - Scenario #18 测了 `awaitLoadingSettledLocally()`，但 `:app` 里 `waitForUiQuiet()` 是死代码；
     - Scenario #14 测了 `PrefixCacheSession` 51.6% 缓存命中，但 `:app` 里 `VisionAiClient` 用 `takeLast(6)` 毁掉了真实前缀缓存；
     - Scenario #13 给 `VisualMemoryBuffer` 喂了上帝视角字符串 `visualCue = "ball_moved=Cup_B->Cup_C"`，而 `:app` 压根没存缩略图也没写 `actionSummary`；
     - Scenario #19 测了思考期打断转向，却因为 Runner 没走 `activePlanJob` 取消→`steps.isEmpty()` 路径，完美错过了 `:app` 里的二次打断误结束 P0 Bug！
2. **循环论证的 Mock Planner（为测而写）**：
   - `StuckRecoveryPlanner`（`line 915`）、`OscillationLoopPlanner`（`line 1218`）、`UnexpectedAppExitPlanner`（`line 1308`）都硬编码了 `if (req.profile.tier == RECOVERY) { 立刻给正确答案 } else { 故意死循环/WAIT }`。这只证明了“条件满足时会切档位”，不代表真实 VLM 升档后就能破局。
3. **人为拉大延迟对比差距**：
   - `AgentBenchmark.kt:318` 对 baseline 手动硬加 `+950ms` 延迟，却只给 adaptive 算 `+60ms`——完全忽略了现有免 GMS 增量 WAV 重传在真机上实际要花 `440ms + 640ms + HTTP RTT ≈ 1.2s` 才能吐出稳定字。
4. **KV-Cache 计费模型过于乐观**：
   - 忽略了云端厂商（OpenAI / DashScope / DeepSeek）的**最小前缀缓存门槛（通常 ≥ 1024 tokens）**，在第 2 轮只有 240+200=440 tokens 时就按 75% 折扣计费。

### 建议立刻补充的 5 个高价值对抗性边界用例

1. **连续两次思考期 Barge-In + 中途截断叠加**：验证第 1 次与第 2 次打断都不会触发 `steps.isEmpty()` 误判完成，且第 2 次转向后正确完成新目标（**直接锁定 `AgentOrchestrator` 真实状态机，而非重写 Runner**）。
2. **多步 SSE 流式管线化中途 `finish_reason=length` / 断网**：第 1 步已在流中执行生效、第 2 步 JSON 截断，验证已执行步不重复执行、未闭合步不乱点、下一轮基于新界面正确续接。
3. **半句抢跑误触发 + 否定语境对抗**：输入 `["帮我打开高德", "帮我打开高德地图不要返回上一页", "别往下滑"]` 与错误 App 名双帧抖动，验证否定句 0 误触，且即便抢跑误开也能被 `StaleFrameGuard`/转向纠正。
4. **执行期用户手动接管（Human-First Priority）**：模拟 Agent 正在思考或点击前，人类手动切到微信或手动点过验证码页，验证 Agent 在 50ms 内让权挂起、**0 次截屏用户私密页**、点击继续后无缝衔接。
5. **弱网 429/503 + 超时 + 异步弹窗三连击**：验证重试次数边界、SSE 取消无连接泄漏、以及弹窗拦截后不触发 `ActionGuard` 假震荡。

### 真机实测验收 KPI 建议（以真实手机录屏 + 日志埋点为准）

| 指标 | 定义 | `v2.9` 验收红线 | `v3.0.0` 目标 |
| :--- | :--- | :---: | :---: |
| **语音端到端首字延迟（TTFT-ASR）** | 开口说话 → 灵动岛/输入栏可见首个有效字 | ≤ 380 ms | ≤ 250 ms |
| **语音说完到首步执行延迟** | 句尾停顿 → 首个动作派发（含提前行动） | ≤ 850 ms | ≤ 500 ms |
| **单步 VLM 端到端耗时（P50 / P90）** | 观测完成 → 首个动作开始执行 | ≤ 1.3s / 2.6s | ≤ 0.9s / 1.8s |
| **人工接管让权响应时间** | 用户触控/切 App → Agent 停止一切动作与截屏 | **≤ 80 ms** | **≤ 50 ms** |
| **真实云端 KV-Cache 命中率** | 读取 API 返回 `usage.prompt_tokens_details.cached_tokens` | ≥ 35%（≥5步任务） | ≥ 55% |
| **真机 20 任务无拟合盲测 SR** | 跨 8+ 常见国产 App（购物/导航/系统设置/文档/社交通用任务） | ≥ 75% | ≥ 85% |
| **连续 10 轮任务峰值内存 / 崩溃率** | Android Profiler PSS + 0 麦克风死锁 / 0 OOM | PSS < 180MB / 0 Crash | PSS < 150MB / 0 Crash |

---

## 七、`v2.9 → v3.0.0` 收官重构路线图（可直接进入编码）

### 第一轮：`v2.9.0-human-first-stream`（止血 P0 + 人机优先 + 真流式语音 + UI 交互重构）

| 优先级 | 改动项 | 预期收益 | 核心改动文件 |
| :---: | :--- | :--- | :--- |
| **P0** | **修复 4 个生产 P0 并发/逻辑 Bug**：① 二次 Barge-In 误判完成；② `stopAll()` 未取消 `activePlanJob` 及回调漏校验 `sessionId`；③ `runAgentCommand` 串行化 `cancelAndJoin` 防旧 `finally` 杀新监听；④ `VoiceOutputManager` 补全 `utteranceId` 比对与 `onStop` | 彻底消除假完成、停后幽灵状态、连点崩溃与回声误判 | `AgentOrchestrator.kt`, `OverlayService.kt`, `VoiceOutputManager.kt` |
| **P0** | **落地「用户操作优先」仲裁机制（`HumanPriorityArbiter`）**：无障碍事件增加人工触控/切页检测 + `AgentActionWindow` 标注 + 自动进入 `HUMAN_YIELDED` 挂起禁截屏 + 拇指区单手接管/继续微胶囊 | 彻底告别“Agent 和人抢手机”、保护切出时的隐私、单手随时可控 | 新增 `:core/HumanPriorityArbiter.kt`; 修改 `OpenskyAccessibilityService.kt`, `opensky_accessibility_config.xml`, `AgentOrchestrator.kt`, `OverlayService.kt` |
| **P0** | **真流式语音底座重构（`AudioCaptureHub` + WebSocket Realtime ASR + 硬件 AEC）**：单 `AudioRecord` 状态机替代 3 条抢麦协程；接入 DashScope Realtime / OpenAI Realtime WebSocket（100ms PCM 推流，HTTP WAV 退居兜底）；统一 `VOICE_COMMUNICATION` + `AEC`/`NS`；收紧 `BargeInController` 防环境音误触；`StreamingIntentGate` 加否定词拦截 | 语音流量/成本降 **80%**、首字延迟压至 **~250ms**、0 抢麦死锁、支持真抢话打断且办公环境 0 误触 | 新增 `AudioCaptureHub.kt`, `StreamingAsrClient.kt`; 重构 `VoiceInputManager.kt`, `VoiceOutputManager.kt`, `BargeInController.kt`, `StreamingIntentGate.kt` |
| **P1** | **UI 交互重做与 `OverlayService` 拆解**：修复录音字幕不可见、语音后清空输入框、合并 8 窗口为 3 层、解决截屏闪灭（停止按钮不消失）、`ASK_USER`/审批支持语音直答、时间轴加「暂停接管 / 语音补充」 | 真机交互质感跃升一个台阶，`OverlayService.kt` 从 2,577 行瘦身至 ~350 行 | 拆出 `OverlayWindowHost.kt`, `DynamicIslandController.kt`, `CommandBarController.kt`, `OverlayCardPresenter.kt`, `OverlayCanvasView.kt`, `VoiceWaveView.kt` |

### 第二轮：`v3.0.0-true-pipeline`（真管线化执行 + 真 KV-Cache + 架构收敛 + 真机验收）

| 优先级 | 改动项 | 预期收益 | 核心改动文件 |
| :---: | :--- | :--- | :--- |
| **P0** | **修通真实生产 KV-Cache 与 Gemini 流式**：移除 `VisionAiClient` 的 `.takeLast(6)`，打通 `PrefixCacheSession` 真实追加历史与 Token 计费统计（读取服务端 `cached_tokens`）；Gemini 切 `:streamGenerateContent?alt=sse` 并全面清除 URL `?key=`；SSE 正常收尾排空保活连接池 | 真实云端缓存命中率从 ~0% 提升至 **40%–60%**，连续轮次省 150–300ms 建连开销 | `VisionAiClient.kt`, `PrefixCacheSession.kt`, `AgentOrchestrator.kt` |
| **P1** | **安全流式管线化执行 + 思考期预抓帧 + 接通 `waitForUiQuiet()`**：统一 `SseStreamAssembler` 完整步骤解析，对安全第 1 步（`OPEN_APP` / 无风险 `CLICK_NUMBER` / 非提交 `TYPE`）边收 SSE 边串行派发；思考期窗口变更自动异步预热控件树；事件驱动 `waitForUiSettle` + 加载态 `waitForUiQuiet`；`VisualMemoryBuffer` 真正存入轻缩略图与 `actionSummary` | 端到端单步延迟再降 **25%–35%**，消除盲轮询 IPC 开销，视觉回溯真机可用 | 拆出 `TurnObservationManager.kt`, `StepExecutionPipeline.kt`, `TaskSessionState.kt`; 修改 `OpenskyAccessibilityService.kt`, `ScreenMutationTracker.kt`, `VisualMemoryBuffer.kt` |
| **P1** | **清理全部死代码 + 重构 `MainActivity` + 升级抗自嗨 Benchmark**：删除 `SessionGuard` 废弃历史、`historyLogs`、8 个死 Scheme 分支、`lastProgressCard`；将 `MainActivity` 拆为 3 Tab 文件 + StateHolder（去掉冗余保存按钮，把偏好归位到 Tab 1）；让 Benchmark 驱动真实核心状态机并补齐 5 项对抗用例 | 零死代码、配置体验清晰、Benchmark 结果与真机行为严格一致 | `SessionGuard.kt`, `MainActivity.kt`（拆 4 文件）, `AgentBenchmark.kt`, `OpenskyBenchmarkTest.kt` |
| **P2** | **可选离线极速语音插件（`sherpa-onnx` 按需下载接口）与流式云端 TTS 播报**：定义 `StreamingAsrEngine` / `StreamingTtsEngine` SPI，核心 APK 零增重，供离线/隐私场景扩展 | 兼顾零体积增量与极致离线低延迟扩展性 | 新增 `StreamingVoiceSpi.kt`（预留插件化加载点） |
