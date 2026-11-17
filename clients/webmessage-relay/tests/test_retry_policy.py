"""Compile and exercise the same C lifetime policy included by the iOS client."""

import ctypes
import os
import shutil
import subprocess
import sys
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]
WORKSPACE = ROOT.parents[1]


@pytest.fixture(scope="module")
def policy(tmp_path_factory):
    header = ROOT / "RetryPolicy.h"
    assert header.is_file(), "The production client must provide the retry policy header"
    folder = tmp_path_factory.mktemp("webmessage-retry-policy")
    source = folder / "policy.c"
    source.write_text(
        '#include "RetryPolicy.h"\n'
        '#ifdef _WIN32\n'
        'int _fltused = 0;\n'
        '#define EXPORT __declspec(dllexport)\n'
        '#else\n'
        '#define EXPORT\n'
        '#endif\n'
        'EXPORT double window(double value, int integer_number) {\n'
        '    return SMSRelayValidatedRetryWindow(value, integer_number);\n'
        '}\n'
        'EXPORT double remaining(double first, double window, double now) {\n'
        '    return SMSRelayRemainingRetryLifetime(first, window, now);\n'
        '}\n',
        encoding="utf-8",
    )
    if os.name == "nt":
        toolchain = Path(os.environ.get(
            "SMSRELAY_TEST_TOOLCHAIN",
            str(WORKSPACE / ".work/ios-build-tools/toolchain/toolchain/windows/iphone/bin"),
        ))
        clang = toolchain / "clang.exe"
        linker = toolchain / "lld.exe"
        assert clang.is_file() and linker.is_file(), "Explicit native test compiler required"
        obj = folder / "policy.obj"
        library = folder / "policy.dll"
        subprocess.run([str(clang), "-target", "x86_64-pc-windows-msvc", "-ffreestanding",
                        "-fno-stack-protector", "-O2", "-I", str(ROOT), "-c", str(source),
                        "-o", str(obj)], check=True, capture_output=True, timeout=30)
        subprocess.run([str(linker), "-flavor", "link", "/dll", "/noentry", "/nodefaultlib",
                        str(obj), "/out:" + str(library)], check=True, capture_output=True, timeout=30)
    else:
        compiler = shutil.which(os.environ.get("CC", "cc"))
        assert compiler, "A native C compiler is required; install cc or set CC"
        library = folder / ("policy.dylib" if sys.platform == "darwin" else "policy.so")
        link_mode = "-dynamiclib" if sys.platform == "darwin" else "-shared"
        subprocess.run([compiler, link_mode, "-fPIC", "-O2", "-I", str(ROOT), str(source),
                        "-o", str(library)], check=True, capture_output=True, timeout=30)
    result = ctypes.CDLL(str(library))
    result.window.argtypes = [ctypes.c_double, ctypes.c_int]
    result.window.restype = ctypes.c_double
    result.remaining.argtypes = [ctypes.c_double, ctypes.c_double, ctypes.c_double]
    result.remaining.restype = ctypes.c_double
    return result


@pytest.mark.parametrize("seconds", [1, 60, 90, 180])
def test_retry_window_accepts_bounded_integer_seconds(policy, seconds):
    assert policy.window(seconds, 1) == seconds


@pytest.mark.parametrize("seconds", [0, -1, 181, 3600, 90.5, float("nan"), float("inf")])
def test_invalid_retry_window_falls_back_to_ninety_seconds(policy, seconds):
    assert policy.window(seconds, 1) == 90


@pytest.mark.parametrize("value", [0, 1, 60, 90, 180])
def test_missing_boolean_string_or_real_field_uses_default(policy, value):
    assert policy.window(value, 0) == 90


def test_window_counts_sleep_and_does_not_restart_on_retry(policy):
    first_seen = 1000.0
    assert policy.remaining(first_seen, 90, first_seen) == 90
    assert policy.remaining(first_seen, 90, first_seen + 30) == 60
    assert policy.remaining(first_seen, 90, first_seen + 89.5) == 0.5
    assert policy.remaining(first_seen, 90, first_seen + 90) == 0
    assert policy.remaining(first_seen, 90, first_seen + 300) <= 0


def test_prior_entries_keep_their_window_when_new_entries_use_a_new_setting(policy):
    first_seen = 1000.0
    previous_window = policy.window(90, 1)
    new_window = policy.window(60, 1)
    assert policy.remaining(first_seen, previous_window, 1040) == 50
    assert policy.remaining(1040, new_window, 1040) == 60
