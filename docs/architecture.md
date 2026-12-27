# Sora v8.0 Architecture

This document covers the internal architecture of Sora (`app.opensky.android`) across the pure-JVM `:core` module (`65` Kotlin files) and the Android `:app` module (`58` Kotlin files).

## 1. End-to-End Execution & Full-Duplex Voice Pipeline

<p align="center">
  <img src="assets/sora-v8-sequence.svg" alt="Sora v8.0 Execution and Full-Duplex Voice Pipeline" width="100%" />
</p>

### Key Pipeline Stages

1. **Edge Voice & Speaker Gating (`fullNeuralVad`)**
   - `AudioCaptureHub` captures via a single `VOICE_RECOGNITION` owner with hardware AEC/NS and `SileroVadEngine` (`silero_vad.onnx`).
   - `SherpaEdgeOfflineVoiceEngine` runs `SenseVoice-Small int8` (with ITN) and `3D-Speaker CAM++` locally via `sherpa-onnx v2.0.4`.
   - `AsrTextPostProcessor` strips `<|TAG|>` markers, drops non-speech events/hallucinations, and fixes common tech terms.
   - `AdaptiveVoiceprintGate` builds an L2-normalized owner baseline from the first 2 valid commands and classifies speech into `OWNER` (`>= 0.48`), `UNCERTAIN` (`0.30–0.48`), or `STRANGER` (`< 0.30`, silently dropped on-device).
   - `FullDuplexVoiceRouter` routes mid-task speech into `BARGE_IN_STOP`, `LIVE_STEERING`, or `CHAINED_QUEUE`.
   - `VoiceOutputManager` uses `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK` during TTS playback.

2. **Four-Tier Low-Latency Routing**
   - **Tier-0 (`ProtocolFirstRouter` / `LocalCommandRouter`):** Allowlisted safe Android Intents (dial, SMS, email, maps, settings, safe `http/https`) and deterministic shortcuts — 0 LLM calls.
   - **DeltaReplay (`TransitionReplayCache`):** Replays verified `(package, template, uiSignature)` edges with `ReplaySafetyGate` enforcing dual `RiskEffect.NONE` checks and automatic invalidation on stall or mismatch.
   - **Tier-1 (`VisionSkipPolicy` before capture):** `TurnObservationManager.observe()` runs Stage A (single-pass A11y DFS + tree health score) first. When `allowTextOnly = true`, Stage B (`takeScreenJpeg` + SoM render) is completely skipped and `captureRawMs = 0L` is recorded honestly.
   - **Tier-2 / Tier-3 (Vision / Recovery):** Captures `32×32`-aligned frames (matching Qwen3-VL patch grids) with on-demand in-place SoM annotations, escalating to detailed/recovery mode on WebView/Canvas/media apps, dialogs, or stalls.

3. **Guarded Streaming & Context Management**
   - `SystemPromptComposer` stabilizes the static prefix (`>= 1,046` estimated tokens, clearing the 1,024-token provider cache floor) and moves task-specific hints to the dynamic tail.
   - `ProviderCacheAdapter` injects `cache_control: ephemeral` (DashScope/Anthropic), `prompt_cache_key` (OpenAI), and session-locked `thinkingBudget` (Gemini, using a separate `:recovery` bucket).
   - `PrefixCacheSession` performs batch eviction (`recordTurnAndMaybeBatchEvict`) and isolates ephemeral probes.
   - `StreamGuard`, `StaleFrameGuard` (with busy-screen animation suppression), `AntiFakeExplainGuard`, `LoopCorrectionAdvisor`, and full-field speculative mismatch rollback protect execution integrity.
   - `Adaptive settle` replaces rigid waits, and `OpenskyAccessibilityService` uses `currentWindowMetrics` plus `EXTRA_IS_SENSITIVE` clipboard handling.

## 2. Memory, Replay & Privacy Architecture

<p align="center">
  <img src="assets/sora-v8-memory.svg" alt="Sora v8.0 Memory, Replay and Privacy" width="100%" />
</p>

- **Personal Memory (`MemoryStore`):** Thread-safe singleton exposing `activeFactsFlow: StateFlow`, encrypted with Android Keystore `AES-256-GCM`, guarded by `PiiScrubber` and foreground-package denylists, and queried via CJK bigram hybrid retrieval. Corrupted ciphertexts trigger quarantine and key-alias reset.
- **Transition Replay (`ReplayCachePersistence`):** Persists only `RiskEffect.NONE`, non-submit edges after PII, phone-number, and sensitive chat-body filtering, encrypted via Android Keystore `AES-256-GCM`.
- **Session Ledger & Episodic Memory:** `StructuredTaskLedger` tracks verified facts and pending subtasks; `EpisodicMemoryIndex` indexes prior trajectories. Runtime structures enforce hard bounds (`TaskTraceRecorder` 60/200, `ActionJournal` 120, `TaskMemory` 32).
- **Voiceprint Profile (`EdgeVoiceProfileStore`):** Stored locally and deletable in one tap from Settings (`ACTION_REFRESH_VOICE`).

## 3. Repository Layout

```text
opensky-android/
├── core/                               # Pure JVM engine (65 main files, 429 tests)
├── app/
│   ├── src/main/                       # Android runtime, UI, overlays, memory, net
│   ├── src/fullNeuralVad/              # Default arm64-v8a flavor (sherpa-onnx + ONNX models)
│   ├── src/cloudOnly/                  # Lightweight cloud-ASR flavor
│   └── src/test/                       # 240 Robolectric / JVM tests
├── scripts/download_edge_voice_models.py
├── tools/realeval20/                   # Real-device evaluation harness & SoraLog analyzer
└── docs/                               # Architecture docs & visual assets
```

## 4. Verification Policy

Sora separates offline determinism checks from real-device performance claims:

- **L0 (CI / Offline JVM):** `./gradlew :core:test :app:testFullNeuralVadDebugUnitTest` (669 tests covering guards, routing, caching schemas, encryption, fuzzing, and parsers).
- **L2 (Real Device):** `tools/realeval20/` + `adb logcat -s SoraLog` on physical hardware (e.g., Xiaomi 14 / HyperOS 4.0, animation scale `1.0`). Real E2E latency, `cached_tokens`, and task success rates are only claimed from L2 logs.
