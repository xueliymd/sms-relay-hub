"""Execute the real updater in an isolated fixture with Docker as an external stub."""

import json
import os
import shutil
import subprocess
from pathlib import Path

import pytest

from tests.test_deploy import ROOT, _posix_path, _posix_sh


def run_update(
    tmp_path: Path, *, fail_health: bool = False
) -> tuple[subprocess.CompletedProcess[str], Path, str]:
    shell = _posix_sh()
    if shell is None:
        pytest.skip("POSIX shell unavailable")
    target = tmp_path / "install"
    source = tmp_path / "source"
    stub_dir = tmp_path / "bin"
    stub_dir.mkdir()
    for root in (target, source):
        for folder in ("backend", "clients", "deploy", "web"):
            (root / folder).mkdir(parents=True)
        (root / "deploy" / "compose.yml").write_text("services: {}\n", encoding="utf-8")
        (root / ".dockerignore").write_text(".env\n", encoding="utf-8")
        (root / "README.md").write_text(root.name, encoding="utf-8")
    (target / "deploy" / ".env").write_text(
        "PLATFORM_VERSION=1.1.0\nPOSTGRES_USER=relay\nPOSTGRES_DB=relay\nOTP_TTL_SECONDS=1800\nOPERATOR_SETTING=keep\n",
        encoding="utf-8",
    )
    releases = source / "web" / "public" / "assets" / "releases"
    releases.mkdir(parents=True)
    (releases / "release-catalog.json").write_text(json.dumps({"releases": []}), encoding="utf-8")
    shutil.copyfile(ROOT / "deploy" / "apply-update.sh", source / "deploy" / "apply-update.sh")
    log = tmp_path / "docker-calls.txt"
    stub = stub_dir / "docker"
    stub.write_text(
        "#!/bin/sh\n"
        'printf \'%s\\n\' "$*" >> "$UPDATE_TEST_LOG"\n'
        'if [ "$1" = ps ]; then\n'
        '  printf \'relay|app|%s/deploy/compose.yml|%s/deploy\\n\' "$UPDATE_TEST_TARGET" "$UPDATE_TEST_TARGET"\n'
        "  exit 0\n"
        "fi\n"
        'case "$*" in\n'
        "  *pg_dump*) printf 'fixture-dump';;\n"
        "  *pg_restore*) cat >/dev/null;;\n"
        "  *'up -d --wait --wait-timeout '*)\n"
        '    if [ "$UPDATE_TEST_FAIL_HEALTH" = 1 ]; then exit 19; fi;;\n'
        "esac\n"
        "exit 0\n",
        encoding="utf-8",
        newline="\n",
    )
    stub.chmod(0o755)
    env = dict(os.environ)
    env.update(
        {
            "PATH": str(stub_dir) + os.pathsep + env.get("PATH", ""),
            "UPDATE_TEST_LOG": _posix_path(log),
            "UPDATE_TEST_TARGET": _posix_path(target),
            "UPDATE_TEST_FAIL_HEALTH": "1" if fail_health else "0",
            "RELAY_COMPOSE_PROJECT": "",
            "RELAY_UPDATE_DETECT_ONLY": "",
        }
    )
    result = subprocess.run(
        [
            shell,
            _posix_path(source / "deploy" / "apply-update.sh"),
            _posix_path(target),
            _posix_path(tmp_path / "history"),
        ],
        env=env,
        capture_output=True,
        text=True,
        timeout=60,
    )
    return result, target, log.read_text(encoding="utf-8")


def test_full_update_waits_for_health_and_advances_only_release_defaults(tmp_path: Path) -> None:
    result, target, calls = run_update(tmp_path)
    assert result.returncode == 0, result.stderr
    assert "up -d --wait --wait-timeout 180" in calls
    configuration = (target / "deploy" / ".env").read_text(encoding="utf-8")
    from app.core.config import settings
    assert f"PLATFORM_VERSION={settings.platform_version}" in configuration
    assert "OTP_TTL_SECONDS=600" in configuration
    assert "OPERATOR_SETTING=keep" in configuration
    assert "update complete" in result.stdout


def test_failed_health_check_restores_the_previous_install_and_database(tmp_path: Path) -> None:
    result, target, calls = run_update(tmp_path, fail_health=True)
    assert result.returncode != 0
    assert "update complete" not in result.stdout
    assert "PLATFORM_VERSION=1.1.0" in (target / "deploy" / ".env").read_text(encoding="utf-8")
    assert (target / "README.md").read_text(encoding="utf-8") == "install"
    assert "pg_restore" in calls
