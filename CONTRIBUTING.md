# Contributing

Thank you for contributing to Sora.

## Ground Rules

1. **Pure Kotlin single APK:** Do not introduce a required Python backend, PC ADB bridge, or Google Mobile Services (GMS) dependency.
2. **No per-app hardcoding:** Fixes must generalize across Android apps (perception, grounding, recovery, safety) rather than hardcoding app-specific coordinates or flows.
3. **Zero secret leakage:** Never commit API keys, tokens, real phone screenshots containing personal data, or downloaded `.aar` / `.onnx` / `.apk` binaries.
4. **Honest benchmarks:** Keep offline JVM tests clearly separated from real-device latency and success-rate numbers.

## Local Development

Requirements: JDK 17, Android SDK 34.

```bash
# Run all offline unit tests
./gradlew :core:test :app:testFullNeuralVadDebugUnitTest

# Build lightweight flavor (no large ONNX downloads)
./gradlew :app:assembleCloudOnlyDebug

# Build default flavor with bundled offline voice models
python3 scripts/download_edge_voice_models.py
./gradlew :app:assembleFullNeuralVadDebug
```

## Pull Requests

- Keep changes scoped; place Android-independent domain logic in `:core`.
- Add unit tests under `:core/src/test` or `:app/src/test` for new logic or bug fixes.
- When reporting a real-device fix, note device model, Android/ROM version, and flavor tested.
