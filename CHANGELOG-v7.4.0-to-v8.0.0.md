# Sora Android AI Agent 迭代记录（v7.4.0 → v8.0.0）

- **版本跨度**：`v7.4.0`（`versionCode = 88`）→ `v8.0.0`（`versionCode = 94`）
- **基线提交**：`62bed98`（`v7.3.0`）
- **当前 HEAD**：`ae3c506`（`v8.0.0`）
- **总提交数**：7 个独立版本提交（累计 +4,673 / -100 行变更，不含大体积下载模型二进制）
- **单测基线**：`:core:test`（69 suites / 429 tests）+ `:app:testFullNeuralVadDebugUnitTest`（56 suites / 240 tests）= **125 suites / 669 tests 全绿（0 失败）**，`cloudOnly` 与 `fullNeuralVad` 双变体编译均通过。

---

## 版本总览

| 版本 | versionCode | Commit SHA | 核心主题 |
| :--- | :---: | :---: | :--- |
| **v7.4.0** | 88 | `9e58caa` | 可展开/可滚动结果浮窗、LLM 死循环自纠偏、本地计算沙盒、剪贴板/屏幕边界加固 |
| **v7.5.0** | 89 | `35972f3` | 全双工语音打断路由器、L2 选择性执行过滤、反虚假解释守卫、动作后新鲜帧同步、Strict JSON Schema |
| **v7.6.0** | 90 | `424f7aa` | SenseVoice 端侧 ASR 后处理管线、三区自适应声纹门控、零 LLM 系统快捷指令 |
| **v7.7.0** | 91 | `6e8c7fb` | StructAgent 结构化任务账本、滑动窗口情景记忆召回、上下文 Callout 避让排版 |
| **v7.8.0** | 92 | `de66169` | 无障碍断连快速失败、IME/导航栏安全避让、AudioFocus 与同步停麦、长会话内存上限与全量接线 |
| **v7.9.0** | 93 | `224b7ef` | 内嵌 `sherpa-onnx v2.0.4` AAR + `SenseVoice-Small int8` + `3D-Speaker CAM++` + `Silero VAD v5` 真实端侧引擎 |
| **v8.0.0** | 94 | `ae3c506` | 设置页端侧语音开关与声纹重置 UI、IO 后台静默预热、`arm64-v8a` 精准瘦身（APK 减重 105.7 MB） |

---

## 分版本详细变更

### v7.4.0（`9e58caa` · `versionCode = 88`）
聚焦长任务交互可读性、执行闭环容错与高风险系统边界加固：
- **可展开/可滚动完成结果浮窗**：重构 `InteractiveSheetLayer.kt` 与 `OverlayUiState.kt`，支持长总结/多步骤结果一键展开与流畅滚动阅读，不再被固定高度截断。
- **LLM 死循环自纠偏（`LoopCorrectionAdvisor.kt`）**：在 `AgentOrchestrator.kt` 检测到连续重复点击/停滞状态时，生成结构化反重复提示与替代策略建议，打破机械死循环。
- **本地计算沙盒（`LocalComputeSandbox.kt`）**：提供纯端侧确定性数学、单位换算与表格聚合计算能力，减少视觉模型算术幻觉。
- **剪贴板与动态屏幕尺寸盲区修复**：`OpenskyAccessibilityService.kt` 写入剪贴板时标记 `EXTRA_IS_SENSITIVE`，并使用 `NonCancellable` 保证任务取消/异常时仍可靠恢复或清理剪贴板；改用 `currentWindowMetrics` 动态获取屏幕边界，修复折叠屏与分屏偏移。
- **测试覆盖**：新增 `V740CompletionResultUiPolicyTest.kt`、`V740LoopCorrectionAndSandboxTest.kt`（10 文件，+1,316 / -59）。

### v7.5.0（`35972f3` · `versionCode = 89`）
吸收全双工语音交互与严格协议约束设计，打通“边执行边说话”核心逻辑：
- **全双工语音打断路由器（`FullDuplexVoiceRouter.kt`）**：将运行中接收的新语音智能分流为 `BARGE_IN_STOP`（紧急急停）、`LIVE_STEERING`（中途改口/微调）与 `CHAINED_QUEUE`（排队续接任务），并内置 `SelectiveExecutionFilter` 过滤自言自语与背景杂音。
- **反虚假解释守卫（`AntiFakeExplainGuard.kt`）**：拦截视觉模型在未实际点击/操作前就声称“已完成”或空谈步骤的偷懒响应，强制触发真实 UI 动作。
- **动作后新鲜帧同步**：`TurnObservationManager.kt` 新增 `markActionCompleted()` 与 `isPreCapturedFrameFresh()`，确保预捕获缓存帧在动作执行后立即失效，杜绝读到旧页面。
- **严格 JSON Schema 支持**：`VisionAiClient.kt` 新增 `buildStrictJsonResponseFormat()`，强化兼容端点下的结构化输出稳定性。
- **测试覆盖**：新增 `V750FreshFrameAndJsonSchemaTest.kt`、`V750QwenDiveInspiredEnginesTest.kt`（8 文件，+766 / -8）。

