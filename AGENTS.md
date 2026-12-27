# AGENTS.md

Concise invariants for coding agents working in `opensky-android` (Sora).

## Hard Constraints

- **Architecture:** Pure Kotlin single APK (`app.opensky.android`). `:core` must have zero Android SDK dependencies.
- **Runtime:** No required Python backend, no PC ADB bridge, no GMS dependency. Default execution is `NativeA11yBackend`; `ShizukuActionBackend` is strictly optional.
- **Packaging:** Keep `jniLibs.useLegacyPackaging = false` (16 KB page-size alignment) and keep `fullNeuralVad` `arm64-v8a` filtered. Do not commit `.apk`, `.aar`, `.onnx`, or `tokens.txt`.
- **Generalization:** Never overfit prompts or heuristics to a single app name or fixed coordinate.
- **Privacy & Safety:** Never log or commit API keys/tokens. Preserve `EXTRA_IS_SENSITIVE` clipboard handling, `PiiScrubber`, `ReplaySafetyGate` dual `RiskEffect.NONE`, and `MemoryStore` / `ReplayCachePersistence` Keystore `AES-256-GCM`.

## Key Commands

```bash
# All offline unit tests (:core + :app)
./gradlew :core:test :app:testFullNeuralVadDebugUnitTest

# Lightweight build (no ONNX model download needed)
./gradlew :app:assembleCloudOnlyDebug

# Full edge-voice build (arm64-v8a)
python3 scripts/download_edge_voice_models.py
./gradlew :app:assembleFullNeuralVadDebug
```

## Benchmarks

- Never cite synthetic/offline harness constants as measured device latency or task SR.
- Real-device evaluation uses `tools/realeval20/` and `adb logcat -s SoraLog` (animation scale `1.0`).
