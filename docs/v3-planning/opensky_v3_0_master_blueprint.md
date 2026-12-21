# Opensky 浮光（`opensky-android`）v3.0 总架构蓝图（Master Blueprint）

> **文档状态**：定稿待审（v3.0 Architecture Master Specification）  
> **目标形态**：纯 Kotlin 单 APK 原生 Android 多模态 GUI Agent（`app.opensky.android` + `:core`），默认 **100% 零 Root / 零 PC ADB / 零 GMS**，全面适配 **HyperOS / HarmonyOS（AOSP 兼容层）/ ColorOS / OriginOS**，严格遵循 **零按 App 硬编码（Zero Per-App Hardcoding）** 原则。  
> **基线依据**：深度综合 `v2.5→v2.8` 代码审计报告（[opensky_v2_5_to_v2_8_architecture_review.md](./opensky_v2_5_to_v2_8_architecture_review.md)）及四份 2025–2026 专项调研报告：全双工流式系谱（[skydive_lineage.md](./research/skydive_lineage.md)）、OEM/超级 App 攻防与协议生态（[oem_app_agents.md](./research/oem_app_agents.md)）、前沿论文与开源真机踩坑（[papers_oss.md](./research/papers_oss.md)）、消费级 UI 与人机优先交互规范（[ux_interaction_spec.md](./research/ux_interaction_spec.md)）。

---

## 0. 执行摘要与四大不可妥协工程铁律

`v2.8`（43 个 `.kt` 文件 / 753.1 KB / Debug APK 18.01 MB）已具备 `:core` 逻辑分层意识，但在快速追赶全双工流式范式的过程中出现了严重的**「`:core` 仿真闭环先行，`:app` 真机装配断链」**问题——前缀 KV-Cache 因 `.takeLast(6)` 生产命中率接近 0%，`waitForUiQuiet()` 为生产死代码，语音仍停留在 5.8× 流量放大的累计 WAV HTTP 重传与三协程抢麦竞态，悬浮窗 8 窗割裂且截屏闪烁，且缺失「用户操作永远优先」机制。

**Opensky 浮光 v3.0 的核心定调**：打造**「L2 辅助驾驶级」原生 Android 人机协同 Agent**——不是与用户和超级 App 对抗的暴力点屏脚本，而是**协议优先（Intent/MCP）、混合感知（无障碍树+按需视觉）、安全流式管线化执行、真全双工语音可抢话、人类触控 `<50ms` 绝对让权**的轻量化单 APK 系统。

### 0.1 四大不可妥协铁律（Hard Invariants）
1. **纯 Kotlin 单 APK 原生架构**：严禁 Python 后端、Electron 壳或 PC ADB 桥接；默认 100% 零 Root（`AccessibilityService` + `SYSTEM_ALERT_WINDOW`）；Shizuku 仅作为严格可选的 Tier-2 极客增强后端。遵循 Android 15/16 **16KB 页对齐**硬要求（`packaging.jniLibs.useLegacyPackaging = false`，`.so` 不压缩存储）：`cloudOnly` 极简风味 Release APK 硬上限 **≤ 12 MB**；含 `sherpa-onnx` (`arm64-v8a`) + `Silero VAD` 的 `fullNeuralVad` 默认 Release APK 硬上限 **≤ 34 MB**（对比 `MiniSkydive-Android.apk` 263.4 MB 仍小近 **8×**）。
2. **零 GMS 国产 ROM 全兼容**：不依赖 Google Play Services、`SpeechRecognizer` GMS 实现或海外必连通道；原生支持大陆直连低延迟 WebSocket ASR/VLM（DashScope / DeepSeek / 自托管 OpenAI 兼容端点）及 Android 14–16 受限制设置与保活引导；明确声明对纯血 HarmonyOS NEXT 的平台边界（仅支持 AOSP 兼容层 / HarmonyOS 4.x）。
3. **延迟、成功率与 Token 成本三角平衡**：绝不为省 Token 盲目牺牲任务成功率（SR），也不为追赶 1fps 连续视频流烧穿账单（Gemini Live 连续共享 $3.08/hr vs 按需前缀缓存 VLM $0.02–$0.20/hr）。
4. **严格零按 App 硬编码（Zero Per-App Hardcoding）**：彻底清除 `v2.8` 遗留的 8 个私有 Scheme 分支（`taobao_search:` 等）与 `OpenskyAccessibilityService.kt:85-131` 中 40+ 行硬编码 `APP_ALIASES`；所有感知、规划、风控降级、快捷宏演化与协议调用均基于通用 Android 机制与用户自定义配置。

### 0.2 四大跨调研核心权衡的终局裁决（Trade-Off Resolutions）

| 核心技术权衡 | 调研冲突点 | v3.0 终局架构裁决 |
| :--- | :--- | :--- |
| **1. AudioSource & 硬件 AEC 权衡** | `VOICE_COMMUNICATION` + `USAGE_VOICE_COMMUNICATION` 可触发部分 HAL 硬件 AEC，但切 `MODE_IN_COMMUNICATION` 会破坏外放媒体音量/误切听筒；而在 `MODE_NORMAL` 下部分 OEM HAL 的 DSP 回声参考并未真正耦合，且 `USAGE_VOICE_COMMUNICATION` 走 `STREAM_VOICE_CALL` 音量总线 | **严禁调用 `audioManager.mode = MODE_IN_COMMUNICATION`！** `AudioCaptureHub` 采用**双配置自适应 + 运行时回声泄漏自动降级**：无外放媒体且需播报时优先尝试 `DUPLEX_AEC`（`VOICE_COMMUNICATION` 录音 + `AEC/NS` + TTS `USAGE_VOICE_COMMUNICATION`）；同时运行**回声泄漏检测器**监控 TTS 播报期麦克风 RMS 相关性——一旦检测到 `AEC.enabled == true` 却实际零抵消（或存在外放媒体 `isMusicActive` / 待命态 / 音量听筒异常），自动降级并持久化该机型为 `MEDIA_SAFE`（`VOICE_RECOGNITION` + TTS `USAGE_ASSISTANT` 媒体音量总线 + `-30/-44 dBFS` 媒体感知门限 + 1.8× 播报期软件降敏，**永不堵死抢话，杜绝自打断循环**）。 |
| **2. APK 体积与 VAD/ASR 权衡** | 云端 WSS ASR 零增重（+0 MB）；`sherpa-onnx` AAR 压缩包约 7.2 MB，但在 Android 15/16 **16KB 页对齐**（`useLegacyPackaging = false`）下未压缩 `arm64-v8a` `.so` 占 ~18.7–19.6 MB；`MiniSkydive` 内置 `SenseVoice` 更使 APK 暴涨至 263.4 MB | **16KB 对齐实算 + 双构建风味 + 外置离线包**：① **v2.9 / `cloudOnly` 风味（+0 MB，Release ≤ 12 MB）**：纯 Kotlin `AdaptiveEnergyZcrVad` + OkHttp WSS 主通道（DashScope `fun-asr-realtime`，~$0.00009/s，首字 200–350ms）；② **v3.0.0 `fullNeuralVad` 默认风味（16KB 对齐未压缩 `.so` ~19 MB + `silero_vad.onnx` ~1.8 MB，总 Release APK ~31–33 MB，硬上限 ≤ 34 MB）**：用 `<1ms/32ms` 神经 VAD + `-50 dBFS` 门控消灭环境误触，并一次备好离线 ASR 运行时；③ **v3.1（APK +0 MB）**：离线流式 ASR 权重（`streaming-zipformer-zh-14M` ~25.3 MB / `paraformer-bilingual` ~226 MB）按需下载至 `getExternalFilesDir(null)`（零存储权限，空闲 90s 自动 `release()`）。 |
| **3. 真生产 KV-Cache 架构统一** | `v2.8` 的 `.takeLast(6)` 每轮滑动删除头部致缓存率归零；`GUI-KV` 指出删改旧消息中的图像块同样击穿前缀哈希；`MiniSkydive` 提出临时 `noop` 探针隔离与无损打断提交 | **四位一体真前缀缓存协议（`PrefixCacheSession v3`）**：① **删除 `.takeLast(6)`**，前缀严格 Append-Only（`静态 System + 静态 Schema + 半静态 Goal/Tips + 历史纯文本轨迹`）；② **尾部瞬态视觉槽位（Tail-Only Live Image Slot）**：历史轮次入库时天生只写纯文本动作与状态摘要，最新 1 帧图仅挂载于每次请求的尾条 `user` 消息，保证 `0..t-1` 前缀 100% 字节稳定；③ **瞬态 `noop` 探针不入库**（`buildMessagesWithEphemeralUser`）；④ **打断无损提交**（取消 SSE 时补齐已执行步 + `[INTERRUPTED_BY_USER]` 合成 `assistant` 轮）+ **85%→50% 零 LLM 滞后压缩** + 解析真实 `usage.prompt_tokens_details.cached_tokens` 上报遥测。 |
| **4. 豆包手机 / SAEP 2026 分水岭应对** | 2026 年 10 月 155–166 款主流 App 通过 SAEP 拒绝屏幕自动化，12 月 14 日豆包系统级 GUI Agent 下线；微信/淘宝/银行叠加 `FLAG_SECURE`、`accessibilityDataSensitive`、静默丢弃无障碍点击与 `FLAG_WINDOW_IS_OBSCURED` 拦截 | **拒绝军备竞赛与硬编码绕过，全面拥抱「风险感知优雅降级 + 协议优先」**：① `<20ms` 通用检测 `ERROR_TAKE_SCREENSHOT_SECURE_WINDOW`（API 34+）与全黑/低熵帧（API 30+）→ 零 VLM 消耗立刻优雅让权；② 检出 `accessibilityDataSensitive` 敏感空树、`isPassword` 控件或连续 2 次点击状态无变化（静默丢弃）→ 立即切换 `HUMAN_YIELDED` 人工接管，严禁重试刷风控；③ 安全/隐私壁垒接管期**0ms 彻底摘除全部覆盖窗口（L1+L2A+L2B+L3）**，保证支付/银行按钮同时满足 `FLAG_WINDOW_IS_OBSCURED == 0` 与 `FLAG_WINDOW_IS_PARTIALLY_OBSCURED == 0`；④ 新增**通用协议快车道（标准 Android Intent + 用户自配 MCP Client + Android 16 AppFunctions 适配层）**，优先无感直达，GUI 仅作长尾兜底。 |

---

## 一、全景调研洞察与架构定调（Industry & Research Synthesis）

### 1.1 2025–2026 四大阵营横向全景对比

#### 阵营 A：全双工流式 GUI Agent 系谱（Skydive 生态，2026.12）
2026 年 12 月 14 日 OpenAI 发布 **Skydive**（GPT-6.1 Terra + macOS `ScreenCaptureKit` H.264 WebRTC 连续视频流 + 原始音频 Token，OSWorld 2.1 耗时从 ~11 分钟降至 ~2 分钟，反应速度提速 17×–26×、峰值 300 clicks/min），但未开放公开流式视频 API 且消耗极高周配额。三大开源系谱在 48 小时内分化出清晰的工程路线：

| 项目 | 形态与包体 | 语音与早启动 | 感知与流式执行 | 记忆与 KV-Cache | 核心局限（对移动端） |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **OpenAI Skydive** | ChatGPT 桌面原生（闭源） | 原始音频 Token 真全双工，支持边说边做 | 连续 H.264 视频流；默认/极速 26× 反应；同步激活探针防提示注入 | 服务端私有上下文 | 无公开流式 API；高配额消耗；句中停顿易误触发；屏幕文本摘要仍存隐私争议 |
| **Opensky Desktop** (`saadkamal`, 6.8k★, v0.9.9) | Electron 跨端（125–183 MB） | 20ms 分块 + 120ms 静默提前起 `whisper.cpp`（140ms 抢跑，本地命令 **266ms**） | 本地命令路由 + Gemini Live (1.26–1.31s) / 本地 Qwen3-VL 2B；动作后校验滚动/输入真生效 | Gemini `contextWindowCompression`；*"超时绝不等于同意"* 铁律 | Electron 体积大；Gemini Live 1fps 连续共享高达 **$3.08/hr**（vs DeepSeek $0.02/hr） |
| **Freefall** (`walidboulanouar`, 37.4k★, v0.3.0) | Swift 客户端 + Python 大脑（140 MB） | 非对称门限 `EarlyTranscriber`（`+12dB` 触发 / `+6dB` 作废）+ 稳态风扇噪声逃逸 | 4 级智能（1ms 语法 / ~400ms 决策模型 / VLM / 0.8B 指针）；**逐行流式执行 + `StreamGuard (attempt, offset)`**；**繁忙动画屏抑制**（7.7→5.0 帧） | 6 时钟遥测；4 执行模式；检查安全期间预先高亮目标降体感 405ms | 双进程架构不适合手机；每点一次调云端决策模型多 +400ms 延迟 |
| **MiniSkydive** (`MiG-NJU`, 409★, v0.2.0) | 桌面三端 + 独立 Kotlin Android APK (**263.4 MB**) | 桌面 Silero VAD + `-50 dBFS` + SenseVoice (250ms 增量)；Android 端含硬件 AEC/NS + **120 零帧抢麦恢复** + 媒体自适应打断 | 单模型双速（`enable_thinking=False/True`）；思考期 220ms 掩码差分抓帧；Issue `#3` 修复 SSE 截断禁止 flush | **128K 共享 KV-Cache + 瞬态 `noop` 探针 + 无损打断提交 + 85%→50% 零 LLM 压缩 + 后台预热** | Android APK 高达 263.4 MB；**Android 端实为纯像素点击（无无障碍树/无 SoM/无 StaleFrameGuard/无硬安全弹窗）** 且无真流式 partial |

#### 阵营 B：移动端 OEM 与大模型厂商 Agent（2025–2026）
- **小米 HyperOS 2–4（超级小爱 + HyperIsland 超级岛）**：长任务收纳至顶部超级岛、行业首创「下拉小窗」无缝展开核查与人工介入，遇验证码/确认弹半透明浮窗而非强抢全屏。
- **荣耀 MagicOS 9–11（YOYO Agent + 任意门 + Agent Harness）**：确立了**前景白盒化（Glass-Box）**行业标杆——实时展示思考链与点击轨迹、显眼暂停/接管键、手指触屏瞬间让权、结账硬停；底层走 `MagicGUI + 系统 MCP + A2A`。
- **华为 HarmonyOS 5–7（小艺 + HMAF 2.0 + 实况窗）**：坚定**协议优先**（Intents Kit + Agent Framework Kit A2A），「小艺帮帮忙」GUI 兜底并在 HarmonyOS 7 主动收窄探索性 GUI 范围——连全栈自研 OS 厂商都在规避暴力点屏摩擦。
- **OPPO ColorOS（超级小布 + 流体云） & vivo OriginOS（蓝心小V + PhoneGPT 6000+ 原子能力 + 原子岛）**：强调低摩擦唤屏与岛屿拖放跨应用流转。
- **字节豆包手机助手（Nubia M153 / NaviX Ultra） & 智谱 AutoGLM**：豆包因特权 GUI 自动化触发微信/淘宝/支付宝/银行全面风控，SAEP 推出后 155–166 款核心 App 正式拒绝，最终于 **2026 年 12 月 14 日关停系统级 GUI Agent**；智谱 `Open-AutoGLM` 则沉淀了清晰的 `confirm_sensitive_action` 与 `request_takeover` 原语（但存在 ADB Keyboard 依赖与单步 5–15s 延迟短板）。
- **Apple Intelligence（iOS 18–26） & Google Android 16 / Gemini**：苹果确立了无遮挡**屏幕边缘流光（Edge Glow）**视觉语言与 100% `App Intents` API 路线；Google 在 Android 16 推出 **`AppFunctions`（端侧 MCP）**、标准 **`Notification.ProgressStyle` Live Updates**（终于给第三方 App 提供 AOSP 级灵动岛/实况通知能力），并在 Pixel 10/S26 推出隔离虚拟窗口后台执行。

