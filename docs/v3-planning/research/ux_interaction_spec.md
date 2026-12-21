# Opensky 浮光 (`opensky-android`) v3.0 消费级 UI、流式交互与「人机操作优先」架构规范

> **作者**：`ux-interaction`（Mobile UX & Real-Time Interaction Architect）  
> **目标版本**：`v3.0.0`（纯 Kotlin、单 APK、免 GMS、适配 HyperOS / HarmonyOS / ColorOS / OriginOS）  
> **基线依据**：深度审计 `v2.8` 真机源码（`OverlayService.kt` 2,577 行、`MainActivity.kt` 1,262 行、`OpenskyAccessibilityService.kt` 1,185 行、`AmbientGlowOverlay.kt`、`CutoutDetector.kt`、`HyperIslandNotifier.kt`、`VoiceOutputManager.kt`）及 `v2.5→v2.8` 架构审阅报告。  
> **设计北极星**：**「L2 辅助驾驶级操控感」**——视觉像系统原生一样克制、语音像真人对话一样可随时插话、只要人的手指碰到方向盘（屏幕），Agent 必须在 **<50ms** 内丝滑让权并保护隐私。

---

## 目录

1. [统一视觉与窗口层级架构（8 窗收敛至 3 层）](#1-统一视觉与窗口层级架构8-窗收敛至-3-层)
2. [全双工流式语音与执行交互规范](#2-全双工流式语音与执行交互规范)
3. [「用户操作永远优先」仲裁规范（Human-First Priority）](#3-用户操作永远优先仲裁规范human-first-priority)
4. [主应用（`MainActivity`）信息架构与实时诊断重构](#4-主应用mainactivity信息架构与实时诊断重构)
5. [Compose / View 技术边界与低风险代码拆解蓝图](#5-compose--view-技术边界与低风险代码拆解蓝图)
6. [可验证验收指标（UX & Real-Device SLA）](#6-可验证验收指标ux--real-device-sla)

---

## 1. 统一视觉与窗口层级架构（8 窗收敛至 3 层）

### 1.1 `v2.8` 窗口碎片化根因诊断

当前 `OverlayService.kt` 同时维护 **8 个彼此割裂的 `WindowManager` 窗口**（`canvasView`、`ambientGlow`、`orbView`、`barContainer`、`stepTimelineView`、`floatingResultView`、`approvalView`、`clarifyView`），直接导致 5 个真机级硬伤：
1. **截屏全屏狂闪，停止按钮在指尖消失**：`withOverlayHiddenForCapture()` 每轮将 5 个窗口同时设为 `View.INVISIBLE` 并 `delay(40ms)` + 截屏 ~200ms；不仅每 1–2 秒闪灭一次，且 `INVISIBLE` 会导致 View 丧失命中测试（hit-testing），用户伸手按停止键经常扑空误触底层 App。
2. **完成态 4 层视觉轰炸**：任务结束瞬间同时触发 `AmbientGlow(SUCCESS)` + `HyperIslandNotifier` + `Top Island(RESULT_TOAST)` + `FloatingResultCard`，视觉噪音极重。
3. **点击防自误触漏网**：`withBarHiddenIfOverlapping()` 只检测 `barContainer`，漏检了 `orbView` 和 `stepTimelineView`，导致点击屏幕上方控件时 Agent 会点到自己的灵动岛。
4. **反人体工学布局**：展开的命令栏固定在顶部 `y = 52dp`，执行态停止键是屏幕最顶端的 `32dp` 小圆点，审批卡与澄清卡用 `Gravity.CENTER` 居中悬浮——在 6.7–6.9 寸国产旗舰机上单手完全够不到。
5. **录音字幕被自己藏掉**：`setListeningVisual(true)` 将 `inputField` 设为 `View.INVISIBLE` 并把 `waveView` 盖上去，但 `onPartial` 还在往不可见的 `inputField` 里写字。

---

### 1.2 `v3.0` 三层内聚窗口架构（`OverlayWindowHost`）

将 8 个离散窗口统一收拢为 **3 个职责严格正交的逻辑层**，由单例 `OverlayWindowHost` 统一掌控生命周期、Z-Order、Cutout Insets、截屏协调与手势透传：

| 层级 | 组件名 | Surface 形态 | 核心职责 | Android `WindowManager.LayoutParams` 精确配置 |
| :--- | :--- | :--- | :--- | :--- |
| **Layer 1**<br>全屏透传反馈层 | `AmbientCanvasLayer` | 1 个全屏 `FrameLayout`<br>（合并原 `AmbientGlowOverlay` + `OverlayCanvasView`） | 边缘呼吸氛围光（6 种语义情绪）+ 点击波纹环 + 屏幕控件编号徽章 + 局部视觉标注 | `TYPE_APPLICATION_OVERLAY`<br>`MATCH_PARENT × MATCH_PARENT`<br>`FLAG_NOT_FOCUSABLE \| FLAG_NOT_TOUCHABLE \| FLAG_LAYOUT_IN_SCREEN \| FLAG_LAYOUT_NO_LIMITS \| FLAG_HARDWARE_ACCELERATED`<br>`layoutInDisplayCutoutMode = ALWAYS`<br>`fitInsetsTypes = 0`（API 30+）<br>`importantForAccessibility = NO` |
| **Layer 2**<br>常驻轻控锚点层 | `ControlAnchorLayer`<br>（含 **2A 顶部灵动岛** + **2B 拇指微柄**） | **2A** 挖孔区动态胶囊<br>**2B** 屏幕中下侧边随手微柄（仅执行/让权态显现） | **2A（只读/轻点展开）**：挖孔融合状态灯、步骤/阶段短字、倒计时微环。<br>**2B（单手热区操作）**：位于屏幕高度 62%–72% 边缘的 `38×76dp` 玻璃微柄（支持单手一键暂停接管、停止、点开插话、上下拖动贴边吸附）。 | **2A & 2B 均使用**：<br>`TYPE_APPLICATION_OVERLAY`<br>`FLAG_NOT_FOCUSABLE \| FLAG_NOT_TOUCH_MODAL \| FLAG_WATCH_OUTSIDE_TOUCH \| FLAG_LAYOUT_IN_SCREEN \| FLAG_HARDWARE_ACCELERATED`<br>2A 额外设置 `layoutInDisplayCutoutMode = ALWAYS`, `fitInsetsTypes = 0`。<br>**关键作用**：`FLAG_WATCH_OUTSIDE_TOUCH` 兼任「人机优先」的 8–16ms 物理触控哨兵（见第 3 节）！ |
| **Layer 3**<br>互斥交互浮卡层 | `InteractiveSheetLayer` | **全局唯一 1 个底部浮卡槽**（同一时刻严格只渲染 1 种卡片，彻底消除多卡叠罗汉） | 按状态机互斥承载：<br>① 语音流式字幕 & 输入栏（底部）<br>② 实时步骤时间轴 + 任务中插话转向抽屉（底部）<br>③ `ASK_USER` 语音直答澄清卡（底部）<br>④ 高危操作审批卡（底部）<br>⑤ 轻量结果摘要卡（顶部/底部按长度自适应） | `TYPE_APPLICATION_OVERLAY`<br>宽度 `min(screenW - 24dp, 440dp)`，默认 `Gravity.BOTTOM \| Gravity.CENTER_HORIZONTAL`，底部留 `navBarInset + 12dp`。<br>**无键盘态**：`FLAG_NOT_FOCUSABLE \| FLAG_NOT_TOUCH_MODAL \| FLAG_WATCH_OUTSIDE_TOUCH`<br>**打字态（动态切换）**：去掉 `FLAG_NOT_FOCUSABLE`，叠加 `SOFT_INPUT_ADJUST_RESIZE` + 拦截 `KEYCODE_BACK` 收起输入法，**永远不拦截音量键**。 |

> **与系统级 Live Updates 的防重复规则**：当 `HyperIslandNotifier`（Android 16 `POST_PROMOTED_NOTIFICATIONS` / HyperOS 4 超级岛 / ColorOS 流体云 / OriginOS 原子胶囊）已成功挂载系统胶囊时，**Layer 2A 顶部自绘灵动岛在执行态自动收缩为极简 6dp 边缘呼吸光点（或用户可选仅保留系统超级岛）**，避免顶部出现“双岛打架”。

---

### 1.3 七态精准交互状态机（`OverlayUiState`）

```mermaid
stateDiagram-v2
    [*] --> IDLE_ISLAND

    IDLE_ISLAND --> LISTENING_STREAM: 点灵动岛/磁贴/语音唤醒词
    IDLE_ISLAND --> EXECUTING_COMPACT: 主界面快捷指令 / 工作流直达

    LISTENING_STREAM --> EXECUTING_COMPACT: 语音句尾定稿 / 文本提交
    LISTENING_STREAM --> IDLE_ISLAND: 取消 / 点外部区域 / 静音超时

    EXECUTING_COMPACT --> HUMAN_YIELDED: 人机仲裁触发(<50ms)\n触控屏幕 / 切App / 点拇指「暂停」
    EXECUTING_COMPACT --> NEED_INPUT_CLARIFY: Agent 发出 ASK_USER
    EXECUTING_COMPACT --> HIGH_RISK_APPROVAL: RiskClassifier 触发审批
    EXECUTING_COMPACT --> COMPLETED_TOAST: 任务 DONE 或可恢复错误
    EXECUTING_COMPACT --> IDLE_ISLAND: 点「停止」或语音说「停下/取消」

    HUMAN_YIELDED --> EXECUTING_COMPACT: 点「继续」或说「继续/转向…」\n(同步新画面后续跑)
    HUMAN_YIELDED --> IDLE_ISLAND: 点「结束」/ 说「算了」/ 自动挂起超时

    NEED_INPUT_CLARIFY --> EXECUTING_COMPACT: 语音直答自动提交 / 点选项 / 输入发送
    NEED_INPUT_CLARIFY --> IDLE_ISLAND: 取消 / 60s 超时

    HIGH_RISK_APPROVAL --> EXECUTING_COMPACT: 手动点「允许」(高危) 或语音允许(中低危)
    HIGH_RISK_APPROVAL --> EXECUTING_COMPACT: 拒绝该步并注入回退提示(非终止)
    HIGH_RISK_APPROVAL --> IDLE_ISLAND: 点「停止任务」/ 语音「取消」/ 24s 超时

    COMPLETED_TOAST --> LISTENING_STREAM: 10s 追问窗口直接开口 / 点「追问」
    COMPLETED_TOAST --> IDLE_ISLAND: 4.5s 自动收拢 / 上滑关闭 / 点外部
```

#### 七态精确行为矩阵

| 状态 | Layer 1 氛围光 | Layer 2A 顶部岛 | Layer 2B 拇指微柄 | Layer 3 互斥底部卡 | 音频通道 (`AudioCaptureHub`) | 截屏权限 |
| :--- | :--- | :--- | :--- | :--- | :--- | :---: |
| **`IDLE_ISLAND`** | 隐藏 | 挖孔融合纯黑极简胶囊 `✦`（常驻待命时显微弱青色呼吸点） | **隐藏**（日常浏览 0 遮挡） | 隐藏 | `IDLE_OFF` 或 `STANDBY_WAKE`（0 Token 本地 VAD） | 禁止 |
| **`LISTENING_STREAM`** | 底部微光上涌（冰蓝 `#66D7FF` 随音量律动） | 紧凑态 `🎙 聆听中` | 隐藏 | **底部流式语音输入卡**：实时双色字幕 + 微声纹 + 抢跑芯片 + 键盘切换 + 取消 | `ACTIVE_DICTATION`（WebSocket 100ms PCM 流） | 禁止 |
| **`EXECUTING_COMPACT`** | 极细 2dp 呼吸流光边框（冰蓝→靛蓝；升档 `RECOVERY` 时偏淡紫） | 紧凑进度岛 `◌ 3/10 · 点击搜索`（点按可展开时间轴） | **显示**（右侧 65% 高度：`⏸ 接管` + `■ 停`，轻滑可贴边半隐藏） | 默认隐藏；点 2A/2B 展开**步骤时间轴 + 底部插话框** | `TASK_BARGE_IN`（硬件 AEC + 严格停词/唤醒前缀） | **允许**（走零闪烁通道） |
| **`HUMAN_YIELDED`** | 琥珀金 `#FFC861` 脉冲闪 600ms 后**彻底熄灭**（零干扰人类操作） | 琥珀态 `✋ 已让权 · 点此继续` | **变形态**（极小半透明 `[ ▶ 继续 ]` + `[ ✕ ]` 贴边胶囊） | 默认隐藏（绝不遮挡用户手动滑验证码/挑商品） | `RESUME_OR_STEER`（仅响应「继续/算了」或唤醒词） | **硬禁止（隐私铁律）** |
| **`NEED_INPUT_CLARIFY`** | 冰蓝慢呼吸（提示等待互动） | `💬 等待回复` | 隐藏（控制权移交 L3） | **底部澄清卡**：问题 + 横向快捷选项胶囊 + **实时语音直答字幕框** + 键盘输入 + `[取消 / 发送]` | `CLARIFY_DIRECT_REPLY`（TTS 播完即开麦，支持 AEC 抢答） | 暂停 |
| **`HIGH_RISK_APPROVAL`** | 珊瑚红 `#FF8D85`（PAY/DELETE）或琥珀 `#FFC861`（SEND/AGREE）静态警示边 | `⚠ 安全确认 · 24s` | 隐藏 | **底部高危审批卡**：风险徽章 + 目标预览 + 倒计时条 + `[ 取消 ] [ 长按/点击 允许 ]`（高危禁语音允许） | `APPROVAL_VOICE_GUARD`（语音永远可说「取消」；仅中低危可说「允许」） | 暂停 |
| **`COMPLETED_TOAST`** | 薄荷绿 `#4FE0B0`（成功）或珊瑚红（失败）流光扫过 1.2s 后熄灭 | `✓ 已完成`（4.5s 后回落 `IDLE_ISLAND`） | 隐藏 | **仅当结果超 18 字或含可操作回复时**才展示紧凑底/顶摘要卡（`[复制] [追问] [关闭]`），短执行（如“已调高音量”）**仅岛轻提示，零弹卡！** | 若开启待命唤醒，打开 10s 免唤醒追问窗 | 禁止 |

---

### 1.4 零闪烁截屏与零自误触策略（Zero-Flicker Capture & Pass-Through）

彻底根除 `v2.8` 每轮 `INVISIBLE + delay(40ms)` 导致的闪屏与停止按钮消失问题，采用**两级自适应截屏 + 透传手势协议**：

#### 策略 A：截屏零闪烁分级管线（`ZeroFlickerCaptureStrategy`）

```kotlin
// 伪代码边界：OpenskyAccessibilityService + OverlayWindowHost 协作协议
suspend fun captureCleanScreen(profile: PerceptionProfile, somControls: List<NormalizedControl>): ScreenshotResult? {
    // 0. 隐私硬拦截：非 AGENT_ACTIVE（如 HUMAN_YIELDED）立即拒绝截屏
    if (!humanPriorityArbiter.isScreenshotAllowed()) return null

    // 1. Tier 1（API 34+ / Android 14~16：HyperOS 2/3/4、ColorOS 14/15/16、OriginOS 4/5/6）
    // 当且仅当存在单一全屏目标 App 窗口（无悬浮权限弹窗 / 输入法 / 分屏叠层）时：
    val singleFullAppWin = findSingleFullscreenTargetAppWindow()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && singleFullAppWin != null) {
        // SurfaceFlinger 直接提取目标 App 窗口缓冲，原生排除所有 TYPE_APPLICATION_OVERLAY！
        // 结果：0ms 隐藏，0 次重绘，0 闪烁，灵动岛与拇指停止键纹丝不动！
        val winShot = takeScreenshotOfWindowSuspend(singleFullAppWin.id, profile, somControls)
        if (winShot != null) return winShot
        // 若返回 ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> 立即标记 FLAG_SECURE，切纯控件树/人机求助
        // 若返回其他窗口错误 -> 无缝降级至 Tier 2
    }

    // 2. Tier 2（Android 11~13 或存在系统权限弹窗 / 软键盘 / 分屏多窗叠加时）
    // 绝不对全量 8 窗设 View.INVISIBLE！仅对可能遮挡 App 内容的层做 1 帧 alpha=0f 透明化：
    return overlayWindowHost.withMinimalAlphaFadeForCapture(
        hideTopIsland = false,         // 2A 顶部岛在挖孔安全区内，不遮挡 App 内容，永不闪烁！
        hideEdgeGlow = false,          // L1 仅 2dp 外框不遮挡内容；仅隐藏指针环与屏幕编号
        fadeThumbHandleToZeroAlpha = true, // 2B 使用 view.alpha = 0f（View 仍为 VISIBLE，点击停止键 100% 命中！）
        fadeSheetToZeroAlpha = true        // L3 若展开了时间轴抽屉，同用 alpha = 0f
    ) {
        takeDisplayScreenshotSuspend(Display.DEFAULT_DISPLAY, profile, somControls)
    }
}
```

> **核心工程洞见（为什么用 `alpha = 0f` 替代 `View.INVISIBLE`）**：在 Android `ViewGroup.dispatchTouchEvent()` 中，`visibility == View.VISIBLE && alpha == 0f` 的视图**依然完整保留输入命中测试（Hit-Testing）**，而 SurfaceFlinger 合成时会跳过 `alpha == 0f` 的像素！因此即便在 Tier 2 降级路径下，抓帧的 35–60ms 窗口内用户点击拇指停止/暂停键**绝不会扑空或误触底层 App**。

#### 策略 B：手势注入防自误触（零闪烁 `FLAG_NOT_TOUCHABLE` 透传）

取代 `v2.8` 有漏检且会闪屏的 `withBarHiddenIfOverlapping()`：
- 每次 `dispatchGesture(tap/swipe)` 前，`OverlayWindowHost.findOverlappingInteractiveWindows(px, py)` 检查 **Layer 2A（灵动岛）+ Layer 2B（拇指微柄）+ Layer 3（互斥浮卡）** 的实时屏幕 `Rect`。
- 若命中任意重叠窗口：对该窗口临时叠加 `WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE`（`wm.updateViewLayout`），**视觉上完全不变（不隐藏、不闪烁）**，让注入的手势直接穿透至底层 App 控件；手势 `onCompleted/onCancelled` 回调后立即移除 `FLAG_NOT_TOUCHABLE`。

---

### 1.5 单手拇指热区人体工学规范（6.5"–6.9" 大屏）

```text
+-----------------------------------+  0%   ┌─ 顶部 15%：只读扫视区 (Glance Zone)
|         [ ✦ 3/10 · 搜索咖啡 ]      |       │  Layer 2A 顶部灵动岛 / 系统超级岛
|                                   | 15%   └─ 绝不放需要高频紧急点按的唯一按钮
|                                   |
|           底层目标 App             |       ┌─ 中部 45%：内容净空区 (Clear Content)
|        （100% 完整可见，           |       │  严禁出现居中大弹窗挡住用户看界面！
|         无居中遮挡卡片）            |       │
|                                   | 60%   └─
|                             ┌───┐ |       ┌─ 下部 40%：单手拇指热区 (Thumb Arc)
|                             │ ⏸ │ | 65%   │  Layer 2B 拇指微柄 (38x76dp, 贴右/左缘)
|                             │ ■ │ |       │  • 轻点 ⏸：立即让权暂停 (<50ms)
|                             └───┘ |       │  • 轻点 ■：立即终止任务
| ┌───────────────────────────────┐ |       │  • 左滑/点开：展开底部时间轴与插话框
| │ 🎙 帮我点一杯冰美式 [大杯去冰]  │ | 86%   │
| │ ⚡ 已提前打开 瑞幸咖啡   [撤销] │ |       │  Layer 3 所有交互卡锚定底部！
| │ [⌨]  ~~~~~~ 声纹 ~~~~~~  [✕] │ |       │  最小触控热区 >= 48x48dp
| └───────────────────────────────┘ | 96%   │  支持向下轻拂 (velocity fling) 收起
+-----------------------------------+ 100%  └─ 底部导航手势条安全避让 (navBarInset+12dp)
```

- **左手/右手自适应**：设置页提供「拇指微柄默认侧（右手右侧 / 左手左侧）」，并且用户随时可水平拖过屏幕中线自动吸附至另一侧，持久化记忆 `thumbHandleSide` 与 `thumbHandleYRatio`（默认 `0.68f`）。

---

## 2. 全双工流式语音与执行交互规范

### 2.1 彻底修复 `v2.8` 两大语音交互 Bug

1. **修复录音字幕不可见（`LISTENING_STREAM` 底部双层胶囊）**：
   - 严禁再将 `inputField` 置为 `INVISIBLE` 用波形盖住！
   - 底部输入卡在 `LISTENING_STREAM` 态采用**两行动态自适应布局**：
     - **主视觉区（上方）**：实时流式字幕文本（`maxLines = 3`，自动滚至末尾），采用**双色调视觉语义**：
       - **已稳定字（Confirmed/Stable）**：纯白 `#FFFFFF`（`15.5sp`, `Medium`）
       - **流式未定稿字（Tentative/In-flight）**：冰青 `#66D7FF` 72% 透明度 + 尾部微弱呼吸光标（WebSocket ASR 每次 delta 更新平滑替换，绝不整句闪烁重排）
     - **抢跑状态芯片行（动态出现，仅当触发安全抢跑时）**：紧贴字幕下方弹出半透明胶囊 `⚡ 已提前打开 高德地图   [撤销]`（点击撤销可立刻切回原 App 并取消预执行提示）。
     - **底部控制栏**：左侧 `[⌨ 切键盘]` + 中间紧凑 `24dp` 高度低频声纹条 + 右侧动态按钮（说话时显示 `[↑ 立即发送]`，静音或手动点停后收口）。
2. **修复“语音结束后按钮变异重发旧指令”**：
   - `runAgentCommand(text, fromVoice)` 派发成功后**第一行立即清空 `inputField`**（`inputField.setText("")`），并将该指令写入 `PrefsStore.recordCommandHistory()`；按钮瞬间复位为 `🎙` 麦克风图标。

#### `LISTENING_STREAM` 线框图（ASCII）

```text
┌─────────────────────────────────────────────┐
│  帮我打开高德地图导航去虹桥火车站[站东广场▍]   │  ← 白色(稳定字) + 青色半透(未定稿流式字)
│  ┌───────────────────────────────────────┐  │
│  │ ⚡ 抢跑执行：已提前打开 高德地图   [撤销]│  │  ← 仅命中白名单 OPEN_APP 时平滑滑入
│  └───────────────────────────────────────┘  │
│  [ ⌨ ]   ▁▃▆█▅▂▁▃▅▃▁   WebSocket · 190ms  [✕] │  ← 底部微声纹 + 延迟状态 + 取消
└─────────────────────────────────────────────┘
```

---

### 2.2 流式语音输出（TTS）与里程碑播报策略

针对 `v2.8` 只在最终 `DONE` 朗读、多步静默、原生 TTS 机械且与录音抢麦的问题，重构为 **「轻量里程碑 + 可插话全双工播报」**：

1. **四档 `VoiceFeedbackPolicy`（替换原三档 `VoiceReplyMode`）**：
   - `SILENT`（静音）：纯文字与视觉反馈，绝不出声。
   - `MILESTONES_ONLY`（**语音触发任务的新默认档位**）：仅在 4 个关键节点用 ≤15 字自然短句播报——① 跨 App 启动确认（“正在打开高德”）、② 卡点自动升档深思（“页面较复杂，我仔细看看”）、③ 发起 `ASK_USER` 追问或安全确认、④ 任务完成一句话总结。**常规点击/滑动静默执行，绝不啰嗦报流水账！**
   - `SUMMARY_ONLY`（仅终态与追问）：仅在 `ASK_USER`、高危审批和 `DONE` 时播报。
   - `ALWAYS`（文字与语音均播报里程碑与结果）。
2. **真全双工可抢话（Hardware AEC + Utterance ID 状态锁定）**：
   - `VoiceOutputManager` 强制配置 `AudioAttributes.USAGE_VOICE_COMMUNICATION` + `CONTENT_TYPE_SPEECH`，与 `AudioCaptureHub`（`MediaRecorder.AudioSource.VOICE_COMMUNICATION` + `AcousticEchoCanceler` + `NoiseSuppressor`）对齐系统 HAL 回声参考通道。
   - 补全 `activeUtteranceId` 严格比对与 `onStop(utteranceId, interrupted)` 覆写，彻底根治连播两句时的回声自打断。
   - **架构预留**：抽象 `TtsEngine` 接口，默认内置零依赖 `AndroidSystemTtsEngine`，支持一键切换云端低延迟流式 PCM 播报（如 DashScope CosyVoice / Qwen-TTS WebSocket 流式 `AudioTrack(USAGE_VOICE_COMMUNICATION)`，首包延迟 <300ms）。
   - **抢话视觉反馈**：AI 播报期间，顶部岛和底卡麦克风环呈现「双环状态」（内环绿色声波 = AI 正在说，外环冰蓝呼吸 = 随时可插话）；一旦 `AudioCaptureHub` 检测到用户人声超过 AEC 门限，**<30ms 立即 `tts.stop()` 闭嘴**并切入收音。

---

### 2.3 语音焦点路由器（`VoiceFocusRouter`）——彻底修复 `ASK_USER` / 审批被吞问题

在 `v2.8` 中，`askUserClarification()` 挂起期间语音仍被送到 `steerRunningTask()` 导致澄清卡纹丝不动。`v3.0` 将所有语音流统一交由与 `OverlayUiState` 强绑定的 `VoiceFocusRouter` 分发：

| 当前 `OverlayUiState` | 语音焦点目标 (`VoiceFocusTarget`) | 语音流路由行为与安全边界 |
| :--- | :--- | :--- |
| `IDLE_ISLAND` / `LISTENING_STREAM` | `NEW_COMMAND` | 唤醒词或点麦启动新指令流；启用带否定前缀拦截的 `StreamingIntentGate`（仅限 `OPEN_APP` 抢跑）。 |
| `EXECUTING_COMPACT` | `TASK_BARGE_IN` | **两级防误触门槛**（彻底移除 `raw.length >= 3`）：<br>① 免唤醒直达：仅限强控词（`停/停下/别动/取消/等等/暂停`）+ 高 SNR 门限；<br>② 任意转向句：必须带唤醒词/转向前缀（`浮光，换成…` / `等等，改成…`），或用户主动点底卡/拇指柄上的 `🎙`。 |
| `HUMAN_YIELDED` | `RESUME_OR_STEER` | 说「继续 / 好了 / 交给你」→ 无缝恢复；说「算了 / 结束 / 关闭」→ 终止任务；说「浮光，接下来帮我…」→ 带新指令恢复。 |
| `NEED_INPUT_CLARIFY` | `CLARIFY_DIRECT_REPLY` | **核心突破**：TTS 问完（或被用户 AEC 抢答）后自动保持收音，流式字幕直接填入澄清卡输入框！<br>• 若识别内容模糊匹配某个选项芯片（如选项 `["冰美式", "热拿铁"]`，用户说“冰的那个”或“冰美式”），芯片实时高亮；<br>• 句尾静音 `650ms` 自动提交回复（期间显示 0.6s 轻进度条，点按可改为手动编辑），零手动点按即可完成多轮追问！ |
| `HIGH_RISK_APPROVAL` | `APPROVAL_VOICE_GUARD` | **安全铁律分级**：<br>• `requireManualTap == false`（如中低危 `SEND`/`AGREE`）：支持语音说「允许 / 确认 / 发吧」放行，或「取消 / 别发」拦截；<br>• `requireManualTap == true`（高危 `PAY`/`DELETE`/`RUN`）：**语音永远不能确认放行**（若用户说“允许”，语音温和提醒“涉及支付/删除，请手动点击允许”，同时卡片上的「允许」按钮轻脉冲提示），但**语音随时可说「取消 / 别买」立即中止**！ |

---

### 2.4 任务中无缝插话转向（Mid-Task Text & Voice Steering）

用户无需点击“停止再重新下指令”，在 `EXECUTING_COMPACT` 态随时可通过 **2 种低阻力入口** 在途转向：
1. **语音在途转向**：直接说「浮光，不要买贵的，换成 30 块以内的」→ `BargeInController` 触发 `PlanOutcome.InterruptedByBargeIn` → 取消当前在途 VLM SSE，保留 `TaskMemory` 与当前页面，顶部岛闪过 `🎙 已转向：换成 30 块以内的` 并立刻重规划。
2. **单手文字/微语音转向（Layer 3 执行抽屉）**：轻点 Layer 2B 拇指微柄（或顶部岛），从底部平滑弹出 **实时任务抽屉**：

```text
┌─────────────────────────────────────────────┐
│  ✦ 浮光任务进度           第 4/12 步 · 精析  │  ← 实时展示自适应档位(极速/精析/深思)
│  ─────────────────────────────────────────  │
│  ✓  打开 美团                                │
│  ✓  点击 搜索框                              │
│  ✓  输入 "瑞幸咖啡"                          │
│  ◌  正在查找销量最高的生椰拿铁...            │  ← 流式展示当前步骤与推理摘要
│  ─────────────────────────────────────────  │
│  [ 补充或修改要求（不重启任务）... ]   [🎙]  │  ← 内联插话输入框 + 一键麦克风
│                                             │
│   [ ⏸ 暂停我来操作 ]             [ ■ 停止 ]  │  ← 拇指热区双主按钮
└─────────────────────────────────────────────┘
```

- 在该抽屉点击输入框打字时，**Agent 自动进入临时 `HUMAN_YIELDED` 静默等待**（防止用户打字时 Agent 乱点把键盘顶掉！），发送后自动携带补充指令恢复执行。

---

## 3. 「用户操作永远优先」仲裁规范（Human-First Priority）

### 3.1 设计铁律（Steering Wheel Contract）

> **任何时候，人类与 Agent 对屏幕的争夺都是产品事故。**  
> 只要检测到非 Agent 窗口期内的人类操作，系统必须在 **<50ms** 内完成「停动作 → 断推理 → 锁截屏 → 柔提示」，绝不把用户切出的微信/桌面强行拉回旧 App。

### 3.2 关键 Android 平台陷阱避坑说明

- **严禁启用 `FLAG_REQUEST_TOUCH_EXPLORATION_MODE`**：`AccessibilityEvent.TYPE_TOUCH_INTERACTION_START` 仅在开启无障碍触摸探索（TalkBack 模式）时才由系统派发；开启该 Flag 会导致全机单击变选中、双击才触发，直接摧毁正常用户手机体验！
- **正确解法**：通过 **「`AgentActionLease` 时间/令牌租约 + 4 路原生 Android 标准信号融合」**，免 Root、免私密 API、全国产 ROM 通用实现 **8–45ms 级人类触控与切屏感知**。

---

### 3.3 `HumanPriorityArbiter` 四路信号融合检测规则

#### 核心前提：给 Agent 自身一切动作加严格租约（`AgentActionLease`）

`OpenskyAccessibilityService` 中所有写操作执行前必须向 `HumanPriorityArbiter` 申请单调递增租约：

| Agent 动作类型 | `touchLeaseMs`（用于过滤 `ACTION_OUTSIDE`） | `eventLeaseMs`（用于过滤无障碍视图回调） | 说明 |
| :--- | :--- | :--- | :--- |
| `tapNormalized` / `longPress` | 精确 `gestureDuration + 120ms`（在 `GestureResultCallback` 结束时立即缩短至 +120ms） | `+450ms` | 手势中若被真人手指碰屏，`onCancelled()` 直接破除租约！ |
| `swipeNormalized` / `scroll` | `gestureDuration + 180ms` | `+550ms` | 覆盖惯性滚动（Fling）尾帧事件 |
| `clickNodeDirect` (`ACTION_CLICK`) | `0ms`（不产生原始触摸事件！） | `+400ms` | 无障碍节点直触不触发 `ACTION_OUTSIDE`，但会触发 `TYPE_VIEW_CLICKED` |
| `typeText` (`ACTION_SET_TEXT` / 粘贴) | `0ms` | `+450ms` | 过滤本次注入产生的 `TYPE_VIEW_TEXT_CHANGED` 与 IME 弹出 |
| `openAppByName` / `DeepLink` | `0ms` | `+1600ms`（并登记 `expectedTargetPkg`） | 允许目标 App 冷启动与开屏页切换 |
| `runSystemAction` (`BACK`/`HOME`) | `0ms` | `+600ms` | 过滤系统导航引发的窗口变化 |

#### 四路融合检测矩阵（按延迟从低到高）

| 信号源 | Android 原生实现机制 | 检测延迟 | 触发 `HUMAN_YIELDED` 条件 | 抗误触过滤规则（False-Positive Immunity） |
| :--- | :--- | :---: | :--- | :--- |
| **信号 1：全屏触控哨兵**（最快） | Layer 2A（顶部岛）与 Layer 2B（拇指柄）窗口自带 `FLAG_WATCH_OUTSIDE_TOUCH`，在 `onTouchEvent` 中监听 `MotionEvent.ACTION_OUTSIDE` | **8–16 ms**（手指刚按下即触发，不等抬手！） | `arbiterState == AGENT_ACTIVE` 且 `!lease.isAgentTouchingNow()` | • 忽略手指直接落在 Layer 2/3 自身内部的事件（由按钮自身处理）<br>• 因 Layer 2 仅占极小边缘面积，不覆盖底层 App，完全满足 Android 12–16 触摸信任策略，**零 Untrusted Touch 阻断**。 |
| **信号 2：手势硬件碰撞** | `dispatchGesture()` 的 `GestureResultCallback.onCancelled()` | **5–15 ms** | Agent 正在派发手势期间收到 `onCancelled()` 且非本服务主动取消 | Android InputDispatcher 在物理手指碰屏瞬间自动取消合成手势，准确率 100%。 |
| **信号 3：无障碍主动交互事件** | 在 `opensky_accessibility_config.xml` 增量开启 `typeViewClicked \| typeViewLongClicked \| typeViewScrolled \| typeViewTextChanged \| typeViewFocused` | **15–40 ms** | 事件包名 `!= app.opensky.android` 且 `!lease.isAgentEventActive()` | • **`TYPE_VIEW_SCROLLED` 防轮播误触**：仅当过去 600ms 内伴随信号 1（`ACTION_OUTSIDE`），或 `event.scrollDeltaY/X` 突增且容器为列表/网页主滚区时才判定为人工滚动，过滤广告 Banner / 股票跑马灯自动滚动。<br>• `TYPE_VIEW_FOCUSED` 忽略非用户输入导致的焦点漂移。 |
| **信号 4：窗口/应用主动逃逸** | `onAccessibilityEvent` 的 `TYPE_WINDOW_STATE_CHANGED` | **20–45 ms** | `!lease.isAppSwitchExpected(newPkg)` 且满足以下任一：<br>① 切回系统桌面（`cachedHomeLaunchers`）<br>② 唤出多任务/通知栏/控制中心（`com.android.systemui`）<br>③ 切入与当前任务无关的第三方 App（如用户切去回微信） | • 豁免合法的系统权限弹窗、登录验证页、同任务内的合法跨 App 跳转（通过 `expectedTargetPkg` 与 `PopupSafetyClassifier` 校验）<br>• 严禁把人类主动切回桌面或微信交给 `ActionGuard` 误判为 `UNEXPECTED_APP_EXIT` 并强拉回旧 App！ |

---

### 3.4 `<50ms` 极速让权、隐私铁律与无缝上下文续接

#### 1. 瞬时让权时序（实测目标 ≤ 35ms，红线 ≤ 50ms）

```text
T =  0 ms  用户手指触屏 / 下拉通知栏 / 切去微信
T = 10 ms  信号 1/2/3/4 命中 HumanPriorityArbiter.onHumanTakeover(reason)
T = 12 ms  [同步原子锁] screenshotAllowed.set(false)   ← 绝对隐私闸门立刻闭合！
T = 14 ms  取消在途 VLM SSE Call (OkHttp Call.cancel) + 清空 TurnExecutionChannel 待执行队列
           + 取消 waitForUiSettle / 后台预抓帧 Job
T = 18 ms  状态切换 -> OverlayUiState.HUMAN_YIELDED：
           • Layer 1 边缘光切琥珀金脉冲 600ms 后完全熄灭
           • Layer 2A 顶部岛变为「✋ 已让权 · 点此继续」
           • Layer 2B 拇指微柄缩为半透明贴边「▶ 继续 | ✕」
           • 触发轻微双滴答触感反馈 (HapticFeedbackConstants.CLOCK_TICK)
T = 22 ms  同步更新 HyperOS / Android 16 Live Update 通知为「已暂停 · 等待你操作」
```

#### 2. 零截屏隐私保护铁律（Privacy Shield）

- **三重零泄漏屏障**：
  1. **让权即禁拍**：处于 `HUMAN_YIELDED` 时，`OpenskyAccessibilityService.captureScreen()` 与 `dumpControls()` 入口处同步校验 `humanPriorityArbiter.isScreenshotAllowed()`，**0 帧截屏、0 节点遍历、0 字节上传**。
  2. **系统安全页硬保护**：一旦遇到 `FLAG_SECURE` 窗口（`ERROR_TAKE_SCREENSHOT_SECURE_WINDOW` 或全黑帧检测），**自动进入 `HUMAN_YIELDED` 并播报**“当前是隐私/密码页面，请由你亲自操作，完成后点继续”，绝不循环重试抓屏。
  3. **用户隐私应用黑名单（Privacy Denylist）**：默认内置常见密码管理器/银行安全键盘类别识别，并支持用户在主应用 Tab 1 勾选任意 App 为「隐私保护应用」——一旦切入立即让权停拍。
- **温和自动挂起（Anti-Haunting Timer）**：
  - 若用户在当前 App 内操作（如手动输密码、划验证码、精挑商品）：保持 `HUMAN_YIELDED` **45 秒**（每次检测到用户继续触屏自动重置计时器，绝不中途打断）。
  - 若用户切换到了桌面或其他无关 App（如切去聊微信）：静默等待 **15 秒** 后自动挂起回 `IDLE_ISLAND`（保留任务快照 5 分钟，用户随时可点灵动岛“恢复上次任务”）。

#### 3. 无缝续接与上下文同步（Context Sync Resume）

用户完成手动操作后，轻点拇指微柄 **`▶ 继续`**、点击顶部岛或口头说 **「浮光，继续」**（亦支持直接说 **「继续，把第一个加入购物车」**）：
1. `HumanPriorityArbiter` 重新打开 `screenshotAllowed.set(true)` 并切回 `AGENT_ACTIVE`。
2. `TurnObservationManager` 立即抓取当前最新 Paired Observation（最新画面 + 控件树），并与让权前的 `PreYieldSnapshot(pkg, activity, frameHash)` 做结构化对比。
3. 自动向 `TaskSessionState`（与 VLM 本轮 Prompt）注入紧凑事实头，**绝不清空已完成的 `TaskMemory`**：
   ```text
   [HUMAN_INTERVENED_RESUME]
   User took over for 12s (reason=HUMAN_TOUCH).
   Page changed: com.xxx.shop/CaptchaActivity -> com.xxx.shop/ProductDetailActivity.
   User note: "把第一个加入购物车" (or none).
   Respect all changes the user just made; do NOT undo them. Continue from the current screen.
   ```
4. VLM 立刻基于用户处理后的新状态顺滑接力，真正实现“人机接力跑”。

---

## 4. 主应用（`MainActivity`）信息架构与实时诊断重构

### 4.1 `v2.8` `MainActivity.kt` 核心体验痛点

1. **Tab 2 成为 475 行“杂物抽屉”**：把模型 URL、API Key、审批模式、Gemini Live、6 个功能开关、HyperOS 预览、最大步数、唤醒词、语音模式、灵动岛形态、X/Y 偏移滑块、**甚至属于 Tab 1 的“个性化指令”**全部塞进一张巨型 `GlassCard` 里。
2. **冗余且误导的「保存并同步到浮光」按钮**：实际上每个输入框和开关在 `onValueChange` 里已经即时写入 `prefs`，再放一个白色大按钮让用户误以为不点就不会生效（同时又确实漏掉了某些设置实时通知 `OverlayService` 的自动同步）。
3. **重复预设数据源**：导入了 `:core` 的 `ProviderPreset` 却闲置，反而在 `MainActivity.kt:95` 另写一份 `ModelPreset`。
4. **权限卡片永远占满半个首页**：哪怕用户已经全部授权完毕，每次打开首页仍被迫滑过 6 条权限大卡片。
5. **零工程可观测性**：用户无法直观看到当前流式语音是 WebSocket 还是降级 HTTP、硬件 AEC 是否真正生效、云端 KV-Cache 真实命中率是多少、单步延迟卡在截屏还是 VLM。

---

### 4.2 `v3.0` 三 Tab 清爽信息架构

保留极简 3-Tab 胶囊导航（`首页` / `技能与隐私` / `设置`），**全面移除「保存并同步」按钮**（改为全量 `MainSettingsViewModel` 即时生效 + 防抖 200ms 自动广播 `OverlayService` + 顶部极轻 `"✓ 已同步"` 状态微闪），并重构各 Tab 信息层次：

#### Tab 0：首页（启动、权限就绪与实时诊断中心）

```text
+---------------------------------------------+
|  ✦ Opensky 浮光               [● 运行中]    |
|  随时待命的人机协同视觉助手                   |
|  [  首页  ]  [ 技能与隐私 ]  [   设置   ]    |
+---------------------------------------------+
| ┌─────────────────────────────────────────┐ |
| │  浮光随行引擎                           │ |
| │  [●] 随时待命唤醒（说「浮光…」0 Token） │ |
| │                                         │ |
| │       [ ▶ 唤起浮光 / ■ 收起浮光 ]       │ |  ← 全宽清晰主 CTA
| └─────────────────────────────────────────┘ |
| ┌─────────────────────────────────────────┐ |
| │ ✓ 4/4 核心权限就绪 · 澎湃 OS   [展开 v] │ |  ← 全部就绪自动折叠为 1 行！
| └─────────────────────────────────────────┘ |    缺失时自动展开并置顶待办项
| ┌─────────────────────────────────────────┐ |
| │ ⚡ 实时引擎诊断                [详情 >] │ |  ← 新增：透明可观测仪表盘
| │  语音: WS流式 210ms · 硬件AEC 已开启    │ |
| │  推理: 上轮 890ms · KV缓存命中 56%      │ |
| │  抓帧: API34 零闪烁 · 让权响应 14ms     │ |
| └─────────────────────────────────────────┘ |
| ┌─────────────────────────────────────────┐ |
| │ 快速体验 & 最近指令             [清空]  │ |
| │ (显示编号) (向下滚动) (🕘 打开高德...)  │ |
| └─────────────────────────────────────────┘ |
+---------------------------------------------+
```

- **首次启动渐进式引导（First-Run Onboarding Sheet）**：检测到 `无障碍` 或 `悬浮窗` 未开启时，首页展示**分步 1-2-3 引导进度条**（① 屏幕操控无障碍 → ② 浮光悬浮层 → ③ 语音与实时动态），配合 `OemPermissionHelper` 一键跳转对应国产 ROM 权限页与后台保活指南，授权完成瞬间自动收拢为绿色 1 行就绪条。

#### Tab 1：技能与隐私（Skills, Personalization & Privacy Shield）

拆分为 3 张清晰卡片：
1. **个性化指令（Custom Instructions）**（从原 Tab 2 归位！）：输入框 + 快捷偏好标签（`放歌用网易云`、`回复简短`、`不自动发消息`）。
2. **快捷工作流（Workflows）**：支持 1 键运行、点击编辑、删除、支持 `{{参数}}` 模板预览；「+ 新建工作流」收敛至底部弹窗（不再把空输入框常驻挤占页面）。
3. **人机优先与隐私盾（Human-First & Privacy）**：
   - 自动让权开关（默认开启，含灵敏度：`标准 / 极敏`）
   - 切出应用自动挂起时长（`15s / 30s / 手动`）
   - **隐私保护应用列表（Zero-Screenshot Denylist）**：一键勾选微信/银行/密码器等敏感应用，切入即硬禁截屏。

#### Tab 2：设置（1 张 475 行瀑布 → 4 张内聚卡片，零冗余保存键）

| 卡片 | 包含项（全部即时生效并自动同步） | 交互亮点 |
| :--- | :--- | :--- |
| **1. 模型与视觉大脑** | 统一复用 `:core/ProviderPreset` 预设胶囊；Base URL / Model / API Key（支持掩码显示）；Live 实时模型；`极速自适应思考`开关；`单次最大步数`滑块（5–50） | 卡片底部自带 **`[测试连接]`**，实测返回 `✓ 已连通 · 首包 340ms · 支持 SSE 流式`。 |
| **2. 流式语音与播报** | 流式语音链路模式（`WebSocket 极速实时(推荐) / HTTP 兜底 / 系统识别`）；唤醒词；4 档 `VoiceFeedbackPolicy`（`静音 / 仅里程碑 / 仅终态 / 始终`）；播报引擎（`系统 TTS / 云端流式 TTS`） | 实时显示 **硬件 AEC/NS 检测徽章**（`✓ 硬件回声消除可用` / `⚠ 机型降级：软件降敏`），提供 3 秒「声纹与回声自测」。 |
| **3. 浮光形态与单手手感** | 形态模式（`自动灵动岛 / 顶部岛 / 侧边球`）；**拇指微柄侧边（右手/左手）**；挖孔校准 X/Y 滑块（拖动实时联动预览 + 一键重置）；外圈氛围光开关；系统实时动态（HyperOS 超级岛 / Android 16 Live Updates）开关 + `[预览]` + `[开启权限]` | 挖孔诊断行直接显示实测状态与是否和系统超级岛互斥避让。 |
| **4. 安全风控与诊断工具** | 4 档 `ApprovalMode`（`全自动(仅高危) / 平衡 / 严格 / 从不`）；脱敏控件树与离屏 SoM 开关；`[核心自检]` + **`[打开实时诊断面板]`** + `[导出脱敏运行日志]` | 导出日志自动正则抹除所有 API Key、手机号与输入框文本。 |

#### 实时诊断详情页（`DiagnosticDashboardSheet`）指标定义

由 `AgentTelemetryBus`（`StateFlow<TelemetrySnapshot>`）实时驱动，**所有数值必须读自生产真实遥测，严禁假估**：
- **语音链路**：当前模式（`WS Realtime / HTTP Fallback / Native`）、TTFT-ASR（开口到首字 ms）、最近一次 Barge-In 响应耗时、硬件 `AcousticEchoCanceler.isAvailable()` 与当前绑定状态。
- **VLM 与真实 KV-Cache**：最近 5 轮端到端延迟柱状微图（拆分为 `抓帧 + 控件树` / `首 Token TTFT` / `动作执行`）、**真实云端缓存命中率**（直接读取 API 响应 `usage.prompt_tokens_details.cached_tokens / prompt_tokens`，并标明是否跨过 1024-token 缓存门槛）。
- **视觉与让权健康**：当前截屏通道（`API 34 Window 零闪烁` vs `Display Alpha 降级`）、平均截屏耗时、累计隐私拦截/人工让权次数及平均让权延迟（ms）。

---

## 5. Compose / View 技术边界与低风险代码拆解蓝图

### 5.1 为什么主应用用 Compose、悬浮层坚持原生 View？

| 维度 | `MainActivity` 及设置/诊断页 | `OverlayService` 三层悬浮窗 |
| :--- | :--- | :--- |
| **选型结论** | **100% Jetpack Compose + Material 3 + `OpenskyTokens`** | **轻量原生 Android `View` + 硬件加速自定义 `Canvas`（`StateFlow` 驱动渲染）** |
| **工程理由** | 声明式列表、卡片折叠、表单联动、实时遥测图开发效率极高；生命周期天然由 `ComponentActivity` 托管。 | 在无 Activity 的 `Service` 中强行承载 ComposeView 需伪造 `ViewTreeLifecycleOwner` + `SavedStateRegistryOwner` + `Recomposer`，在低内存国产 ROM 上额外增加 **20–35 MB RSS** 与 **100ms+ 首次拉起掉帧**，且在 HyperOS / ColorOS 切换输入法焦点时极易触发 `WindowToken` 崩溃。纯原生 View 实现三层窗口仅占 **<12 MB RSS**、帧率稳定 60/120fps、0 框架兼容风险。 |

### 5.2 代码模块化拆解清单（可直接映射为 PR 目录结构）

1. **悬浮层重构（原 `OverlayService.kt` 2,577 行 → 7 个高内聚文件，`OverlayService` 缩至 ~320 行）**：
   - `app/opensky/android/overlay/OverlayUiState.kt`：7 态密封类、`VoiceFocusTarget`、`TelemetrySnapshot` 契约。
   - `app/opensky/android/overlay/OverlayWindowHost.kt`：统一管理 3 层窗口增删、Cutout/Insets、`withMinimalAlphaFadeForCapture()` 与 `withTouchPassThroughIfOverlapping()`。
   - `app/opensky/android/overlay/AmbientCanvasLayer.kt`：合并原 `AmbientGlowOverlay` + `OverlayCanvasView`（单 SurfaceFlinger 层）。
   - `app/opensky/android/overlay/ControlAnchorLayer.kt`：管理 **2A 顶部灵动岛** 变形动画 + **2B 拇指微柄**（贴边吸附、滑动让权、单手停/续）+ `ACTION_OUTSIDE` 触控哨兵上报。
   - `app/opensky/android/overlay/InteractiveSheetLayer.kt`：全局唯一底部互斥浮卡宿主，承载 `VoiceInputSheet`（双色流式字幕 + 抢跑芯片）、`ExecutionTimelineSheet`（步骤列表 + 内联插话框）、`ClarifySheet`（语音直答）、`ApprovalSheet`（分级语音保护）、`CompletionToastSheet`。
   - `app/opensky/android/overlay/VoiceWaveView.kt`：独立紧凑声纹条组件。
   - `app/opensky/android/OverlayService.kt`：薄服务协调壳（生命周期、前台服务、桥接 `AgentOrchestrator` / `AudioCaptureHub` / `HumanPriorityArbiter` / `HyperIslandNotifier`）。
2. **人机优先核心（纯 JVM 可单测，跨平台零依赖）**：
   - `core/src/main/kotlin/app/opensky/core/HumanPriorityArbiter.kt`：状态机、`AgentActionLease` 租约校验、噪声过滤规则、`PreYieldSnapshot` 差异上下文生成。
3. **主应用重构（原 `MainActivity.kt` 1,262 行 → 5 个文件）**：
   - `app/opensky/android/ui/MainSettingsViewModel.kt`：单向数据流 `StateFlow<MainUiState>`，消除 25+ 裸 `mutableStateOf` 与冗余保存按钮，统一使用 `:core/ProviderPreset`。
   - `app/opensky/android/ui/HomeTabScreen.kt`：Hero 引擎开关、渐进折叠权限条、实时诊断摘要条、快速体验。
   - `app/opensky/android/ui/SkillsPrivacyTabScreen.kt`：个性化指令、工作流管理、隐私盾与让权设置。
   - `app/opensky/android/ui/SettingsTabScreen.kt`：4 张独立设置卡片（模型 / 语音 / 形态与手感 / 安全与工具）。
   - `app/opensky/android/ui/DiagnosticSheet.kt`：实时遥测详情面板。

---

## 6. 可验证验收指标（UX & Real-Device SLA）

| 验收维度 | 量化验收标准（真机 HyperOS / ColorOS / OriginOS 实测） | 对应架构保障 |
| :--- | :--- | :--- |
| **截屏视觉零闪烁** | Android 14+ 单应用前景下录屏 60fps 检查 **0 帧闪灭**；Android 11–13 降级时顶部灵动岛 0 闪灭，抓帧瞬间点按拇指停止键 **100% 命中不扑空** | `takeScreenshotOfWindow` (API 34+) + Tier 2 `alpha = 0f` 保留 hit-test |
| **流式字幕首字可见** | 开口说话 → 底部语音卡清晰可见双色流式文字 **≤ 250ms**；稳定字/未定稿字视觉区分明确；派发指令后按钮 100% 复位为 `🎙` | `LISTENING_STREAM` 底部双区布局 + 派发清空 `inputField` |
| **人机优先让权响应** | 执行态下任意物理触屏、滑验证码、按 Home 或切至微信：**≤ 50ms** 停止一切规划与手势，切出期间 **0 次截屏**，点「继续」或说「继续」**0 重复覆盖人工操作** | `HumanPriorityArbiter` 四路信号 + `screenshotAllowed` 原子锁 + `[HUMAN_INTERVENED_RESUME]` |
| **全双工语音闭环** | AI 播报追问期间直接开口抢答 **≤ 30ms** 截停 TTS；`ASK_USER` 语音直答自动提交成功率 **≥ 95%**；高危 `PAY/DELETE` 语音确认 **0 放行**、语音取消 **100% 立即终止** | `AudioCaptureHub` 硬件 AEC + `VoiceFocusRouter` |
| **单手可达性与整洁度** | 6.7" 机型单手拇指无需换手即可完成「暂停接管 / 停止 / 插话转向 / 批准确认」；任何状态下屏幕最多同时存在 1 张交互浮卡；悬浮层常驻内存 **< 15 MB RSS** | 3 层窗口收敛 + 底部锚定 + 拇指微柄 + 纯原生 View 悬浮层 |
