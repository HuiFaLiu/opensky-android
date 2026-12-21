# Opensky 浮光 v3.0 前沿论文、开源项目与真机工程调研报告 (`papers-oss`)

> **适用约束**：纯 Kotlin 单 APK 原生 Android GUI Agent（当前 v2.8），零 GMS 依赖、适配国产 ROM（HyperOS / HarmonyOS / ColorOS / OriginOS）、低延迟、高任务成功率、可控 Token 成本，且**严格禁止按 App 硬编码**。  
> **调研时间范围**：2025 年 1 月 – 2026 年 12 月（覆盖顶会/arXiv 前沿论文、主流开源移动端 GUI Agent 仓库、Android 端侧语音/实时云端 API 工程规格、GitHub Issues / Reddit / HN / 知乎 / V2EX 真机踩坑实录）。

---

## 执行摘要：v3.0 架构最值得落地的 5 条高杠杆工程结论

1. **「无障碍树优先 + 视觉按需兜底 + 局部裁剪」混合感知，彻底替代每步全屏重解析**：2025–2026 论文（`Mobile-Agent-v3`、`Agent S2`、`GUI-Eyes`、`DroidRun`、`Mobile-MCP`）与真机踩坑共识一致表明：纯无障碍树在 Flutter / WebView / 自定义画布上必瞎，纯视觉每步全图定位则慢至 5–15 秒/步。v3.0 应建立**无障碍紧凑节点树（带编号 `ref`）为主通道**，当检测到树空洞/WebView/Flutter/操作无效时自动触发**多模态视觉坐标定位（或局部放大裁剪）**，兼顾 <2s 单步感知延迟与跨框架零硬编码鲁棒性。
2. **「按需分层反思 + 动作后确定性校验」，而非每步强行长思考**：`MobileUse`（arXiv:2507.16853）、`UI-R1-Efficient`（AAAI 2026）与 `Agent S2`（arXiv:2504.00906）证明，每步都跑长链 `<think>` 或重型多 Agent 编排会灾难性拉高延迟。v3.0 应采用**快速单步执行器（Fast Executor）+ 零成本本地状态差分校验（包名/窗口/树哈希/局部像素变化）+ 仅在卡死/无变化/偏离时唤醒高层规划与反思（Reflection-on-Demand）**。
3. **严格 Append-Only 前缀缓存 + 滑动窗口图像裁剪（Token 成本直降 70–88%）**：`GUI-KV`（arXiv:2510.00536）与商业 API Prompt Caching 实测表明，多轮截图累积是长任务费用爆炸与延迟攀升的头号元凶，而在 Prompt 前部插入动态时间戳/可变记忆会直接击穿 KV Cache。v3.0 必须固化「静态系统提示 → 静态工具定义 → 半静态经验记忆 → Append-Only 历史文字轨迹 → 仅保留最近 1–2 帧图像」的消息排布规范，旧帧只保留结构化动作与状态摘要。
4. **零硬编码「自演化 Tips + Macro 捷径」记忆层**：`Mobile-Agent-E`（arXiv:2501.11733）与 `AppAgentX`（arXiv:2503.02268）展示了如何在不写一行 App 专属代码的前提下越用越快：将成功轨迹沉淀为**通用交互经验（Tips）**与**跨步骤可复用高层宏（Shortcuts）**，并在执行前做视觉/节点前置条件校验，失配即平滑回退至原子步骤。
5. **零 GMS 双轨语音架构：APK 内仅内置 9 MB `sherpa-onnx + Silero VAD` 底座，主通道走纯 OkHttp WebSocket 实时流式 ASR（DashScope `fun-asr-realtime`），离线模型按需外部存储下载**：`sherpa-onnx` 单 ABI (`arm64-v8a`) AAR 仅约 7.2 MB，`silero_vad.onnx` 仅 1.5–2 MB（<1 ms/32ms 帧），打包进 APK 几乎无负担；而中文流式 ASR 权重（25 MB–240 MB）通过 `getExternalFilesDir(null)` 按需下载。日常联网直连 DashScope `fun-asr-realtime`（约 $0.00009/秒，大陆直连、原生 `server_vad` + `partial/final` 增量上屏），彻底摆脱 GMS 与系统语音识别碎片化。

---

## 第一部分：2025–2026 前沿移动端 / GUI Agent 学术论文深度调研

### 1.1 核心论文全景对比与 Opensky v3.0 采纳评级