#### 阵营 C：前沿顶会/arXiv 论文与开源真机工具链（2025–2026）
- **基座模型跃迁**：`UI-TARS-2` (arXiv:2509.02544) 与 `Mobile-Agent-v3 / GUI-Owl` (arXiv:2508.15144) 将 AndroidWorld 推至 **73.3**，`MAI-UI` (arXiv:2512.22047) 融合端云协同、主动澄清与 MCP，`MobileRL / AutoGLM-Phone-9B` (arXiv:2509.18119) 强化中文手机生态；但 `MobileWorld` (arXiv:2512.19432, 平均 27.8 步、62.2% 跨 App) 揭示真实复杂跨 App 成功率仅 ~51–52%。
- **系统工程核心共识**：
  - **混合定位（MoG）**：`Agent S2` (arXiv:2504.00906)、`DroidRun`、`Mobile-MCP` 证明「紧凑无障碍树 `ref` 主通道 + WebView/Flutter 树健康度检测自动升级视觉/局部放大裁剪 (`GUI-Eyes`)」显著优于端侧跑 OmniParser/YOLO（省 300–800ms 与 200MB RAM）。
  - **按需反思**：`MobileUse` (arXiv:2507.16853) 与 `UI-R1-Efficient` (arXiv:2503.21620) 否定每步多 Agent 串行调用，主张单次快循环 + 本地确定性步级校验 + 仅卡死时升级反思。
  - **时空 KV 压缩与缓存保鲜**：`GUI-KV` (arXiv:2510.00536) 证明 GUI 跨层视觉注意力稀疏度 >0.99，结合商用 Prompt Caching 规则，尾部瞬态图像槽位 + 严格 Append-Only 文本前缀可降本 **70%–88%**。
  - **信息困境与演化记忆**：`ReInAgent` (arXiv:2510.07988) 通过槽位缺失检测与主动追问将模糊指令成功率提升 **+25%**；`Mobile-Agent-E` (arXiv:2501.11733) 与 `AppAgentX` (arXiv:2503.02268) 在零 App 硬编码下通过在线沉淀 `Tips + Shortcuts` 持续加速。

### 1.2 Opensky 浮光 v3.0「采纳 / 适配 / 拒绝」决策矩阵（Adopt / Adapt / Reject）

| 决策 | 技术机制 | 原始来源 | 面向 Opensky v3.0 的落地定位与原因 |
| :---: | :--- | :--- | :--- |
| **ADOPT**<br>直接采纳 | **单 `AudioRecord` + 硬件 AEC/NS + 120 零帧抢麦恢复** | MiniSkydive Android + v2.8 审计 | 根治 v2.8 三协程抢麦/ABA 踩踏，并解决国产 ROM 下微信/抖音抢麦后静默失聪问题。 |
| **ADOPT**<br>直接采纳 | **`StreamGuard (attempt, offset)` + 截断禁止 Flush** | Freefall + MiniSkydive `#3` | 流式管线化执行的生命线：杜绝 SSE 重试拼接两套计划或截断 JSON 引发幽灵误点。 |
| **ADOPT**<br>直接采纳 | **瞬态 `noop` 探针隔离 + 无损 `[INTERRUPTED_BY_USER]` 提交** | MiniSkydive `memory.py` | 与 `GUI-KV` 尾部单图槽位结合，确保真实生产 KV-Cache 命中率突破 55%+。 |
| **ADOPT**<br>直接采纳 | **繁忙动画屏抑制（无障碍树不变 + 局部动态区过滤）** | Freefall `ChangeGate` | 避免短视频/直播/滚动广告反复击穿 `StaleFrameGuard` 引发无意义重抓帧。 |
| **ADOPT**<br>直接采纳 | **风险感知优雅降级 + 明确 `confirm` / `request_takeover` 原语** | AutoGLM + 豆包/SAEP 教训 + Honor | `FLAG_SECURE`/敏感空树/连续 2 次点击无变化立刻让权，零风控封号风险；*"超时绝不等于同意"*。 |
| **ADOPT**<br>直接采纳 | **前景白盒视觉语言（边缘流光 + 点击波纹 + 紧凑岛 + Android 16 `ProgressStyle`）** | Apple + Honor + Xiaomi + Android 16 | 8 窗收敛至 3 层，非侵入、零闪烁、单手拇指可控，原生承接系统超级岛/实况窗。 |
| **ADAPT**<br>移动适配 | **WebSocket 实时流式 ASR 主通道 + 双风味 `Silero VAD` + 按需下载离线 ASR** | `sherpa-onnx` + DashScope + Opensky | 消灭 v2.8 5.8× WAV 重传并规避 MiniSkydive 263MB APK 膨胀；严格满足 16KB 页对齐（`cloudOnly` ≤12MB，`fullNeuralVad` ≤34MB）。 |
| **ADAPT**<br>移动适配 | **双配置自适应 `AudioSource`（不切 `MODE_IN_COMMUNICATION`）** | 综合 MiniSkydive + v2.8 审计 | 兼顾无媒体时的真 HAL AEC 抢话与刷视频/听歌时的外放共存，适配国产 ROM 音频 HAL 碎片化。 |
| **ADAPT**<br>移动适配 | **混合感知（紧凑 `ref` 树 + 树健康度评分 + 局部放大裁剪）+ 思考期结构预抓** | `Agent S2` + `DroidRun` + `GUI-Eyes` | 无障碍树健康时快且省 Token，遇 WebView/Flutter/空树自动升档视觉，零 App 硬编码。 |
| **ADAPT**<br>移动适配 | **通用协议快车道（标准 Android Intent + 用户自配 MCP Client + AppFunctions 预留）** | Huawei HMAF + Android 16 + Alipay/WeChat MCP | 协议直达将 10 步点屏压缩为 1 次调用，且 Opensky 本体不含任何特定 App 代码。 |
| **ADAPT**<br>移动适配 | **自演化本地记忆（Tips + 带前置校验的 Shortcuts 宏）** | `Mobile-Agent-E` + `AppAgentX` | 纳入 v3.1，按包名在线沉淀通用经验，执行前做语义节点校验，失配毫秒降级。 |
| **REJECT**<br>明确拒绝 | **APK 内置 228MB `SenseVoice` 或端侧 2B VLM** | MiniSkydive Android / Opensky Desktop | 破坏单 APK 轻量化、引发国产 ROM 内存查杀与严重发热。 |
| **REJECT**<br>明确拒绝 | **纯像素坐标定位 + 硬编码 30+ App 别名表** | MiniSkydive Android / v2.8 遗留 | 违背零硬编码铁律，浪费 Android 无障碍树核心优势，且无法跨分辨率/折叠屏泛化。 |
| **REJECT**<br>明确拒绝 | **半句语音抢跑允许执行 `click` / `double_click` / `BACK` / `SCROLL`** | MiniSkydive Desktop / v2.8 `StreamingIntentGate` | 移动端误触支付/删除/返回代价过高；抢跑严格收敛至带否定词拦截的可逆 `OPEN_APP`（附撤销芯片）。 |
| **REJECT**<br>明确拒绝 | **每步独立云端决策模型往返（+400ms）或每步多 Agent 串行调用** | Freefall `gpt-6-luna` / 学术版 `Mobile-Agent-E` | 移动端网络 RTT 下不可接受；改由 `<2ms` 本地 `RiskClassifier`/`UiDiff` + 同前缀按需反思替代。 |
| **REJECT**<br>明确拒绝 | **常驻 1fps 连续视频流 / 全天候 Audio-to-Audio 会话** | OpenAI Skydive / 常开 Gemini Live | 耗电、流量与成本高达 $3.08/hr（贵 15–150×），且极易泄露个人隐私通知。 |
| **REJECT**<br>明确拒绝 | **端侧 OmniParser/YOLO 检测器、ADB Keyboard 切换 IME、双进程 Python 桥** | `Open-AutoGLM` / Freefall / 学术方案 | 违背纯 Kotlin 单 APK 零 Root 铁律，且存在输入法卡死（`Open-AutoGLM #429`）等真机灾难。 |

---

## 二、v3.0 总体分层架构与模块拆解（Pure Kotlin Single-APK Architecture）

### 2.1 系统总架构图（单进程纯 Kotlin 分层）

```mermaid
flowchart TB
    subgraph UI["表现与交互层 (app.opensky.android.ui / overlay)"]
        MAIN["MainActivity (Compose 3-Tab)\nHome / Skills & Privacy / Settings\n+ DiagnosticDashboardSheet"]
        OVHOST["OverlayWindowHost (原生 View 3层)\nL1 AmbientCanvas | L2A 顶部岛 + L2B 拇指柄 | L3 互斥底卡"]
        LIVEUPD["HyperIslandNotifier\nAndroid 16 ProgressStyle / HyperOS 超级岛"]
    end

    subgraph VOICE["全双工语音子系统 (app.opensky.android.voice)"]
        AHUB["AudioCaptureHub (唯一 AudioRecord)\n双配置 AEC/NS + 120零帧看门狗 + Silero VAD"]
        ASR["StreamingAsrEngine SPI\nDashScope WSS / OpenAI / Gemini / 按需 sherpa-onnx"]
        VFR["VoiceFocusRouter\n按7态精准路由: 指令 / 抢话 / 澄清直答 / 审批护栏"]
        TTS["VoiceOutputManager (TtsEngine SPI)\nUtteranceId 锁定 + 4档里程碑 + 流式 PCM"]
    end

    subgraph CORE["纯 JVM 确定性大脑 (:core / app.opensky.core)"]
        HPA["HumanPriorityArbiter\n4路信号 <50ms 让权 + epochId 锁 + 隐私停拍"]
        STATE["TaskSessionState\n唯一易变状态收拢"]
        PKV["PrefixCacheSession v3\nAppend-Only + 尾部单图 + 瞬态noop + 无损打断"]
        SG["StreamGuard + PipelineEligibilityGate\n(attempt, offset) 校验 + 安全抢跑白名单"]
        GUARD["RiskClassifier + StaleFrameGuard + ActionGuard\n+ TreeHealthScorer + RiskDegradationDetector"]
        MEM["TaskMemory + VisualMemoryBuffer + LocalCommandRouter\n+ StreamingIntentGate(否定词拦截) + BargeInController"]
    end

    subgraph EXEC["编排、协议路由与执行底座 (app.opensky.android.agent / backend)"]
        ORCH["AgentOrchestrator (薄主循环 ~360行)"]
        PROTO["ProtocolFirstRouter\n1. 本地命令 -> 2. 标准 Intent -> 3. 用户 MCP Client -> 4. GUI"]
        OBS["TurnObservationManager\n零闪烁抓帧 + 树健康度 + 思考期预抓 + waitForUiQuiet"]
        PIPE["StepExecutionPipeline\n单协程 FIFO Channel + 3阶文本输入 + 步级后置校验"]
        VLM["VisionAiClient\nOpenAI/DashScope/Gemini SSE + 80ms尾流排空保活 + 真实 cached_tokens"]
        AB["ActionBackend SPI\nTier-1 NativeA11yBackend (默认零Root) | Tier-2 ShizukuBackend (可选)"]
    end

    MAIN <--> ORCH
    OVHOST <--> VFR
    OVHOST <--> HPA
    OVHOST <--> LIVEUPD
    AHUB --> ASR --> VFR --> ORCH
    TTS -.->|HAL AEC 参考/鸭声| AHUB
    ORCH --> STATE
    ORCH --> PROTO
    PROTO -->|GUI Fallback| OBS
    OBS --> GUARD
    ORCH --> VLM
    VLM <--> PKV
    VLM -->|SSE 增量步| SG --> PIPE --> AB
    HPA -.->|<50ms 强制中断/锁截屏| ORCH
    HPA -.->|禁截屏/撤浮层| OBS
    HPA -.->|取消在途手势| AB
```

### 2.2 彻底拆解 `v2.8` 三大巨石文件与包结构规划

将 `v2.8` 中臃肿的 `OverlayService.kt`（2,577 行）、`AgentOrchestrator.kt`（1,361 行）、`MainActivity.kt`（1,262 行）按「窗口 / 状态机 / 观测 / 管线 / 音频 / 后端」垂直拆解，**保留原入口类名作为薄协调壳，实现零包名破坏与低风险渐进重构**：

| 模块 | 目录 / 核心文件 | 职责边界 | 目标规模 / 变化 |
| :--- | :--- | :--- | :--- |
| **`:core`**<br>(`app.opensky.core`) | `HumanPriorityArbiter.kt` *(新增)* | 人机优先状态机、`AgentActionLease`、`epochId`、`PreYieldSnapshot` 差异生成 | ~260 行（纯 JVM 可测） |
| **`:core`** | `StreamGuard.kt` *(新增)* | `(attempt, offset)` 增量去重、乱序缓冲、重试分歧熔断、截断禁 flush 契约 | ~180 行（纯 JVM 可测） |
| **`:core`** | `TreeHealthScorer.kt` *(新增)* | `<0.5ms` 无障碍树健康度评分（WebView/Flutter/空洞/敏感树识别）+ 繁忙动画区抑制 | ~170 行（纯 JVM 可测） |
| **`:core`** | `RiskDegradationPolicy.kt` *(新增)* | `FLAG_SECURE` / `accessibilityDataSensitive` / 连续 2 次静默丢点击优雅降级决策 | ~140 行（纯 JVM 可测） |
| **`:core`** | `TaskSessionState.kt` *(新增)* | 收拢单次任务所有易变状态，根治 `ASK_USER`/Barge-In 漏重置 Bug | ~160 行 |
| **`:core`** | `PrefixCacheSession.kt` *(升级)* | 严格 Append-Only、尾部瞬态图像槽位、瞬态 `noop` 探针、`[INTERRUPTED_BY_USER]`、85%→50% 滞后压缩 | ~260 行 |
| **`:core`** | `StreamingIntentGate.kt`, `BargeInController.kt`, `SessionGuard.kt`, `Protocol.kt` | 否定词拦截+仅 `OPEN_APP` 抢跑；两级防误触 Barge-In；**清理 `SessionGuard` 全部死代码**；新增 `PlanOutcome` 密封类与 `ProtocolAction` | 精简并清理全部历史残留 |
| **`:app` 悬浮层**<br>(`android/overlay/`) | `OverlayService.kt` *(瘦身)* + `OverlayUiState.kt`, `OverlayWindowHost.kt`, `AmbientCanvasLayer.kt`, `ControlAnchorLayer.kt`, `InteractiveSheetLayer.kt`, `VoiceWaveView.kt` | 8 窗合并为 3 层原生 View；零闪烁截屏与透传；单手拇指微柄；7 态状态机与双色流式字幕 | `OverlayService` **2,577 → ~320 行** |
| **`:app` 语音**<br>(`android/voice/`) | `AudioCaptureHub.kt`, `VadEngine.kt`, `StreamingAsrEngine.kt`, `DashScopeAsrClient.kt`, `VoiceFocusRouter.kt`, `VoiceInputManager.kt`, `VoiceOutputManager.kt`, `TtsEngine.kt` | 全局唯一 `AudioRecord` 采集管道；双配置 AEC/NS；120 零帧恢复；OkHttp WSS 推流；`SileroVadEngine`；`UtteranceId` 严格比对 | 彻底取代 3 协程抢麦与 WAV 重传 |
| **`:app` 执行内核**<br>(`android/agent/`) | `AgentOrchestrator.kt` *(瘦身)* + `TurnObservationManager.kt`, `StepExecutionPipeline.kt`, `ProtocolFirstRouter.kt`, `McpJsonRpcClient.kt`, `StepDescriber.kt`, `AgentTelemetryBus.kt` | 薄循环编排；零闪烁抓帧与 `waitForUiQuiet`；安全管线化执行；Intent + MCP 路由；真实遥测总线 | `AgentOrchestrator` **1,361 → ~360 行** |
| **`:app` 驱动底座**<br>(`android/backend/`) | `ActionBackend.kt`, `NativeA11yBackend.kt`, `ShizukuActionBackend.kt`, `OpenskyAccessibilityService.kt` *(加固)* | 双层后端抽象；无障碍树节点级异常隔离、`HardwareBuffer` 即时释放、3 阶文本输入级联、可选 Shizuku 插件 | 100% 零 Root 默认 + 可选 Tier-2 |
| **`:app` 主界面**<br>(`android/ui/`) | `MainActivity.kt` *(瘦身)* + `MainSettingsViewModel.kt`, `HomeTabScreen.kt`, `SkillsPrivacyTabScreen.kt`, `SettingsTabScreen.kt`, `DiagnosticSheet.kt` | 3-Tab Compose 信息架构，移除冗余保存键，统一复用 `:core/ProviderPreset`，内置分 ROM 受限设置引导与实时遥测面板 | `MainActivity` **1,262 → ~180 行** |

