#!/bin/sh
# Download only model.int8.onnx and tokens.txt into the mounted voice_models
# volume using Python stdlib (streaming tar.bz2, no /tmp archive or tmpfs blowup).
set -eu

if [ -n "${SMS_RELAY_MODEL_DIR:-}" ]; then
    TARGET_BASE="$SMS_RELAY_MODEL_DIR"
elif [ -n "${1:-}" ]; then
    case "${1%/}" in
        */sensevoice-small-int8) TARGET_BASE="${1%/}" ;;
        *) TARGET_BASE="${1%/}/sensevoice-small-int8" ;;
    esac
elif [ -n "${VOICE_ASR_MODEL_DIR:-}" ]; then
    TARGET_BASE="${VOICE_ASR_MODEL_DIR%/}/sensevoice-small-int8"
else
    TARGET_BASE="/data/voice-models/sensevoice-small-int8"
fi

python3 - "$TARGET_BASE" <<'PY'
import contextlib
import hashlib
import os
from pathlib import Path
import sys
import tarfile
import urllib.request

DEFAULT_URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17.tar.bz2"
DEFAULT_EXPECTED_FILES = {
    "model.int8.onnx": {
        "size": 239233841,
        "sha256": "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51",
    },
    "tokens.txt": {
        "size": 315894,
        "sha256": "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc",
    },
}
CHUNK_BYTES = 1024 * 1024


def _make_readable(path):
    try:
        os.chmod(path, 0o755 if path.is_dir() else 0o644)
    except OSError:
        pass


def _sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        while True:
            chunk = handle.read(CHUNK_BYTES)
            if not chunk:
                break
            digest.update(chunk)
    return digest.hexdigest()


def _file_matches(path, expected):
    try:
        if not path.is_file() or path.stat().st_size != expected["size"]:
            return False
    except OSError:
        return False
    return _sha256_file(path) == str(expected["sha256"]).lower()


def download_models(target_base, url=None, expected_files=None):
    target_dir = Path(target_base)
    expected = DEFAULT_EXPECTED_FILES if expected_files is None else expected_files
    expected_names = tuple(expected.keys())
    if not expected_names:
        raise ValueError("expected_files must not be empty")

    if all(_file_matches(target_dir / name, expected[name]) for name in expected_names):
        _make_readable(target_dir)
        for name in expected_names:
            _make_readable(target_dir / name)
        print(f"Voice ASR model already ready in {target_dir} (size and SHA-256 verified)", flush=True)
        return {name: str(target_dir / name) for name in expected_names}

    resolved_url = url or os.environ.get("SMS_RELAY_MODEL_URL") or DEFAULT_URL
    target_dir.mkdir(parents=True, exist_ok=True)
    _make_readable(target_dir)
    part_paths = {name: target_dir / f"{name}.part" for name in expected_names}

    try:
        print(f"Streaming {resolved_url} -> {target_dir}", flush=True)
        remaining = set(expected_names)
        with contextlib.closing(urllib.request.urlopen(resolved_url, timeout=300)) as response:
            with tarfile.open(fileobj=response, mode="r|bz2") as archive:
                for member in archive:
                    if not member.isfile():
                        continue
                    name = os.path.basename(member.name.replace("\\", "/"))
                    if name not in remaining:
                        continue
                    spec = expected[name]
                    hasher = hashlib.sha256()
                    written = 0
                    source = archive.extractfile(member)
                    if source is None:
                        raise RuntimeError(f"Archive member is not readable: {member.name}")
                    with source, open(part_paths[name], "wb") as output:
                        while True:
                            chunk = source.read(CHUNK_BYTES)
                            if not chunk:
                                break
                            output.write(chunk)
                            hasher.update(chunk)
                            written += len(chunk)
                    digest = hasher.hexdigest()
                    expected_digest = str(spec["sha256"]).lower()
                    if written != spec["size"] or digest != expected_digest:
                        raise RuntimeError(
                            f"Verification failed for {name}: size={written} (expected {spec['size']}), "
                            f"sha256={digest} (expected {expected_digest})"
                        )
                    remaining.remove(name)
                    print(f"Verified {name}: {written} bytes, sha256={digest}", flush=True)
                    if not remaining:
                        break

        if remaining:
            raise RuntimeError(f"Archive is missing required files: {sorted(remaining)}")

        for name in expected_names:
            destination = target_dir / name
            os.replace(part_paths[name], destination)
            _make_readable(destination)
    finally:
        for part_path in part_paths.values():
            try:
                part_path.unlink()
            except FileNotFoundError:
                pass

    print(f"Installed voice ASR model files into {target_dir}: {sorted(expected_names)}", flush=True)
    return {name: str(target_dir / name) for name in expected_names}


if __name__ == "__main__":
    download_models(sys.argv[1])
PY
