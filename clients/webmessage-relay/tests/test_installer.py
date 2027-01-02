"""Run the actual maintainer script with isolated iOS utility substitutes."""

import os
import plistlib
import shutil
import subprocess
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]


def bash_path() -> Path:
    override = os.environ.get("RELAY_TEST_BASH")
    if override:
        candidate = Path(override)
    elif found := shutil.which("bash"):
        candidate = Path(found)
    elif os.name == "nt" and (git := shutil.which("git")):
        candidate = Path(git).resolve().parent.parent / "bin/bash.exe"
    else:
        raise AssertionError("Bash is required; install Bash or set RELAY_TEST_BASH")
    assert candidate.is_file(), "Configured Bash executable does not exist"
    return candidate


def posix(path: Path) -> str:
    value = path.resolve().as_posix()
    if len(value) > 2 and value[1] == ":":
        return "/" + value[0].lower() + value[2:]
    return value


@pytest.mark.parametrize("scenario", ["upgrade", "new", "kickstart_failed", "daemon_missing"])
def test_install_preserves_connection_or_creates_disabled_default(tmp_path, scenario):
    bash = bash_path()
    preferences = tmp_path / "var/mobile/Library/Preferences"
    preferences.mkdir(parents=True)
    documents = tmp_path / "var/mobile/Documents"
    documents.mkdir(parents=True)
    config_path = preferences / "com.smsrelay.webmessage.plist"
    original = plistlib.dumps({"Enabled": False, "BaseURL": "", "Token": "", "RetryWindowSeconds": 60})
    if scenario != "new":
        config_path.write_bytes(original)
    source = (ROOT / "layout/DEBIAN/postinst").read_text(encoding="utf-8")
    source = source.replace("/var/mobile/", posix(tmp_path / "var/mobile") + "/")
    source = source.replace("/Library/LaunchDaemons/", posix(tmp_path / "Library/LaunchDaemons") + "/")
    installer = tmp_path / "postinst"
    installer.write_text(source, encoding="utf-8", newline="\n")
    wrapper = tmp_path / "run.sh"
    wrapper.write_text(r'''#!/bin/bash
chown() { return 0; }
plutil() { return 0; }
stat() { printf '%s\n' 'relay_config_uid=0 gid=0 mode=600'; }
launchctl() {
    printf '%s\n' "$*" >> "$CALLS"
    if [ "$SCENARIO" = daemon_missing ]; then return 1; fi
    if [ "$1" = kickstart ] && [ "$SCENARIO" = kickstart_failed ]; then return 1; fi
    if [ "$1" = list ]; then printf '%s\n' '"PID" = 2468;' '"LastExitStatus" = 0;'; fi
    return 0
}
export -f chown plutil stat launchctl
exec "$BASH" --noprofile --norc "$INSTALLER" configure
''', encoding="utf-8", newline="\n")
    calls = tmp_path / "calls.txt"
    env = {**os.environ, "BASH": posix(bash), "INSTALLER": posix(installer),
           "CALLS": posix(calls), "SCENARIO": scenario, "MSYS_NO_PATHCONV": "1"}
    result = subprocess.run([str(bash), "--noprofile", "--norc", posix(wrapper)],
                            env=env, capture_output=True, text=True, timeout=20, check=False)
    assert result.returncode == 0, result.stderr
    if scenario == "new":
        assert plistlib.loads(config_path.read_bytes()) == {
            "Enabled": False, "BaseURL": "", "Token": "", "RetryWindowSeconds": 90,
        }
    else:
        assert config_path.read_bytes() == original
    report = (documents / "sms-relay-webmessage-status.txt").read_text(encoding="utf-8")
    assert "companion_version=0.2.5" in report
    assert "default_retry_window_seconds=90" in report
    assert "bridge_ownership=" in report
    assert "retry_configuration_key=RetryWindowSeconds" in report
    assert "BaseURL" not in report and "Token" not in report
    log = calls.read_text(encoding="utf-8")
    assert "SpringBoard" not in log and "reboot" not in log
    if scenario == "kickstart_failed":
        assert "daemon_reload=reload_ok" in report
        assert "unload " in log and "load " in log
    elif scenario == "daemon_missing":
        assert "daemon_reload=not_loaded" in report
        assert "kickstart" not in log
    else:
        assert "daemon_reload=kickstart_ok" in report