### 2.3 双层 `ActionBackend` 抽象（默认 100% 零 Root + 可选 Tier-2 Shizuku）

为兼顾普通用户开箱即用与极客在极端国产 ROM 杀无障碍/受限环境下的稳定运行，执行底层抽象为统一的 `ActionBackend` SPI：

```kotlin
package app.opensky.android.backend

enum class BackendTier { NATIVE_ACCESSIBILITY, SHIZUKU_SHELL }

sealed interface ScreenshotOutcome {
    data class Success(
        val jpegBytes: ByteArray,
        val width: Int,
        val height: Int,
        val captureMode: CaptureChannel, // API34_WINDOW_ZERO_FLICKER | DISPLAY_ALPHA_FALLBACK | SHIZUKU_SCREENCAP
        val elapsedMs: Long
    ) : ScreenshotOutcome
    data class SecureWindowBlocked(val reason: String) : ScreenshotOutcome // FLAG_SECURE 或全黑低熵帧
    data class RateLimited(val retryAfterMs: Long) : ScreenshotOutcome      // ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
    data class Unavailable(val cause: String) : ScreenshotOutcome
}

sealed interface ActionResult {
    data class Dispatched(val method: String, val elapsedMs: Long) : ActionResult
    data class CancelledByHumanTouch(val elapsedMs: Long) : ActionResult    // GestureResultCallback.onCancelled()
    data class BlockedBySecurity(val reason: String) : ActionResult         // accessibilityDataSensitive / 保护态
    data class Failed(val reason: String, val retryable: Boolean) : ActionResult
}

interface ActionBackend {
    val tier: BackendTier
    fun isReady(): Boolean
    suspend fun captureScreen(maxEdge: Int, jpegQuality: Int, windowId: Int? = null): ScreenshotOutcome
    suspend fun tap(normX: Float, normY: Float, holdMs: Long = 55L): ActionResult
    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 320L): ActionResult
    suspend fun clickNode(nodeId: Int, fallbackNormX: Float, fallbackNormY: Float): ActionResult
    suspend fun inputText(nodeId: Int?, normX: Float, normY: Float, text: String, submit: Boolean): ActionResult
    suspend fun performSystemAction(action: SystemAction): ActionResult
    suspend fun launchAppByPackage(packageName: String): ActionResult
}
```

- **Tier 1：`NativeA11yBackend`（默认唯一必选项，100% 零 Root）**：基于 `OpenskyAccessibilityService`（API 34+ `takeScreenshotOfWindow` / API 30–33 `takeScreenshot(DEFAULT_DISPLAY)` / API 26–29 纯控件树模式降级 + `dispatchGesture` + `ACTION_SET_TEXT`/事务剪贴板 + `PackageManager` 动态标签解析，彻底删除硬编码 `APP_ALIASES`）。
- **Tier 2：`ShizukuActionBackend`（严格可选极客开关，零 Root）**：通过 Shizuku Binder（无线调试授权，免 PC 数据线，仅在用户主动安装 Shizuku 并于设置页开启时绑定）提供高稳定 `input tap/swipe/text` 注入与 `screencap` 兜底；**但同样严格遵守 `HumanPriorityArbiter`、风险降级策略与确认闸门，严禁用于绕过银行/支付安全拦截或刷风控！**

### 2.4 协议优先 → GUI 兜底路由（Protocol-First Routing，零 App 硬编码）

吸取华为 HMAF、Google Android 16 `AppFunctions` 与支付宝/微信 MCP 的生态趋势，v3.0 在进入截屏+VLM 点屏循环前建立**四级零硬编码路由漏斗**：

```mermaid
flowchart LR
    CMD["用户自然语言指令"] --> R0["L0: LocalCommandRouter\n零 Token 系统/屏幕原子操作\n(返回/回桌面/音量/亮度/闹钟/显示编号)\n<30ms"]
    R0 -->|未命中| R1["L1: StandardIntentResolver\n标准 Android Intent + 动态 PackageManager\n(ACTION_DIAL/VIEW/SEND/SET_ALARM/打开App)\n<120ms · 0 VLM"]
    R1 -->|未命中| R2["L2: GenericMcpRouter\n用户自配 MCP Server (HTTP Streamable / SSE)\n自动发现 tools/list，命中则协议直达\n300-800ms · 省 5-15 步 GUI"]
    R2 -->|无匹配工具或失败| R3["L3: Hybrid GUI Agent Loop\n混合感知 + 流式管线化执行 + 优雅降级\n长尾通用兜底"]
```

- **标准 OS Intent（L1）**：仅使用 AOSP 公开标准 Action（`Intent.ACTION_DIAL`、`ACTION_VIEW` `https://`/`mailto:`、`AlarmClock.ACTION_SET_ALARM`、`Settings.ACTION_*` 等）及 `PackageManager.queryIntentActivities(ACTION_MAIN + CATEGORY_LAUNCHER)` 实时构建的已安装应用名索引（附用户可选自定义别名表），**绝不内置任何第三方私有 DeepLink Scheme**。
- **通用 MCP Client（L2，零 App 硬编码）**：内置轻量纯 Kotlin `McpJsonRpcClient`（基于现有 `OkHttp`，支持 MCP 2025-03+ Streamable HTTP / SSE 传输），用户在「设置 → 协议与工具」中自由填入任意标准 MCP Server URL 与 Token（如用户自建的日历/笔记/支付沙箱/智能家居 MCP）；启动时缓存 `tools/list` Schema，由主模型在单次规划中通过标准 tool-call 优先调用，执行前同样经过 `RiskClassifier` 高危审批闸门。
- **Android 16 `AppFunctions` 预留**：在 `ProtocolFirstRouter` 中预留 `OnDeviceFunctionProvider` 接口，待 Android 16（API 36）国产 ROM 开放第三方 Agent `AppFunctionManager` 调用权限后平滑接入。

---

## 三、v3.0 UI 视觉与交互逻辑全方案（3-Layer Overlay + 7-State Machine + MainActivity）

### 3.1 8 窗收敛至 3 层正交悬浮架构（`OverlayWindowHost`）

彻底重构 `v2.8` 中 8 个互相打架的独立 `WindowManager` 窗口（`canvasView` / `ambientGlow` / `orbView` / `barContainer` / `stepTimelineView` / `floatingResultView` / `approvalView` / `clarifyView`），收敛为 **3 个正交逻辑层**，并坚持 **「主应用 Jetpack Compose + 悬浮层纯原生 View/Canvas」** 技术边界（避免无 Activity Service 强塞 `ComposeView` 带来 +20–35MB RSS、首次拉起掉帧及 HyperOS/ColorOS 输入法 `WindowToken` 崩溃，悬浮层常驻内存压控至 **< 12 MB RSS**）：

| 层级 | 组件 | 视觉形态与职责 | `WindowManager.LayoutParams` 精确规范 |
| :--- | :--- | :--- | :--- |
| **Layer 1**<br>全屏透传反馈层 | `AmbientCanvasLayer` | 合并原 `AmbientGlowOverlay` + `OverlayCanvasView`：仅绘制 2–4dp 屏幕边缘流光（6 种情绪色）+ 400ms 点击目标波纹环 + 屏幕控件编号徽章（SoM）。 | **强制优先使用 `TYPE_ACCESSIBILITY_OVERLAY`**（挂载于 `OpenskyAccessibilityService` 上下文，天然豁免 Android 12+ `BLOCK_UNTRUSTED_TOUCHES` 不可信触摸拦截！）；若无障碍未连需降级 `TYPE_APPLICATION_OVERLAY`，则**必须硬上限 `layoutParams.alpha = min(0.78f, inputManager.maximumObscuringOpacityForTouch)`**（Android 12+ 校验的是 `WindowManager.LayoutParams.alpha` 而非像素透明度，默认 `alpha = 1.0f` 会静默拦截全部底层点击！）。叠加 `MATCH_PARENT`、`FLAG_NOT_FOCUSABLE \| FLAG_NOT_TOUCHABLE \| FLAG_LAYOUT_IN_SCREEN \| FLAG_LAYOUT_NO_LIMITS \| FLAG_HARDWARE_ACCELERATED`、`layoutInDisplayCutoutMode = ALWAYS`、`fitInsetsTypes = 0`（API 30+）、`importantForAccessibility = NO`。<br>**硬规则**：任何 `HUMAN_YIELDED` 态均在 **0ms 立刻 `removeView`**（绝不保留 600ms 全屏脉冲遮挡）。 |
| **Layer 2**<br>常驻轻控锚点层 | `ControlAnchorLayer`<br>（**2A 顶部灵动岛** + **2B 拇指微柄**） | **2A（顶部只读扫视区）**：挖孔融合胶囊，展示状态灯与 ≤12 字步骤摘要，点按展开 L3 抽屉。<br>**2B（单手拇指热区）**：位于屏幕 62%–72% 高度边缘的 `38×76dp` 玻璃微柄（仅执行/让权态显现，支持左手/右手拖拽贴边吸附），一键 `⏸ 接管` / `■ 停止` / 左滑展开插话抽屉。 | `TYPE_APPLICATION_OVERLAY`，`WRAP_CONTENT`，`FLAG_NOT_FOCUSABLE \| FLAG_NOT_TOUCH_MODAL \| FLAG_LAYOUT_IN_SCREEN \| FLAG_HARDWARE_ACCELERATED`。<br>**单哨兵防自误触规范**：仅在当前唯一主锚点（如 2A）挂载 `FLAG_WATCH_OUTSIDE_TOUCH`（或按 `event.downTime` 去重），同时 2A / 2B / L3 在自身 `dispatchTouchEvent(ACTION_DOWN)` 中同步写入 `lastOwnOverlayDownTimeMs = event.downTime`，经 1 帧（~16–20ms）确认非自身窗口消费该 `downTime` 后才触发 `OUTSIDE_PHYSICAL_TOUCH`，**彻底杜绝点 2A 展开或拖 2B 时互相触发 `ACTION_OUTSIDE` 假让权**（`ACTION_OUTSIDE` 坐标被系统置 `(0,0)`，零隐私采集风险）。 |
| **Layer 3**<br>互斥交互浮卡层 | `InteractiveSheetLayer` | **全局唯一 1 个底部浮卡槽**（锚定屏幕下方 `navBarInset + 12dp`，彻底取消 `Gravity.CENTER` 居中遮挡）：同一时刻严格只渲染 1 种卡片——① 流式语音输入卡 ② 步骤时间轴+内联插话抽屉 ③ `ASK_USER` 语音直答澄清卡 ④ 高危操作审批卡 ⑤ 轻量结果摘要卡（短结果仅顶部岛提示，彻底杜绝完成态 4 层视觉轰炸）。 | `TYPE_APPLICATION_OVERLAY`，宽度 `min(screenW - 24dp, 440dp)`，`Gravity.BOTTOM \| CENTER_HORIZONTAL`。<br>默认 `FLAG_NOT_FOCUSABLE \| FLAG_NOT_TOUCH_MODAL`（自身 `ACTION_DOWN` 同步登记 `lastOwnOverlayDownTimeMs` 防哨兵误判）；仅在用户主动点击输入框打字时动态清除 `FLAG_NOT_FOCUSABLE` 并叠加 `SOFT_INPUT_ADJUST_RESIZE`（此时自动进入临时 `HUMAN_YIELDED` 防止 Agent 顶掉键盘），**永远不拦截音量键**。 |

### 3.2 与系统级 Live Updates（Android 16 `ProgressStyle` / HyperIsland）的融合避让

- **Android 16（API 36+）AOSP 标准实时更新与工具链前置**：
  - 根项目需从 v2.8 的 `AGP 8.4.2 / Kotlin 1.9.24` 升级至 **`AGP ≥ 8.9.0 + Gradle ≥ 8.9 + Kotlin 2.0/2.1`（启用 `org.jetbrains.kotlin.plugin.compose`）**；
  - `app/build.gradle.kts` 严格配置 **`compileSdk = 36` 且 `targetSdk = 36`**（Android 16 强要求 `targetSdk = 36` 才允许提升 `setRequestPromotedOngoing(true)`），并满足全部提升硬条件：`POST_PROMOTED_NOTIFICATIONS`、`setOngoing(true)`、非空 `contentTitle`、**严禁使用 `RemoteViews` 与 `setColorized(true)`**，结合 `Notification.ProgressStyle` 呈现分段进度条与状态栏胶囊。
- **Android 11–15（API 30–35）国产 ROM 兼容**：保留 `HyperIslandNotifier` 对 HyperOS 超级岛 / ColorOS 流体云 / OriginOS 原子胶囊的兼容增强，并优雅降级为带「暂停 / 继续 / 停止」快捷 Action 的高优常驻通知。
- **防“双岛打架”精确判定规则**：不以 `canPostPromotedNotifications()` 盲目收缩 2A，而是实际发包后读取通知提升状态——仅当 `notification.hasPromotableCharacteristics()` 且活跃通知满足 **`(postedNotification.flags and Notification.FLAG_PROMOTED_ONGOING) != 0`**（或国产 ROM 系统超级岛确认生效）时，Layer 2A 顶部自绘灵动岛才在 `EXECUTING_COMPACT` 态收缩为 `6dp` 呼吸微点，确保绝不出现“系统岛没弹出来、自绘岛又被隐藏”的空窗。

### 3.3 七态精准交互状态机（`OverlayUiState`）

