# Security & Privacy

## Design Principles

- **Local-first storage:** API keys, personal memories, voiceprint profiles, and transition replay caches remain on the device. Sora does not operate a proxy server or telemetry cloud.
- **Encryption at rest:** `MemoryStore` and `TransitionReplayCache` use Android Keystore `AES-256-GCM`. Corrupted ciphertexts are quarantined and the key alias is reset automatically.
- **Sensitive surface protection:** Focused password fields, payment pages, and user-denylisted packages trigger immediate overlay hide, screenshot prohibition, and memory-write blocking.
- **Clipboard hygiene:** Temporary clipboard writes are marked `EXTRA_IS_SENSITIVE` and restored inside a `NonCancellable` block.
- **Zero-upload standby voice (`fullNeuralVad`):** Wake detection, SenseVoice transcription, and CAM++ speaker gating run locally on-device when enabled; stranger speech is dropped before leaving the device.
- **Action gating:** High-risk or irreversible actions (pay, delete, send) require confirmation. `ReplaySafetyGate` restricts cached replay strictly to `RiskEffect.NONE`, non-submit actions and blocks PII, phone numbers, and chat bodies from disk persistence.
- **Redacted logging:** `SoraLog` strips bearer tokens, API keys, emails, and raw screenshots/Base64 payloads.

## Verifying Downloads

Every release publishes a `SHA256SUMS.txt` file alongside the APK:

```bash
sha256sum -c SHA256SUMS.txt
```

## Reporting Vulnerabilities

Please report security issues privately via GitHub Security Advisories (or open a minimal issue without posting keys, tokens, personal data, or unredacted screenshots/traces).