| 论文 / 模型 | 发布时间 & 链接 | 核心机制与算法亮点 | 关键基准表现 | v3.0 采纳评级 |
| :--- | :--- | :--- | :--- | :--- |
| **UI-TARS / 1.5 / 2** (ByteDance Seed) | 2025.01–2025.09<br>[arXiv:2501.12326](https://arxiv.org/abs/2501.12326)<br>[arXiv:2509.02544](https://arxiv.org/abs/2509.02544) | 原生端到端视觉 GUI 模型；统一动作空间；System-2 反思推理 + 多轮在线 RL（v1.5/v2）+ 混合 GUI/终端沙箱数据飞轮 | AndroidWorld:<br>v1: **46.6** → v1.5: **64.2** → v2: **73.3**<br>OSWorld: 47.5 | **MUST ADOPT**（作为首选云端/自托管视觉定位与执行后端模型适配目标） |
| **Mobile-Agent-E** (Alibaba / UIUC) | 2025.01 (NeurIPS)<br>[arXiv:2501.11733](https://arxiv.org/abs/2501.11733) | 分层多 Agent（Manager + Perceptor / Operator / Action Reflector / Notetaker）+ **自演化持久记忆（Tips 经验 + Shortcuts 捷径）** | Mobile-Eval-E / AndroidWorld 复杂长程任务显著提升 | **MUST ADOPT**（Tips + Shortcuts 双层记忆与轻量化 Notetaker 机制） |
| **Mobile-Agent-v3 / v3.5 (GUI-Owl)** (Alibaba X-PLUG) | 2025.08–2026<br>[arXiv:2508.15144](https://arxiv.org/abs/2508.15144) | 开源基座 GUI-Owl（2B–235B，含 Instruct/Thinking）；轨迹感知策略优化（TRPO/MRPO）；原生支持 MCP 工具调用与长程记忆 | GUI-Owl-7B: **66.4**<br>Mobile-Agent-v3: **73.3** on AndroidWorld | **MUST ADOPT**（支持 GUI-Owl 系列开源模型接入 + GUI/工具混合调用范式） |
| **MAI-UI** (Tongyi-MAI) | 2025.12<br>[arXiv:2512.22047](https://arxiv.org/abs/2512.22047) | 2B–235B 全谱系；面向真实世界的三项突破：**端云协同按状态路由**（省云端调用+护隐私）、原生人机交互澄清、MCP 工具融合 | AndroidWorld & MobileWorld 顶尖成绩 | **MUST ADOPT**（端云分层路由思想 + 主动向用户澄清机制） |
| **Agent S2** (Simular AI / UCSC) | 2025.04 (COLM)<br>[arXiv:2504.00906](https://arxiv.org/abs/2504.00906) | 组合式通专协同：**Mixture-of-Grounding (MoG)** 专家定位路由 + **Proactive Hierarchical Planning (PHP)** 多时间尺度动态重规划 | OSWorld / WindowsAgentArena / AndroidWorld SOTA | **MUST ADOPT**（MoG 路由思路：无障碍树专家 + 视觉定位专家按需切换） |
| **MobileUse** (Weinan Zhang 等) | 2025.07<br>[arXiv:2507.16853](https://arxiv.org/abs/2507.16853) | **按需分层反思（Reflection-on-Demand）**（步级/子目标级/任务级三层错误监控与恢复）+ 陌生界面主动探索 | AndroidWorld / AndroidLab SOTA | **MUST ADOPT**（按需触发反思，避免每步多调一次 LLM） |
| **AppAgentX** (西湖大学 / AGI Lab) | 2025.03<br>[arXiv:2503.02268](https://arxiv.org/abs/2503.02268) | 演化记忆机制：自动挖掘历史执行链中的高频重复子序列，**编译为高层可执行宏（High-Level Action Shortcuts）** | 显著减少长任务步数与 LLM 推理开销 | **SELECTIVE**（v3.1 引入：基于历史成功链自动提炼跨 App 通用宏，附前置条件校验） |
| **GUI-KV** | 2025.10<br>[arXiv:2510.00536](https://arxiv.org/abs/2510.00536) | 发现 GUI 截图跨层注意力稀疏度一致 >0.99；免训练时空 KV 压缩：**空间显著性保护按钮文本 + 时间子空间投影裁剪冗余历史帧** | 解码 FLOPs 降近 **40%**，OSWorld/AgentNetBench 精度不降反升 | **MUST ADOPT**（核心洞察应用于客户端历史截图帧差分去重与视觉 Token 预算控制） |
| **ReInAgent** (北交大 / 联想 / 复旦) | 2025.10<br>[arXiv:2510.07988](https://arxiv.org/abs/2510.07988) | 面向“信息困境（模糊指令/需求变更/约束冲突）”的 **Human-in-the-Loop** 架构：槽位信息管理 Agent + 冲突感知规划 + 一致性反思 | 信息困境任务较 Mobile-Agent-v2 成功率 **+25%** | **MUST ADOPT**（槽位缺失检测 → 结构化语音/悬浮卡片追问，而非盲目乱点） |
| **InfiGUI-R1** | 2025.04 (ICLR)<br>[arXiv:2504.14239](https://arxiv.org/abs/2504.14239) | *Actor2Reasoner* 两阶段训练：空间推理蒸馏 + 子目标引导与错误恢复场景 RL，将反应式执行器升级为审慎推理器 | AndroidControl 多步任务与错误恢复大幅提升 | **WATCH**（模型侧训练范式；v3.0 通过适配 R1 系推理模型间接获益） |
| **UI-R1 / UI-R1-Efficient** (浙大 / vivo AI Lab) | 2025.03 (AAAI 2026)<br>[arXiv:2503.21620](https://arxiv.org/abs/2503.21620) | GRPO 规则动作奖励（格式/类型/坐标/文本）；`UI-R1-E-3B` 两阶段压缩推理链长度，提速同时提准 | 3B 模型在 ScreenSpot-Pro / AndroidControl 媲美大模型 | **SELECTIVE**（对 Prompt 工程的启示：强制约束短推理预算，禁止冗长 CoT） |
| **GUI-R1** | 2025.04<br>[arXiv:2504.10458](https://arxiv.org/abs/2504.10458) | 跨平台统一动作空间 + GRPO 强化微调，仅用约 3K 精选样本即超越大规模 SFT 基线 | 8 项跨平台基准验证极高数据效率 | **WATCH**（若未来自微调小端侧定位模型，优先选 RFT 而非海量 SFT） |
| **MobileRL / MobileGUI-RL** (清华 THUDM / Z.AI) | 2025.07–2025.09<br>[arXiv:2509.18119](https://arxiv.org/abs/2509.18119)<br>[arXiv:2507.05720](https://arxiv.org/abs/2507.05720) | **ADAGRPO** 难度自适应正样本回放 + 失败课程过滤 + **最短路径奖励校正**，直接赋能 `AutoGLM-Phone-9B` | AndroidWorld / AndroidLab 领先开源成绩 | **SELECTIVE**（优先支持 `AutoGLM-Phone-9B` 等经在线 RL 强化过的中文手机专精模型） |
| **ShowUI** (NUS / Microsoft) | CVPR 2025<br>[arXiv:2411.17465](https://arxiv.org/abs/2411.17465) | **UI 引导视觉 Token 剪枝**：把截图建模为 UI 连通图，剔除大面积同质背景，削减 ~33% 视觉 Token、提速 1.4× | 2B 轻量 VLA 模型高效跨端定位 | **SELECTIVE**（客户端启发：上传图像前按分辨率上限缩放 + 无变化区域感知/局部裁剪） |
| **OS-ATLAS** & **Aguvis** | ICLR / ICML 2025<br>[arXiv:2410.23218](https://arxiv.org/abs/2410.23218)<br>[arXiv:2412.04454](https://arxiv.org/abs/2412.04454) | OS-ATLAS 构建 1300 万元素跨平台定位基座；Aguvis 解耦低层纯视觉定位与高层“内心独白”规划 | 奠定 2025 年开源 GUI Grounding 基石 | **SKIP（直接替代）**（已被 GUI-Owl / UI-TARS-2 / Qwen-VL 新一代超越，但保留其“规划与定位解耦”思想） |
| **MobileWorld** & **A3** (评测基准) | 2025.01–2025.12<br>[arXiv:2512.19432](https://arxiv.org/abs/2512.19432)<br>[arXiv:2501.01149](https://arxiv.org/abs/2501.01149) | MobileWorld：201 任务、平均 **27.8 步**、**62.2% 跨 App**、含人机交互与 MCP；A3：真实商业 App + **Essential-State 关键状态验证** | 揭示 AndroidWorld 已饱和（>87–90%），真实跨 App 仅 ~51–52% | **MUST ADOPT**（用 **Essential-State 关键里程碑验证**思路构建 v3.0 自身测试集与在线完成判定） |
| **SkyDive** (OpenAI) & **MobileExplorer / FlashAgents / StreamRUA** | 2025–2026<br>(OSWorld 2.1 / arXiv 2026) | 打破离散“截图-等待-点击”串行死循环：连续视听流（SkyDive 提速 5×）、并行 UI 探索预热（MobileExplorer 降延迟 >20%）、Token 级流水线（FlashAgents）、双通道流式回滚（StreamRUA） | OSWorld 2.1 单任务从 ~11 分钟压缩至 ~2 分钟 | **SELECTIVE**（纯 Kotlin 客户端立即实现**管线重叠**：动作动画等待期间并行预采集+差分，流式解析 LLM 首个动作 JSON 即提前准备执行） |

---

### 1.2 无需 App 硬编码即可显著提升「成功率 + 降延迟」的五大核心技术剖析

#### 1.2.1 混合感知与 Mixture-of-Grounding（无障碍树为主，视觉按需精定位）
* **论文依据**：`Agent S2` (MoG)、`Mobile-Agent-v3`、`GUI-Eyes` (AAAI 2026)、`OmniParser` 延迟瓶颈分析（MobiSys/MobiCom 2026 趋势）。
* **工程权衡**：
  * **不要在手机端部署 OmniParser/YOLO 图标检测器**：端侧跑额外检测模型会增加 300–800ms 延迟与 200MB+ 内存压力，且现代 VLM（Qwen-VL / UI-TARS-2 / GUI-Owl / Gemini）本身已具备极强原生坐标定位能力。
  * **双轨路由策略（Zero Hardcoding）**：
    1. **主通道（Fast Structural Path）**：采集紧凑化 Accessibility Tree（仅保留可见、可交互/含语义文本的节点，分配紧凑短编号 `#1..#N` 及归一化中心坐标），在原生 Android 控件场景下结构精确、Token 极省。
    2. **视觉兜底与精定位触发器（Visual Grounding Escalation）**：以下任一条件成立时自动附带截图或触发局部放大裁剪（Active Zoom-Crop，借鉴 `GUI-Eyes`）：
       - 树内有效可点击/含文本节点数过少（如 `< 5` 且屏幕非纯黑，典型特征为 Flutter 未开 Semantics / 游戏 / 自定义 Canvas / 弹窗图片广告）；
       - 当前前台包含 `android.webkit.WebView` / 小程序容器且树深度异常扁平；
       - 上一步基于节点树执行动作后，**后置校验检测到界面无变化（No-Op）**。

#### 1.2.2 分层规划 + 按需反思（Hierarchical Planning + Reflection-on-Demand）
* **论文依据**：`MobileUse` (arXiv:2507.16853)、`Agent S2` (PHP)、`Mobile-Agent-E`、`UI-R1-Efficient`。
* **为什么不能照搬论文的多 Agent 全套串行调用？**
  * 学术版 `Mobile-Agent-E` 每一步可能调用 Perceptor + Operator + Reflector + Manager，导致每步 2–4 次 LLM 往返、延迟高达 8–15 秒，真机体验完全不可用。
* **v3.0 适配形态（Single-Call Fast Loop + Escalated Reflection）**：
  * **正常推进路径（1 次 LLM 调用/步）**：在单次响应中输出紧凑结构：`{milestone_check, short_thought(<=30字), action}`。
  * **零成本本地步级校验器（Deterministic Post-Action Verifier）**：执行点击/输入/滑动后等待 250–600ms（动态监听窗口稳定事件，而非固定 `Thread.sleep(2000)`），本地比对：
    - `packageName` / `activityClass` 是否变化；
    - 压缩无障碍树结构哈希（`treeHash`）或焦点的文本值是否变化；
    - （无障碍失效时）低分辨率缩略图像素差分（`pHash / MSE`）是否超过阈值。
  * **按需触发反思与重规划（Reflection-on-Demand）**：仅当出现 **连续 2 步无变化（Stuck）**、**连续重复同一动作（Loop）**、**意外跳出目标包名/弹出权限或广告遮罩**、或**步数超过子目标预算**时，才注入失败诊断上下文并触发高层重规划/回退（如 `BACK` + 换路径）。

#### 1.2.3 零硬编码结构化情景记忆（Tips + Evolutionary Shortcuts）
* **论文依据**：`Mobile-Agent-E` (Tips & Shortcuts)、`AppAgentX` (Evolutionary Memory)。
* **如何严格做到「零 App 硬编码」却拥有类专属优化体验？**
  * **Tips 层（文本级避坑经验）**：当某次任务经历错误恢复并最终成功时，后台异步（任务结束后低优先级调用）提炼 1 条不超过 50 字的通用交互提示，按 `packageName` 索引存入本地 Room/SQLite，下次进入同一包名时仅注入最相关的 Top-3 条（作为半静态前缀，避免破坏 KV Cache）。
  * **Shortcuts 层（可回放高层宏）**：对高频成功序列（如“打开搜索 → 聚焦输入 → 提交查询”），记录每步的**语义特征锚点（文本/ContentDesc/相对区域）**而非绝对像素坐标。回放前执行本地节点匹配验证：若命中则**零 LLM 延迟直接执行**；若页面改版失配则**毫秒级降级回 VLM 单步决策**。

#### 1.2.4 流水线重叠、推测执行与流式动作解析（Latency Breaking）
* **论文依据**：`SkyDive` (2026)、`MobileExplorer` (2026)、`FlashAgents` (2025/2026)、`StreamRUA` (2026)。
* **v3.0 可立刻工程化的 4 个零风险降延迟手段**：
  1. **事件驱动动态等待（替代固定 `delay`）**：动作注入后，通过 `AccessibilityEvent` (`TYPE_WINDOW_STATE_CHANGED` / `TYPE_WINDOW_CONTENT_CHANGED`) 配合 180–250ms 防抖窗口判定页面稳定，典型页面切换从固定 1500ms 压降至 350–600ms。
  2. **SSE 流式动作早停与预解析**：云端流式输出 JSON 时，一旦解析出完整 `action` 字段即准备手势对象，无需等待尾部解释字段全部吐完。
  3. **多动作批处理（Macro-Step Batching）**：对强确定性的相邻原子操作（如 `CLICK(search_box)` + `TYPE("咖啡")` + `ENTER`），允许模型在单次决策中输出最多 2–3 步带前置校验的原子链，单次往返完成原本 3 步任务。
  4. **语音流式早启动（Speculative Intent Launch）**：结合实时流式 ASR，在用户说出完整意图的稳定前缀时（如“帮我在美团搜一下……”），提前预热网络连接/读取当前屏幕快照，待语音终结（VAD endpoint）后 100ms 内发出首包请求。

#### 1.2.5 KV-Cache 保鲜与视觉历史裁剪（Token 成本核心防线）
* **论文依据**：`GUI-KV` (arXiv:2510.00536) + 主流 API Prompt Caching 经济规律。
* **核心发现**：
  * GUI 截图的空间信息极度稀疏（注意力稀疏度跨层 >0.99），连续多步的旧截图存在严重的时间冗余。
  * 商业 API（OpenAI / Anthropic / Gemini / DashScope）对命中前缀缓存的输入给予 **75%–90% 折扣**，但任何位于前缀中段的动态字符（如在 System Prompt 里放 `current_time`、剩余步数、或动态修改早期消息）都会导致 **100% 缓存击穿**，反而因写入溢价而变贵。
* **v3.0 消息组织铁律**：
  1. `[STATIC]` System Prompt + 固定工具/动作 Schema（全程字节级不变）；
  2. `[SEMI-STATIC]` 本次任务目标 + 检索到的少量历史 Tips（任务启动后固定不变）；
  3. `[APPEND-ONLY HISTORY]` 历史第 `1 .. t-2` 步：**只保留纯文本摘要**（`Step k: screen_summary -> action -> verified_result`），**彻底剥离旧步的 Base64 截图与完整 XML 树**（注意：为了保住服务端前缀缓存，可采用“双轨上下文”——要么每步图像仅放最新 turn、历史 turn 从一开始就不存图像块而只存文本摘要；要么按每 5 步做一次显式 Checkpoint 压缩，避免每一步都改动旧消息导致缓存每步失效！）；
     > **关键工程陷阱提示**：如果你在第 `t` 步把第 `t-1` 步已经发过的 image 删掉再发给 LLM，**前缀哈希会立即变化，导致第 `1..t-1` 步的 KV Cache 全部失效**！  
     > **正确做法**：**“瞬态视觉通道（Transient Vision Slot）”或“周期性 Checkpoint”**——方案 A（推荐用于低成本长任务）：只把文本历史放在 Append-Only 对话流中，每次请求的**最后一条 User 消息**携带最新截图 + 压缩树，发送完下一轮时，上一轮回写进对话历史的**本来就只有文本动作与状态摘要**（或由客户端固定只维护最近 1 帧图在尾消息），这样 `0..t-1` 的文本前缀 100% 稳定命中缓存；方案 B（需要视觉对比时）：保留 2 帧，每 6 步做一次摘要折叠，折中缓存命中率与视觉上下文。
  4. `[DYNAMIC TAIL]` 最新时间戳、当前包名、当前压缩无障碍树、最新缩放截图（建议长边 720p–1080p、JPEG 质量 70–80 或 WebP，控制在 80–180 KB 以内）。

#### 1.2.6 人机协同与上下文感知中断（HITL）
* **论文依据**：`ReInAgent` (arXiv:2510.07988)、`MobileWorld` (arXiv:2512.19432)。
* **工程转化**：
  * 真实手机任务大量失败并非“点不准”，而是**信息缺失或歧义**（如“给张三发消息”有 3 个张三、“点杯瑞幸”未说冷热糖度）以及**高风险动作**（支付、删除、发送给外部联系人、授权登录）。
  * 引入 `ASK_USER(slot_name, question, quick_options[])` 与 `REQUEST_CONFIRM(risk_level, summary)` 一等公民动作，配合悬浮窗快捷选项与语音直答，将任务成功率提升 20%+ 同时消除用户恐惧感。

---

## 第二部分：开源移动端 GUI Agent 项目与 Android 原生工具链调研

### 2.1 主流开源 Android GUI Agent 架构横向剖析

| 开源项目 | GitHub 仓库 | 控制通道与感知方式 | 架构亮点 | 暴露短板（Opensky 需规避） | 对 v3.0 借鉴价值 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **DroidRun / Mobilerun** | `droidrun/mobilerun`<br>(`mobilerun-portal`, `mobilerun-agents`) | **混合感知**：配套 Android 无障碍 App (`mobilerun-portal`) 导出交互节点树 + 截图；ADB/云端驱动 | 工程完成度高；支持多模型后端 + Fast Executor / Planner / Macro Replay 分层；暴露标准 MCP 接口 | 依赖外部 Python 宿主与 ADB；GitHub Issues 反馈 Chrome/App 内嵌 **WebView 元素暴露仍不稳定** | **极高**：参考其 `mobilerun-portal` 的紧凑节点过滤与编号协议 + Macro Replay 机制 |
| **Open-AutoGLM / PhoneAgent** | `zai-org/Open-AutoGLM` | 纯视觉循环（截图 → `AutoGLM-Phone-9B` → 坐标 → ADB + `ADB Keyboard`） | 针对微信/淘宝/美团等**中文 App 生态深度优化**；支持单模型直出与「高层规划 + 底层视觉执行」双模型模式；经 `MobileRL` 训练 | GitHub `#63` 实测单步延迟 **5–15 秒**；依赖 ADB 与 `ADB Keyboard`，`#429` 反馈中断时**默认输入法无法恢复** | **高**：原生适配 `AutoGLM-Phone-9B` API 协议作为中文视觉定位强后端；严禁照搬其切换系统 IME 方案 |
| **Mobile-MCP** | `mobile-next/mobile-mcp` 及衍生 WebSocket 桥接版 | **结构化 JSON UI Tree + 紧凑编号 `ref`**；部分变体采用 WebSocket Hub + 无障碍 App（免 ADB） | 标准化工具抽象（`list_elements`, `click`, `type`, `screenshot`），极大削减 Token；可被外部 Agent 驱动 | 纯树模式在无语义节点界面失灵；定位偏“给桌面 IDE 控手机”而非独立手机助手 | **高**：借鉴其极简 `ref` 索引表示法与清晰原子工具 Schema；未来 v3.1 可选暴露 MCP Server |
| **Android-Use** | `arcships/android-use` | 截图检查 + 可选轻量决策层 **Jev** + MCP + 本地 ADB | 引入轻量 **Jev** 决策层处理重复候选 UI 选择，主 Agent 只做终审，降低主模型消耗 | 仍需打包 Python/ADB/ffmpeg 外部运行时，非纯端侧 APK | **中**：借鉴“轻量快速层 + 主模型终审”的分级推理思想 |
| **Mobile-Agent (E / v3 / GUI-Owl)** | `X-PLUG/MobileAgent` | 多模态视觉 + 可选结构信息 + 长期 Tips/Shortcuts 记忆 | 学术与开源 SOTA（AndroidWorld 73.3）；GUI-Owl 权重开源可自部署 | 原始 Python 框架多角色串行调用太重，延迟过高 | **极高**：吸收其 Tips/Shortcuts 记忆格式与 GUI-Owl 模型兼容 |
| **AppAgent / AppAgentX** | `TencentQQGYLab/AppAgent`<br>AppAgentX | 无障碍 XML / Set-of-Mark + 文档探索 → X 代升级为历史轨迹演化宏 | AppAgentX 摆脱了初版耗时的离线逐页探索，转向**在线使用中自动沉淀高层动作** | 初版 AppAgent 的离线 App 文档库维护成本极高，App 一更新即过期 | **高**：坚持“在线使用自演化”，绝不做重型离线 App 爬虫 |

---

### 2.2 端侧流式 ASR 与 VAD：`sherpa-onnx` + `Silero VAD` 精确工程可行性评估

针对 Opensky 浮光“纯 Kotlin 单 APK、零 GMS、包体克制、高响应语音交互”的核心诉求，对 `k2-fsa/sherpa-onnx` Android 生态的精确工程指标核实如下：

#### A. APK 原生底座开销（`arm64-v8a` 单 ABI）
* **`sherpa-onnx` Android AAR 核心动态库**：总计约 **7.2 MB**（其中 `libonnxruntime.so` 约 **5.8 MB**，JNI 封装约 1.4 MB）。
  * *工程提示*：使用 `abiFilters "arm64-v8a"`（2025–2026 国产中高端及主流手机已全面 64 位化），可避免多 ABI 导致体积翻倍。
* **Silero VAD (`silero_vad.onnx`)**：仅 **1.5–2.0 MB**，可**直接内置于 APK `assets/`**（需在 Gradle 配置 `androidResources { noCompress += "onnx" }` 防压缩导致加载内存峰值）。
  * **帧大小与延迟**：32 ms 音频帧，现代 `arm64-v8a` CPU 推理耗时 **< 1 ms/帧**（几乎零 CPU 开销），非常适合做本地“说话起止检测（Endpointing）+ 静音门控（省云端流量费）+ 语音打断（Barge-in）初筛”。
* **底座总增量**：**~9 MB**，完全在单 APK 可控范围内。

#### B. 端侧中文/中英 ASR 模型选型对比（严禁内置 APK，必须按需下载）

| 模型名称 (`sherpa-onnx`) | 模式 | 量化权重大小 | 压缩包下载体积 | 端侧推理内存峰值 | 适用场景与评价 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **`streaming-zipformer-zh-14M`** | **真流式** (Online Transducer) | **~25.3 MB** (`int8`: enc 21.6 + dec 1.89 + join 1.8 MB) | ~74–81 MB (含词表/测试文件，自托管精简后 **<30 MB**) | 低 (<150 MB) | **离线流式首选**：极轻、低端 CPU 可跑，适合弱网/离线实时字幕上屏；英文混说偏弱 |
| **`streaming-paraformer-bilingual-zh-en`** | **真流式** (Online Paraformer) | **~226 MB** (`int8`: enc 158 + dec 68 MB) | ~230 MB | 中 (~400 MB) | **中英混说真流式首选**：适合含 App 英文名、技术词的日常口令，实时出字 |
| **`sense-voice-zh-en-ja-ko-yue`** | 非流式 (VAD 切段模拟) | **~237–239 MB** (`int8`) | ~244 MB | **高 (550–750 MB)** | 识别精度高、自带标点/ITN/多语种，RTF < 0.2；但无真流式逐字反馈，且 RAM 峰值在国产杀后台环境下风险较高 |
| **`streaming-zipformer-bilingual-zh-en`** | **真流式** (Online Transducer) | ~340–500 MB | ~511 MB | 较高 | 体积偏大，在手机端性价比不如 `paraformer-bilingual-zh-en int8` |

#### C. 按需外部存储加载方案（零危险权限）
* **存储路径**：使用应用专属外部目录 `context.getExternalFilesDir(null)`（解析为 `/storage/emulated/0/Android/data/<pkg>/files/asr_models/<model_id>/`），在 Android 10–15 上**无需申请 `READ/WRITE_EXTERNAL_STORAGE` 权限**。
* **下载与校验**：仅当用户开启“离线语音模式”时，通过 `OkHttp` 分块断点续传从国内镜像/GitHub Release 代理下载精简打包的 `.tar.bz2`/`.zip`（剔除测试 wav 文件），SHA-256 校验后解压，直接将 `File.absolutePath` 传入 `OnlineModelConfig`（**无需 AssetManager 拷贝**）。
* **内存治理**：仅在语音会话激活时加载 ASR Session，空闲超过 60–120 秒主动 `release()` 释放 200–500 MB Native 内存，防止触发国产 ROM 后台查杀。

---

### 2.3 零 GMS 云端实时语音 WebSocket API 深度对比

所有方案均可使用 **纯 Kotlin + `OkHttp` WebSocket (`readTimeout(0)`) + 原生 `AudioRecord` (16kHz / Mono / PCM16 / 100ms=3200B 分片) + `AudioTrack` (`MODE_STREAM`)** 实现，**零 GMS 依赖、零重型 WebRTC C++ SDK 膨胀**。

| 方案 / 协议 | 国内直连可用性 | 协议与音频能力 | 典型延迟 | 计费模型与参考价格 (2025–2026) | v3.0 推荐定位 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **DashScope `fun-asr-realtime` / `Paraformer` / `Qwen-Audio-ASR-Flash`** | **原生大陆直连（极佳）** | OkHttp WSS 流式二进制 PCM16 上行，下行 `partial` / `final` 增量文本 + 热词 + `server_vad` / `smart_turn_v2` | 首字 **200–400 ms**，尾字 <500 ms | **按秒计费**，极便宜：约 **~$0.000090 / 秒**（≈ $0.324 / 小时，国内站按人民币更低） | **P0 默认首选主通道**：性价比无敌，完美支撑“稳定词+候选词”双色实时字幕与热词注入 |
| **DashScope `Qwen-Omni-Realtime` (Flash / Turbo)** | **原生大陆直连（极佳）** | 全双工 WebSocket / WebRTC，原生支持语音输入 + 语音/文本双路流式输出 + 视觉帧融合 | 端到端语音 **300–600 ms** | 按模态 Token 计费：文本/视觉输入 ~$0.15–0.23/1M，音频输入 **~$0.70–0.93/1M**，音频输出单独计费 | **P1 高级语音对话模式**：用于需要高拟人全双工播报与口头打断的场景（或仅音频会话，GUI 规划仍走独立可控闭环） |
| **Gemini Live API (`BidiGenerateContent`)** | 需海外代理（大陆受限） | 纯 OkHttp WSS：`wss://generativelanguage.googleapis.com/...BidiGenerateContent`，原生音频全双工 + 工具调用 | **300–600 ms**（视海外链路） | 音频输入约 **$3.00 / 1M tokens**，音频输出约 **$12.00 / 1M tokens**（长会话需注意多轮历史重计费） | **P1 海外/代理用户可选后端**：与现有 Gemini 配置体系自然衔接 |
| **OpenAI Realtime API (`gpt-realtime` / `mini`)** | 需海外代理（大陆受限） | 纯 OkHttp WSS：`wss://api.openai.com/v1/realtime`，原生 PCM16 全双工 + Server VAD + 函数调用 | **300–500 ms**（视海外链路） | `mini` 版：音频入 **$10 / 1M**、出 **$20 / 1M**（约 $0.02–0.04/分钟）；标准版 $32 / $64 | **P2 兼容选项**：价格显著高于 DashScope 与 Gemini，仅作为 BYOK 兼容选项 |

> **关键成本警示（全双工 Audio-to-Audio API）**：`Qwen-Omni-Realtime` / `Gemini Live` / `OpenAI Realtime` 若长时间保持未清理音频历史的多轮连接，每轮都会重算历史音频 Token。对于 GUI Agent 这种“短语音下令 + 20–60 秒屏幕执行 + 简短里程碑播报”的形态，**「本地 Silero VAD 门控 + DashScope 流式 ASR + 结构化 GUI Agent 闭环 + 轻量流式 TTS」** 比全程挂着 Speech-to-Speech 会话**便宜 10 倍以上**且可控性高得多。

---

## 第三部分：开发者社区与真实手机踩坑实录（GitHub / Reddit / HN / 知乎 / V2EX）

汇集 2025–2026 年 `Open-AutoGLM`、`droidrun`、Android Accessibility 自动化项目 GitHub Issues 及国内知乎/V2EX 实战帖，Android 无障碍 GUI Agent 在真机上失败的 **6 大真实根因与工程解药**如下：

### 坑 1：文本输入（IME / `ACTION_SET_TEXT` / 剪贴板粘贴）的“玄学失效”
* **真实症状**：
  1. `ACTION_SET_TEXT` 仅对原生 `EditText` 可靠；在 WebView、Flutter、微信/淘宝等自定义富文本输入框中频繁静默返回 `false`、抛 `IllegalStateException`（未密封节点），或者**文字看似填上去了却未触发前端 Vue/React `onChange` 事件**，导致“搜索/发送”按钮始终置灰。
  2. 厂商输入法（Gboard / 三星 / 搜狗 / 讯飞 / 小米定制版）接管 `InputConnection` 后，强行注入易将文字困在候选词区（`composing text`）未真正提交；远端或模拟键入中文时常因 `keyCode 229` 导致拼音乱码或重复字符。
  3. 类似 `Open-AutoGLM` 依赖 `ADB Keyboard` 切换系统 IME 的方案，不仅违反 Opensky 免 ADB/纯 APK 定位，且如 `Open-AutoGLM #429` 所示，任务中断后极易将用户手机卡死在空白 ADB 键盘上。
  4. **剪贴板粘贴方案的隐蔽新坑**：Android 13–15 会弹出系统级“某应用读取了剪贴板”隐私 Toast，国产 ROM（HyperOS/ColorOS）还有剪贴板权限管控与自动定时清空；同时点击聚焦与执行 `ACTION_PASTE` 之间存在**焦点抢占时序竞态**，太快会导致粘贴失败或粘入旧内容。
* **v3.0 零硬编码三阶输入级联协议（3-Tier Text Input Cascade）**：
  1. **前置**：点击输入框坐标/节点 → 等待 `TYPE_VIEW_FOCUSED` 或 150–250ms 确认焦点就绪。
  2. **Tier 1（优先无侵入）**：尝试 `ACTION_SET_TEXT`（若支持），**紧接着读取该节点最新 `text` 验证**；若目标位于 WebView/Flutter 或 `ACTION_SET_TEXT` 失败/文本未变更，自动滑落至 Tier 2。
  3. **Tier 2（剪贴板事务粘贴）**：快照保存原剪贴板内容 → 写入目标文本 → 等待 80ms → 执行 `ACTION_PASTE` → 验证节点文本或局部屏幕像素变化 → 延迟 500ms 恢复原剪贴板（注意：仅在用户授权剪贴板且前台聚焦时执行）。
  4. **Tier 3（高权限/可选增强通道）**：若用户开启了 Shizuku 增强模式，降级通过 Shizuku 注入；若仍无权限且输入验证失败，触发 `ASK_USER` / 悬浮软键盘接管提示，**绝不静默假装输入成功继续乱点**。

### 坑 2：WebView 与 Flutter 的“无障碍全盲 / 异步滞后”
* **真实症状**：
  * Flutter 应用（尤其未显式开启 Semantics 或部分三星/Impeller 渲染场景）在无障碍服务中常表现为一整块空节点或单一 Canvas；有时语义树直到**首次手势/布局刷新后才延迟生成**。
  * 电商/超级 App（淘宝、京东、小程序、内嵌 H5 支付/登录页）在 `android.webkit.WebView` 处树结构断裂，或 **DOM 无障碍树更新比视觉画面慢 300–1000ms**，Agent 看到视觉加载完立刻抓树结果拿的是旧页或空树。
* **v3.0 工程解药**：
  * **树健康度评分（Tree Health Score）**：每次采集无障碍树后，0.5ms 内计算健康指标（可见可交互节点数、覆盖屏幕面积占比、是否含 WebView/SurfaceView 巨型叶节点）。评分低于阈值时自动标记 `vision_required = true`，无缝切入视觉定位通道。
  * **WebView 稳定防抖**：检测到前台主容器为 WebView 时，适当延长防抖静默期（如从 200ms 放宽至 400ms）并结合轻量截屏差分判定真正加载完成。

### 坑 3：`AccessibilityService` 的 ANR 暴毙、`StaleObjectException` 与事件雪崩
* **真实症状**：
  * 在 `onAccessibilityEvent` 主线程同步遍历整棵十几层控件树、序列化 JSON 或 `while(true)` 轮询，极易触发系统超时静默强杀（`Process killed due to timeout`）。
  * 滑动列表时 `TYPE_WINDOW_CONTENT_CHANGED` 每秒触发数十次，不做防抖会导致主线程卡顿、内存抖动与误触发重复决策。
  * 拿到 `AccessibilityNodeInfo` 准备 `performAction` 时页面局部刷新，频繁抛 `StaleObjectException`。
* **v3.0 工程解药**：
  * **`onAccessibilityEvent` 极致轻量化**：仅记录事件时间戳、包名、窗口 ID 与变更标记，发送信号给单线程/协程 `Conflated` Channel，**绝不在回调里遍历树或做 I/O**。
  * **按需快照 + 剪枝遍历**：仅在决策节点到来且页面进入防抖静默态后，在后台工作线程执行一次受限深度（如 maxDepth=24）、丢弃不可见/零尺寸容器的增量剪枝遍历，并严格回收节点引用。
  * **坐标+节点双保险执行**：执行 `performAction` 遇 `StaleObjectException` 或返回 `false` 时，立即校验界限并回退至 `dispatchGesture` 物理坐标点击（带随机微偏移与自然按压时长 40–80ms）。

### 坑 4：国产定制 ROM（HyperOS / ColorOS / OriginOS / HarmonyOS）与 Android 14/15 安全围剿
* **真实症状**：
  1. **`FLAG_SECURE` 不可逾越的黑屏壁垒**：银行、支付密码盘、部分微信/支付宝敏感页启用 `FLAG_SECURE`，`AccessibilityService.takeScreenshot()` 返回黑屏或报错。
  2. **侧加载“受限制的设置（Restricted Settings）”锁定**：Android 13–15 叠加 HyperOS / ColorOS / OriginOS 安全中心，APK 侧装后无障碍开关默认灰显锁定，且国产系统会弹出 5–10 秒高危倒计时警示。
  3. **高频截屏与后台保活风控**：无障碍服务高频调用 `takeScreenshot()` 或后台长时间活跃，会被手机管家标记为“高耗电/恶意录屏”并静默关闭无障碍开关。
  4. **HarmonyOS NEXT 分水岭**：纯血 HarmonyOS NEXT 已剥离 Android `AccessibilityService`；Opensky v3.0 仅需明确兼容基于 AOSP 的 HarmonyOS 4.x/兼容层，对 NEXT 明确声明平台边界。
* **v3.0 工程解药**：
  * **`FLAG_SECURE` 优雅接管机制**：检测到截屏黑屏（全黑像素方差 ≈ 0）或 `ERROR_TAKE_SCREENSHOT_SECURE_WINDOW` 时，**严禁死循环重试**！立刻暂停自动执行、切换至“人工安全接管态（`HUMAN_TAKEOVER`）”，语音+悬浮胶囊提示用户“当前为隐私/支付安全界面，请您手动完成，完成后点击继续或直接说‘继续’”。
  * **截屏节流与按需截图**：原生无障碍树健康且置信度高时**尽量少截图**；仅在视觉必需节点或界面稳定后截屏，杜绝高频轮询式截图，既省电又规避厂商风控。
  * **国产 ROM 引导向导**：在主界面内置分 ROM（HyperOS / ColorOS / OriginOS）图文引导，一步到位完成“允许受限制设置 + 自启动 + 电池无限制 + 锁后台卡片”。

### 坑 5：单步 5–15 秒延迟与 KV-Cache 意外击穿
* **真实症状**：
  * `Open-AutoGLM #63` 与知乎实测普遍反馈：串行“截图 → 编码 → 上传原图 → 推理长 CoT → 固定休眠 2 秒”导致单步 5–15 秒，10 步任务耗时超过 1.5 分钟，用户早已失去耐心手动接管。
  * 许多开源 Agent 每次请求都把当前时间、步数计数器放在 System Prompt 顶部，或每轮动态重写历史消息，导致商用 API 的 Prefix Cache 命中率归零、账单翻 5–8 倍。
* **v3.0 工程解药**：
  * 落实第一部分 1.2.4（事件驱动动态等待 + 压缩图像 720p/WebP + 多动作批处理）与 1.2.5（静态前缀铁律 + 尾部瞬态视觉槽位），将**典型单步延迟目标压降至 1.5–3.0 秒**，Prompt Cache 命中率目标 **>75%**（并在设置/诊断面板实时暴露缓存命中率指标）。

### 坑 6：人类随时打断与上下文漂移
* **真实症状**：Agent 执行慢或点错时，用户下意识伸手划一下屏幕、按返回键或切走回复一条消息；旧版 Agent 毫无察觉，1 秒后照着过期截图继续点，和用户“抢手机”。
* **v3.0 工程解药**：
  * 结合手势监听 / 窗口非预期变化事件检测“人类介入信号”（非 Agent 自身 `dispatchGesture` 触发的滚动/点击/切应用），**<50 ms 立即中止挂起中的动作与网络请求**，进入 `HUMAN_YIELDED` 暂停态；若用户切入其他隐私 App 立即停止一切截屏与树采集，待用户显式恢复后再以**最新画面重新同步规划上下文**。

---

## 第四部分：Opensky v3.0 技术采纳路线图总表

| 优先级 | 技术 / 模块 | 来源依据 | 预期收益（成功率 / 延迟 / 成本 / 包体） | 约束合规性 |
| :--- | :--- | :--- | :--- | :--- |
| **P0 (v3.0 必做)** | **混合感知引擎**：紧凑 `ref` 无障碍树 + 树健康度评分 + 视觉/局部裁剪按需兜底 | `Agent S2` (MoG), `DroidRun`, `Mobile-MCP`, `GUI-Eyes` | 成功率 **+15–25%**（攻克 Flutter/WebView），减少非必要截屏防风控 | 纯 Kotlin，零 App 硬编码 |
| **P0 (v3.0 必做)** | **按需分层反思 + 本地步级确定性校验器**（事件驱动动态等待，去固定 sleep） | `MobileUse`, `UI-R1-Efficient` | 单步延迟从 5–15s 压至 **1.5–3.0s**，避免死循环卡死 | 纯 Kotlin，零额外 LLM 调用 |
| **P0 (v3.0 必做)** | **严格 Append-Only 前缀缓存 + 尾部瞬态视觉槽位** | `GUI-KV` + Prompt Caching 规则 | 长任务输入 Token 费用降 **70–88%**，首字延迟显著降低 | 全模型通用 |
| **P0 (v3.0 必做)** | **零 GMS 双轨语音架构**：APK 内置 `sherpa-onnx` AAR + `Silero VAD` (~9 MB) + 主通道纯 OkHttp WSS DashScope `fun-asr-realtime` | `sherpa-onnx` + DashScope 实测 | 零 GMS、首字 **200–400ms**、~$0.32/小时、本地 <1ms VAD 静音门控与打断初筛 | 纯 Kotlin + 9MB `.so`/`.onnx` |
| **P0 (v3.0 必做)** | **三阶零 Root 文本输入级联 + `FLAG_SECURE` 优雅人工接管 + 人类优先中断** | `ReInAgent`, `Open-AutoGLM` Issues, 国产 ROM 实录 | 解决 WebView/自定义输入框静默失效与银行黑屏死循环，消除“抢手机” | 零 ADB 依赖，合规适配 Android 14/15 |
| **P0 (v3.0 必做)** | **原生模型协议适配**：优先兼容 `UI-TARS-1.5/2`、`GUI-Owl` (`Mobile-Agent-v3`)、`AutoGLM-Phone-9B`、`Qwen-VL` 坐标系与动作规范 | 2025–2026 基准验证 | 直接享受最新在线 RL GUI 基座红利（AndroidWorld 73+） | 模型无关抽象层 |
| **P1 (v3.1 快跟)** | **自演化本地记忆（Tips + 带前置校验的 Shortcuts 宏）** | `Mobile-Agent-E`, `AppAgentX` | 高频重复路径步数降 **30–50%**，越用越快 | 零硬编码，按包名在线自沉淀 |
| **P1 (v3.1 快跟)** | **离线流式 ASR 按需下载**（`streaming-zipformer-zh-14M` <30MB / `paraformer-bilingual` ~226MB 存 `getExternalFilesDir`） | `sherpa-onnx` 实测 | 弱网/断网可用，APK 体积零膨胀 | 免存储危险权限，空闲释放 RAM |
| **P1 (v3.1 快跟)** | **端云分层协同 & 多动作微批处理**（2–3 步确定性原子链单次下发） | `MAI-UI`, `MobileExplorer` | 简单操作进一步省往返，端到端流畅度逼近原生 | 附带每步前置校验，失配即中断 |
| **P2 (长期观望)** | 全双工原生视听流（`SkyDive` / `Qwen-Omni-Realtime` / `Gemini Live` 直驱 GUI）& 可选 MCP Server 暴露 | `SkyDive` (2026), `Mobile-MCP`, `MobileWorld` | 未来 12 个月多模态实时流成本再降 5× 后可成为下一代交互范式 | 持续跟踪价格与国内链路可用性 |

---

## 关键参考索引

* **学术论文（arXiv / 顶会）**：
  * UI-TARS: [arXiv:2501.12326](https://arxiv.org/abs/2501.12326) | UI-TARS-2: [arXiv:2509.02544](https://arxiv.org/abs/2509.02544)
  * Mobile-Agent-E: [arXiv:2501.11733](https://arxiv.org/abs/2501.11733) | Mobile-Agent-v3 (GUI-Owl): [arXiv:2508.15144](https://arxiv.org/abs/2508.15144)
  * MAI-UI: [arXiv:2512.22047](https://arxiv.org/abs/2512.22047)
  * Agent S2: [arXiv:2504.00906](https://arxiv.org/abs/2504.00906)
  * MobileUse: [arXiv:2507.16853](https://arxiv.org/abs/2507.16853)
  * AppAgentX: [arXiv:2503.02268](https://arxiv.org/abs/2503.02268)
  * InfiGUI-R1: [arXiv:2504.14239](https://arxiv.org/abs/2504.14239) | UI-R1: [arXiv:2503.21620](https://arxiv.org/abs/2503.21620) | GUI-R1: [arXiv:2504.10458](https://arxiv.org/abs/2504.10458)
  * MobileRL: [arXiv:2509.18119](https://arxiv.org/abs/2509.18119) | MobileGUI-RL: [arXiv:2507.05720](https://arxiv.org/abs/2507.05720)
  * ShowUI: [arXiv:2411.17465](https://arxiv.org/abs/2411.17465) | OS-ATLAS: [arXiv:2410.23218](https://arxiv.org/abs/2410.23218) | Aguvis: [arXiv:2412.04454](https://arxiv.org/abs/2412.04454)
  * GUI-KV: [arXiv:2510.00536](https://arxiv.org/abs/2510.00536) | ReInAgent: [arXiv:2510.07988](https://arxiv.org/abs/2510.07988)
  * MobileWorld: [arXiv:2512.19432](https://arxiv.org/abs/2512.19432) | A3: [arXiv:2501.01149](https://arxiv.org/abs/2501.01149)
* **开源项目与工具链**：
  * `droidrun/mobilerun` (`mobilerun-portal`, `mobilerun-agents`), `zai-org/Open-AutoGLM`, `mobile-next/mobile-mcp`, `arcships/android-use`, `X-PLUG/MobileAgent`, `TencentQQGYLab/AppAgent`, `k2-fsa/sherpa-onnx`