```mermaid
stateDiagram-v2
    [*] --> IDLE_ISLAND

    IDLE_ISLAND --> LISTENING_STREAM: 点灵动岛 / 磁贴 / 语音唤醒词
    IDLE_ISLAND --> EXECUTING_COMPACT: 主界面快捷指令 / 工作流直达

    LISTENING_STREAM --> EXECUTING_COMPACT: 语音句尾定稿 / 文本提交
    LISTENING_STREAM --> IDLE_ISLAND: 取消 / 点外部区域 / 静音超时

    EXECUTING_COMPACT --> HUMAN_YIELDED: 人机仲裁触发 (<50ms)\n触屏 / 切App / FLAG_SECURE / 点暂停
    EXECUTING_COMPACT --> NEED_INPUT_CLARIFY: Agent 发出 ASK_USER
    EXECUTING_COMPACT --> HIGH_RISK_APPROVAL: RiskClassifier 触发审批
    EXECUTING_COMPACT --> COMPLETED_TOAST: 任务 DONE 或可恢复错误
    EXECUTING_COMPACT --> IDLE_ISLAND: 点停止 / 音量下紧急停 / 语音说停下

    HUMAN_YIELDED --> EXECUTING_COMPACT: 点继续 / 语音继续或转向\n(同步新画面后接力)
    HUMAN_YIELDED --> IDLE_ISLAND: 点结束 / 语音算了 / 自动挂起超时

    NEED_INPUT_CLARIFY --> EXECUTING_COMPACT: 语音直答自动提交 / 点选项 / 输入发送
    NEED_INPUT_CLARIFY --> IDLE_ISLAND: 取消 / 60s 超时

    HIGH_RISK_APPROVAL --> EXECUTING_COMPACT: 手动点允许(高危) 或 语音允许(中低危)
    HIGH_RISK_APPROVAL --> EXECUTING_COMPACT: 拒绝该步并注入回退提示
    HIGH_RISK_APPROVAL --> IDLE_ISLAND: 点停止 / 语音取消 / 24s 超时(超时绝不自动同意)

    COMPLETED_TOAST --> LISTENING_STREAM: 10s 追问窗口直接开口 / 点追问
    COMPLETED_TOAST --> IDLE_ISLAND: 4.5s 自动收拢 / 上滑关闭
```

### 3.4 零闪烁截屏与零自误触协议（Zero-Flicker Capture & Pass-Through）

根除 `v2.8` 每轮 `withOverlayHiddenForCapture()` 将 5 窗设 `INVISIBLE + delay(40ms)` 导致的疯狂闪屏与停止键扑空，同时补全 Android 11–16 全版本 API 兼容与 `333ms` 截屏节流防错：

1. **Tier 1（API 34+ / Android 14–16，覆盖 HyperOS 2–4 / ColorOS 14–16 / OriginOS 4–6）**：
   - 当检测到单一全屏目标 App 窗口（无软键盘、权限弹窗或分屏叠层）时，调用 `AccessibilityService.takeScreenshotOfWindow(targetWindow.id, captureExecutor, callback)`（需 `android:canTakeScreenshot="true"`，v2.8 已配置）。
   - SurfaceFlinger 直接提取目标窗口帧缓冲，**原生排除全部 `TYPE_APPLICATION_OVERLAY` 与 `TYPE_ACCESSIBILITY_OVERLAY`**：**0ms 隐藏、0 次闪烁、灵动岛与拇指停止键纹丝不动！**
   - 若回调返回 `ERROR_TAKE_SCREENSHOT_SECURE_WINDOW (6)` → 立即触发 `RiskDegradationPolicy` 进入 `HUMAN_YIELDED` 安全接管态（0 VLM 消耗）。
2. **Tier 2（API 30–33 / Android 11–13，或存在弹窗/软键盘/分屏多窗叠层）**：
   - 调用 `AccessibilityService.takeScreenshot(Display.DEFAULT_DISPLAY, captureExecutor, callback)`。
   - **绝不设 `View.INVISIBLE`！** Layer 2A 顶部岛（挖孔安全区）与 Layer 1 极细外框保持显示不闪；仅对可能遮挡 App 内容的 Layer 2B 拇指柄、Layer 3 展开抽屉及 L1 指针/编号临时设为 **`view.alpha = 0f`**。由于 Android `ViewGroup.dispatchTouchEvent()` 中 `VISIBLE && alpha == 0f` **完整保留点击命中测试（Hit-Testing）**，用户在抓帧的 35–60ms 窗口内点停止键 **100% 命中不扑空**！
   - 若返回全黑低熵帧（20ms 内像素采样方差 ≈ 0）→ 判定为 `FLAG_SECURE` 安全窗口，同样立刻进入 `HUMAN_YIELDED`。
3. **Tier 3（API 26–29 / Android 8–10 兜底）**：
   - 因 `AccessibilityService.takeScreenshot()` 始于 API 30，在 API 26–29 自动切换为「纯无障碍控件树模式」（或可选启用 Tier-2 Shizuku `screencap`），避免调用不存在 API 导致崩溃。
4. **API 分级节流与防自误触（兼容 Android 12+ 不可信触摸规则）**：
   - 内置 API 感知的 `ScreenshotRateLimiter`：`val minIntervalMs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) 350L else 1050L`（精准匹配 Android 13+ 的 333ms 与 Android 11–12 的 1000ms 系统限流，杜绝 `ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT (3)`）；
   - 手势注入前检查 **Layer 2A + 2B + 3 全部交互窗口实时 `Rect`**（修补 `v2.8` 漏检 `orbView`/`stepTimelineView` 的缺陷）；若坐标与任意 `TYPE_APPLICATION_OVERLAY` 重叠，对该命中窗口同时叠加 `FLAG_NOT_TOUCHABLE` **并将 `layoutParams.alpha` 临时置为 `0f`（或 `≤ min(0.78f, inputManager.maximumObscuringOpacityForTouch)`）**，防止 Android 12+ `BLOCK_UNTRUSTED_TOUCHES` 静默吞掉穿透手势；手势 `onCompleted/onCancelled` 回调后（55–100ms）立即恢复原 `alpha` 与可触控标志。

### 3.5 双色调实时流式字幕与输入框清空修复

- **彻底修复 `v2.8` 录音字幕不可见 Bug（`OverlayService.kt:1214-1220`）**：`LISTENING_STREAM` 底部语音卡严禁隐藏文字框，改为上下分区——主区展示最多 3 行自动滚底的**双色调流式字幕**（**已确认稳定字**纯白 `#FFFFFF` + **流式未定稿字**冰青 `#66D7FF` 72% 透明 + 呼吸光标）；命中白名单 `OPEN_APP` 抢跑时在字幕下方平滑滑出 `⚡ 已提前打开 <App> [撤销]` 胶囊；底部为 `[⌨ 切键盘] + 24dp 紧凑声纹 + 实时延迟标签(如 WS · 190ms) + [✕]`。
- **彻底修复 `v2.8` 麦克风按钮变异重发旧指令 Bug（`OverlayService.kt:186`）**：`runAgentCommand()` 派发成功后第一行立即清空 `inputField` 并复位右侧按钮为 `🎙`；最近指令保留在历史条供点选，不再污染输入框。

### 3.6 `MainActivity` 三 Tab 信息架构与实时遥测面板

彻底拆解 `MainActivity.kt`（1,262 行），移除冗余的「保存并同步」按钮（由 `MainSettingsViewModel` `StateFlow` 驱动即时生效 + 200ms 防抖自动同步至 `OverlayService`），统一删除重复的 `ModelPreset` 全面复用 `:core/ProviderPreset`：

- **Tab 0 · 首页（启动、权限引导与实时引擎诊断）**：
  1. Hero 卡片：浮光随行引擎总开关 + 随时待命唤醒开关 + 全宽 `[▶ 唤起浮光 / ■ 收起浮光]` CTA；
  2. **分 ROM 渐进式权限就绪条**：缺失权限时置顶展示 1-2-3 步骤条，集成 `OemPermissionHelper` 针对 HyperOS / ColorOS / OriginOS / HarmonyOS 精准跳转「允许受限制的设置（Android 14–16 侧载解锁）+ 无障碍 + 悬浮窗 + 自启动/电池无限制」；全部就绪后自动折叠为绿色单行 `✓ 4/4 核心权限就绪`；
  3. **实时引擎诊断摘要条**（点击展开 `DiagnosticDashboardSheet`）：由 `AgentTelemetryBus` 驱动，**全部展示生产真实遥测**——语音通道与 TTFT-ASR（如 `WS流式 210ms · 硬件AEC开启`）、上轮 VLM 耗时与**真实云端 KV-Cache 命中率**（`cached_tokens / prompt_tokens`）、抓帧通道（`API34 零闪烁` / `Alpha 降级`）及平均人工让权响应耗时（ms）。
- **Tab 1 · 技能与隐私（Skills, Personalization & Privacy Shield）**：
  - 将错放在设置页的「个性化指令（Custom Instructions）」归位至此；快捷工作流支持模板预览与底部弹窗新建；新增**人机优先与隐私盾**卡片（自动让权灵敏度、切出自动挂起时长、**隐私保护应用零截屏黑名单**）。
- **Tab 2 · 设置（4 张内聚卡片替代 475 行瀑布）**：
  1. **模型与视觉大脑**：统一 `:core/ProviderPreset`（内置 Qwen-VL / UI-TARS / GUI-Owl / AutoGLM-Phone / DeepSeek / Gemini / OpenAI 兼容坐标规范）、Base URL / Key / 自适应思考开关 + `[测试连接]`（实测返回首包耗时与 SSE 支持状态）；
  2. **流式语音与播报**：语音通道选择（`WebSocket 实时 / 按需离线 / HTTP 兜底 / 系统识别`）、离线模型下载管理（显示精确 MB 与 SHA-256 校验）、4 档 `VoiceFeedbackPolicy`、硬件 AEC/NS 实测徽章与 3 秒自测按钮；
  3. **浮光形态与单手手感**：灵动岛形态、拇指微柄左/右手偏好、挖孔 X/Y 实时校准、系统实时动态（Android 16 Live Updates / HyperIsland）避让开关；
  4. **协议工具、安全与驱动后端**：用户自配 MCP Server 列表、4 档 `ApprovalMode`、可选 Tier-2 Shizuku 开关、`[核心自检]` 与自动脱敏日志导出。

---

## 四、「用户操作永远优先」人机仲裁协议（Human-First Priority Arbiter）

### 4.1 架构铁律与避坑声明

> **方向盘契约（Steering Wheel Contract）**：任何时刻，人类手指触控屏幕、按下系统导航键或切换前台应用，都拥有高于 Agent 的绝对优先权。系统必须在 **< 50ms** 内完成「停手势 → 断 SSE → 锁截屏 → 撤浮层 → 柔提示」，绝不允许 Agent 将用户切出的微信或桌面强行拉回旧 App。

- **关键 Android SDK 避坑**：**严禁在 `opensky_accessibility_config.xml` 中开启 `FLAG_REQUEST_TOUCH_EXPLORATION_MODE`！** `AccessibilityEvent.TYPE_TOUCH_INTERACTION_START` 仅在开启触摸探索（TalkBack 模式）时才由系统派发，开启该 Flag 会把整机单击变成朗读选中、双击才触发，直接瘫痪正常手机使用。
- **正确零 Root 方案**：采用 **「`AgentActionLease` 动作租约 + `epochId` 单调代际锁 + 四路原生标准信号融合」**，无需 Root、无需私密 API、全国产 ROM 通用实现 **8–45ms 级人类接管感知**。

### 4.2 状态机与核心 Kotlin 契约（`:core/HumanPriorityArbiter.kt`）

```kotlin
package app.opensky.core

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class ArbiterState { IDLE, AGENT_ACTIVE, HUMAN_YIELDED, PAUSED_BY_USER }

enum class TakeoverReason {
    OUTSIDE_PHYSICAL_TOUCH,      // 信号 1: 单哨兵 FLAG_WATCH_OUTSIDE_TOUCH + 1帧自窗防误触核验 (20-32ms)
    GESTURE_CANCELLED_BY_HUMAN,  // 信号 2: GestureResultCallback.onCancelled() (5-15ms)
    UNEXPECTED_A11Y_INTERACTION, // 信号 3: 非租约期 Click/Scroll/TextChanged (15-40ms)
    FOREGROUND_APP_ESCAPE,       // 信号 4: 主动切桌面/系统栏/无关隐私 App (20-45ms)
    HARDWARE_KEY_STOP,           // 硬件紧急键: Volume-Down (onKeyEvent)
    SECURITY_OR_PRIVACY_BARRIER, // FLAG_SECURE / 敏感空树 / 隐私黑名单 / 静默丢点击
    MANUAL_PAUSE_BUTTON          // 用户点击拇指柄/抽屉「暂停」
}

data class AgentActionLease(
    val leaseId: Long,
    val touchLeaseUntilMs: Long,     // 仅物理 dispatchGesture 设为 duration + 120~180ms；节点直触为 0ms
    val eventLeaseUntilMs: Long,     // 过滤本次动作触发的无障碍回调 (+400~600ms; OPEN_APP +1600ms)
    val expectedTargetPkg: String? = null
)

data class PreYieldSnapshot(
    val yieldedAtMs: Long,
    val reason: TakeoverReason,
    val beforePkg: String,
    val beforeActivity: String,
    val beforeTreeHash: String,
    val activeEpochId: Long
)

interface HumanPriorityArbiter {
    val currentEpochId: Long
    val state: ArbiterState
    val isScreenshotAllowed: Boolean // 同步原子闸门：非 AGENT_ACTIVE 一律 false！

    fun beginAgentTurn(): Long       // 递增并返回新 epochId
    fun isEpochCurrent(epochId: Long): Boolean
    fun acquireActionLease(kind: ActionLeaseKind, durationMs: Long, targetPkg: String? = null): AgentActionLease
    fun shortenTouchLeaseAfterGestureComplete(leaseId: Long)

    // 四路原生信号入口（线程安全、非阻塞、<2ms）
    fun onOwnOverlayTouchDown(downTimeMs: Long) // 2A/2B/3 自身 dispatchTouchEvent(ACTION_DOWN) 同步登记防自误触
    fun onOutsideTouchDetected(downTimeMs: Long, nowMs: Long): Boolean
    fun onGestureCancelledBySystem(nowMs: Long): Boolean
    fun onAccessibilityUserEvent(eventType: Int, pkg: String, scrollDelta: Int, nowMs: Long): Boolean
    fun onWindowChanged(newPkg: String, newActivity: String, isSystemLauncherOrUi: Boolean, isPrivacyDenylisted: Boolean, nowMs: Long): Boolean
    fun onSecurityBarrierDetected(reason: String, nowMs: Long)

    // 续接：构建 [HUMAN_INTERVENED_RESUME] 增量上下文
    fun resumeFromYield(afterPkg: String, afterActivity: String, afterTreeHash: String, userNote: String? = null): String
}
```

### 4.3 四路 `<50ms` 人工接管信号融合矩阵

