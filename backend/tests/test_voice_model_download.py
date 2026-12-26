from __future__ import annotations

import copy
import hashlib
import io
import re
import tarfile
import urllib.request
from pathlib import Path
from typing import Any

import pytest

ROOT = Path(__file__).resolve().parents[2]
SCRIPT_PATH = ROOT / "deploy" / "download-voice-model.sh"
COMPOSE_PATH = ROOT / "deploy" / "compose.yml"


def _load_download_namespace() -> dict[str, Any]:
    raw = SCRIPT_PATH.read_bytes()
    assert b"\r" not in raw
    assert not raw.startswith(b"\xef\xbb\xbf")
    text = raw.decode("utf-8")
    _, marker, tail = text.partition("<<'PY'\n")
    assert marker, "download script must use a quoted <<'PY' heredoc"
    src, end_marker, _ = tail.partition("\nPY\n")
    assert end_marker, "download script heredoc must end with a standalone PY line"
    namespace: dict[str, Any] = {"__name__": "model_dl_test"}
    exec(compile(src, str(SCRIPT_PATH), "exec"), namespace)
    return namespace


@pytest.fixture(scope="module")
def download_models() -> Any:
    return _load_download_namespace()["download_models"]


def _expected_for(files: dict[str, bytes]) -> dict[str, dict[str, Any]]:
    return {
        name: {"size": len(data), "sha256": hashlib.sha256(data).hexdigest()}
        for name, data in files.items()
    }


def _write_archive(path: Path, members: list[tuple[str, bytes]]) -> Path:
    with tarfile.open(path, "w:bz2") as archive:
        dir_info = tarfile.TarInfo("sensevoice")
        dir_info.type = tarfile.DIRTYPE
        archive.addfile(dir_info)
        for arcname, data in members:
            info = tarfile.TarInfo(arcname)
            info.size = len(data)
            archive.addfile(info, io.BytesIO(data))
    return path


def _sample_files() -> dict[str, bytes]:
    return {
        "model.int8.onnx": b"int8-model-payload\x00\xff" * 2048,
        "tokens.txt": b"0 <blk>\n1 <unk>\n" * 64,
    }


def _assert_only_clean_files(target: Path, expected_names: set[str]) -> None:
    assert {path.name for path in target.iterdir()} == expected_names
    assert not list(target.rglob("*.part"))


def test_first_install_extracts_only_wanted_files(download_models: Any, tmp_path: Path) -> None:
    files = _sample_files()
    archive = _write_archive(
        tmp_path / "models.tar.bz2",
        [
            ("sensevoice/model.int8.onnx", files["model.int8.onnx"]),
            ("sensevoice/tokens.txt", files["tokens.txt"]),
            ("sensevoice/model.onnx", b"fp32-model-that-must-not-be-extracted"),
            ("sensevoice/test_wavs/0.wav", b"RIFF-sample-audio"),
        ],
    )
    expected = _expected_for(files)
    target = tmp_path / "install"

    download_models(target, url=archive.as_uri(), expected_files=expected)

    _assert_only_clean_files(target, {"model.int8.onnx", "tokens.txt"})
    assert (target / "model.int8.onnx").read_bytes() == files["model.int8.onnx"]
    assert (target / "tokens.txt").read_bytes() == files["tokens.txt"]
    assert not (target / "model.onnx").exists()


