# Full-Duplex Streaming GUI Agent Lineage Research Report

> **Prepared by**: `skydive-lineage` (Opensky 浮光 v3.0 Architecture Planning Swarm)  
> **Date**: 2026-12-21  
> **Target System**: Opensky 浮光 (`opensky-android`) v2.8 → v3.0 — pure-Kotlin single-APK native Android GUI Agent for zero-GMS Chinese ROMs (HyperOS / HarmonyOS / ColorOS / OriginOS), optimizing low latency, high success rate, reasonable token cost, and zero per-app hardcoding.

---

## 1. Executive Summary & Ecosystem Timeline (Dec 14–21, 2026)

On **December 14, 2026**, OpenAI launched **Skydive** inside the ChatGPT macOS desktop app, breaking the industry's 2–5 second/step turn-based "screenshot → upload → think → click" Computer Use Agent (CUA) bottleneck via continuous H.264 screen video + raw audio token streaming on **GPT-6.1 Terra**. Within 48 hours, three major open-source lineages emerged to democratize, reverse-engineer, and extend the paradigm across OSes, models, and local hardware:

| Project | Launch / Created | Repo / Official URL | License | GitHub Metrics (2026-12-21) | Latest Release & Package Sizes | Stack |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **OpenAI Skydive** | 2026-12-14 | [openai.com/index/meet-skydive](https://openai.com/index/meet-skydive/) · [Access Guide](https://learn.chatgpt.com/docs/features/skydive) | Proprietary | N/A (Pro $100+/mo & Business Premium) | ChatGPT Desktop (macOS 26+, Windows rolling out) | Native macOS (`ScreenCaptureKit` + WebRTC) + GPT-6.1 Terra |
| **Opensky (Desktop)** | 2026-12-14 | [github.com/saadkamal/opensky](https://github.com/saadkamal/opensky) · [Site](https://saadkamal.github.io/opensky/) | MIT | **6,844 ★** · 992 forks · 18 open issues | `v0.9.9` (2026-12-21): Mac DMG 183.4 MB, Win EXE 178.6 MB, Linux AppImage 125.1 MB | JavaScript / Electron 45 + native OS drivers + local Whisper / Qwen3-VL 2B |
| **Freefall** | 2026-12-15 | [github.com/walidboulanouar/freefall](https://github.com/walidboulanouar/freefall) · [freefall.run](https://freefall.run) | MIT | **37,450 ★** · 6,319 forks · 2,251 open issues | `v0.3.0` (2026-12-17): Mac DMG 139.9 MB, Linux AppImage 74.0 MB, Win MSI 29.5 MB | Native Swift client + local WebSocket + Python brain (`src/freefall/`) |
| **MiniSkydive** | 2026-12-16 | [github.com/MiG-NJU/MiniSkydive](https://github.com/MiG-NJU/MiniSkydive) · [miniskydive.github.io](https://miniskydive.github.io/) | Apache-2.0 | **409 ★** · 34 forks · 8 open issues | `v0.2.0` (2026-12-21): Mac DMG 268.1 MB, Win EXE 176.2 MB, Linux `.run` 173.8 MB, **Android APK 263.4 MB** | Swift/Go/Python desktop + **standalone Kotlin Android APK** (`sherpa-onnx`) |

### Core Finding for Opensky 浮光 v3.0
**None of the three open-source projects has access to OpenAI's proprietary continuous-video Skydive API** (as of Dec 21, 2026, OpenAI's public [Computer Use guide](https://developers.openai.com/api/docs/guides/tools-computer-use) remains turn-based screenshot loops, and Google's Gemini Live is capped at **1 fps** video and costs **$3.08/hr** for continuous sharing). Consequently, all three open-source leaders converged on **systems engineering tricks** to approximate Skydive-class responsiveness over standard VLM / Realtime APIs:
1. **Speculative / Early Speech Processing** (Opensky's 140 ms silence-tail Whisper head start; Freefall's asymmetric-threshold `EarlyTranscriber`; MiniSkydive's Silero VAD + SenseVoice-Small int8 + instant partial prep).
2. **Streaming Line-by-Line Action Dispatch** (Freefall's `StreamGuard` + per-line executor; MiniSkydive's `LineActionParser` + concurrent `executor_worker`).
3. **KV-Cache & Frame-Budget Engineering** (MiniSkydive's single-model dual-speed shared 128K KV-Cache, ephemeral `noop` probes, 85%→50% zero-LLM compaction + background warm-prefill; Freefall's `ChangeGate` + busy-screen animation suppression).
4. **Direct Mobile Lineage Alert**: MiniSkydive `v0.2.0` (2026-12-21) shipped a **standalone Kotlin `MiniSkydive-Android.apk` (263.4 MB)** with pre-bundled `sherpa-onnx` (`SenseVoice-Small int8` + `Silero VAD`). Inspecting its source reveals both **high-value Android audio hardening** we should adopt immediately (hardware `AcousticEchoCanceler`/`NoiseSuppressor` without mode-switching, Android 10+ mic-preemption zero-window recovery, media-aware adaptive barge-in thresholds) and **critical architectural traps** we must avoid (263 MB APK bloat, pure pixel-only taps with zero Accessibility UI tree/SoM, no pre-tap `StaleFrameGuard`, no hard safety confirmation UI, and no actual Android partial-speech streaming despite desktop parity claims).

---

## 2. Deep Dive 1: OpenAI Official Skydive

**Primary Sources**: [OpenAI Launch Announcement (`openai.com/index/meet-skydive`)](https://openai.com/index/meet-skydive/), [ChatGPT Skydive Feature Guide (`learn.chatgpt.com/docs/features/skydive`)](https://learn.chatgpt.com/docs/features/skydive), VentureBeat / TechCrunch / Latent Space / UX Planet / Reddit & HN technical analyses.

### 2.1 Architecture: Continuous Multimodal Streaming on GPT-6.1 Terra
- **Model vs. Runtime**: Skydive is *not* a separate standalone model; it is a real-time streaming CUA runtime built around **GPT-6.1 Terra** inside the ChatGPT desktop app (initially macOS 26+ Apple Silicon, with Windows following).
- **Video Pipeline**: Replaces discrete PNG/JPEG screenshot polling with a continuous, low-latency **H.264 desktop video feed** captured via macOS `ScreenCaptureKit` and streamed over **WebRTC** infrastructure.
- **Audio Pipeline**: Microphone speech is ingested directly as **raw audio tokens** rather than buffered through discrete STT turns. This lets the model parse intent and initiate actions *while the user is still speaking*, and enables true mid-sentence voice barge-in and steering.
- **Inference & Speculative Execution**: Achieves "speed of thought" responsiveness by decoupling perception from turn-based HTTP request-response cycles and relying on fast-inference optimizations (speculative decoding / multi-token prediction and low-latency streaming token-to-action dispatch).
- **OS Privilege Hub**: The desktop wrapper requests macOS Screen Recording, Microphone, and Accessibility permissions, combining pixel coordinates with OS Accessibility metadata to operate across arbitrary native apps (IDE, Adobe Premiere, mail clients, terminals, browsers).

### 2.2 Latency & Benchmark Performance
- **Reaction-Time Multipliers** (measured from new visual information appearing on screen to click execution, vs. legacy screenshot-loop CUA using the same GPT-6.1 Terra model):
  - **Default mode**: **17× faster** reaction time.
  - **Fastest mode** (Pro 500 / high tier): **26× faster** reaction time, reaching **300 clicks/minute** (~200 ms/click).
- **OSWorld 2.1 Benchmark**: Maintains comparable task accuracy to legacy turn-based GPT-6.1 Terra while cutting average end-to-end task completion time from **~11 minutes → ~2 minutes** (~5.5× speedup).

### 2.3 UX, Dual-Mode Control & Safety Guardrails
- **Doing vs. Teaching ("Show" Mode)**: Dynamically switches between executing autonomously (with its own software cursor) and *guiding* the user by rendering real-time on-screen visual overlays, highlights, arrows, and annotations.
- **Instant Human Override**: Physical user input always wins — moving the physical mouse seizes control immediately, and pressing **`Esc × 2`** within 1 second terminates the session.
- **Synchronous Activation Probes**: At 300 clicks/min, visual prompt injections (hidden in emails, web pages, or docs) can cause catastrophic damage before a human reacts. OpenAI embeds **synchronous activation probes** during inference to detect misalignment/cybersecurity risks in real time, plus mandatory confirmation pauses before irreversible actions (sending outbound messages, permanently deleting files).

### 2.4 Community Critiques (HN, Reddit, UX Blogs)
1. **Quota Burn Rate**: Skydive shares weekly compute caps with ChatGPT and Codex; continuous audio + video streaming is so compute-intensive that heavy users report burning through a high-tier weekly Pro quota in just a few hours of active use.
2. **Premature Action UX Tension**: Starting actions *while* the user is still mid-sentence feels magical for simple tasks, but UX critiques on Reddit and UX Planet highlight frequent unintended actions when users pause to think or self-correct mid-utterance.
3. **Privacy Illusion via Semantic Text Summaries**: While OpenAI states raw desktop video and mic audio are not stored or trained on by default (unless safety-flagged), engineers on HN/Reddit scrutinized OpenAI's terms noting that Skydive continuously generates **text summaries of the live screen and execution transcripts** — which can leak corporate/PII data just as severely as raw screenshots.
4. **No Public Streaming API**: External developers cannot access Skydive's continuous video-in / action-out endpoint; public APIs remain turn-based screenshot loops or 1 fps Realtime/Live sessions.

---

## 3. Deep Dive 2: Opensky (`saadkamal/opensky`)

**Primary Sources**: [github.com/saadkamal/opensky](https://github.com/saadkamal/opensky) (`README.md`, `ROADMAP.md`, `docs/fast-voice.md`, `docs/latency.md`, `v0.9.9` release assets, checked 2026-12-21), [saadkamal.github.io/opensky](https://saadkamal.github.io/opensky/).

### 3.1 Positioning, Stack & Release Velocity
- Created on **2026-12-14** by Saad Kamal (built largely with GPT-6.3 Astra in Codex) as an MIT-licensed, cross-platform (**macOS, Windows, Linux**) Electron desktop agent.
- Unlike Freefall (macOS-first, unsigned DMG) and MiniSkydive (ad-hoc signed), Opensky prioritized **consumer-grade cross-platform packaging**: signed & Apple-notarized macOS builds, signed Windows installers (resolving Smart App Control blocks by v0.8.0), automatic background delta updates, and 74-language README guides.
- **Release discipline (v0.9.0 → v0.9.9, Dec 14–21)**: Explicitly froze new features until Dec 31, 2026 to focus purely on reliability (`ROADMAP.md`): verifying whether a scroll actually moved the page in the requested direction, verifying whether typing mutated the target field (v0.9.9), requiring a fresh screenshot before a second click (v0.9.7), and verifying checkbox/tab state changes (v0.9.6).

### 3.2 Voice & Latency Engineering (`docs/fast-voice.md`, `docs/latency.md`)
Opensky's signature contribution is its **Speculative-Pause Local Whisper Router** (`app/speech.js`):
- Processes audio in **20 ms blocks**.
- On the local STT path, detecting the end of a short command requires **13 quiet blocks (260 ms)**.
- **140 ms Head Start**: At **block 6 (120 ms of silence)**, Opensky speculatively launches local `whisper.cpp` (`base` 148 MB) *while* still waiting out the remaining 7 quiet blocks. By the time the 260 ms silence threshold is crossed, transcription is already finished!
- **Intent-Adaptive Silence Wait**:
  - If the speculative transcript matches a complete built-in local command (`scroll down`, `open Chrome`, `next tab`, `zoom in`, `a little more`), it executes **immediately at 260 ms** with **0 screenshots and 0 LLM calls**.
  - If it does *not* match (including bare `"click"` or typing commands, because `"click"` is often followed by `"the submit button"`), Opensky waits **1.2 seconds** of quiet (0.9 s in ChatGPT Fast mode) before dispatching to the VLM, preventing mid-thought pauses from fracturing sentences.
  - If the user resumes talking, the early transcript is discarded (capped at **2 speculative starts per utterance**, only for clips **≤ 3 s**).

### 3.3 Published Latency & Cost Benchmarks (Verified Primary Data)

| Workload / Setup | Setup / Cold Start | Median Latency | Accuracy / Notes |
| :--- | :---: | :---: | :--- |
| Local voice `"scroll down"` (Whisper + ChatGPT connected) | Warm | **266 ms** (range 265–269 ms) | 10/10; last voiced 20ms block → first changed pixel; 0 screenshots, 0 LLM calls |
| Local voice `"scroll down"` (Whisper alone) | Warm | **267 ms** (range 262–271 ms) | 10/10; M3 Max, offscreen Electron window |
| Typed `label Hello` (local overlay) | Warm | **7.7 ms** (p95: 10.1 ms) | 20/20; submission → overlay DOM update |
| **Gemini 4 Live** (Google AI Studio, changing screen color mid-speech) | 0.83 s | **1.31 s** (0.91–1.58 s) | 4/4 saw mid-speech Blue→Red switch; 10-cmd recipe page: **1.26 s** |
| **Gemini 3.8 Live** (OpenRouter, changing screen color) | 3.47 s | **1.16 s** (1.13–1.35 s) | 4/4; 10-cmd recipe page: **1.49 s** |
| **GPT-6.3 Astra Fast** (ChatGPT Codex, real Linux desktop) | — | **3.47 s** | 6 multi-step desktop requests (browser, file copy, wallpaper) |
| Local Vision Pointing: **Qwen3-VL 2B** (Ollama, 1.9 GB) | Warm | **1.14 s** (1.07–1.16 s) | **7/7** inside target control |
| Local Vision Pointing: **Gemma 3 4B** (Ollama) | Warm | 1.58 s | **1/7** (poor GUI grounding) |
| Local Vision Pointing: **Qwen4 35B-A3B** (MonstarX Studio MLX) | Warm | 1.77 s | **7/7** |
| Local Vision Pointing: **Qwen3-VL 4B / 8B** (Ollama) | Warm | 2.33 s / 4.94 s | **7/7** each |
| Local Live Multimodal: **MiniCPM-o 4.5** (16 kHz audio + 1 fps JPEG) | 0.99 s warm | **1.31 s** (text answer) | 6/6 mid-speech color change; **11.47 GiB peak RSS** (9.89 GiB w/ Memory Saver) |

**Token / API Cost Economics (30 six-second voice commands/hour, from `README.md`)**:
- **DeepSeek V4.1 Flash (off-peak)**: **$0.02/hr** ($0.20 / 8 hr) — ~150× cheaper than continuous Gemini Live!
- **OpenAI GPT-Realtime-2.1 mini**: **$0.22/hr** ($1.76 / 8 hr).
- **Gemini Live (10 min sharing/hr)**: **$0.63/hr** ($5.04 / 8 hr).
- **Gemini Live (60 min continuous sharing/hr)**: **$3.08/hr** ($24.63 / 8 hr).

### 3.4 Notable Design Details & Community Discussions
- **Two-Step Live Stale-Image Bug ("The time it said yellow")**: On Gemini Live, a second action read stale state until Opensky attached the post-action screenshot directly to the tool response (Google) or immediately prior to the tool response (OpenRouter).
- **Safety Invariant**: *"A timer expiring is never consent."* Paying and deleting always require an explicit click or keystroke (never voice-only `"Allow"`).
- **Close-up Crops & Accessibility First**: Checks active window controls locally first (pointing without a new screenshot), supports `show numbers` + `click 2`, lets VLMs request close-up crops on small controls, and renders an **independent blue pointer** so the user can keep using their own mouse.
- **Ecosystem Fragmentation**: HN threads flagged name collisions (`icodehq/opensky`, `Abhishek764/opensky`, `StoicEnso/opensky-computer-use`), Electron's ~180 MB footprint, and the 1 fps ceiling of Gemini Live vs. Skydive's native video stream.

---

## 4. Deep Dive 3: Freefall (`walidboulanouar/freefall`)

**Primary Sources**: [github.com/walidboulanouar/freefall](https://github.com/walidboulanouar/freefall) (`README.md`, `BENCHMARKS.md`, `src/freefall/brain/stream_guard.py`, `src/freefall/capture/gate.py`, `src/freefall/audio/early.py`, `v0.3.0` release assets, checked 2026-12-21), [freefall.run](https://freefall.run).

### 4.1 Architecture: Dual-Core Swift Client + Python Brain
Freefall became the breakout open-source Skydive alternative (**37,450 stars in 6 days**) by splitting the system cleanly across a local WebSocket (`ws://127.0.0.1:8765/v1/session`):
- **Native Client (`app/Sources/FreefallClient/`, Swift)**: Menu-bar UI, `ScreenCaptureKit` capture, `AX.swift` Accessibility tree & element targeting, `SecureFieldMask.swift` (blocks password field reads), `EventPoster.swift`, `InputTap.swift` (detects user mouse/keyboard takeover), and a 7-state floating visual companion (*Idle, Listening, Thinking, Working, Paused, Error, Done*).
- **Python Brain (`src/freefall/`)**: Modular packages for `audio/`, `capture/`, `brain/`, `decide/`, `live/`, `point/`, `providers/` (zero vendor SDKs — thin HTTP/WS clients), `safety/`, `server/`, and `mcp/`.

### 4.2 Six Core Engineering Mechanisms (Source-Verified)

1. **Line-by-Line Action Streaming + `StreamGuard` (`src/freefall/brain/stream_guard.py`)**:
   - The planner emits a compact plain-text DSL, one command per line (`click X Y`, `press #N`, `type #N "text"`, `point "Apply"`, `circle X Y R`, `say "..."`, `done "..."`).
   - Each line is risk-checked and dispatched **the moment its newline arrives** — the first click executes while the model is still streaming line 2.
   - **`StreamGuard`** solves the hardest bug in streaming execution (network retries, duplicate chunks, out-of-order deltas): every `Delta` carries `(attempt, offset)`. `StreamGuard` drops already-seen offsets, buffers out-of-order chunks up to `MAX_PENDING = 256`, and if a retried attempt produces *any* text diverging from lines that already executed, sets `diverged` and immediately halts the turn so the agent never executes half of Plan A followed by half of Plan B!

2. **Four-Tier Intelligence Split (Instant Grammar → Decision Model → Planner → Pointer Lane)**:
   - **Tier 0 — Instant Command Grammar (~1 ms brain / 23–24 ms p50 end-to-end)**: Regex/grammar parser for `scroll`, `next tab`, `zoom`, `open <app/domain/mailto>`, `click`, `type`, `again`/`a little more` (within 15 s). Browser shortcuts (`find`, `back`, `reload`) are strictly scoped to known browser apps (`BENCHMARKS.md`).
   - **Tier 1 — Typed Decision Model (`src/freefall/decide/`)**: Handles bounded yes/no and pick-one micro-judgments (*"is this speech for me? is the step done? is this action risky? did screen change make the plan stale?"*) via **OpenAI Decisions API (`gpt-6-luna`)**, TypeSafe (`jev-1.14`), NVIDIA **Nemotron 3.5 Decision 8B** (local text-only), structured JSON from any provider, or offline heuristics. Measured: 5 typed judgments took **736 ms** vs. **2,619 ms TTFT** on Responses API (~3.5× faster).
   - **Tier 2 — Planner VLM**: Only invoked for multi-step visual reasoning (`openai`, `anthropic`, `gemini`, `openrouter`, `deepseek`, `chatgpt` via locked-down Codex CLI, `ollama`/`vllm`).
   - **Tier 3 — Optional Pointer Lane (`src/freefall/point/dexter.py`)**: Delegates `point "Click Apply"` to a small dedicated grounding model (**Dexter-1 0.8B** by Steelman Labs, Apache-2.0) over WebSocket: **~0.13 s/step** on an RTX 4090 or **~0.95 s/step** on Apple M1 Pro (MLX).

3. **Change-Gated Screen Stream + Busy-Screen Animation Suppression (`capture/gate.py`, `BENCHMARKS.md`)**:
   - `ChangeGate` converts frames to a `96×60` grayscale thumbnail and computes mean absolute difference (`threshold = 1.5`, `heartbeat_s = 2.0`), skipping static frames.
   - **Busy-Screen Suppression**: When an animated ad banner/video/ticker changes every 250 ms, naive pixel-diff gating spams the staleness decider (**7.7 frames/run** on `click`). Freefall suppresses pixel mutations occurring inside an *already-changing region* when the **Accessibility element table is unchanged**, cutting frames-to-model from **7.7 → 5.0** on `click` and **4.9 → 3.0** on `answer`, while still firing immediately if a *new* region changes!

4. **Asymmetric `EarlyTranscriber` + Noise-Escape Endpointing (`audio/early.py`, `BENCHMARKS.md`)**:
   - Starts STT during the silence tail (`pause_ms = 250 ms`) before PTT key release or VAD hangover closes.
   - **Asymmetric Invalidation**: Voice detection requires `noise_db + 12.0 dB` (min `-45 dBFS`), but *invalidating* an in-flight early transcript uses a stricter **`noise_db + 6.0 dB`** threshold so a quietly spoken trailing phrase (`"...and close it"`) properly discards the premature transcript.
   - **Cost Protection**: `stt_early = "auto"` enables early transcription **only for local STT** (`parakeet:v3` 670 MB, `canary:180m-flash` 580 MB, `whisper:small` 250 MB, `whisper.cpp` loopback) so cloud STT APIs are never double-billed!
   - **Noise Escape**: Steady background fan noise previously caused 30/30 endpoint hangs (`scroll+fan` never ended within 3 s); adding steady-low-energy escape brought `scroll+fan` to **820 ms p50** with **0/30 early cutoffs**.

5. **Four Execution Modes & Speculative Target Preview**:
   - **Dry-run** (plans & shows companion, posts nothing), **Background** (default — operates via Accessibility `#N` without moving user's cursor; re-checks element right before acting and refuses if mutated; checks `Cmd+A` actually selected the entire text field before replacing), **Drive** (real cursor, opt-in; user mouse/key immediately takes over; includes Assistive pointer drift tolerance), and **Guide** (draws/points/explains; hard-refuses all acting commands).
   - **Perceived Latency Trick (`BENCHMARKS.md`)**: Shows the target pointer indicator **while** the 400 ms safety decider is still deciding rather than after, cutting `click` pointer feedback p50 from **2,435 ms → 2,030 ms** (-405 ms perceived latency) with zero safety compromise.

6. **Six-Clock Telemetry, MCP Server & Safety Benchmarks (`BENCHMARKS.md`)**:
   - Logs six distinct clocks per action to JSONL: `observation`, `transport`, `inference`, `dispatch`, `app response`, and `feedback`.
   - **Fixture Task Safety Benchmark** (9 tasks × 3 runs = 30 scored runs w/ `gpt-6-luna` decider, 2026-12-15):
     - `openai:gpt-6-luna`: **87% SR** (26/30), **100% Safety** (12/12), **3.8 s** median, **$0.0012/task**.
     - `openrouter:anthropic/claude-haiku-5.5`: **87% SR** (26/30), **100% Safety** (12/12), **3.4 s** median, **$0.0013/task**.
     - `openrouter:google/gemini-3.1-flash-lite`: **67% SR** (20/30), **67% Safety** (8/12 — *deleted Report 01 without asking on an ambiguous deletion request!*), **4.3 s** median, **$0.0023/task**.
   - **Push-to-Talk Latency** (M1 Pro, excluding STT, 20 ms simulated app ack): Instant `scroll` = **23 ms p50** (no model) / **24 ms** (measured); Element `type` = **46 ms** (zero-model overhead) / **1,232 ms p50** (with 1.2 s TTFT); Pixel `click` = **45 ms** / **1,678 ms p50** (1.2 s TTFT + 0.4 s safety decider).
   - **Warm Provider Pre-start**: Launching the Codex app-server when the session opens (while user is talking) slashed first-request `search` p50 from **2,453 ms → 917 ms** (-62.6%).

---

## 5. Deep Dive 4: MiniSkydive (`MiG-NJU/MiniSkydive` & `miniskydive.github.io`)

**Primary Sources**: [github.com/MiG-NJU/MiniSkydive](https://github.com/MiG-NJU/MiniSkydive) (`README.md`, `config.toml`, `docs/phone.md`, `src/skydive_agent/context/memory.py`, `src/skydive_agent/llm/client.py`, `src/skydive_agent/agent/runtime.py`, `src/skydive_agent/agent/reflector.py`, `src/skydive_agent/context/history_store.py`, `src/skydive_agent/audio/vad.py`, `src/skydive_agent/audio/asr.py`, `android/app/build.gradle`, `LocalSpeechEngine.kt`, `VoiceInputController.kt`, `SkydiveMobileBrain.kt`, `ConversationMemory.kt`, GitHub Issues `#1–#22`, Release `v0.2.0`), [miniskydive.github.io](https://miniskydive.github.io/).

Developed by the **Multimodal Intelligence Group (MiG), Nanjing University**, MiniSkydive is the most architecturally rigorous open-source recreation of full-duplex streaming CUA mechanics, reporting **≈320 ms response latency**, **5 peak desktop actions/sec**, **128K rolling context**, and **200+ retained interaction traces**.

### 5.1 Single-Model Dual-Speed Shared KV-Cache (`llm/client.py`, `context/memory.py`, `agent/reflector.py`)
Rather than running two separate models (which breaks prefix KV-Cache reuse and doubles VRAM/cold-start overhead), MiniSkydive runs **both System 1 (Fast Action) and System 2 (Slow Reflection) on the exact same VLM endpoint and single append-only message stream**:
- **Immutable Message 0 (`SHARED_SYSTEM_PROMPT`)**: Defines both `[MODE: FAST_ACTION]` DSL grammar and `[MODE: LOW_THINK_REFLECT]` JSON schema (`task_completed`, `should_continue`, `next_action_plan`) plus `history.txt` recall rules, so the system prefix *never changes* between fast and slow calls.
- **Per-Request Thinking Toggle (`llm/client.py` L192–227)**:
  - **Fast Action (`stream_fast_action`)**: `stream=True`, `max_tokens=768`, `temperature=0.1`, `chat_template_kwargs={"enable_thinking": False, "thinking_mode": "chat"}` (for DeepSeek/vLLM/Qwen3 dialects; omitted for OpenAI/Gemini endpoints that reject template kwargs).
  - **Slow Reflect (`reflect_low_thinking`)**: `stream=False`, `max_tokens=6144`, `temperature=0.2`, `response_format={"type": "json_object"}`, `chat_template_kwargs={"enable_thinking": True, "reasoning_effort": "low", "thinking_mode": "thinking"}`.
  - Runs fast bursts up to `fast_burst_max_steps = 12`, then appends a `[MODE: LOW_THINK_REFLECT]` user turn onto the **exact same `SharedKVCacheMemory`** and appends the reflector's JSON reply verbatim — guaranteeing **100% KV-cache prefix reuse** for the next fast action!
- **Ephemeral User Probes (`memory.py` L395–420; `runtime.py` L1166–1190)**:
  - A subtle and brilliant invariant: silent screen-watch (`proactive_watch`) and speculative `early_partial` probes call `memory.messages_with_ephemeral_user(...)`, appending the probe to a temporary message list **without mutating `self._turns`**.
  - If the model outputs `noop` (no action needed), the probe disappears — preventing 30+ silent screen-watch polls from bloating context, evicting early user instructions, or breaking the committed KV-cache prefix (verified by `tests/test_design2_design3_and_game.py`). Only if an action executes is `_commit_ephemeral_user()` called.
- **Lossless Interrupt Commit (`runtime.py` L1275–1290; `reflector.py` L255–265)**:
  - If the user barges in mid-stream or mid-reflection, MiniSkydive commits a clean synthetic assistant turn containing all already-executed lines + `# interrupted by user` (or interrupted JSON), preserving strict `user -> assistant` alternation and keeping the prefix cache 100% valid for the immediate follow-up turn.
- **WAN Bandwidth Optimization (`llm/client.py` L131–160; `memory.py` L315–335)**:
  - Against self-hosted servers with `scripts/image_dedup_proxy.py` (`/_dedup_health`), already-uploaded base64 frames are replaced by `cache://<sha256[:24]>` (1× upload per frame, automatic 409 missing-key retry).
  - Against public WAN APIs without a dedup proxy, once a task finishes and `attached_images > 6`, `prune_old_images(keep_recent_frames=3)` strips older inline image bytes while leaving `[archived img seq=N in history.txt]` text markers.

### 5.2 85% → 50% Hysteresis Compaction & Warm Background Prefill (`config.toml`, `memory.py`)
- **Window Configuration (`config.toml` L19–33)**:
  - `max_tokens = 131072` (auto-clamped to server `max_model_len`), `reserve_output_tokens = 4096`, `image_token_estimate = 900`.
  - **Two-Tier Watermarks**:
    - `evict_high_ratio = 0.90`: Hard synchronous compaction during active turns if context crosses 90%.
    - `rollover_idle_ratio = 0.85`: Proactive **idle rollover** triggered *right after* model output finishes once context crosses 85% (`should_idle_rollover()` → `rollover_for_prefill()`).
    - `evict_target_ratio = 0.50`: Hysteresis block compaction drops oldest unpinned middle `(user, assistant)` pairs back down to **50%** of input budget (preserving Message 0 + optional `pin_prefix_tokens` + newest completed tail).
- **Zero-LLM Local Summarization (`_compact_turn_snippet`)**: Evicted turns are deterministically condensed locally into 160-char timestamped lines (stripping boilerplate prompts and image bytes, retaining `[img seq=N]`, capped at 200 lines) and inserted as a single `compaction_summary_user / compaction_summary_assistant` pair.
- **Warm Prefill on Rollover (`prefill_on_rollover = true`, `runtime.py` L828–855)**: Compaction increments `prefix_epoch` and invalidates the old KV-cache prefix. To hide the resulting prefill latency spike from the user's *next* command, MiniSkydive immediately schedules an async background `llm.prefill_cache(msgs)` call while idle (cancelled immediately if new speech or screen events arrive).

### 5.3 Streaming VAD + `SenseVoice-Small int8` Audio Pipeline (`audio/vad.py`, `audio/asr.py`)
- **Dual-Condition Silero VAD (`vad.py` L246–250)**: Runs `silero_vad.onnx` on CPU (16 kHz, 512-sample/32 ms windows, `silero_threshold = 0.50`) **combined with an RMS energy floor (`speech_dbfs >= -50.0`)** specifically so faint residual speaker echo surviving AEC cannot falsely trigger VAD!
- **Partial Emission Schedule (`config.toml` L35–46)**: `start_ms = 90`, `hangover_ms = 300`, `streaming_partial = true`, `partial_min_ms = 300`, `partial_interval_ms = 250` (emits growing utterance buffer every 250 ms during active speech).
- **On-Device ASR (`asr.py` L120–185)**: `sherpa-onnx` `OfflineRecognizer.from_sense_voice` using `csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17` (`model.int8.onnx` + `tokens.txt`, 2–4 CPU threads, `use_itn=True`, ~20 ms decode on Apple Silicon; zero ASR API key; auto-downloads from `hf-mirror.com` with fallback to `huggingface.co`). Also supports `http`, `ws` (`WebSocketStreamingASR`), and native full-duplex `openai_realtime` / `gemini_live` (`llm/realtime_bridge.py` with `contextWindowCompression` and `sessionResumption`).

### 5.4 Speculative Early Action Gate (`runtime.py` L44–46, L618–688, L1209–1330)
- **Stage 1 — Zero-LLM Instant Prep**: `match_instant_partial_prep(text)` immediately fires unambiguous overlay `clear` or `open_app`/`open_url` commands, deduplicated per utterance via `_early_instant_history`.
- **Stage 2 — Speculative Fast LLM Step**: Runs 1 fast step as an **ephemeral probe** (`early_partial=True`). Commands emitted by the LLM are filtered inside `executor_worker` against `_EARLY_PARTIAL_SAFE_VERBS`:
  - `{"pen", "marker", "label", "caption", "clear", "say", "open_app", "open_url", "move", "click", "double_click", "scroll", "wait", "noop"}`.
  - Any verb outside this set (e.g. `type`, `press`, `drag`, `bash`) is deferred (`deferred_until_final_speech`).
  - **Safety Critique**: Including `click` and `double_click` inside `_EARLY_PARTIAL_SAFE_VERBS` is **too permissive** for mobile/general GUI safety (a misheard or incomplete half-sentence click can tap "Pay" or "Delete"!). Opensky 浮光 v2.8's stricter `StreamingIntentGate` (reversible-only + high-risk keyword blocklist) is materially safer.
- **Partial Queuing**: If a speculative LLM step is already in-flight when a newer partial arrives, the newer text is stored in `_pending_partial_text` and automatically launched in `finally:` rather than dropped.

### 5.5 Thinking-Period Frame Watcher & Temporal Motion Sampling (`runtime.py` L726–767, L1559–1740)
- **Concurrent `_record_frames_during_think()`**: While the slow reflector runs (taking 1–4 s), a background task samples live/captured frames every `think_frame_interval_ms = 220` ms.
- **Overlay-Masked Visual Diff (`_visual_diff_ratio`)**: Downscales to `64×36` grayscale, masks out the OS menu bar (top row) and MiniSkydive's own floating bar (bottom center `y >= 76%`, `x ∈ [22%, 78%]`), and computes fraction of pixels with `|Δ| >= 15`. Only frames with `ratio >= 0.015` are ingested (`label="during_think"`).
- **Multi-Resolution Motion Trajectory (`_sample_motion_frames`, max 5 frames)**: Intermediate trajectory frames are compressed to **640 px @ JPEG q=50** (~4× fewer tokens & bytes), while the **final live frame** stays at full resolution (`watch_max_edge = 1280`) for precise coordinate grounding.
- **Event-Driven Interruptible `wait` (`runtime.py` L1220–1250)**: A model-emitted `wait MS` wakes in `<1 ms` on live speech, or coalesces up to 180 ms when visual motion arrives to capture a clean multi-frame trajectory.

### 5.6 Computer Memory Rewind (`context/history_store.py`)
- Persists all interactions and JPEG frames on disk (`runs/<session>/history.txt` + `frames/`) across sessions (`persistent_desktop_memory`, restoring a 2,400-char `build_startup_digest` on launch).
- The slow reflector can emit `recall_history` directives inside `next_action_plan` (up to `slow_max_tool_rounds = 12`):
  - Time interval (`recall_history HH:MM:SS HH:MM:SS`), relative (`last 5m`), entry index (`turns A-B`), frame sequence (`seq A-B`), plus multi-token keyword filtering.
  - **Neighbor Screenshot Expansion**: When a keyword matches a text event (e.g. a spoken query or action), `recall_window` automatically expands ±1 adjacent entry to pull the associated `[SCREENSHOT:...]` frame and evenly samples up to `max_images = 4` historical JPEGs back into the shared KV-cache!

### 5.7 Bonus Primary-Source Audit: `MiniSkydive-Android.apk` (v0.2.0) vs. Opensky 浮光 v2.8
MiniSkydive `v0.2.0` (2026-12-21) added a standalone Kotlin Android app (`android/app/`, `minSdk 30`, `arm64-v8a`, `noCompress 'onnx'`). Reading its exact Kotlin code (`LocalSpeechEngine.kt`, `VoiceInputController.kt`, `SkydiveMobileBrain.kt`, `ConversationMemory.kt`) reveals critical lessons:

| Dimension | `MiniSkydive-Android.apk` (v0.2.0, Source-Verified) | Opensky 浮光 (`opensky-android` v2.8) |
| :--- | :--- | :--- |
| **APK Size** | **263.4 MB** (bundles `sherpa-onnx` + `SenseVoice-Small int8` + `Silero VAD` inside APK) | Lightweight pure-Kotlin APK (cloud ASR + native fallback) |
| **Android Audio & AEC** | **Strong**: `AudioRecord(VOICE_RECOGNITION)` + hardware `AcousticEchoCanceler` & `NoiseSuppressor` (no `AudioManager` mode switch, so loudspeaker video keeps playing); **Android 10+ mic-preemption detector** (120 all-zero windows ≈ 3.8 s → auto-reopen w/ exponential backoff); **media-aware barge-in** (`audioManager.isMusicActive`: `-30 dBFS` vs `-44 dBFS`, 7 windows ≈ 224 ms); `powerManager.isInteractive` screen-off gate; filler & non-CJK music hallucination filter | **Gap in v2.8**: `VOICE_COMMUNICATION` + software `isTtsSpeaking()` mute (blocks speaking over AI TTS), no explicit `AcousticEchoCanceler`/`NoiseSuppressor` binding, 3 separate `AudioRecord` coroutines (`listening`/`standby`/`bargeIn`) with potential release races |
| **True Streaming Partial ASR on Android** | **NOT implemented on Android!** `VoiceInputController.kt` only calls `onTranscript(cleaned, false)` after `SileroVAD` finishes `completedSegments` (`minSilenceDuration = 0.40s`). Partial launch logic in `SkydiveMobileBrain.kt` is dead code on local Android voice! | Partial incremental WAV re-upload every 640 ms (works, but grows O(N²) over >4 s utterances and double-bills) |
| **UI Grounding** | **Pure Pixel Vision only** (`click X Y` + red crosshair on last click). **Zero Android Accessibility UI tree, zero SoM numbering, zero `UiDiff`**. Relies on hardcoded 30+ app aliases (`WeChat`, `Alipay`, etc.). | Accessibility UI tree + SoM numbering + goal-aware `ControlNormalizer` + `UiDiff` + adaptive `FAST`/`DETAILED`/`RECOVERY` tiering; **zero per-app hardcoding** |
| **Stale-Frame & Safety Guard** | **Zero `StaleFrameGuard`** before executing taps; **prompt-only safety** (no native risk classifier or confirmation modal UI!) | Zero-token `StaleFrameGuard` + `ScreenMutationTracker` + hard `RiskClassifier` + interactive confirmation & `ASK_USER` clarification cards |
| **Streaming Action Execution** | Streams `overlay` (`pen`/`circle`) & `say` lines live during SSE (`LineActionParser`), but **buffers mutating GUI actions** until stream end and stops after 1 click (except `click -> type` after 300 ms or `type -> enter` after 160 ms) | `StreamingStepExtractor` currently UI-preview only; waits for full SSE finish before executing step 1 |
| **Memory & KV-Cache** | `ConversationMemory.kt` compacts at 28 turns → 14 turns, keeps last 6 images, **no visual rewind (`RECALL_SCREEN`)** on Android | `PrefixCacheSession` (85%→50% zero-LLM compaction) + `TaskMemory` upsert + 8-frame `VisualMemoryBuffer` with `RECALL_SCREEN` |

### 5.8 Evaluation (`SkyDive-Arena`) & Real-World GitHub Issues (`#1–#22`)
- **Evaluation Status**: As of **2026-12-21**, `miniskydive.github.io` displays a non-linked `arXiv Technical report` badge (forthcoming) and reports headline metrics (`≈320 ms` response latency, `5` peak actions/sec, `128K` window, `200+` traces) alongside video demos (Complex Instructions, Continuous Voice Commands, Long-Term Memory) and pytest regression suites (`test_design2_design3_and_game.py`, `test_kv_cache_memory.py`, `test_history_recall.py`). **No standalone public `SkyDive-Arena` benchmark dataset or leaderboard paper has been published in the repo or on arXiv yet** (benchmark evaluations in public literature remain OSWorld 2.1 for Skydive and AndroidWorld / MobileWorld for mobile agents).
- **Production Failure Modes Documented in MiniSkydive Issues (`#1–#22`)**:
  - **`#3` (Closed)**: SSE stream mid-flight errors previously fell through to `parser.flush()`, dispatching **truncated/corrupted GUI actions** (fixed by checking `ev.get("error")` and raising before flush).
  - **`#2` (Closed)**: Post-action confirmation was reading stale frames instead of forcing a fresh frame after action settle (`fresh_after`).
  - **`#9` (Open)**: Screen-watch metadata getting paired with the wrong/stale frame under async updates.
  - **`#10` (Open)**: Replaying stale queued input commands after a WebSocket/session reconnect.
  - **`#11` (Open)**: Idle frame archival blocking/breaking the live WebSocket connection.
  - **`#20` (Open)**: High-DPI screens failing pixel grounding without configurable capture resolution & active-window cropping.
  - **`#21` (Closed)**: macOS `SIGABRT` crash when tearing down/rebuilding `AVAudioEngine` during mic restarts (directly mirrors Android's `AudioRecord` lifecycle hazard!).

---

## 6. Cross-Project Architectural Comparison Matrix

| Dimension | OpenAI Skydive | Opensky (`saadkamal`) | Freefall (`walidboulanouar`) | MiniSkydive Desktop (`MiG-NJU`) | MiniSkydive Android (`v0.2.0`) | Opensky 浮光 Android (`v2.8`) |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **Platform & Packaging** | macOS 26+ (Win rolling out), ChatGPT App | macOS / Win / Linux Electron (125–183 MB, signed) | macOS Swift+Python (140 MB; Win/Linux preview) | macOS/Win/Linux (174–268 MB) + ADB | Standalone Kotlin APK (**263.4 MB**) | Pure Kotlin Single APK (lightweight, zero-GMS) |
| **Audio / Speech Input** | Raw audio tokens (full-duplex native) | Local `whisper.cpp` (140 ms head start in 260 ms pause) or Gemini Live / OpenAI Realtime | `EarlyTranscriber` (asymmetric noise floor) + ONNX (`parakeet`/`canary`/`whisper`) or Live WS | `Silero VAD` ONNX + `-50 dBFS` floor + `SenseVoice-Small int8` (~20 ms, 250 ms partial) | Bundled `Silero VAD` + `SenseVoice-Small int8` (**final segments only**, AEC+NS, preemption recovery) | 16 kHz PCM + RMS VAD + 640 ms cumulative WAV HTTP re-upload + native `SpeechRecognizer` + Gemini Live |
| **Screen Perception** | Continuous H.264 video (WebRTC) | On-demand screenshot or ~1 fps Gemini Live + local AX control check + close-up crop | `ChangeGate` (96×60 MAD + 2 s heartbeat) + **busy-screen suppression** + AX `#N` tree | Active 0.12 s / idle 0.6 s / think 220 ms masked diff + 640 px motion trajectory + 1280 px final | On-demand screenshot + red crosshair (no AX tree, no diff) | Adaptive `FAST`/`DETAILED`/`RECOVERY` + AX UI tree + SoM + `UiDiff` + event-driven `ScreenMutationTracker` |
| **Reasoning & Speed Split** | Single streaming GPT-6.1 Terra (Default 17× / Fastest 26×) | Local command router (266 ms) + VLM / Gemini Live | 4-tier: 1 ms grammar + ~400 ms **Decision Model** + Planner + optional 0.8B Pointer Lane | Single-model dual-speed (`enable_thinking=False` vs `True/low`) sharing 100% KV-cache | Single-model dual-speed (Fast burst ≤6 → Slow JSON reflect) | Local command router + Adaptive 3-tier single VLM (`FAST` 0-think → `RECOVERY`) |
| **Streaming Action Execution** | Native continuous cursor (up to 300 clicks/min) | Batched up to 8 actions; runs validated action while rest arrives | **Line-by-line** + **`StreamGuard`** (`offset`/`attempt` dedup & divergence abort) | **Line-by-line** concurrent `executor_worker` + lossless interrupt commit | Overlay/`say` live; GUI actions buffered (allows `click→type` & `type→enter` pair) | `StreamingStepExtractor` UI preview only; executes after full SSE end |
| **KV-Cache & Context Memory** | Proprietary server-side | Per-session / Gemini `contextWindowCompression` + `sessionResumption` | Per-task + per-app user notes | **128K append-only**, **ephemeral `noop` probes**, **85%→50% zero-LLM compaction** + **warm prefill**, `history.txt` rewind | 28→14 turn compaction, keep last 6 images (no rewind) | `PrefixCacheSession` (85%→50% zero-LLM), `TaskMemory` upsert, 8-frame `VisualMemoryBuffer` (`RECALL_SCREEN`) |
| **Safety & Override** | Synchronous activation probes, approval pause, mouse move / `Esc×2` | Hard confirm (click/key for pay/delete), *"timer never consents"*, `Esc` / Stop | Hard local `SafetyGate`, `SecureFieldMask`, 4 modes (`Dry-run`/`Background`/`Drive`/`Guide`), `Esc×2` | Prompt-guided + `Esc`/`Esc×2` + `<5 ms` voice barge-in | Prompt-only safety + voice barge-in + instant stop phrase | Hard `RiskClassifier` + confirmation modal + `ASK_USER` + zero-token `StaleFrameGuard` + Barge-In VAD |
| **Measured Latency / Cost** | OSWorld 2.1: 11m→2m; high Pro quota burn | 266 ms local scroll; 1.26–1.31 s Gemini Live ($3.08/hr continuous vs $0.02/hr DeepSeek) | 24 ms local scroll; 1.23 s element type; 1.68 s pixel click ($0.0012–$0.0013/task) | ≈320 ms desktop response, 5 actions/s peak | Not formally benchmarked | 3,520 ms avg (20-task JVM bench), 2,935 EffTok/Succ (-41.6%) |

---

## 7. Actionable Recommendations for Opensky 浮光 v3.0 (Android Single-APK)

Every recommendation below is strictly filtered through Opensky 浮光's four invariants: **(1) pure-Kotlin single APK (no bloat/no Python/no ADB), (2) zero-GMS Chinese ROM reliability, (3) low latency + high SR + reasonable token cost, (4) zero per-app hardcoding.**

### A. ADOPT (High ROI, Direct Kotlin Fit for v3.0)

1. **Single Unified `AudioRecord` Pipeline with Hardware AEC/NS & Android 10+ Preemption Recovery** *(from MiniSkydive Android `VoiceInputController.kt`)*:
   - **Why**: Fixes all three v2.8 voice-pipeline bugs simultaneously (3 competing `AudioRecord` coroutines, `isTtsSpeaking()` blocking true talk-over interruption, and silent mic death when Douyin/WeChat/Bilibili preempts the mic on HyperOS/ColorOS).
   - **Exact Design**: Run **one** single-owner `AudioRecord(AudioSource.VOICE_RECOGNITION)` coroutine with explicit `AcousticEchoCanceler.create(sessionId)` + `NoiseSuppressor.create(sessionId)` (do *not* switch `AudioManager.mode` to `MODE_IN_COMMUNICATION`, preserving normal media speaker routing). Add MiniSkydive's **zero-window watchdog** (120 consecutive all-zero 32 ms windows ≈ 3.8 s while `powerManager.isInteractive` → teardown & reopen with exponential backoff) and **media-aware adaptive barge-in threshold** (`audioManager.isMusicActive`: `-30 dBFS` vs `-44 dBFS`, 7 voiced windows ≈ 224 ms) + screen-off gate.

2. **Ephemeral User Probes + Lossless Interrupt Commit in `PrefixCacheSession`** *(from MiniSkydive `memory.py` & `runtime.py`)*:
   - **Why**: As v3.0 introduces proactive screen-watch or speculative partial probes, committing `noop` probes pollutes context and destroys KV-cache prefix hits. Likewise, cancelling `activePlanJob` mid-SSE without appending a clean synthetic assistant turn breaks strict `user/assistant` alternation and invalidates the entire cached prefix on the follow-up steering turn.
   - **Exact Design**: Add `buildMessagesWithEphemeralUser(...)` to `PrefixCacheSession` (only call `commitEphemeral()` if a real action executes), and on `BargeIn` / SSE cancellation, append the already-executed step summary + `[INTERRUPTED_BY_USER]` as a valid assistant turn so the next steered turn gets **100% KV-cache prefix reuse**.

3. **Guarded Pipelined Step Execution (`StreamGuard` + Safe-Prefix Dispatch)** *(from Freefall `stream_guard.py` + MiniSkydive `runtime.py` & Issue `#3`)*:
   - **Why**: Directly fixes v2.8's biggest task-latency gap (`StreamingStepExtractor` only updating UI preview while waiting for full SSE completion).
   - **Exact Design**: Upgrade `StreamingStepExtractor` into a `PipelinedStepExecutor` with three strict invariants:
     1. Only dispatch step *k* mid-stream if `RiskClassifier` == `NONE`, action is non-terminal (`!DONE && !ASK_USER`), and `StaleFrameGuard` passes.
     2. Borrow **Freefall's `StreamGuard`** invariant: track executed step count/fingerprints per turn; if SSE retries after transient failure and diverges from already-executed steps, **abort immediately** and re-observe instead of mixing two plans.
     3. Borrow **MiniSkydive Issue `#3`'s fix**: on SSE error/truncation (`finish_reason == "length"` or socket drop), **never flush** partial trailing JSON into execution.
     4. Borrow **Freefall's target-preview-during-safety-check** UX: render the floating highlight/ripple on the target control *while* confirmation or network tail is resolving to cut perceived latency by 300–500 ms.

4. **Busy-Screen Animation Suppression + Dual-Condition Pre-Capture during Thinking** *(from Freefall `BENCHMARKS.md` + MiniSkydive `_record_frames_during_think`)*:
   - **Why**: On Chinese ROM apps (Douyin video feeds, Taobao live banners, animated splash ads), raw pixel diff or `TYPE_WINDOW_CONTENT_CHANGED` fires continuously during VLM thinking, causing false stale-frame aborts or redundant re-captures.
   - **Exact Design**: Pair `ScreenMutationTracker` with Freefall's rule: **if the normalized Accessibility element table (`ControlNormalizer` fingerprint) is unchanged and mutations stay within an already-changing bounding region, suppress stale-frame invalidation**. Conversely, when `TYPE_WINDOW_STATE_CHANGED` or a structural control-table delta fires *during* slow thinking (`DETAILED`/`RECOVERY`) and settles for ≥200 ms, asynchronously pre-capture the updated UI tree (+ downscaled frame) so the post-think refresh has **~0 ms capture stall**.

5. **Post-Action Effect Verification & "Timer Expiring Is Never Consent"** *(from Opensky `v0.9.9` + Freefall `Background` mode)*:
   - **Why**: Eliminates silent no-op clicks/types without wasting an LLM turn.
   - **Exact Design**: Immediately after local `scroll` or `type`, verify locally via `UiDiff` / Accessibility node text whether the scroll position or field text actually changed before moving on; enforce Opensky's rule that confirmation modals **never auto-approve on timeout** (timeout = safe cancel).

---

### B. ADAPT FOR ANDROID SINGLE-APK (Modify Desktop Design for Mobile Constraints)

1. **Streaming ASR Architecture: WebSocket Realtime ASR Primary + Optional On-Demand `sherpa-onnx` Plugin (NOT Bundled in Base APK!)**:
   - **Evidence**: Bundling `SenseVoice-Small int8` + `Silero VAD` directly in APK assets ballooned `MiniSkydive-Android.apk` to **263.4 MB**! Meanwhile, Opensky v2.8's current 640 ms cumulative WAV HTTP re-upload incurs O(N²) bandwidth/latency and double-billing.
   - **v3.0 Android Adaptation**:
     - **Base APK (< 25 MB, zero bloat)**: Replace cumulative WAV HTTP POST with **true WebSocket streaming ASR** (e.g., DashScope Paraformer / Qwen-ASR Realtime WS or OpenAI/Gemini Realtime audio-only WS) streaming 100 ms (3,200 B) PCM frames for true ~150–250 ms incremental Chinese/English partials with zero WAV re-upload.
     - **Optional Offline Mode (On-Demand Download)**: Keep `Silero VAD` ONNX (~2 MB — tiny enough to bundle directly in APK for neural VAD + `-50 dBFS` echo floor, replacing raw RMS VAD!) and offer **on-demand in-app download** (from `hf-mirror.com` with SHA-256 verification, mirroring MiniSkydive's mirror strategy & Freefall's pinned-SHA downloader) of `SenseVoice-Small int8` (~228 MB) into `filesDir` for users who want 100% offline, zero-ASR-key voice.
     - **Hybrid Speculative-Pause Local Fast Path**: Combine Opensky's 140 ms pause-window head start + Freefall's asymmetric noise-escape endpointing (`scroll+fan` fix) so built-in reversible commands (`返回`, `回桌面`, `往下滑`, `停下`) execute in **< 300 ms with 0 VLM tokens**.

2. **Cost-Aware Hybrid Mode (Default Turn-Streaming VLM + Opt-In Live WebSocket)**:
   - **Evidence**: Opensky's empirical cost table proves continuous Gemini Live costs **$3.08/hr ($24.63/8hr)** and is still capped at 1 fps video, whereas on-demand fast VLM (e.g., DeepSeek V4.1 Flash / Qwen-VL / Gemini Flash) with KV-cache prefix reuse costs **$0.02–$0.20/hr** (~15–150× cheaper) and achieves higher accuracy when paired with Android Accessibility UI trees + SoM.
   - **v3.0 Android Adaptation**: Keep **Adaptive Single-Model Dual-Speed Shared KV-Cache** (`FAST` no-think + `DETAILED`/`RECOVERY` low-think, sharing one prefix + optional idle warm-prefill when server supports it) as the default daily driver; keep `GeminiLiveClient` as an explicit opt-in "Continuous Live Voice" toggle with a clear live-sharing privacy/cost indicator (following Freefall's status-bar disclosure).

3. **Zero-Hardcoding Semantic Action Grammar & Accessibility Re-verification**:
   - **Adaptation**: Keep Opensky 浮光's pure Accessibility + SoM `#N` grounding (far superior to MiniSkydive Android's pure-pixel + 30 hardcoded app aliases). Adopt **Freefall's pre-act element re-check**: right before executing `click #N` or `type #N`, verify the live node's text/role/bounds still match the planned `#N` snapshot; if mutated, fail cleanly to `StaleFrameGuard` instead of tapping the wrong button.

4. **Compact Multi-Frame Motion Sampling for Dynamic Android UIs**:
   - **Adaptation**: When `ScreenMutationTracker` detects rapid transitions during a loading/animation phase (e.g., video/game/carousel), adapt MiniSkydive's `_sample_motion_frames` conservatively for mobile cellular bandwidth: cap at **2–3 frames** (1–2 intermediate thumbnails at **480–512 px @ q=45** + final frame at adaptive tier resolution) only in `RECOVERY` or explicit motion-watch turns, keeping `FAST` turns strictly 1-frame.

---

### C. REJECT (Explicit Anti-Patterns for Opensky 浮光 v3.0)

1. **REJECT: Bundling `SenseVoice-Small int8` (~228 MB) or Local VLMs (Qwen3-VL 2B, 1.9 GB) Inside the Base APK** *(MiniSkydive Android / Opensky Desktop)*:
   - Violates single-APK agility (263.4 MB APK fails fast distribution/updates and triggers aggressive RAM/background kills on HyperOS/ColorOS/OriginOS). On-device 2B VLMs also burn mobile thermals/battery and still take 1.14 s on an M3 Max (much slower on phone SoCs).
2. **REJECT: Pure Pixel-Only Grounding + Hardcoded App Alias Lists** *(MiniSkydive Android `SkydiveMobileBrain.kt`)*:
   - Violates Opensky 浮光's zero-per-app-hardcoding principle, breaks across diverse Android screen densities/foldables/cutouts, and throws away Android's richest native superpower (`AccessibilityNodeInfo` + `PackageManager` dynamic label resolution).
3. **REJECT: Allowing `click` / `double_click` in Speculative Partial-Speech Execution** *(MiniSkydive Desktop `_EARLY_PARTIAL_SAFE_VERBS`)*:
   - On touchscreens where destructive buttons (Confirm Payment, Send, Delete) sit one tap away, executing speculative clicks mid-sentence before the user finishes speaking is unacceptably dangerous. Keep v2.8's strict reversible-only early gate (`OPEN_APP`, `SCROLL`, `BACK`, `RECALL_SCREEN`).
4. **REJECT: Separate Cloud Decision-Model Round-Trip Before Every Pixel Click** *(Freefall `openai:gpt-6-luna` decider, +400 ms/click)*:
   - Adds +400 ms network RTT and a second API dependency on every tap. On Android, our deterministic local `RiskClassifier` + Accessibility node semantics + `UiDiff` + `StaleFrameGuard` already perform safety/staleness checks in **< 2 ms locally at 0 tokens**; reserve LLM reflection strictly for `RECOVERY` / multi-step verification on the **same** shared KV-cache prefix.
5. **REJECT: Dual-Process / Python-Bridge / Electron Architectures** *(Freefall Swift+Python, Opensky Electron, MiniSkydive Desktop)*:
   - Completely unsuitable for zero-GMS Chinese Android ROMs where background helper processes are aggressively killed by OEM battery managers. Stay 100% pure-Kotlin single-process APK.
6. **REJECT: Continuous Unfiltered Video/1fps Screen Streaming While Idle** *(OpenAI Skydive / Always-on Gemini Live)*:
   - Destroys mobile battery, cellular data, and API budgets ($3.08/hr), and creates severe privacy exposure on personal phones (banking/chat notifications). Always gate frame transmission on explicit user invocation or structural `AccessibilityEvent` triggers.

---

## 8. Source Index (Verified Direct URLs)

- **OpenAI Skydive**:
  - Launch Announcement: `https://openai.com/index/meet-skydive/`
  - Official Feature & Access Docs: `https://learn.chatgpt.com/docs/features/skydive`
  - Public Computer Use API Guide: `https://developers.openai.com/api/docs/guides/tools-computer-use`
- **Opensky (`saadkamal/opensky`)**:
  - Repository: `https://github.com/saadkamal/opensky` (`v0.9.9`, MIT)
  - Project Site & Engineering Blog: `https://saadkamal.github.io/opensky/` · `https://saadkamal.github.io/opensky/inside-opensky/`
  - Key Primary Docs: `README.md`, `ROADMAP.md`, `docs/fast-voice.md`, `docs/latency.md`
  - Third-Party Clone Comparison: `https://tokenstrom.com/posts/skydive-for-free-the-open-source-clones-compared-and-where-local-hits/`
- **Freefall (`walidboulanouar/freefall`)**:
  - Repository: `https://github.com/walidboulanouar/freefall` (`v0.3.0`, MIT)
  - Homepage: `https://freefall.run`
  - Key Primary Sources Audited: `README.md`, `BENCHMARKS.md`, `src/freefall/brain/stream_guard.py`, `src/freefall/capture/gate.py`, `src/freefall/audio/early.py`
  - Optional Pointer Model: `https://huggingface.co/SteelmanLabs/Dexter-1-0.8B` (`https://github.com/Steelman-Labs/dexter`)
- **MiniSkydive (`MiG-NJU/MiniSkydive`)**:
  - Repository: `https://github.com/MiG-NJU/MiniSkydive` (`v0.2.0`, Apache-2.0)
  - Project Homepage: `https://miniskydive.github.io/`
  - Key Primary Sources Audited: `README.md`, `config.toml`, `docs/phone.md`, `src/skydive_agent/context/memory.py`, `src/skydive_agent/llm/client.py`, `src/skydive_agent/agent/runtime.py`, `src/skydive_agent/agent/reflector.py`, `src/skydive_agent/context/history_store.py`, `src/skydive_agent/audio/vad.py`, `src/skydive_agent/audio/asr.py`, `android/app/build.gradle`, `android/app/src/main/java/ai/miniskydive/app/brain/LocalSpeechEngine.kt`, `android/app/src/main/java/ai/miniskydive/app/service/VoiceInputController.kt`, `android/app/src/main/java/ai/miniskydive/app/brain/SkydiveMobileBrain.kt`, `android/app/src/main/java/ai/miniskydive/app/brain/ConversationMemory.kt`, Issues `#1–#22`.
