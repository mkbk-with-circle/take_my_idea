#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")"
: "${1:?Usage: prepare-offline.sh /absolute/path/to/model-downloads [/path/to/kotlin-stdlib.jar]}"
downloads="$1"
kotlin="${2:-/Applications/Android Studio.app/Contents/plugins/Kotlin/kotlinc/lib/kotlin-stdlib.jar}"
model_name="sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17"
mkdir -p .offline-asr/assets
python3 - "$downloads" <<'PY'
import hashlib
import pathlib
import sys

root = pathlib.Path(sys.argv[1])
for name, checksum in {
    "sherpa-onnx-2.0.3.aar": "4c766e2e74c9d33d595338c21fe3b305c73ba45d47e96a235675c33142a2ec50",
    "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17.tar.bz2": "7d1efa2138a65b0b488df37f8b89e3d91a60676e416f515b952358d83dfd347e",
    "silero_vad.onnx": "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6",
}.items():
    with (root / name).open("rb") as source:
        digest = hashlib.sha256()
        for block in iter(lambda: source.read(1 << 20), b""):
            digest.update(block)
    if digest.hexdigest() != checksum:
        raise SystemExit(f"Checksum mismatch: {name}")
PY

cp "$downloads/sherpa-onnx-2.0.3.aar" .offline-asr/sherpa.aar
cp "$kotlin" .offline-asr/kotlin-stdlib.jar
tar -xjf "$downloads/$model_name.tar.bz2" -C .offline-asr \
    "$model_name/model.int8.onnx" "$model_name/tokens.txt" "$model_name/LICENSE" "$model_name/test_wavs/zh.wav"
mv ".offline-asr/$model_name/model.int8.onnx" .offline-asr/assets/sensevoice.int8.onnx
mv ".offline-asr/$model_name/tokens.txt" .offline-asr/assets/sensevoice-tokens.txt
mv ".offline-asr/$model_name/LICENSE" .offline-asr/assets/sensevoice-LICENSE.txt
cp "$downloads/silero_vad.onnx" .offline-asr/assets/silero_vad.onnx