| 信号源 | Android 原生实现机制 | 实测延迟 | 判定条件与抗误触过滤（False-Positive Immunity） |
| :--- | :--- | :---: | :--- |
| **信号 1：单哨兵触控感知** | 仅在单一活跃锚点（如 2A）携带 `FLAG_WATCH_OUTSIDE_TOUCH`，监听 `MotionEvent.ACTION_OUTSIDE`（或按 `event.downTime` 全局去重） | **20–32 ms**<br>（含 1 帧自身窗口核验） | `state == AGENT_ACTIVE && now > lease.touchLeaseUntilMs`。**防多窗自误触门控**：2A/2B/3 任一自身窗口收到 `ACTION_DOWN` 时同步调用 `onOwnOverlayTouchDown(event.downTime)`；哨兵收到 `ACTION_OUTSIDE` 后延后 1 帧（~16ms）核验 `event.downTime != lastOwnOverlayDownTimeMs` 才触发让权，彻底避免点 2A 展开或拖 2B 时假自让权。 |
| **信号 2：合成手势硬件碰撞** | `dispatchGesture()` 的 `GestureResultCallback.onCancelled()` | **5–15 ms** | Android `InputDispatcher` 在真人手指碰屏瞬间自动打断合成手势，排除本服务主动取消后准确率 100%。 |
| **信号 3：无障碍主动交互事件** | `opensky_accessibility_config.xml` 增量开启 `typeViewClicked \| typeViewLongClicked \| typeViewScrolled \| typeViewTextChanged` | **15–40 ms** | 事件包名非本应用且 `now > lease.eventLeaseUntilMs`。**防轮播/跑马灯误触**：`TYPE_VIEW_SCROLLED` 仅在过去 `600ms` 内伴随信号 1（`ACTION_OUTSIDE`）或主列表容器突发位移时才触发，自动过滤广告 Banner 自动轮播。 |
| **信号 4：前台应用逃逸 + 硬件紧急键** | `TYPE_WINDOW_STATE_CHANGED` + 硬件音量下键（`flagRequestFilterKeyEvents` + `android:canRequestFilterKeyEvents="true"`） | **20–45 ms** | ① 窗口逃逸：非 `expectedTargetPkg` 且切回桌面 / 下拉通知栏 / 切入隐私黑名单或其他无关 App（豁免合法系统权限弹窗），**绝不交由 `ActionGuard` 强拉回旧 App**；<br>② **严格作用域 `onKeyEvent()`**：只要 `state != AGENT_ACTIVE` 一律直接 `return false` 绝不拦截正常音量调节；仅在 `AGENT_ACTIVE` 时响应音量下键急停（且当外放媒体活跃时默认支持「双击音量下」避免误吞调音量）。 |

### 4.4 `<50ms` 让权时序、隐私零截屏铁律与 `FLAG_WINDOW_IS_OBSCURED` 支付全净空

```mermaid
sequenceDiagram
    autonumber
    participant User as 用户手指/按键
    participant Arb as HumanPriorityArbiter
    participant Orch as AgentOrchestrator / VLM
    participant Obs as TurnObservationManager
    participant Host as OverlayWindowHost

    User->>Arb: T=0ms 触碰屏幕 / 切微信 / 遇 FLAG_SECURE
    Arb->>Arb: T=10ms epochId++ & screenshotAllowed.set(false)
    par 瞬时并发阻断 (<25ms)
        Arb->>Orch: 取消在途 OkHttp SSE Call + 清空待执行动作队列
        Arb->>Obs: 终止 waitForUiSettle / 后台预抓帧 (硬禁一切截屏与树遍历)
        Arb->>Host: 0ms 立刻摘除 Layer 1 与 Layer 3 (安全壁垒态同步摘除 2A+2B 全部浮层!)
    end
    Note over Host: 安全与支付页 0 个残余 Overlay，保证 FLAG_WINDOW_IS_OBSCURED == 0 且 PARTIALLY_OBSCURED == 0
    Host-->>User: T=20ms 普通让权靠 L2 琥珀边提示；安全壁垒态靠系统通知/Live Update「继续」与语音唤回
    Note over User: 用户手动输密码/滑验证码/支付 (0 截屏, 0 遮挡, 0 干扰)
    User->>Arb: 点击「继续」(L2 或通知栏 Action) 或口头说「浮光，继续」
    Arb->>Obs: 重开 screenshotAllowed & 采集最新 Paired Observation
    Arb->>Orch: 注入 [HUMAN_INTERVENED_RESUME] 页面 Diff + 用户补充指令，接力续跑
```

- **隐私零截屏铁律**：进入 `HUMAN_YIELDED` 后，`captureScreen()` 与 `dumpControls()` 入口同步校验 `humanPriorityArbiter.isScreenshotAllowed`，保证用户切出回微信或输入银行密码期间 **0 帧截屏、0 节点遍历、0 字节上传**。
- **分级浮层净空协议（同时满足 `FLAG_WINDOW_IS_OBSCURED == 0` 与 `FLAG_WINDOW_IS_PARTIALLY_OBSCURED == 0`）**：
  - 金融/支付类 App 的防点击劫持不仅检测 `FLAG_WINDOW_IS_OBSCURED`，只要全屏目标窗口任意一角被 `TYPE_APPLICATION_OVERLAY` 重叠即触发 **`MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED`**（且 API 31+ 敏感窗口调用 `setHideOverlayWindows(true)` 也会强制隐藏普通悬浮窗）。
  - **普通 `HUMAN_YIELDED`（非安全壁垒）**：在 **0ms 立刻 `removeView` 全屏 Layer 1**（彻底取消 600ms 全屏琥珀脉冲！）并收起 Layer 3，仅在紧凑的 Layer 2A/2B 边缘做柔和琥珀高亮，供单手点 `▶ 继续`。
  - **`SECURITY_OR_PRIVACY_BARRIER`（命中 `FLAG_SECURE`、`isPassword`、`accessibilityDataSensitive` 或隐私/金融黑名单）**：在 **0ms 立刻摘除全部悬浮窗口（L1 + L2A + L2B + L3 全部 `removeView`）**，确保整个屏幕 **0 个叠加 Overlay**（双重标志位绝对归零）；改为通过 **系统通知 / Android 16 Live Update 的「继续」Action 按钮** + **语音口令「浮光，继续」** 承接续跑，待监听到安全窗口退出后再自动恢复 Layer 2 锚点！
- **温和自动挂起（Anti-Haunting Timer）**：在当前 App 内手动操作时保持 `HUMAN_YIELDED` 45 秒（每次触控自动续期）；若用户切走至桌面/其他 App，静默等待 15 秒后温和挂起回 `IDLE_ISLAND`（保留任务快照 5 分钟供一键恢复）。
- **无损上下文续接（`[HUMAN_INTERVENED_RESUME]`）**：用户点「继续」或语音续跑时，绝不重放旧 `epochId` 残留计划，而是采集新画面并与 `PreYieldSnapshot` 比对，生成紧凑声明头（含持续时间、页面跃迁、用户附加语音指令及 *"Respect all changes the user just made; do NOT undo them"* 约束），无缝接力。

---

## 五、全双工流式语音交互架构（Full-Duplex Streaming Voice & Output）

### 5.1 彻底根治 `v2.8` 语音并发死锁与 5.8× 流量黑洞

`v2.8` 的 `VoiceInputManager.kt` 同时存在四大致命缺陷：① 累计 WAV HTTP 重传导致 6 秒指令上传 35 秒等效音频（5.8× 成本放大 + 1.0–1.5s 尾延迟）；② `listening` / `standby` / `bargeIn` 三条协程争抢硬件 `AudioRecord`、取消无 `join()`、ABA `finally` 相互清零标志位，且 `stopAndAwaitRelease()` 与 `destroy()` 完全漏掉 `bargeInJob`；③ 在 `rec.read()` 主循环内同步阻塞等待 HTTP ASR 导致丢帧与失聪；④ `if (isTtsSpeaking()) continue` 粗暴静音阻断真全双工抢话。

**v3.0 重构核心**：引入全局唯一硬件持有者 **`AudioCaptureHub`**，用单协程 20ms/32ms 固定采样泵 + `Mutex` + 单调代际 `sessionEpoch: AtomicLong` 串行化切换消费者模式，实现 **`STANDBY_WAKE ↔ ACTIVE_DICTATION ↔ TASK_BARGE_IN ↔ CLARIFY_DIRECT_REPLY` 0ms 无缝热交接**，永不再反复销毁/重建硬件 `AudioRecord`。
- **Android 14+（API 34+）`FOREGROUND_SERVICE_MICROPHONE` 合规启停**：`OverlayService` 后台/开机常驻时**先仅以 `FOREGROUND_SERVICE_TYPE_SPECIAL_USE` 启动**，仅当可见悬浮窗已挂载或由用户前台/无障碍显式触发开麦时，才动态提升为 `FOREGROUND_SERVICE_TYPE_SPECIAL_USE | FOREGROUND_SERVICE_TYPE_MICROPHONE`，彻底避免后台冷启抛出 `ForegroundServiceStartNotAllowedException` / `SecurityException`。

```mermaid
flowchart LR
    subgraph HW["唯一硬件采集与回声治理 (AudioCaptureHub)"]
        REC["唯一 AudioRecord (16kHz Mono PCM16)\n双配置自适应 AudioSource (严禁切 MODE_IN_COMMUNICATION)\n+ AcousticEchoCanceler + NoiseSuppressor\n+ API 29+ isClientSilenced & 120零帧抢麦看门狗"]
        VAD["VadEngine SPI\nv2.9: AdaptiveEnergyZcrVad (+0MB)\nv3.0: SileroVadEngine (~1.8MB ONNX, <1ms/32ms)\n+ -50dBFS 残余回声底噪门控 + 稳态风扇噪声逃逸"]
    end

    REC --> VAD
    VAD -->|IDLE_OFF| OFF["真正释放 AudioRecord"]
    VAD -->|STANDBY_WAKE| WAKE["环形缓冲 -> 异步短句唤醒\n(不阻塞 rec.read 线程)"]
    VAD -->|ACTIVE_DICTATION / CLARIFY| ASR["StreamingAsrEngine SPI\n主: DashScope fun-asr-realtime WSS (100ms/3200B)\n备: OpenAI/Gemini WSS · 按需 sherpa-onnx · HTTP兜底"]
    VAD -->|TASK_BARGE_IN| BARGE["BargeInController\n两级门控: 强停词+SNR / 唤醒前缀\n媒体自适应 (-30 / -44 dBFS)"]

    ASR --> VFR["VoiceFocusRouter\n(强绑定 OverlayUiState 7态)"]
    BARGE --> VFR
    VFR -->|NEW_COMMAND| GATE["StreamingIntentGate\n否定前缀拦截 + 仅可逆 OPEN_APP 抢跑"]
    VFR -->|CLARIFY_DIRECT_REPLY| CLARIFY["直填澄清卡 + 650ms 静音自动提交"]
    VFR -->|APPROVAL_VOICE_GUARD| APPROVE["高危禁语音允许 · 语音永远可取消"]
    VFR -->|TASK_BARGE_IN| ORCH["AgentOrchestrator\nPlanOutcome.InterruptedByBargeIn"]

    TTS["VoiceOutputManager (TtsEngine SPI)\nUtteranceId 严格比对 + onStop\n4档里程碑 + 可选云端流式 PCM"] -.->|HAL AEC 参考或软件降敏| REC
```

### 5.2 关键权衡裁决一：`AudioSource`、硬件 AEC 与国产 ROM 抢麦看门狗

综合 `MiniSkydive-Android` 实测教训与国产 ROM 音频 HAL 特性，制定明确可执行的**双配置自适应策略**：

1. **铁律：严禁调用 `audioManager.mode = AudioManager.MODE_IN_COMMUNICATION`**！
   - 切换系统通话模式会在 HyperOS / ColorOS / OriginOS 上强行将外放路由切至听筒、拉低蓝牙 A2DP 音质至 HFP 8kHz 并压制抖音/音乐播放。
2. **双配置自适应选择（`AudioRoutingProfile`）与 HAL 现实约束兜底**：
   - **配置 A：`DUPLEX_AEC`（优先尝试的真全双工态）**
     - 触发条件：`VoiceFeedbackPolicy != SILENT` 且 `!audioManager.isMusicActive` 且该设备未被标记 `aecFallbackToMediaSafe`。
     - 参数：`AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16000, CHANNEL_IN_MONO, ENCODING_PCM_16BIT)`，显式绑定 `AcousticEchoCanceler.create(rec.audioSessionId)` 与 `NoiseSuppressor.create(rec.audioSessionId)`；`VoiceOutputManager` 同步使用 `AudioAttributes.Builder().setUsage(USAGE_VOICE_COMMUNICATION).setContentType(CONTENT_TYPE_SPEECH)`。
     - **HAL 与音量总线现实提示（重要约束）**：在不切 `MODE_IN_COMMUNICATION`（保持 `MODE_NORMAL`）的前提下，部分高通/联发科 OEM HAL 的 VoIP DSP 回声参考路径可能处于未耦合状态（表现为 `AEC.enabled == true` 但实际消除量 ≈ 0 dB），且 `USAGE_VOICE_COMMUNICATION` 默认映射至 `STREAM_VOICE_CALL` 音量总线（可能与用户侧边媒体音量键脱节或误走听筒）。
     - **自动运行时回声泄漏检测器（Auto Echo-Leak Demotion）**：`AudioCaptureHub` 在 TTS 播放期间持续监测麦克风帧 RMS 与 TTS 播放起止的时间相关性；若连续 2 句播报出现回声泄漏触发假打断（或 3 秒自测检出无有效回声抵消 / 走听筒），**自动将该机型持久化降级为配置 B（`MEDIA_SAFE`）**，并在诊断面板透明提示，彻底杜绝自打断死循环！
   - **配置 B：`MEDIA_SAFE`（外放媒体共存 / 常驻待命 / 机型自动降级态）**
     - 触发条件：`audioManager.isMusicActive == true`，或处于 `STANDBY_WAKE` / `SILENT` 模式，或 `AcousticEchoCanceler.isAvailable() == false`，或被回声泄漏检测器/自测降级。
     - 参数：`AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, ...)` + 尽力绑定 `AEC/NS`；TTS 改走 `USAGE_ASSISTANT + CONTENT_TYPE_SPEECH`（走媒体音量总线外放，100% 跟随媒体音量键、绝不切听筒）；**废除 `v2.8` 的 `if (isTtsSpeaking()) continue` 全盲静音**，改为播报期动态提升人声能量门槛 `1.8×` + 结合 `audioManager.isMusicActive` 切换自适应门限（外放音乐/视频时 `-30 dBFS`、安静环境 `-44 dBFS`，持续 7 帧 ≈ 224ms 才触发打断），既防回声误触又允许用户大声喊「浮光停」随时抢话。
3. **Android 10+ 麦克风被抢占自动恢复看门狗（Zero-Window + `isClientSilenced`）**：
   - API 29+ 注册 `AudioManager.AudioRecordingCallback`，实时感知 `AudioRecordingConfiguration.isClientSilenced()`（微信语音、抖音拍摄或系统录音抢占麦克风时零延迟获知）；
   - 同步叠加 `MiniSkydive-Android` 实测有效的**全零帧看门狗**：当 `powerManager.isInteractive == true`（亮屏态，熄屏自动暂停采集省电）且连续 **120 帧 32ms（≈3.84 秒）** 读出全零 PCM 时，判定被国产 ROM 静默抢麦，触发受控释放并以指数退避（`1s → 2s → 4s → 8s`，最多 5 次）重连，避免死锁或耗电空转。

### 5.3 关键权衡裁决二：APK 体积预算（含 Android 15/16 16KB 页对齐实算）与 VAD / 流式 ASR 分层选型

> **关键工程核算（16KB Page-Alignment Reality Check）**：AGP 8+ 默认且 Android 15/16 强制要求 `packaging.jniLibs.useLegacyPackaging = false`（16KB 页对齐，APK 内 `.so` **不压缩存储**）。`sherpa-onnx` 单 ABI (`arm64-v8a`) AAR 压缩包虽仅 ~7.2 MB，但展开后未压缩原生库为 `libonnxruntime.so` (~15 MB) + `libsherpa-onnx-jni.so` (~3.7–4.6 MB) = **~18.7–19.6 MB**，叠加 `silero_vad.onnx` (~1.8 MB, `noCompress`) 后总原生增量约为 **+20.5–21.5 MB**。严禁通过倒退开启 `useLegacyPackaging = true` 破坏 16KB 页对齐来虚造包体数字！