def test_second_call_is_idempotent_and_skips_urlopen(
    download_models: Any,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    files = _sample_files()
    archive = _write_archive(
        tmp_path / "models.tar.bz2",
        [(f"sensevoice/{name}", data) for name, data in files.items()],
    )
    expected = _expected_for(files)
    target = tmp_path / "install"
    download_models(target, url=archive.as_uri(), expected_files=expected)

    def forbidden_urlopen(*args: Any, **kwargs: Any) -> Any:
        raise AssertionError("urlopen must not be called when target files already match")

    monkeypatch.setattr(urllib.request, "urlopen", forbidden_urlopen)
    download_models(target, url="https://example.invalid/unused.tar.bz2", expected_files=expected)

    _assert_only_clean_files(target, {"model.int8.onnx", "tokens.txt"})
    assert (target / "model.int8.onnx").read_bytes() == files["model.int8.onnx"]


def test_env_url_override_is_used_when_url_is_none(
    download_models: Any,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    files = _sample_files()
    archive = _write_archive(
        tmp_path / "models.tar.bz2",
        [(f"sensevoice/{name}", data) for name, data in files.items()],
    )
    monkeypatch.setenv("SMS_RELAY_MODEL_URL", archive.as_uri())
    target = tmp_path / "from-env"

    download_models(target, expected_files=_expected_for(files))

    _assert_only_clean_files(target, {"model.int8.onnx", "tokens.txt"})
    assert (target / "model.int8.onnx").read_bytes() == files["model.int8.onnx"]


def test_hash_mismatch_preserves_existing_files_and_removes_parts(
    download_models: Any,
    tmp_path: Path,
) -> None:
    files = _sample_files()
    archive = _write_archive(
        tmp_path / "models.tar.bz2",
        [
            ("sensevoice/model.int8.onnx", files["model.int8.onnx"]),
            ("sensevoice/tokens.txt", files["tokens.txt"] + b"-corrupted"),
        ],
    )
    expected = _expected_for(files)
    target = tmp_path / "existing"
    target.mkdir(parents=True)
    old_model = b"M" * len(files["model.int8.onnx"])
    old_tokens = b"old-tokens-content"
    (target / "model.int8.onnx").write_bytes(old_model)
    (target / "tokens.txt").write_bytes(old_tokens)

    with pytest.raises(RuntimeError, match="Verification failed"):
        download_models(target, url=archive.as_uri(), expected_files=expected)

    _assert_only_clean_files(target, {"model.int8.onnx", "tokens.txt"})
    assert (target / "model.int8.onnx").read_bytes() == old_model
    assert (target / "tokens.txt").read_bytes() == old_tokens


def test_size_mismatch_in_expected_files_preserves_existing_files(
    download_models: Any,
    tmp_path: Path,
) -> None:
    files = _sample_files()
    archive = _write_archive(
        tmp_path / "models.tar.bz2",
        [(f"sensevoice/{name}", data) for name, data in files.items()],
    )
    expected = copy.deepcopy(_expected_for(files))
    expected["tokens.txt"]["size"] += 1
    target = tmp_path / "existing-size"
    target.mkdir(parents=True)
    (target / "model.int8.onnx").write_bytes(b"old-model")
    (target / "tokens.txt").write_bytes(b"old-tokens")

    with pytest.raises(RuntimeError, match="Verification failed"):
        download_models(target, url=archive.as_uri(), expected_files=expected)

    _assert_only_clean_files(target, {"model.int8.onnx", "tokens.txt"})
    assert (target / "model.int8.onnx").read_bytes() == b"old-model"
    assert (target / "tokens.txt").read_bytes() == b"old-tokens"


def test_truncated_stream_preserves_existing_files_and_removes_parts(
    download_models: Any,
    tmp_path: Path,
) -> None:
    incompressible_model = b"".join(
        hashlib.sha256(str(index).encode("ascii")).digest() for index in range(4096)
    )
    files = {
        "model.int8.onnx": incompressible_model,
        "tokens.txt": _sample_files()["tokens.txt"],
    }
    archive = _write_archive(
        tmp_path / "full.tar.bz2",
        [(f"sensevoice/{name}", data) for name, data in files.items()],
    )
    raw_archive = archive.read_bytes()
    assert len(raw_archive) > 65536
    truncated = tmp_path / "truncated.tar.bz2"
    truncated.write_bytes(raw_archive[: len(raw_archive) // 2])

    target = tmp_path / "existing-truncated"
    target.mkdir(parents=True)
    (target / "model.int8.onnx").write_bytes(b"previous-model")
    (target / "tokens.txt").write_bytes(b"previous-tokens")

    with pytest.raises((EOFError, OSError, tarfile.TarError, RuntimeError, ValueError)):
        download_models(target, url=truncated.as_uri(), expected_files=_expected_for(files))

    _assert_only_clean_files(target, {"model.int8.onnx", "tokens.txt"})
    assert (target / "model.int8.onnx").read_bytes() == b"previous-model"
    assert (target / "tokens.txt").read_bytes() == b"previous-tokens"


def test_missing_member_preserves_existing_files_and_removes_parts(
    download_models: Any,
    tmp_path: Path,
) -> None:
    files = _sample_files()
    archive = _write_archive(
        tmp_path / "missing-tokens.tar.bz2",
        [
            ("sensevoice/model.int8.onnx", files["model.int8.onnx"]),
            ("sensevoice/model.onnx", b"unrelated-model-file"),
        ],
    )
    target = tmp_path / "existing-missing"
    target.mkdir(parents=True)
    (target / "model.int8.onnx").write_bytes(b"keep-old-model")
    (target / "tokens.txt").write_bytes(b"keep-old-tokens")

    with pytest.raises(RuntimeError, match="missing required files"):
        download_models(target, url=archive.as_uri(), expected_files=_expected_for(files))

    _assert_only_clean_files(target, {"model.int8.onnx", "tokens.txt"})
    assert (target / "model.int8.onnx").read_bytes() == b"keep-old-model"
    assert (target / "tokens.txt").read_bytes() == b"keep-old-tokens"


def test_script_defaults_and_compose_app_tmpfs_configuration() -> None:
    text = SCRIPT_PATH.read_text(encoding="utf-8")
    assert "urlretrieve" not in text
    assert "extractall" not in text
    assert "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17.tar.bz2" in text
    assert "SMS_RELAY_MODEL_URL" in text
    assert "SMS_RELAY_MODEL_DIR" in text
    assert 'python3 - "$TARGET_BASE" <<\'PY\'' in text

    compose = COMPOSE_PATH.read_text(encoding="utf-8")
    app_match = re.search(r"(?ms)^  app:\n.*?(?=^  [a-z0-9_-]+:\n|\Z)", compose)
    assert app_match is not None
    assert "- /tmp:size=128m,mode=1777" in app_match.group(0)


def test_resolve_local_model_dir_accepts_parent_or_leaf(tmp_path):
    from app.services.voice_asr import probe_local_asr_runtime, resolve_local_model_dir

    leaf = tmp_path / "sensevoice-small-int8"
    leaf.mkdir()
    (leaf / "model.int8.onnx").write_bytes(b"x" * (11 * 1024 * 1024))
    (leaf / "tokens.txt").write_bytes(b"token\n" * 3000)
    assert resolve_local_model_dir(str(tmp_path)) == str(leaf)
    assert resolve_local_model_dir(str(leaf)) == str(leaf)
    info = probe_local_asr_runtime(str(tmp_path))
    assert info["model_dir"] == str(leaf)
    assert info["model_file"] == "model.int8.onnx"
    assert info["tokens_present"] is True
