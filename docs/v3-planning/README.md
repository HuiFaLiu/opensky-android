# Opensky 浮光（`opensky-android`）v3.0 调研、架构蓝图与协作导览

本目录集中存放 **Opensky 浮光** 从 `v2.5 → v2.8` 演进审计、多视角外部调研、以及经严格 Android SDK/ROM 对抗审查签核的 **v3.0 总体设计蓝图与推进进度**，供核心协作者统一上下文、认领模块与评审方案。

> **核心工程约束（全员必守）**：纯 Kotlin 单 APK 原生安卓（无 Python 后端 / 无 PC ADB 桥接）· 零 GMS 国产 ROM 全兼容（HyperOS / HarmonyOS AOSP 兼容层 / ColorOS / OriginOS）· 低延迟 + 高成功率 + 合理 Token 效率 · **严格零按 App 硬编码**。

---

## 目录导航（推荐阅读顺序）

| 序号 | 文件 | 定位与建议读者 |
| :---: | :--- | :--- |
| **1** | **[PROGRESS.md](./PROGRESS.md)** | **【必读】推进进度总看板**：已拍板的 3 项关键架构决策（ADR）、当前里程碑、v2.9 → v3.0.0 → v3.1 可认领任务清单与真机验收门禁。 |
| **2** | **[opensky_v3_0_master_blueprint.md](./opensky_v3_0_master_blueprint.md)** | **【核心设计】v3.0 总架构蓝图（757 行，终审签核）**：涵盖全景对比裁决、纯 Kotlin 分层与模块拆解、3 层零闪烁悬浮 UI、`<50ms` 人机优先仲裁、全双工流式语音（单麦中枢 + WSS ASR + AEC/降级）、真流式管线化执行与真 KV-Cache 方案。 |
| **3** | **[opensky_v2_5_to_v2_8_architecture_review.md](./opensky_v2_5_to_v2_8_architecture_review.md)** | **【现状审计】`v2.5 → v2.8` 代码深度审阅**：精确到文件与行号的 14 项已知 P0/P1 缺陷（`B-01..B-14`）、死代码清单、大文件拆解边界与 Benchmark 防自嗨分析。 |
| **4** | **[research/ux_interaction_spec.md](./research/ux_interaction_spec.md)** | **【UI/交互专案】** 8 窗收拢 3 层规范、Android 14+ 零闪烁抓屏、单手拇指热区、流式双色字幕、`VoiceFocusRouter` 与 `MainActivity` 信息架构重设计。 |
| **5** | **[research/skydive_lineage.md](./research/skydive_lineage.md)** | **【流式系谱调研】** OpenAI Skydive、`saadkamal/opensky` v0.9.9、`walidboulanouar/freefall` v0.3.0 与 `MiG-NJU/MiniSkydive`（含 `MiniSkydive-Android.apk` 源码拆解）横向评测。 |
| **6** | **[research/oem_app_agents.md](./research/oem_app_agents.md)** | **【行业与厂商调研】** 小米/荣耀/华为/OPPO/vivo/豆包/智谱/Apple/Google 端侧 Agent 范式，以及 2026 豆包/SAEP 分水岭与超级 App 风控应对策略。 |
| **7** | **[research/papers_oss.md](./research/papers_oss.md)** | **【论文与开源调研】** 20+ 篇 2025–2026 前沿 GUI Agent 论文、6 个开源安卓 Agent 项目、`sherpa-onnx`/Silero VAD/DashScope WSS 成本实测与国产 ROM 真机踩坑。 |
| **8** | **[handover/v0.1_to_v2.4_technical_iteration_handover.md](./handover/v0.1_to_v2.4_technical_iteration_handover.md)** & **[handover/v2.5_to_v2.8_technical_iteration_handover.md](./handover/v2.5_to_v2.8_technical_iteration_handover.md)** | **【历史交接档案】** `v0.1 → v2.8` 全版本演进背景与基准数据溯源。 |

---

## 快速上手协作

1. 当前 `main` 分支已按版本完整归档 `v2.5.0 → v2.6.0 → v2.7.0 → v2.8.0` 源码基线（附 Git Tags），**尚未开始 `v2.9` 代码改动**。
2. 协作者请先阅读 **[PROGRESS.md](./PROGRESS.md)** 与 **[opensky_v3_0_master_blueprint.md](./opensky_v3_0_master_blueprint.md)**，对方案细节有异议请直接在 GitHub Issue / PR Review 中针对具体章节提出。
3. 正式进入代码实施阶段后，统一从 `main` 切出 `feat/v2.9-human-first-stream`（或各模块子分支），每项 PR 需对照 `PROGRESS.md` 勾选完成项并补齐对应单测/真机录屏验证。