| 阶段 / 构建风味 | 组件构成 | APK 实测增量（`arm64-v8a`, 16KB 对齐） | 预计 Release APK 总大小（R8） | 首字延迟（TTFT-ASR） | 成本 / 离线能力 |
| :--- | :--- | :---: | :---: | :---: | :--- |
| **`v2.8` 基线** | 无 R8 Debug APK + 640ms 累计 WAV HTTP POST | — | 18.01 MB (Debug) | 1,000–1,500 ms | 5.8× 重复计费，无离线 |
| **`v2.9` / `cloudOnly` 极简风味** | 纯 Kotlin `AdaptiveEnergyZcrVad`（非对称 `+12dB/+6dB` + 风扇噪声逃逸）+ **OkHttp WSS 主通道（DashScope `fun-asr-realtime`）** | **+0.0 MB** | **~10.5 MB**（硬上限 **≤ 12 MB**） | **200–350 ms** | ~$0.00009/s（省 80%+ 流量与费用），大陆直连零 GMS，适合极致轻包体需求 |
| **`v3.0.0` `fullNeuralVad` 默认正式版** | **16KB 对齐单 ABI `sherpa-onnx` (`arm64-v8a`, 未压缩 `.so` ~19 MB) + `silero_vad.onnx` (~1.8 MB, `noCompress += "onnx"`)** + 云端 WSS 主通道（DashScope / OpenAI / Gemini BYOK） | **+~21 MB**（下载传输层经 HTTP/商店压缩后仅增 ~9 MB） | **~31–33 MB**（硬上限 **≤ 34 MB**，比 MiniSkydive 263.4 MB 小近 **8×**） | **180–280 ms** | 神经 VAD (`<1ms/32ms`) + `-50 dBFS` 门控削减 80%+ 误触发与无效云端计费；**一次备好离线 ASR 运行时，无需重装 APK** |
| **`v3.1` 离线扩展包（按需外置）** | 通过 `OkHttp` 断点续传 + SHA-256 校验（优先国内镜像 / `hf-mirror.com`）下载至 `context.getExternalFilesDir(null)/asr_models/`（**零存储危险权限**） | **+0.0 MB**（外置存储） | **~31–33 MB** | **90–180 ms**（纯端侧零 RTT） | 两个精选真流式包可选：<br>• **极速中文包**：`streaming-zipformer-zh-14M` int8（~25.3 MB，精简归档 <30 MB，RAM <150 MB）<br>• **中英双语包**：`streaming-paraformer-bilingual-zh-en` int8（~226 MB，RAM ~400 MB）<br>空闲 90s 自动 `release()` 释放 Native RAM；**明确拒绝**内置非流式高内存的 `SenseVoice-Small`（550–750 MB RAM） |

> **双风味零分叉**：通过 `VadEngine` SPI，Gradle 同步产出 `fullNeuralVad`（默认主发版，≤ 34 MB，支持端侧 Silero VAD 与按需离线 ASR）与 `cloudOnly`（极简云端版，≤ 12 MB），业务层 0 分叉。

### 5.4 核心语音 Kotlin 接口契约（`app.opensky.android.voice`）

```kotlin
package app.opensky.android.voice

enum class CaptureMode { IDLE_OFF, STANDBY_WAKE, ACTIVE_DICTATION, TASK_BARGE_IN, CLARIFY_DIRECT_REPLY, APPROVAL_VOICE_GUARD, GEMINI_LIVE_PASSTHROUGH }
enum class AudioRoutingProfile { DUPLEX_AEC, MEDIA_SAFE }
enum class VoiceFeedbackPolicy { SILENT, MILESTONES_ONLY, SUMMARY_ONLY, ALWAYS }

data class VadFrameDecision(
    val speechProb: Float,       // Silero VAD [0..1]；能量 VAD 归一化映射
    val rmsDbfs: Float,          // 如 -42.5f
    val isSpeech: Boolean,       // speechProb >= 0.50f && rmsDbfs >= dynamicFloorDbfs
    val shouldInvalidateEarly: Boolean // Freefall 非对称作废门限 (+6dB 尾音延续)
)

interface VadEngine {
    val name: String
    val frameSamples: Int        // 512 (32ms @ 16kHz)
    fun reset()
    fun processFrame(pcm16: ShortArray, noiseFloorDbfs: Float, dynamicSpeechFloorDbfs: Float): VadFrameDecision
    fun release()
}

data class AsrPartialEvent(
    val sessionEpoch: Long,
    val stableText: String,      // 白色已定稿前缀（双色字幕）
    val tentativeText: String,   // 冰青色未定稿尾部
    val isFinal: Boolean,
    val ttftMs: Long? = null
)

interface StreamingAsrEngine {
    val providerId: String       // "dashscope_fun_asr_ws" | "openai_realtime_ws" | "gemini_live_ws" | "sherpa_offline" | "http_wav_fallback"
    suspend fun openSession(sessionEpoch: Long, hotwords: List<String>, onEvent: (AsrPartialEvent) -> Unit)
    suspend fun pushPcm16(pcmBytes: ByteArray) // 100ms = 3200B 二进制帧，零 Base64 膨胀
    suspend fun finishUtterance()
    suspend fun abortSession()
}

interface TtsEngine {
    val engineId: String         // "android_system_tts" | "dashscope_cosyvoice_ws"
    fun speak(text: String, utteranceId: String, profile: AudioRoutingProfile, onDone: (String) -> Unit)
    fun stopImmediately()        // <30ms 硬件抢话闭嘴
    fun release()
}
```

### 5.5 语音焦点路由、否定词安全门控与四档里程碑播报

1. **`VoiceFocusRouter`（修复 `ASK_USER` 与审批语音被吞）**：
   - 将所有识别流与当前 7 态 `OverlayUiState` 严格绑定：`NEED_INPUT_CLARIFY` 态下流式字幕直接写入澄清卡、模糊高亮选项芯片并在句尾静音 `650ms` 自动提交（彻底终结 `v2.8` 被 `bargeInMonitor` 吞掉导致傻等 60 秒的 Bug）；
   - `HIGH_RISK_APPROVAL` 态下贯彻 ***"超时绝不等于同意"*** 与分层原则：语音**随时**可说「取消/别买/停」立即中止；`requireManualTap == true`（`PAY`/`DELETE`/`RUN`）**严禁语音放行**，若用户口头说「允许」则温和语音提示并轻脉冲高亮手动「允许」键。
2. **否定词安全的 `StreamingIntentGate` + 修复 `nativeSpeechStartMs` 泄漏**：
   - 每次原生 `SpeechRecognizer` 触发 `onBeginningOfSpeech` / `onResults` / `onError` 均重置 `nativeSpeechStartMs`（修复 `v2.8` 第 2 轮起防抖失效问题）；
   - `StreamingIntentGate` 在规则匹配前增加否定/取消前缀阻断词表（`别 / 不要 / 不用 / 别帮我 / 暂停 / 取消 / 算了 / don't / not / stop`），且将半句提前执行**严格收敛至唯一最可逆动作：`OPEN_APP`**（移除易误触的半句 `BACK`/`SCROLL`，并配底部 `[撤销]` 芯片）。
3. **防办公/电视误触的两级 `BargeInController`**：
   - **彻底删除 `BargeInController.kt:62` 的 `raw.length >= 3` 无条件打断**！改为两级门槛：① 免唤醒直达仅限强控制词（`停/停下/别动/取消/别点/等等/暂停`）+ 满足媒体自适应 SNR 门限；② 任意转向句必须带唤醒前缀/转向前缀（`浮光，换成…` / `等等，改成…`），或用户点击拇指微柄/抽屉麦克风。
4. **四档 `VoiceFeedbackPolicy` 与 `VoiceOutputManager` 竞态修复**：
   - 语音发起任务默认启用 `MILESTONES_ONLY`（仅在跨 App 启动、升档深思、追问/审批、终态总结 4 个里程碑用 ≤15 字自然短句播报，常规点击静默不啰嗦）；
   - `VoiceOutputManager` 维护 `@Volatile var activeUtteranceId: String?`，覆写 `UtteranceProgressListener.onStop(utteranceId, interrupted)`，**仅当回调 `utteranceId == activeUtteranceId` 时才将 `speaking` 置为 `false`**，根治连播两句时的回声自打断竞态；并通过 `TtsEngine` SPI 预留 DashScope CosyVoice / Qwen-TTS 流式 PCM 播放（`AudioTrack(MODE_STREAM)`，首包 <300ms）。

---

## 六、真流式任务执行与高成功率内核（True Pipelined Execution + Hybrid Perception + True KV-Cache）

### 6.1 安全流式管线化执行器（`StreamGuard` + `PipelinedStepExecutor`）

彻底升级 `v2.8` 仅做 UI 预览、字段残缺且等整包结束才执行的 `StreamingStepExtractor`，融合 **Freefall `StreamGuard (attempt, offset)`**、**MiniSkydive Issue `#3` 截断禁 Flush** 与 **Freefall 预渲染目标高亮** 三大工程机制：

```kotlin
package app.opensky.core

sealed interface PlanOutcome {
    data class Completed(val plan: AiPlanResult, val executedDuringStream: List<ActionStep>, val usage: TokenUsageTelemetry?) : PlanOutcome
    data class InterruptedByBargeIn(val hint: String, val executedDuringStream: List<ActionStep>) : PlanOutcome
    data class InterruptedByHumanTakeover(val reason: TakeoverReason, val executedDuringStream: List<ActionStep>) : PlanOutcome
    data class TruncatedOrStreamError(val cause: String, val executedDuringStream: List<ActionStep>) : PlanOutcome
    data class Failed(val error: String) : PlanOutcome
}

data class StreamDelta(val attempt: Int, val offset: Int, val chunk: String)

class StreamGuard(private val maxPendingOutOfOrder: Int = 256) {
    private var activeAttempt: Int = 0
    private var nextExpectedOffset: Int = 0
    private val pending = sortedMapOf<Int, String>()
    private val committedPrefix = StringBuilder()
    private val retryReplayBuffer = StringBuilder()
    var diverged: Boolean = false; private set

    /** 仅当 delta 属于合法连续序列时返回新文本；若重试流与已执行前缀发生任何分歧，立即置 diverged=true 熔断！ */
    fun ingest(delta: StreamDelta, hasExecutedSteps: Boolean): String? { /* 详见实现规范 */ TODO() }
}
```

- **全保真流式解析与安全抢跑白名单（`PipelineEligibilityGate`）**：
  - 统一复写完整单步 JSON 解析（保留 `x2, y2, w, h, durationMs, options, effect, reason` 全部字段，修复 `VisionAiClient.kt:853-870` 丢字段缺陷）。
  - **可管线化抢跑白名单（严苛边界）**：
    1. `OPEN_APP`（批内第 1 步且 `effect == NONE`）：最高收益，将 400–1200ms App 冷启动与剩余 Token/语音摘要生成并行折叠；**硬边界同第 2 条**：因 `OPEN_APP` 必然触发前台包名/窗口跳变，同一流中排在其后的任何屏幕坐标/编号步骤（`CLICK_NUMBER`/`TAP`/`SWIPE`）必须**全部作废丢弃**，强制进入下一轮针对新前景页重新观测！
    2. `CLICK_NUMBER` / `TAP`（仅限批内第 1 步 + `RiskClassifier.assess() == NONE` + `StaleFrameGuard` 零突变 + **执行前实时复检目标节点 `text/role/bounds` 与计划快照一致**）；一旦第 1 步引发窗口/包名跳变，流中后续坐标步立即作废重观测，严禁盲点！
    3. `TYPE(submit = false)`（紧随已聚焦输入框，经单协程 FIFO `TurnExecutionChannel` 串行执行，不可并发）。
  - **严禁管线化**：`TYPE(submit = true)`、`ASK_USER`、`DONE`、`ZOOM`、`RECALL_SCREEN` 以及任何 `RiskEffect != NONE` 的步骤，必须等 SSE 正常闭合后统一风控终审。
- **异常/打断一致性铁律**：
  - **截断禁 Flush（MiniSkydive `#3`）**：遇 `finish_reason == "length"` 或网络异常断开，立即丢弃未闭合尾部 JSON，**绝不 flush 残缺步骤**；已执行成功的步骤记录在 `executedDuringStream`，如实记入 `TaskMemory` 与 `PrefixCacheSession` 后进入下一轮重观测（绝不重放已生效点击）。
  - **显式 `PlanOutcome` 根治二次 Barge-In 误判完成（P0-1 闭环）**：`AgentOrchestrator` 主循环取消 `activePlanJob` 时返回 `PlanOutcome.InterruptedByBargeIn`（而非伪装成空 `AiPlanResult` 落入 `steps.isEmpty()`），在任何 `steps.isEmpty()` 分支之前最优先处理打断与转向！
  - **感官降延迟（Freefall 技巧）**：在步骤安全核验或审批弹出瞬间，提前在 Layer 1 渲染目标控件柔和定位框/涟漪，削减 300–400ms 主观等待感，同时保持 100% 安全闸门。
- **`VisionAiClient` 传输层三大修复**：
  1. **Gemini 全面切流式 + 清除 3 处 URL API Key 泄漏**：将 `VisionAiClient.kt:249, 318, 700` 的 `?key=$key` 全部迁移至 `x-goog-api-key` 请求头；`callGeminiNative` 切换为 `:streamGenerateContent?alt=sse` 并复用可取消 SSE 读取器；
  2. **SSE 尾流 80ms 排空保活连接池**：收到 `finish_reason` 后不再直接 `break` 杀掉 HTTP/1.1 TCP/TLS 连接，改为有界 `80ms` 快速排空至 `[DONE]`/EOF 再归还 OkHttp 连接池，连续多轮每步直接省 **150–300ms** 建连握手延迟；
  3. **全回调 `sessionGuard.isCurrent(sessionId)` + `stopAll()` 同步取消 `activePlanJob` 与 OkHttp `Call`**（彻底关闭 P0-2 幽灵状态回写）。

### 6.2 混合感知内核：树健康度评分 + 局部放大裁剪 + 繁忙动画抑制 + 真 `waitForUiQuiet`

1. **`TreeHealthScorer`（`<0.5ms` 零硬编码混合定位路由，融合 `Agent S2` MoG + `DroidRun`）**：
   - 每轮采集压缩无障碍树（限制 `maxDepth = 24`，丢弃零尺寸/不可见容器，保留紧凑 `#1..#N` 短编号与归一化中心坐标）后，在 `<0.5ms` 内计算 `TreeHealthReport`：
     - **触发 `vision_required = true`（自动附带截图或升档 `DETAILED`）的通用条件**：① 可见可交互/含文本节点 `< 5` 且屏幕非纯黑（典型 Flutter 未开 Semantics / 游戏 / 自定义 Canvas / 弹窗图片广告）；② 前台包含 `android.webkit.WebView` 或巨型 `SurfaceView/TextureView` 且子树覆盖率 `< 30%`；③ 上一步基于控件树执行动作后，本地步级校验器检测到界面无变化（No-Op）。
     - **主动局部放大裁剪（`GUI-Eyes` + `ZoomMapper`）**：当 VLM 请求 `ZOOM` 或针对高密小控件连续两次点偏时，以目标区域为中心输出 2× 高清裁剪图，避免全屏上传超高分辨率原图。
     - **多模型原生坐标规范适配**：在 `VisionAiClient` 抽象 `ModelDialectAdapter`，原生兼容 `Qwen-VL` / `UI-TARS-1.5/2` / `GUI-Owl` (`Mobile-Agent-v3`) / `AutoGLM-Phone-9B` / `Gemini` / `OpenAI` 的归一化坐标系（`[0,1000]` / `[0,1]`）与紧凑动作输出，同时强制短推理约束（`short_thought <= 30字`），避免冗长 CoT 拖慢延迟（`UI-R1-Efficient`）。
