<div align="center">

<img src="docs/assets/sora-v8-hero.jpg" alt="Sora" width="100%" />

# Sora

**A native Android GUI agent written in pure Kotlin. No PC bridge, no root, no GMS.**

[![Release](https://img.shields.io/github/v/release/HuiFaLiu/opensky-android?style=flat-square&color=3B82F6&label=release)](https://github.com/HuiFaLiu/opensky-android/releases/latest)
[![License](https://img.shields.io/badge/License-Apache_2.0-1F2937?style=flat-square)](LICENSE)
[![Android](https://img.shields.io/badge/Android-8.0%2B-1F2937?style=flat-square)](#build-flavors)
[![Kotlin](https://img.shields.io/badge/Kotlin-100%25-1F2937?style=flat-square)](#build-from-source)
[![Tests](https://img.shields.io/badge/Unit_Tests-669_passing-059669?style=flat-square)](#testing)

[Download APK](https://github.com/HuiFaLiu/opensky-android/releases/tag/v8.0.0) · [Architecture](docs/architecture.md) · [Changelog](CHANGELOG.md) · [Security](SECURITY.md) · [简体中文](README.zh-CN.md)

</div>

Sora operates Android apps directly from voice or text by combining the Accessibility tree, on-demand screenshots, and multimodal LLMs inside a single APK (`app.opensky.android`). It is designed to run cleanly on stock Chinese ROMs (**HyperOS, HarmonyOS, ColorOS, OriginOS**) without Google Mobile Services.

---

## Why Sora

- **Single native APK** — No Python backend, no ADB server, no cloud relay. Runs on-device over Accessibility by default (`Shizuku` optional).
- **Offline voice & speaker gating** — The default `fullNeuralVad` build bundles `sherpa-onnx`, `SenseVoice-Small int8`, `3D-Speaker CAM++`, and `Silero VAD v5`. Standby wake, noise filtering, and stranger rejection happen locally with zero audio uploaded.
- **Human-first safety** — Touching the screen yields control immediately. Password fields, payment screens, and denylisted apps hide overlays, block screenshots, and block memory writes. Irreversible actions require confirmation.
- **Encrypted local memory & replay** — Personal preferences (`MemoryStore`) and safe transition edges (`TransitionReplayCache`) are stored locally under Android Keystore `AES-256-GCM`, with PII and chat-body scrubbing before disk write.

---

## Interface

<p align="center">
  <img src="docs/assets/sora-v37-ux-showcase.jpg" alt="Sora Light and Dark UI" width="100%" />
</p>

<p align="center">
  <img src="docs/assets/sora-v8-overlay.svg" alt="Overlay and Edge Voice UI Anatomy" width="100%" />
</p>

---

## Quick Start

### 1. Install

Download **`Sora-v8.0.0-fullNeuralVad-arm64-debug.apk`** from [Releases](https://github.com/HuiFaLiu/opensky-android/releases/tag/v8.0.0) and verify the checksum against `SHA256SUMS.txt`:

```bash
sha256sum -c SHA256SUMS.txt
adb install -r Sora-v8.0.0-fullNeuralVad-arm64-debug.apk
```

> Package ID stays `app.opensky.android`, so upgrading in place preserves existing system permissions.

### 2. Grant permissions

Enable **Accessibility Service**, **Display over other apps**, and **Microphone** from the home screen prompt.

<details>
<summary><b>Chinese ROM notes (HyperOS / HarmonyOS / ColorOS / OriginOS)</b></summary>

- **Greyed-out Accessibility toggle (Android 13+):** App Info → ⋮ → *Allow restricted settings*, then return to enable Accessibility.
- **HyperOS:** Enable *Autostart*, set battery policy to *No restrictions*, and grant Notifications if using Super Island status updates.
- **HarmonyOS / ColorOS / OriginOS:** Lock Sora in Recents to prevent background termination during multi-step tasks.

</details>

### 3. Connect a model

Open **Settings**, pick a preset or custom OpenAI-compatible endpoint, paste your API key (stored locally only), and run **Test**.

---

## Build Flavors

| Flavor | ABI | Size | Voice Pipeline | Best For |
| --- | :---: | :---: | --- | --- |
| **`fullNeuralVad`** *(default)* | `arm64-v8a` | ~311 MB | Bundled `sherpa-onnx` + `SenseVoice-Small int8` + `CAM++` + `Silero VAD v5` | Offline ASR, adaptive speaker gating, zero cloud audio |
| **`cloudOnly`** | universal | lightweight | Cloud streaming ASR + energy VAD | Small APK footprint, lower RAM usage |

Both flavors keep `jniLibs.useLegacyPackaging = false` for **16 KB page-size alignment** (`minSdk = 26`, `targetSdk = 34`).

---

## Supported Providers & Extensions

| Category | Supported |
| --- | --- |
| **Models** | DashScope (Qwen-VL), Google Gemini, OpenAI, DeepSeek, any OpenAI-compatible endpoint |
| **Tooling** | MCP servers over JSON-RPC 2.0 (Settings → Advanced → MCP Servers JSON) |
| **Backends** | `NativeA11yBackend` (default, zero root) · `ShizukuActionBackend` (optional) |
| **Caching** | Explicit `cache_control: ephemeral` (DashScope/Anthropic), `prompt_cache_key` (OpenAI), locked-budget implicit cache (Gemini) |

---

## Architecture

Sora separates pure-JVM domain logic (`:core`, zero Android SDK dependencies) from Android runtime, Accessibility/Shizuku backends, overlays, and edge voice (`:app`).

<p align="center">
  <img src="docs/assets/sora-v8-architecture.svg" alt="Sora v8.0 Architecture" width="100%" />
</p>

See **[docs/architecture.md](docs/architecture.md)** for the full-duplex voice pipeline, four-tier routing (`Tier-0` → `Tier-3`), encrypted memory/replay design, and evaluation methodology.

---

## Build from Source

Requires **JDK 17** and **Android SDK 34**.

```bash
# Download sherpa-onnx AAR & ONNX models (required only for fullNeuralVad)
python3 scripts/download_edge_voice_models.py

# Build default arm64 debug APK (bundled offline ASR / speaker ID / VAD)
./gradlew :app:assembleFullNeuralVadDebug

# Build lightweight cloudOnly debug APK
./gradlew :app:assembleCloudOnlyDebug
```

### Testing

All **669 unit tests** (`:core` 429 + `:app` 240) run offline with zero device or API dependency:

```bash
./gradlew :core:test :app:testFullNeuralVadDebugUnitTest
```

On-device evaluation tools and `SoraLog` analyzers live in [`tools/realeval20/`](tools/realeval20/). Real-device latency and success-rate numbers should always be measured via `adb logcat -s SoraLog`, not inferred from offline unit tests.

---

## Documentation

- [Architecture & Pipeline Deep Dive](docs/architecture.md)
- [Changelog (`v6.0 → v8.0`)](CHANGELOG.md)
- [Security & Privacy Model](SECURITY.md)
- [Contributing Guide](CONTRIBUTING.md)
- [Agent Coding Notes (`AGENTS.md`)](AGENTS.md)
- [Real-Device Eval Kit (`tools/realeval20`)](tools/realeval20/README.md)

---

## Status & Feedback

Sora is actively developed. On-device CPU warmup time, per-utterance latency, and speaker-verification thresholds for the newly bundled `v8.0` edge models are still being benchmarked across ROMs. When filing a bug report, please include your device model, Android/ROM version, flavor, and redacted `SoraLog` output.

## License

Licensed under the [Apache License 2.0](LICENSE).