### v7.6.0（`424f7aa` · `versionCode = 90`）
补齐端侧语音信号净化、零摩擦声纹防误触与极速本地快捷路由：
- **端侧 ASR 文本后处理（`AsrTextPostProcessor.kt`）**：解析并剥离 SenseVoice `<|TAG|>` 情绪/事件标签，自动丢弃 `BGM`/`Laughter`/`Cough` 等纯非人声片段、日韩文幻觉乱码与常见字幕幻觉短语（如“谢谢观看”），并修正中英高频科技词同音误识别（如 Sora / GitHub / VS Code / Gemini）。
- **三区自适应声纹门控（`AdaptiveVoiceprintGate.kt`）**：免手动录声纹引导，前 2 条有效指令自动建立 L2 归一化主人声纹基线；后续按余弦相似度划分为 `OWNER`（>= 0.48，直接放行并 EMA 温和自适应）、`UNCERTAIN`（0.30–0.48，放行但要求更严格寻址校验）与 `STRANGER`（< 0.30，端侧静默拦截）。
- **零 LLM 系统快捷指令**：扩展 `LocalCommandRouter.kt`（`routeSystemShortcut`），覆盖音量、亮度、返回、主页、截图等确定性系统快捷操作，0 Token 毫秒级直达。
- **测试覆盖**：新增 `V760EdgeAudioAndShortcutsTest.kt`（5 文件，+586 / -2）。

### v7.7.0（`6e8c7fb` · `versionCode = 91`）
增强多步骤跨应用任务的记忆一致性与视觉反馈排版：
- **结构化任务账本（`StructuredTaskLedger.kt`）**：按步骤记录目标、当前状态、已验证事实与待完成子项，防止长任务中途失忆或重复执行。
- **滑动窗口情景记忆索引（`EpisodicMemoryIndex.kt`）**：对历史任务轨迹建立可检索的轻量情景记忆索引，在相似任务中按相关性召回成功路径与关键坑点。
- **上下文 Callout 避让排版**：在 `OverlayUiState.kt` 新增 `CalloutAnnotation` 与 `CalloutLayoutPolicy`，根据目标控件坐标自动计算气泡锚点与屏幕边界避让，不遮挡操作目标。
- **测试覆盖**：新增 `V770CalloutLayoutPolicyTest.kt`、`V770LedgerAndEpisodicMemoryTest.kt`（6 文件，+756 / -3）。

### v7.8.0（`de66169` · `versionCode = 92`）
长尾稳定性加固、系统音频礼让与内存边界封顶：
- **无障碍服务断连快速失败**：`OverlayService.kt` 与 `AgentOrchestrator.kt` 监听无障碍失联状态，立即安全中止循环并清晰提示恢复，避免空转耗电。
- **IME 键盘与底部导航栏安全避让**：`InteractiveSheetLayer.kt` 改用 `maxOf(imeBottom, navBarBottom)` 计算底部安全内边距，修复输入法弹出或手势导航条遮挡输入框问题。
- **音频焦点礼让与同步停麦**：`VoiceOutputManager.kt` 接入 `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`（播报时自动压低背景音乐并在结束后释放）；`GeminiLiveClient.kt` 改为同步 `activeAudioRecord?.stop()` 避免麦克风释放竞态。
- **长会话内存硬上限**：为 `TaskTraceRecorder`（60/200）、`ActionJournal`（120）与 `TaskMemory`（32）加上严格有界容量上限，杜绝长时间挂机 OOM。
- **测试覆盖**：新增 `V780LongTailHardeningTest.kt`（10 文件，+181 / -4）。

### v7.9.0（`224b7ef` · `versionCode = 93`）
联网下载官方 `sherpa-onnx` 运行时与三大端侧 ONNX 模型，打通真正零云端音频上传的端侧语音与声纹闭环：
- **官方组件与模型内嵌（`fullNeuralVad` 变体）**：
  - `app/libs/sherpa-onnx-2.0.4.aar`
  - `app/src/fullNeuralVad/assets/sora_edge_voice/sense-voice-int8/model.int8.onnx`（`228.15 MB`）+ `tokens.txt`（`0.30 MB`）
  - `app/src/fullNeuralVad/assets/sora_edge_voice/3dspeaker_campplus.onnx`（`26.97 MB`）
  - `app/src/fullNeuralVad/assets/sora_edge_voice/silero_vad.onnx`（`0.61 MB`）
  - 提交可复现下载脚本 `scripts/download_edge_voice_models.py` 并在 `.gitignore` 排除大体积二进制以保持仓库轻量。