2. **繁忙动画屏抑制（Freefall `ChangeGate` 移动化）**：
   - 在抖音视频流、电商直播横幅、股票跑马灯等持续动画场景，原始 `TYPE_WINDOW_CONTENT_CHANGED` 会每秒触发数十次，引发误判界面未稳定或 `StaleFrameGuard` 误熔断。
   - **抑制规则**：当 `ControlNormalizer` 归一化交互控件表指纹未变，且视觉/事件变化局限于「已持续抖动的局部包围盒」内时，**抑制陈旧帧作废**；一旦出现新区域突变或 `TYPE_WINDOW_STATE_CHANGED`，立刻放行。
3. **接通事件驱动 `waitForUiQuiet()` 与思考期零闪烁结构预抓**：
   - 将 `v2.8` 中 0 调用的 `waitForUiQuiet()` 正式接通，并把 `AgentOrchestrator.waitForUiSettle()` 从每 35ms 跨 Binder 轮询改为挂起在 `ScreenMutationTracker` 的 `MutableSharedFlow<MutationEvent>` 上（页面稳定防抖窗：原生页 `180–250ms`，检测到 `WebView` 自动放宽至 `400ms`）；
   - 观测前若检测到高频骨架屏/加载条且可交互控件为 0，先执行 `waitForUiQuiet(quietMs = 280, maxWaitMs = 1200)` 实现真正的零 Token 本地静默等待；
   - **思考期结构预热（0 视觉闪烁）**：VLM 思考期间若收到 `TYPE_WINDOW_STATE_CHANGED` 且静默 180ms 稳定，后台**仅异步预抓纯无障碍树 + `fastUiFingerprint`**（绝不触发截屏闪烁），存入 `PrewarmedUiSnapshot`；若 `StaleFrameGuard` 拦截可立即复用预热树，恢复耗时从 ~400ms 压至 ~120ms。
4. **`OpenskyAccessibilityService` 稳定性与内存峰值加固（关闭 P1-3）**：
   - `onAccessibilityEvent` 极致轻量化（仅投递 `Conflated` Channel，严禁在主线程回调里遍历树）；
   - `walk()` 与 `orderedInteractiveRoots()` 增加节点级 `runCatching` 隔离 `IllegalStateException` / `StaleObjectException` / `SecurityException`，并按轮清空 `cachedNodes` 且在 `onDestroy` 释放引用；
   - `takeScreenshot` 拿到 `HardwareBuffer` 后，在 `soft = hw.copy(...)` 完成的下一行**立刻** `hw.recycle()` + `result.hardwareBuffer.close()`（绝不拖到 JPEG/Base64 结束的 `finally` 锁死 SurfaceFlinger 显存）；将单线程 `captureExecutor` 改为有界 2 线程带超时重建机制。

### 6.3 真生产 KV-Cache 架构（`PrefixCacheSession v3` + 真缩略图 `VisualMemoryBuffer`）

彻底根除 `v2.8` 因 `VisionAiClient.kt:559, 715` 的 `.takeLast(6)`、假摘要和写死 `120` Token 导致的「生产 KV-Cache 实际命中率 ≈ 0%」问题，实现 **GUI-KV + MiniSkydive 四位一体真缓存协议**：

```mermaid
flowchart TB
    P0["[STATIC · 字节级永久不变]\nMessage 0: 统一 System Prompt (含 FAST 与 RECOVERY/REFLECT 双模式规则)\n+ 固定工具/动作 Schema (含用户已启用 MCP tools/list)"]
    P1["[SEMI-STATIC · 任务期内固定不变]\nMessage 1: 用户原始任务目标 + 个性化指令 + 检索到的 Top-3 历史 Tips\n(严禁放当前时间戳/剩余步数等动态字段！)"]
    P2["[STRICT APPEND-ONLY · 历史纯文本轨迹 (Turn 1 .. t-1)]\n每轮固定追加 (user紧凑文本状态摘要, assistant已执行动作JSON)\n• 严禁 .takeLast(6) 滑动删头！\n• 严禁写入 Base64 图像块（避免后轮删图击穿前缀哈希）\n• 瞬态 noop 探针不入库 (ephemeral probe exclusion)\n• 语音/人工打断时补齐已执行步 + [INTERRUPTED_BY_USER] 合成 assistant 轮"]
    P3["[TRANSIENT TAIL · 仅本轮最新动态载荷 (Turn t)]\n当前时间戳 + 当前包名 + 压缩无障碍树/UiDiff\n+ 最新 1 帧缩放截图 (720p~1080p WebP/JPEG q=70~78, 80~160KB)\n(仅在 RECOVERY 或 RECALL_SCREEN 时按需附带 1-2 张 480px 历史缩略图)"]

    P0 --> P1 --> P2 --> P3
```

- **85% → 50% 零 LLM 滞后压缩（Hysteresis Compaction）**：仅当累计估算输入 Token 跨越上下文窗口 **85%** 水位时，一次性在本地确定性折叠最旧的一批非固定中间轮次（降至 **50%** 水位）并递增 `prefixEpoch`；在其余 95% 的轮次中前缀头部纹丝不动，持续享受商用 API **75%–90% 缓存输入折扣**！
- **真实云端 `cached_tokens` 遥测**：`VisionAiClient` 解析 OpenAI/DashScope 响应 `usage.prompt_tokens_details.cached_tokens` 与 Gemini `usageMetadata.cachedContentTokenCount`，连同是否跨过 1024-token 厂商最小缓存门槛，如实写入 `AgentTelemetryBus` 并在首页诊断面板展示（彻底告别 `v2.8` 盲算）。
- **接通真实 `VisualMemoryBuffer`**：在 `:app` 生产链路每轮真正存入 `320–480px @ JPEG q=45` 轻缩略图（单帧 ~12–25 KB，8 帧总计 <200 KB）与真实 `actionSummary`，使 `RECALL_SCREEN` 视觉回溯能力真机可用。

### 6.4 零 Root 三阶文本输入级联与按需分层反思

1. **三阶零 Root 文本输入级联（3-Tier Text Input Cascade，彻底告别 ADB Keyboard 坑）**：
   - **前置**：聚焦输入框（点击节点或坐标 → 等待 `TYPE_VIEW_FOCUSED` 或 `150–250ms`）。
   - **Tier 1（无侵入优先）**：若目标非已知 WebView/Flutter 富文本坑且支持 `ACTION_SET_TEXT`，执行后立即 `refresh()` 校验节点 `text` 是否真变为目标字符串；若返回 `false` 或内容未变（或处于 WebView 需触发前端 `onChange`），自动降级 Tier 2。
   - **Tier 2（事务剪贴板粘贴）**：记录是否真实读到旧剪贴板（解决 Android 10+/HyperOS 后台读 `primaryClip` 返回 `null` 误覆盖问题）→ 写入目标文本 → 等待 `80ms` → 执行 `ACTION_PASTE` → **延迟 `100–120ms` 后再 `refresh()` 校验文本或局部像素变化**（修复 `v2.8` 0ms 校验误判失败）→ 延迟 `500ms` 仅在确实拿到旧内容时恢复剪贴板。
   - **Tier 3（可选 Shizuku / 安全人工兜底）**：若已启用 Tier-2 Shizuku 则尝试 Shell 注入；否则**严禁静默假装输入成功继续乱点**，立即弹出 `ASK_USER` / 人工接管提示请用户一键粘贴或键入。
2. **本地步级确定性校验 + 按需分层反思（`MobileUse` Reflection-on-Demand）**：
   - 正常推进保持 **1 次 LLM 调用/步**；每次动作后通过事件驱动等待 + 本地 0-Token 校验（包名/Activity、`UiDiff` 树哈希、输入文本/滚动位移、无障碍失效时的缩略图 MSE）；
   - 仅当出现 **连续 2 步无变化（Stuck）**、**重复震荡（Loop）**、**意外遮罩弹窗**或**超出子目标步数预算**时，才在**同一 `PrefixCacheSession` 前缀下**切换至 `RECOVERY`（开启低思考预算 `enable_thinking=true / reasoning_effort=low`）执行诊断重规划。

### 6.5 豆包/SAEP 2026 风险感知优雅降级协议（Zero Per-App Hardcoding）

彻底杜绝暴力重试触发微信/淘宝/支付宝/银行账号风控或封号，全部信号均基于通用 Android 系统行为（**0 行特定 App 规则**）：

| 风险/壁垒信号 | 通用检测方式（零 App 硬编码） | 延迟 | Opensky v3.0 确定性响应 |
| :--- | :--- | :---: | :--- |
| **1. `FLAG_SECURE` 隐私/金融黑屏** | API 34+ `ERROR_TAKE_SCREENSHOT_SECURE_WINDOW (6)`；API 30–33 `<20ms` 截屏位图熵/方差全黑检测 | **< 20 ms** | **跳过 VLM 调用（省 Token + 零风控）** → 立刻进入 `SECURITY_OR_PRIVACY_BARRIER` 让权态，**0ms 摘除全部浮层（L1+L2A+L2B+L3）**，通过通知/Live Update 与语音提示「当前为安全/密码页面，请您手动完成后点继续」。 |
| **2. `accessibilityDataSensitive` 敏感空树 / 密码框** | API 34+ 敏感节点掩码导致树突然稀疏空洞，或聚焦节点 `isPassword == true` | **< 5 ms** | 判定为隐私边界而非感知故障 → 严禁改用盲坐标点屏，立刻进入 `SECURITY_OR_PRIVACY_BARRIER` 让权态并 **0ms 全清浮层**。 |
| **3. 静默丢弃合成点击（Anti-Accessibility Defense）** | 针对同一可交互目标连续 **2 次**执行点击/输入后，`UiDiff`（树哈希 + 局部像素 MSE）均零变化 | **2 步内止损** | 判定目标界面主动忽略 `InputDevice.id == -1` / 合成手势 → **严禁第 3 次重试刷风控**！立即暂停并请求人工轻点该步（或由用户自主切换已授权 MCP/协议通道）。 |
| **4. 支付/删除/外发高危提交与滑块/OTP 弹窗** | 本地 `RiskClassifier`（通用语义词根+结构特征）与 VLM 显式 `request_confirmation` / `request_takeover` 原语双保险 | **< 2 ms 本地** | 强制停在 `HIGH_RISK_APPROVAL` 或 `SECURITY_OR_PRIVACY_BARRIER`，贯彻 ***"超时绝不等于同意"***；进入人工操作支付页时确保 **0 个残余 Overlay（`FLAG_WINDOW_IS_OBSCURED == 0` 且 `FLAG_WINDOW_IS_PARTIALLY_OBSCURED == 0`）**。 |

---

## 七、分阶段工程实施路线图与验收标准（v2.9 → v3.0.0 → v3.1）

### 7.1 `v2.8` 全量 P0 / P1 缺陷闭环追踪表（Zero Left Behind）

| 缺陷编号 | 严重度 | `v2.8` 根因位置 | v3.0 架构根治方案 | 闭环版本 |
| :---: | :---: | :--- | :--- | :---: |
| **B-01** | **P0** | `AgentOrchestrator.kt:629-635, 734-765, 790`（二次思考期 Barge-In 误判任务完成） | 引入显式 `PlanOutcome.InterruptedByBargeIn`，在 `steps.isEmpty()` 前最优先分支处理，并将易变状态收拢至 `TaskSessionState` | **`v2.9.0`** |
| **B-02** | **P0** | `AgentOrchestrator.kt:178-192, 613-618`（`stopAll()` 未取消 `activePlanJob` + 回调漏检 `sessionId`） | `stopAll()` 同步递增 `sessionId`/`epochId` 并取消 `activePlanJob` 与 OkHttp `Call`；所有流回调首行守卫 `sessionGuard.isCurrent(sessionId)` | **`v2.9.0`** |
| **B-03** | **P0** | `VoiceInputManager.kt:82-84, 293, 596, 699, 716-755`（三协程抢麦 + ABA + 漏停 `bargeInJob` + 录音线程阻塞 HTTP） | 全面替换为单 `AudioRecord` `AudioCaptureHub` + `Mutex` + `sessionEpoch` + 异步非阻塞派发 + `destroy()` 完整清理 | **`v2.9.0`** |
| **B-04** | **P0** | `OverlayService.kt:1267-1289`（新旧 `activeTaskJob` `finally` 互相踩踏杀掉新 Barge-In） | 任务启动串行 `prevJob?.cancelAndJoin()` + `TaskLeaseToken` 句柄校验释放 | **`v2.9.0`** |
| **B-05** | **P0** | `OverlayService.kt:1214-1220, :186`（录音字幕被设 `INVISIBLE` 隐藏；语音后输入框不清空导致按钮变异重发） | 底部 `VoiceInputSheet` 双色流式字幕与紧凑声纹分区共存；`runAgentCommand` 首行清空 `inputField` 复位 `🎙` | **`v2.9.0`** |
| **B-06** | **P0** | `AgentOrchestrator.kt:705-706`（`ASK_USER` / 审批期语音回答被 `bargeInMonitor` 吞掉） | 接入与 7 态强绑定的 `VoiceFocusRouter`，澄清直填自动提交、高危审批禁语音允许且随时可语音取消 | **`v2.9.0`** |
| **B-07** | **P0** | 缺失人机优先仲裁（Agent 与人抢手机、切微信被截屏偷窥且强拉回旧 App） | 落地 `HumanPriorityArbiter`（4 路 `<50ms` 信号、`epochId`、零截屏原子锁、撤浮层净空支付、`[HUMAN_INTERVENED_RESUME]`） | **`v2.9.0`** |
| **B-08** | **P0** | `VisionAiClient.kt:559, 715` & `PrefixCacheSession.kt:72`（`.takeLast(6)` 毁掉生产 KV-Cache + 假摘要 + `accountOutgoingTurn` 死代码） | 删除 `.takeLast(6)`，重构 `PrefixCacheSession v3`（严格 Append-Only + 尾部单图 + 瞬态 `noop` + 无损打断 + 真实 `cached_tokens` 遥测） | **`v3.0.0`** |
| **B-09** | **P1** | `VoiceOutputManager.kt:33-53, 136-146`（缺失 `utteranceId` 比对与 `onStop` 致回声自打断） | 增加 `@Volatile activeUtteranceId` 精确比对、覆写 `onStop` 并接入双配置硬件 AEC | **`v2.9.0`** |
| **B-10** | **P1** | `VoiceInputManager.kt:365-376`、`StreamingIntentGate.kt:42-45`、`BargeInController.kt:62`（未重置起始时间、无否定词拦截、`len>=3` 电视误触） | 全生命周期重置 `nativeSpeechStartMs`；否定词阻断+仅 `OPEN_APP` 抢跑；两级 SNR+强停词/唤醒前缀 Barge-In | **`v2.9.0`** |
| **B-11** | **P1** | `OverlayService.kt:1874-1919, 1853`（8 窗截屏闪屏致停止键扑空；`withBarHiddenIfOverlapping` 漏检 `orbView`/`stepTimelineView`） | 收敛为 3 层 `OverlayWindowHost`（L1 走 `TYPE_ACCESSIBILITY_OVERLAY` 或 `alpha≤0.78f`）+ API 34+ `takeScreenshotOfWindow` + Tier-2 `alpha=0f` 保留 hit-test + 重叠窗口 `FLAG_NOT_TOUCHABLE`+`alpha=0f` 透传 | **`v2.9.0`** |
| **B-12** | **P1** | `VisionAiClient.kt:249, 318, 680-686, 690-750, 853-870`（Gemini 3 处 URL 漏 Key + 无流式；SSE 早 `break` 杀连接池；预览丢字段） | 全部改 `x-goog-api-key` Header + `:streamGenerateContent?alt=sse`；80ms 尾流排空保活；完整字段解析 + `StreamGuard` 管线化执行 | **`v3.0.0`** |
| **B-13** | **P1** | `OpenskyAccessibilityService.kt:182, 224-289, 612-654, 1052-1129`（`waitForUiQuiet` 死代码、多线程树遍历缺异常隔离、`HardwareBuffer` 锁太久、剪贴板 0ms 竞态） | 接通事件驱动 `waitForUiQuiet`；节点级 `runCatching`+轮清缓存；`hw.copy` 后立即关闭 `HardwareBuffer`+2 线程执行器；3 阶文本输入级联（100ms 校验） | **`v3.0.0`** |
| **B-14** | **P1** | 死代码与重复状态（`SessionGuard` 废弃历史、`historyLogs`、8 个死 Scheme、40 行硬编码 `APP_ALIASES`、`ModelPreset` 重复、`lastProgressCard`） | 全量清除死代码与所有硬编码 App 别名/私有 Scheme；`MainActivity` 拆解为 3 Tab + `MainSettingsViewModel`；`VisualMemoryBuffer` 接入真实缩略图 | **`v3.0.0`** |

