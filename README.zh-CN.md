<div align="center">

<img src="docs/assets/sora-v8-hero.jpg" alt="Sora" width="100%" />

# Sora

**纯 Kotlin 原生安卓 GUI 智能体。免电脑、免 Root、免 GMS。**

[![Release](https://img.shields.io/github/v/release/HuiFaLiu/opensky-android?style=flat-square&color=3B82F6&label=release)](https://github.com/HuiFaLiu/opensky-android/releases/latest)
[![License](https://img.shields.io/badge/License-Apache_2.0-1F2937?style=flat-square)](LICENSE)
[![Android](https://img.shields.io/badge/Android-8.0%2B-1F2937?style=flat-square)](#构建风味)
[![Kotlin](https://img.shields.io/badge/Kotlin-100%25-1F2937?style=flat-square)](#从源码构建)
[![Tests](https://img.shields.io/badge/Unit_Tests-669_passing-059669?style=flat-square)](#运行测试)

[English](README.md) · [下载 APK](https://github.com/HuiFaLiu/opensky-android/releases/tag/v8.0.0) · [架构文档](docs/architecture.md) · [更新日志](CHANGELOG.md) · [安全与隐私](SECURITY.md)

</div>

Sora 通过无障碍控件树、按需截屏与多模态大模型，在单个 APK（`app.opensky.android`）内直接通过语音或文字操作安卓应用，兼容 **HyperOS / HarmonyOS / ColorOS / OriginOS** 等免 GMS 国产系统。

---

## 核心特性

- **纯原生单 APK** — 无 Python 后端、无电脑 ADB 桥接、无中转云；默认走无障碍执行，`Shizuku` 仅作可选项。
- **端侧离线语音与声纹** — 默认 `fullNeuralVad` 变体内嵌 `sherpa-onnx`、`SenseVoice-Small int8`、`3D-Speaker CAM++` 与 `Silero VAD v5`，待机唤醒、噪音过滤与陌生人声纹拦截均在本地完成，零音频上传。
- **人工优先与安全边界** — 触屏立即让权暂停；密码框、支付页与黑名单应用隐藏浮窗、禁截屏并拦截记忆写入；不可逆操作必须确认。
- **本地加密记忆与回放** — 个人偏好（`MemoryStore`）与安全状态转移边（`TransitionReplayCache`）均由 Android Keystore `AES-256-GCM` 加密落盘，写入前执行 PII 与聊天正文过滤。

---

## 界面预览

<p align="center">
  <img src="docs/assets/sora-v37-ux-showcase.jpg" alt="Sora 浅色与深色界面" width="100%" />
</p>

<p align="center">
  <img src="docs/assets/sora-v8-overlay.svg" alt="悬浮交互与端侧语音设置结构" width="100%" />
</p>

---

## 快速开始

### 1. 安装并校验

前往 [Releases](https://github.com/HuiFaLiu/opensky-android/releases/tag/v8.0.0) 下载 **`Sora-v8.0.0-fullNeuralVad-arm64-debug.apk`**：

```bash
sha256sum -c SHA256SUMS.txt
adb install -r Sora-v8.0.0-fullNeuralVad-arm64-debug.apk
```

> 包名保持 `app.opensky.android`，覆盖升级保留已有权限。

### 2. 授予权限

按首页提示开启 **无障碍服务**、**悬浮窗** 与 **麦克风**。

<details>
<summary><b>国产系统说明（HyperOS / HarmonyOS / ColorOS / OriginOS）</b></summary>

- **无障碍开关置灰（Android 13+）：** 应用信息 → ⋮ → **允许受限制的设置**，再返回开启无障碍。
- **HyperOS：** 开启自启动、省电策略设为无限制；使用超级岛实时状态需开启通知权限。
- **HarmonyOS / ColorOS / OriginOS：** 建议在最近任务卡片加锁，避免长任务期间被后台清理。

</details>

### 3. 配置模型

在 **设置** 中选择预设或自定义 OpenAI 兼容地址，填入 API Key（仅保存在本地）并点击测试。

---

## 构建风味

| 变体 | 架构 | 体积 | 语音链路 | 适用场景 |
| --- | :---: | :---: | --- | --- |
| **`fullNeuralVad`** *(默认)* | `arm64-v8a` | ~311 MB | 内嵌 `sherpa-onnx` + `SenseVoice-Small int8` + `CAM++` + `Silero VAD v5` | 离线转写、自适应声纹门控、零音频上传 |
| **`cloudOnly`** | 通用 | 轻量 | 云端流式识别 + 能量门限 VAD | 小体积安装包、更低内存占用 |

两个变体均保持 `jniLibs.useLegacyPackaging = false`（**16 KB 页对齐**，`minSdk = 26`，`targetSdk = 34`）。

---

## 模型与扩展

| 类别 | 支持范围 |
| --- | --- |
| **模型供应商** | 通义百炼（Qwen-VL）、Google Gemini、OpenAI、DeepSeek、任意 OpenAI 兼容接口 |
| **外部工具** | MCP（JSON-RPC 2.0，设置 → 高级 → MCP Servers JSON） |
| **执行后端** | `NativeA11yBackend`（默认免 Root）· `ShizukuActionBackend`（可选） |
| **前缀缓存** | DashScope / Anthropic `cache_control: ephemeral`、OpenAI `prompt_cache_key`、Gemini 锁定预算隐式缓存 |

---

## 系统架构

Sora 将纯 JVM 领域引擎（`:core`，零 Android SDK 依赖）与 Android 运行时、执行后端、悬浮层和端侧语音（`:app`）彻底解耦。

<p align="center">
  <img src="docs/assets/sora-v8-architecture.svg" alt="Sora v8.0 系统架构" width="100%" />
</p>

完整全双工语音管线、四级路由（`Tier-0` → `Tier-3`）、加密记忆/回放设计与评测口径见 **[docs/architecture.md](docs/architecture.md)**。

---

## 从源码构建

环境要求：**JDK 17**、**Android SDK 34**。

```bash
# 拉取 sherpa-onnx AAR 与 ONNX 模型（仅构建 fullNeuralVad 时需要）
python3 scripts/download_edge_voice_models.py

# 构建默认 arm64 Debug APK
./gradlew :app:assembleFullNeuralVadDebug

# 构建轻量 cloudOnly Debug APK
./gradlew :app:assembleCloudOnlyDebug
```

### 运行测试

全部 **669 项单元测试**（`:core` 429 + `:app` 240）均离线可跑：

```bash
./gradlew :core:test :app:testFullNeuralVadDebugUnitTest
```

真机评测与 `SoraLog` 分析脚本位于 [`tools/realeval20/`](tools/realeval20/)。真机延迟与成功率一律以 `adb logcat -s SoraLog` 实测为准。

---

## 相关文档

- [架构与管线详解](docs/architecture.md)
- [版本更新日志（`v6.0 → v8.0`）](CHANGELOG.md)
- [安全与隐私模型](SECURITY.md)
- [贡献指南](CONTRIBUTING.md)
- [AI 协作约束（`AGENTS.md`）](AGENTS.md)
- [真机评测工具包（`tools/realeval20`）](tools/realeval20/README.md)

---

## 当前状态与反馈

项目仍在持续迭代中。`v8.0` 新内嵌的端侧模型在真实手机 CPU 上的预热耗时、单句延迟与声纹阈值体验仍在多机型实测校准阶段。提交 Issue 时请附上设备型号、系统/ROM 版本、构建风味及脱敏后的 `SoraLog`。

## 开源协议

基于 [Apache License 2.0](LICENSE) 开源。