- **真实端侧推理接线**：
  - `SileroVadEngine.kt` 升级为直接加载 `silero_vad.onnx` 驱动 `com.k2fsa.sherpa.onnx.Vad` 神经网络语音概率评估，保留 JVM/缺失资产安全降级。
  - 新增 `EdgeOfflineVoiceSpi.kt`、`SherpaEdgeOfflineVoiceEngine.kt`（支持外部覆盖目录优先 + APK Assets 零拷贝加载、SenseVoice 中文+ITN、CAM++ 声纹提取、二进制声纹持久化 `EdgeVoiceProfileStore`）以及 `cloudOnly` 无操作桩 `EdgeOfflineVoiceFactory.kt`。
  - 接入 `VoiceInputManager.kt`：待机唤醒、端侧离线优先或云端 WSS 异常时自动走端侧 SenseVoice + CAM++，噪音与陌生人声纹在端侧静默拦截，0 字节音频上传。
- **测试覆盖**：新增 `V790EdgeOfflineVoiceEngineTest.kt`（9 文件，+798 / -20）。

### v8.0.0（`ae3c506` · `versionCode = 94`）
面向真机日常使用的收口打磨版本：
- **设置页端侧语音与声纹控制 UI**：在 `MainSettingsViewModel.kt` 与 `SettingsTabScreen.kt` 新增「优先端侧离线识别」开关、端侧模型就绪状态（`端侧就绪 · SenseVoice int8 + CAM++ + Silero VAD`）、主人声纹学习/校准进度显示与「重置声纹」按钮；重置后立即删除本地声纹文件并通过 `OverlayService.ACTION_REFRESH_VOICE` 同步重置运行中的声纹门控。
- **IO 线程静默预热**：`VoiceInputManager` 在进入待机唤醒或开启端侧离线优先时后台触发 `edgeOfflineEngine.warmup()`，消除首句冷启动等待。
- **`arm64-v8a` 精准瘦身**：`app/build.gradle.kts` 为 `fullNeuralVad` 配置 `ndk { abiFilters += listOf("arm64-v8a") }`，移除未使用的 `armeabi-v7a`/`x86`/`x86_64` 原生库，APK 从 `416.44 MB` 降至 `310.70 MB`（减少 `105.74 MB`），所有 `arm64-v8a` `.so` 与 `.onnx` 保持 `STORED` 未压缩状态以兼容 16KB 页对齐与直接内存映射。
- **测试覆盖**：新增 `V800EdgeVoiceUiAndLifecycleTest.kt`（9 文件，+270 / -4）。

---

## 交付产物与校验和

| 文件名 | 大小 | SHA-256 | 说明 |
| :--- | :---: | :--- | :--- |
| `Sora-v8.0.0-fullNeuralVad-arm64-debug-apk.zip` | 215.43 MB | `dc0b85dfea1a8f3c7bac8486ce7133b394fc635c5049fc39c524e65af35eac3a` | 内含 `Sora-v8.0.0-fullNeuralVad-arm64-debug.apk`（`310.70 MB`，已内嵌 `sherpa-onnx v2.0.4` arm64 与三大 ONNX 模型） |
| `Sora-v8.0.0-clean-source.zip` | 1.89 MB | `a9701809e22c2d9dbd4cd2d758bc6badb4b602a321c3adc8dbf898c97d0566b1` | `v8.0.0` 干净源码归档（含 `scripts/download_edge_voice_models.py`） |
| `Sora-v7.4.0-to-v8.0.0-git-patches.zip` | 114.8 KB | `11ab71cce14c1a1005ed378a7e6f515f8e20bfb3d4282dff7b4f0c43b08e541b` | 含 `0001`–`0007` 按提交顺序的 `git format-patch` 系列 + 一体化合并补丁 `Sora-v7.4.0-to-v8.0.0-combined.patch` |
| `Sora-v7.4.0-to-v8.0.0-Changelog.md` | 本文件 | — | `v7.4.0`–`v8.0.0` 完整迭代记录文档 |

## 使用提示（Patch 与源码复现）
- **应用 Git Patch 到 `v7.3.0`（`62bed98`）基线**：
  ```bash
  git am patches/*.patch
  # 或单文件合并应用：
  git apply Sora-v7.4.0-to-v8.0.0-combined.patch
  ```
- **从干净源码构建全量端侧模型 APK**：
  ```bash
  python3 scripts/download_edge_voice_models.py
  ./gradlew :core:test :app:testFullNeuralVadDebugUnitTest :app:assembleFullNeuralVadDebug
  ```
- **验证边界说明**：以上测试结果均基于沙盒环境下的 L0 JVM 单元测试（125 suites / 669 tests）、双变体编译与 APK 打包完整性校验；SenseVoice 与 CAM++ 在真实手机 CPU 上的首次预热耗时、单句延迟与声纹阈值体验需在真机安装后实测。