### 7.2 三阶段精确文件级实施清单（`v2.9 → v3.0.0 → v3.1`）

#### Phase 1：`v2.9.0-human-first-stream`（止血 P0 + 人机优先 + 真流式语音 + 3 层悬浮交互重构）
- **`:core` 新增与改造**：
  - 新增 `core/src/main/kotlin/app/opensky/core/HumanPriorityArbiter.kt`、`TaskSessionState.kt`、`RiskDegradationPolicy.kt`；
  - 修改 `Protocol.kt`（新增 `PlanOutcome` 密封类）、`StreamingIntentGate.kt`（否定词阻断 + 仅 `OPEN_APP`）、`BargeInController.kt`（两级 SNR + 强停词/唤醒前缀）。
- **`:app` 语音与音频重写**：
  - 新增 `app/.../voice/AudioCaptureHub.kt`、`VadEngine.kt`（含 `AdaptiveEnergyZcrVad`）、`StreamingAsrEngine.kt`、`DashScopeAsrClient.kt`、`VoiceFocusRouter.kt`、`TtsEngine.kt`；
  - 重构 `VoiceInputManager.kt`（降级为薄门面）、`VoiceOutputManager.kt`（`activeUtteranceId` + `onStop` + 双配置 `AudioAttributes` + 4 档里程碑）。
- **`:app` 悬浮层拆解与人机仲裁接线**：
  - 拆出 `app/.../overlay/OverlayUiState.kt`、`OverlayWindowHost.kt`、`AmbientCanvasLayer.kt`、`ControlAnchorLayer.kt`、`InteractiveSheetLayer.kt`、`VoiceWaveView.kt`；
  - 瘦身 `OverlayService.kt`（2,577 → ~320 行，并落实 API 34+ 分阶段 `SPECIAL_USE` → 按需提升 `SPECIAL_USE|MICROPHONE` 前台服务合规启动），`AgentOrchestrator.kt` 关闭 B-01/B-02/B-04/B-06/B-07；
  - 修改 `opensky_accessibility_config.xml`（增量开启点击/滚动/文本变化事件与 `flagRequestFilterKeyEvents` + `android:canRequestFilterKeyEvents="true"`，**严禁**触摸探索模式）与 `OpenskyAccessibilityService.kt`（接入 `AgentActionLease`、API 34+ `takeScreenshotOfWindow` 与 `FLAG_SECURE` 瞬时检测）。

#### Phase 2：`v3.0.0-true-pipeline`（真流式管线 + 混合感知 + 真 KV-Cache + Silero VAD + 协议路由 + `MainActivity` 重构）
- **Gradle 与 SDK 升级**：
  - 升级根构建工具链：从 v2.8 的 `AGP 8.4.2 / Kotlin 1.9.24` 升级至 **`AGP ≥ 8.9.0 + Gradle ≥ 8.9 + Kotlin 2.0/2.1`（`org.jetbrains.kotlin.plugin.compose`）**；
  - 修改 `app/build.gradle.kts`：升级 **`compileSdk = 36` 且 `targetSdk = 36`**（满足 Android 16 `Notification.ProgressStyle` 与 `setRequestPromotedOngoing(true)` 强制要求）；Release 开启 `isMinifyEnabled = true` + `isShrinkResources = true` + `abiFilters("arm64-v8a")` + 保持 `packaging.jniLibs.useLegacyPackaging = false`（Android 15/16 **16KB 页对齐**）；配置双构建风味：`cloudOnly`（Release **≤ 12 MB**）与默认 `fullNeuralVad`（引入 `sherpa-onnx` 单 ABI 未压缩 `.so` ~19 MB + `assets/silero_vad.onnx` ~1.8 MB `noCompress += "onnx"`，总 Release APK **≤ 34 MB**）。
- **`:core` 与 `:app` 真流式内核**：
  - 新增 `core/.../StreamGuard.kt`、`TreeHealthScorer.kt`；升级 `PrefixCacheSession.kt`（v3 四位一体协议）与 `VisualMemoryBuffer.kt`；清理 `SessionGuard.kt` 全部死代码；
  - 拆出 `app/.../agent/TurnObservationManager.kt`、`StepExecutionPipeline.kt`、`ProtocolFirstRouter.kt`、`McpJsonRpcClient.kt`、`StepDescriber.kt`、`AgentTelemetryBus.kt`，瘦身 `AgentOrchestrator.kt`（1,361 → ~360 行）；
  - 拆出 `app/.../backend/ActionBackend.kt`、`NativeA11yBackend.kt`、`ShizukuActionBackend.kt`（严格可选）；加固 `OpenskyAccessibilityService.kt`（删 40 行硬编码 `APP_ALIASES`、接通 `waitForUiQuiet`、`HardwareBuffer` 即时释放、3 阶文本输入级联）；
  - 升级 `VisionAiClient.kt`（删 `.takeLast(6)`、Gemini SSE + Header Key、80ms 尾流排空、`cached_tokens` 真实解析、多模型坐标适配）与 `HyperIslandNotifier.kt`（Android 16 `ProgressStyle` + 双岛避让）；
  - 新增 `app/.../voice/SileroVadEngine.kt`。
- **`:app` 主应用重构**：
  - 拆出 `app/.../ui/MainSettingsViewModel.kt`、`HomeTabScreen.kt`、`SkillsPrivacyTabScreen.kt`、`SettingsTabScreen.kt`、`DiagnosticSheet.kt`，瘦身 `MainActivity.kt`（1,262 → ~180 行）。

#### Phase 3：`v3.1.0-evolving-edge`（自演化记忆 + 按需离线流式 ASR + 流式云端 TTS）
- 新增 `app/.../memory/EvolutionaryMemoryStore.kt`（Room/SQLite，按 `packageName` 在线沉淀通用 `Tips` 与带语义前置校验的 `Shortcuts` 高层宏，借鉴 `Mobile-Agent-E` & `AppAgentX`，零硬编码）；
- 新增 `app/.../voice/OfflineAsrModelDownloader.kt` & `SherpaOfflineAsrEngine.kt`（`getExternalFilesDir(null)/asr_models/` 分块断点下载 + SHA-256 校验，支持 `streaming-zipformer-zh-14M` 与 `streaming-paraformer-bilingual-zh-en`，空闲 90s 自动释放内存）；
- 新增 `DashScopeStreamingTtsEngine.kt`（CosyVoice/Qwen-TTS WebSocket 流式 PCM `AudioTrack`）与 `OnDeviceAppFunctionsBridge.kt`（面向 Android 16 生态跟进）。

### 7.3 抗“自嗨”升级版 JVM 对抗基准测试（`AgentBenchmark v3`）

针对 `v2.8` Benchmark 的 4 处失真（自写 Runner 绕过生产代码、循环论证 Mock、人为 `+950ms` 延迟夸大、忽略 1024-token 缓存门槛），v3.0 重构测试纪律如下：

1. **铁律：Benchmark 与对抗测试必须直接驱动真实生产状态机**：直接驱动 `AgentOrchestrator` 核心协作环（`TaskSessionState` + `HumanPriorityArbiter` + `StreamGuard` + `PrefixCacheSession` + `TreeHealthScorer` + `RiskDegradationPolicy`），仅注入虚拟 `ActionBackend` 与 `MockWebServer` SSE 流。
2. **去除全部人为偏置**：删除 `AgentBenchmark.kt:318` 的硬编码 `+950ms` 偏置；KV-Cache 计费模拟器严格实施 **1024-token 最小缓存门槛**，低于门槛按 0% 折扣计费；引入 `MobileWorld / A3` 的 **Essential-State 关键里程碑状态验证**（检验最终 UI 状态断言而非模型自称 `DONE`）。
3. **强制新增 7 项高价值对抗性回归用例**（全部纳入 `OpenskyBenchmarkTest` & `EndToEndAgentTest` CI 门禁）：
   - **Adv-01 二次思考期 Barge-In + SSE 取消叠加**：验证连续 2 次打断 0 次触发 `steps.isEmpty()` 误判完成，且第 2 次转向完整保留 `PrefixCacheSession` 前缀命中；
   - **Adv-02 SSE 流式管线化中途 `finish_reason=length` / 重试分歧**：第 1 步已在流中执行，第 2 步截断或重试内容分歧，验证 `StreamGuard` 立即熔断、已执行步 0 重放、未闭合步 0 误点；
   - **Adv-03 否定语境与误听抢跑对抗**：输入 `["帮我打开高德", "帮我打开高德地图不要返回上一页", "别往下滑", "电视里正在播吃饭了吗"]`，验证否定句 0 误触、环境 3 字闲聊 0 误打断；
   - **Adv-04 `<50ms` 人工接管 + `FLAG_SECURE` + 隐私零截屏**：模拟执行中物理触屏、切出至隐私应用及遇到 `ERROR_TAKE_SCREENSHOT_SECURE_WINDOW`，断言让权耗时 `<50ms`、让权期截屏次数 `== 0`、恢复后注入 `[HUMAN_INTERVENED_RESUME]` 且不撤销人工操作；
   - **Adv-05 静默丢点击风控降级 + 繁忙动画屏抑制**：验证连续 2 次点击无 `UiDiff` 变化自动停止重试并转交人工；验证顶部 Banner 每 200ms 动画刷新时不误触发 `StaleFrameGuard`；
   - **Adv-06 `ASK_USER` 语音直答与高危审批语音防线**：验证澄清态语音直达澄清卡并提交；验证 `PAY`/`DELETE` 高危审批中口头说「允许」0 放行，说「取消」100% 立即终止，且 24s 超时安全取消；
   - **Adv-07 弱网 429/503 + 超时 + 异步弹窗 + `AudioCaptureHub` 并发压测**：100 次快速连点启停/切换验证 0 ABA 踩踏、0 `AudioRecord` 泄漏、0 连接池泄漏。

### 7.4 真机验收 KPI（HyperOS / ColorOS / OriginOS / HarmonyOS 4.x 实测录屏 + 遥测为准）

| 验收维度 | 量化指标定义 | `v2.9.0` 验收红线 | `v3.0.0` 正式目标 |
| :--- | :--- | :---: | :---: |
| **包体与内存预算** | Release APK（`arm64-v8a` + R8 + 16KB 页对齐）/ 悬浮层 RSS / 连续 10 轮峰值 PSS | `cloudOnly` ≤ 12 MB / 悬浮 < 15 MB / PSS < 180 MB | **`fullNeuralVad` ≤ 34 MB**（`cloudOnly` **≤ 12 MB**）/ 悬浮 **< 12 MB** / PSS **< 150 MB** |
| **语音首字延迟（TTFT-ASR）** | 开口说话 → 底部语音卡可见双色流式首字 | ≤ 350 ms | **≤ 250 ms** |
| **语音说完到首步执行** | 句尾静音结束 → 首个动作派发（含 `OPEN_APP` 抢跑） | ≤ 800 ms | **≤ 500 ms** |
| **全双工抢话截停延迟** | AI 播报追问时人声开口 → TTS 彻底闭嘴 | ≤ 50 ms | **≤ 30 ms** |
| **单步 VLM 端到端耗时（P50 / P90）** | 观测完成 → 首个动作开始派发（含管线化折叠） | ≤ 1.3s / 2.6s | **≤ 0.9s / 1.8s** |
| **人工接管让权响应 & 隐私** | 物理触屏/切 App → 停动作+断 SSE+锁截屏+撤浮层 | **≤ 50 ms** / 让权期 **0 截屏** | **≤ 35 ms** / 让权期 **0 截屏** / 安全支付页 **0 Overlay**（`OBSCURED == 0` 且 `PARTIALLY_OBSCURED == 0`） |
| **截屏视觉零闪烁** | Android 14+ 单应用前景 60fps 录屏闪灭帧数 / Tier-2 停止键命中率 | 0 帧闪灭 / 100% 命中 | 0 帧闪灭 / 100% 命中 |
| **真实云端 KV-Cache 命中率** | API 响应 `cached_tokens / prompt_tokens`（≥ 5 步任务实测） | 埋点就绪 | **≥ 55%**（长任务总输入成本降 **65%–80%**） |
| **真机 20 任务无拟合盲测 SR** | 跨 8+ 常见国产 App（购物/导航/系统/文档/通信通用任务，0 App 硬编码） | ≥ 75% | **≥ 85%**（含优雅人工接力，0 风控封号，0 Crash / 0 抢麦死锁） |

---

## 附：核心参考来源索引

- **代码基线审阅**：[opensky_v2_5_to_v2_8_architecture_review.md](./opensky_v2_5_to_v2_8_architecture_review.md)（`v2.5→v2.8` 全量静态审计与行号级缺陷清单）
- **Wave 1 专项调研报告**：
  - [skydive_lineage.md](./research/skydive_lineage.md)（OpenAI Skydive、`saadkamal/opensky` v0.9.9、`walidboulanouar/freefall` v0.3.0、`MiG-NJU/MiniSkydive` v0.2.0 含 Android APK 源码级审计）
  - [oem_app_agents.md](./research/oem_app_agents.md)（HyperOS/SuperXiaoAi/HyperIsland、MagicOS/YOYO、HarmonyOS/HMAF、ColorOS/OriginOS、Apple Intelligence、Android 16 `AppFunctions`/`ProgressStyle`、豆包手机/SAEP 2026 关停复盘与超级 App 防御栈）
  - [papers_oss.md](./research/papers_oss.md)（UI-TARS-2 `arXiv:2509.02544`、Mobile-Agent-E `arXiv:2501.11733`、Mobile-Agent-v3/GUI-Owl `arXiv:2508.15144`、MAI-UI `arXiv:2512.22047`、Agent S2 `arXiv:2504.00906`、MobileUse `arXiv:2507.16853`、AppAgentX `arXiv:2503.02268`、GUI-KV `arXiv:2510.00536`、ReInAgent `arXiv:2510.07988`、UI-R1 `arXiv:2503.21620`、MobileRL `arXiv:2509.18119`、MobileWorld `arXiv:2512.19432`、DroidRun/Open-AutoGLM/Mobile-MCP、`sherpa-onnx` & DashScope 实测数据）
  - [ux_interaction_spec.md](./research/ux_interaction_spec.md)（3 层窗口规范、7 态交互矩阵、单手热区规范、4 路人机优先仲裁协议与 `MainActivity` 3-Tab 重构方案）
