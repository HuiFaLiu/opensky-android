#!/usr/bin/env python3
"""
Download official k2-fsa/sherpa-onnx Android AAR and on-device ONNX voice models
for Sora `fullNeuralVad` flavor:
  - sherpa-onnx-2.0.4.aar -> app/libs/
  - silero_vad.onnx (~630 KB) -> app/src/fullNeuralVad/assets/sora_edge_voice/
  - 3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx (~27 MB) -> app/src/fullNeuralVad/assets/sora_edge_voice/3dspeaker_campplus.onnx
  - SenseVoice-Small int8 (~228 MB) -> app/src/fullNeuralVad/assets/sora_edge_voice/sense-voice-int8/
"""
import os
import subprocess
import tarfile
import tempfile

AAR_VERSION = "2.0.4"
AAR_URL = f"https://github.com/k2-fsa/sherpa-onnx/releases/download/v{AAR_VERSION}/sherpa-onnx-{AAR_VERSION}.aar"
SILERO_URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx"
CAMPPLUS_URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx"
SENSE_VOICE_URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17.tar.bz2"

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
LIBS_DIR = os.path.join(ROOT, "app", "libs")
ASSETS_DIR = os.path.join(ROOT, "app", "src", "fullNeuralVad", "assets", "sora_edge_voice")
SV_DIR = os.path.join(ASSETS_DIR, "sense-voice-int8")


def download(url: str, dest: str) -> None:
    if os.path.isfile(dest) and os.path.getsize(dest) > 1024:
        print(f"[skip] {dest} ({os.path.getsize(dest) / 1024 / 1024:.2f} MB)")
        return
    os.makedirs(os.path.dirname(dest), exist_ok=True)
    print(f"[download] {url} -> {dest}")
    subprocess.run(["curl", "-fL", "--retry", "3", "-o", dest, url], check=True)
    print(f"[ok] {dest} ({os.path.getsize(dest) / 1024 / 1024:.2f} MB)")


def main() -> None:
    os.makedirs(LIBS_DIR, exist_ok=True)
    os.makedirs(SV_DIR, exist_ok=True)

    download(AAR_URL, os.path.join(LIBS_DIR, f"sherpa-onnx-{AAR_VERSION}.aar"))
    download(SILERO_URL, os.path.join(ASSETS_DIR, "silero_vad.onnx"))
    download(CAMPPLUS_URL, os.path.join(ASSETS_DIR, "3dspeaker_campplus.onnx"))

    sv_model = os.path.join(SV_DIR, "model.int8.onnx")
    sv_tokens = os.path.join(SV_DIR, "tokens.txt")
    if os.path.isfile(sv_model) and os.path.isfile(sv_tokens):
        print("[skip] SenseVoice-Small int8 already extracted")
        return

    with tempfile.TemporaryDirectory() as td:
        archive = os.path.join(td, "sense-voice-int8.tar.bz2")
        download(SENSE_VOICE_URL, archive)
        with tarfile.open(archive, "r:bz2") as tf:
            for member in tf.getmembers():
                base = os.path.basename(member.name)
                if base in ("model.int8.onnx", "tokens.txt"):
                    out_path = os.path.join(SV_DIR, base)
                    with tf.extractfile(member) as src, open(out_path, "wb") as dst:
                        while True:
                            chunk = src.read(1024 * 1024)
                            if not chunk:
                                break
                            dst.write(chunk)
                    print(f"[extract] {out_path} ({os.path.getsize(out_path) / 1024 / 1024:.2f} MB)")


if __name__ == "__main__":
    main()
