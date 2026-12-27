"""Build and verify the rootful arm64/iOS 12 companion with explicit local tools.

Only Python's standard library is needed. This script never downloads build
dependencies or includes the SDK, toolchain or private configuration in a deb.
"""

from __future__ import annotations

import argparse
import gzip
import hashlib
import io
import json
import plistlib
import re
import struct
import subprocess
import tarfile
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent
NAME = "SMSRelayWebMessage"
INSTALL_PATH = f"/Library/MobileSubstrate/DynamicLibraries/{NAME}.dylib"
VOICE_ANSWER_NAME = "SMSRelayVoiceAnswer"
VOICE_ANSWER_INSTALL_PATH = (
    f"/Library/MobileSubstrate/DynamicLibraries/{VOICE_ANSWER_NAME}.dylib"
)
SYSTEM_LIBRARIES = {
    "/System/Library/Frameworks/Foundation.framework/Foundation",
    "/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation",
    "/System/Library/Frameworks/CoreTelephony.framework/CoreTelephony",
    "/System/Library/Frameworks/AVFoundation.framework/AVFoundation",
    "/usr/lib/libobjc.A.dylib",
    "/usr/lib/libSystem.B.dylib",
    "/usr/lib/libsqlite3.dylib",
}


def verify_signature(data: bytes, offset: int, length: int) -> int:
    """Verify ad-hoc CodeDirectory page hashes, not Apple trust/notarization."""
    blob = data[offset : offset + length]
    magic, size, count = struct.unpack_from(">III", blob)
    if magic != 0xFADE0CC0 or size > len(blob):
        raise ValueError("invalid embedded signature")
    verified = 0
    for index in range(count):
        slot, start = struct.unpack_from(">II", blob, 12 + index * 8)
        if slot != 0 and not 0x1000 <= slot <= 0x1005:
            continue
        values = struct.unpack_from(">9I4B", blob, start)
        cd_magic, cd_size, _, _, hash_offset, _, special, pages, limit = values[:9]
        hash_size, hash_type, _, page_bits = values[9:]
        if cd_magic != 0xFADE0C02 or start + cd_size > size or limit > offset:
            raise ValueError("invalid CodeDirectory")
        if hash_type not in (1, 2, 3) or page_bits > 20:
            raise ValueError("unsupported CodeDirectory hash or page size")
        algorithm = hashlib.sha1 if hash_type == 1 else hashlib.sha256
        page_size = 1 << page_bits
        if pages != (limit + page_size - 1) // page_size or pages == 0:
            raise ValueError("invalid CodeDirectory page count")
        if (
            hash_offset < special * hash_size
            or hash_offset + pages * hash_size > cd_size
        ):
            raise ValueError("invalid CodeDirectory hash bounds")
        for page in range(pages):
            expected = algorithm(
                data[page * page_size : min((page + 1) * page_size, limit)]
            ).digest()[:hash_size]
            hash_start = start + hash_offset + page * hash_size
            if blob[hash_start : hash_start + hash_size] != expected:
                raise ValueError("ad-hoc signature page hash mismatch")
        verified += 1
    if verified == 0:
        raise ValueError("no signed CodeDirectory")
    return verified


def verify_dylib(data: bytes, expected_install_name: str = INSTALL_PATH) -> dict[str, object]:
    magic, cpu, _, file_type, command_count, commands_size, _, _ = struct.unpack_from(
        "<8I", data
    )
    if (magic, cpu, file_type) != (0xFEEDFACF, 0x0100000C, 6):
        raise ValueError("expected a thin arm64 Mach-O dynamic library")
    cursor = 32
    minimum = None
    signature = None
    install_name = None
    libraries = []
    for _ in range(command_count):
        command, size = struct.unpack_from("<II", data, cursor)
        if size < 8 or cursor + size > 32 + commands_size:
            raise ValueError("invalid Mach-O load command")
        if command == 0x32:  # LC_BUILD_VERSION
            platform, minimum = struct.unpack_from("<II", data, cursor + 8)
            if platform != 2:
                raise ValueError("not built for iOS")
        elif command == 0x25:  # LC_VERSION_MIN_IPHONEOS
            minimum = struct.unpack_from("<I", data, cursor + 8)[0]
        elif command == 0x1D:  # LC_CODE_SIGNATURE
            signature = struct.unpack_from("<II", data, cursor + 8)
        elif command in (0xC, 0xD, 0x80000018):
            name_offset = struct.unpack_from("<I", data, cursor + 8)[0]
            name = (
                data[cursor + name_offset : cursor + size]
                .split(bytes((0,)), 1)[0]
                .decode()
            )
            if command == 0xD:
                install_name = name
            else:
                libraries.append(name)
        cursor += size
    if minimum != 12 << 16 or install_name != expected_install_name:
        raise ValueError("unexpected deployment target or install name")
    if not libraries or not set(libraries).issubset(SYSTEM_LIBRARIES):
        raise ValueError("unexpected runtime library dependency")
    if signature is None:
        raise ValueError("unsigned dynamic library")
    verified = verify_signature(data, *signature)
    return {
        "architecture": "arm64",
        "minimum_ios": "12.0",
        "libraries": libraries,
        "verified_code_directories": verified,
    }


def tar_gz(files: dict[str, tuple[bytes, int]]) -> bytes:
    buffer = io.BytesIO()
    with tarfile.open(fileobj=buffer, mode="w", format=tarfile.USTAR_FORMAT) as archive:
        # dpkg must be able to create our new documentation directory even on
        # a clean device. Include parents explicitly, before regular files.
        directories = {
            parent.as_posix()
            for name in files
            for parent in Path(name).parents
            if parent.as_posix() != "."
        }
        for directory in sorted(directories):
            info = tarfile.TarInfo(directory)
            info.type = tarfile.DIRTYPE
            info.mode = 0o755
            info.uid = info.gid = 0
            info.uname = "root"
            info.gname = "wheel"
            info.mtime = 0
            archive.addfile(info)
        for name, (data, mode) in sorted(files.items()):
            info = tarfile.TarInfo(name)
            info.size = len(data)
            info.mode = mode
            info.uid = info.gid = 0
            info.uname = "root"
            info.gname = "wheel"
            info.mtime = 0
            archive.addfile(info, io.BytesIO(data))
    return gzip.compress(buffer.getvalue(), compresslevel=9, mtime=0)


def ar_archive(files: dict[str, bytes]) -> bytes:
    result = bytearray(b"!<arch>" + bytes((10,)))
    for name, data in files.items():
        header = f"{name + '/':<16}{0:<12}{0:<6}{0:<6}{'100644':<8}{len(data):<10}{chr(96)}{chr(10)}"
        result.extend(header.encode("ascii"))
        result.extend(data)
        if len(data) % 2:
            result.extend(bytes((10,)))
    return bytes(result)


def verify_deb(data: bytes) -> dict[str, object]:
    if not data.startswith(b"!<arch>" + bytes((10,))):
        raise ValueError("invalid Debian ar magic")
    cursor = 8
    members: dict[str, bytes] = {}
    while cursor < len(data):
        header = data[cursor : cursor + 60]
        if header[58:] != bytes((96, 10)):
            raise ValueError("invalid ar header")
        name = header[:16].decode().strip().rstrip("/")
        size = int(header[48:58])
        if name in members or cursor + 60 + size > len(data):
            raise ValueError("duplicate or truncated ar member")
        members[name] = data[cursor + 60 : cursor + 60 + size]
        cursor += 60 + size + size % 2
    if list(members) != ["debian-binary", "control.tar.gz", "data.tar.gz"] or members[
        "debian-binary"
    ] != b"2.0" + bytes((10,)):
        raise ValueError("unsupported Debian archive layout")
    contents: dict[str, bytes] = {}
    modes: dict[str, int] = {}
    directories: set[str] = set()
    for section in ("control", "data"):
        with tarfile.open(
            fileobj=io.BytesIO(members[section + ".tar.gz"]), mode="r:gz"
        ) as archive:
            for entry in archive.getmembers():
                if entry.name.startswith("/") or ".." in Path(entry.name).parts:
                    raise ValueError("unsafe Debian tar member")
                key = section + "/" + entry.name
                if (
                    key in contents
                    or key in directories
                    or entry.uid != 0
                    or entry.gid != 0
                ):
                    raise ValueError("invalid Debian member owner or duplicate path")
                if entry.isdir():
                    if entry.mode != 0o755:
                        raise ValueError("invalid directory permissions")
                    directories.add(key)
                    continue
                if not entry.isfile():
                    raise ValueError("Debian package cannot contain links or devices")
                handle = archive.extractfile(entry)
                if handle is None:
                    raise ValueError("unreadable Debian member")
                with handle:
                    contents[key] = handle.read()
                modes[key] = entry.mode
    expected = {
        "control/control",
        "control/postinst",
        "control/postrm",
        "control/md5sums",
        "data" + INSTALL_PATH,
        f"data/Library/MobileSubstrate/DynamicLibraries/{NAME}.plist",
        "data" + VOICE_ANSWER_INSTALL_PATH,
        f"data/Library/MobileSubstrate/DynamicLibraries/{VOICE_ANSWER_NAME}.plist",
        "data/usr/share/doc/com.smsrelay.webmessage/README.md",
    }
    if set(contents) != expected:
        raise ValueError("Debian package contains missing or extra files")
    expected_directories = {
        "data/" + parent.as_posix()
        for key in expected
        if key.startswith("data/")
        for parent in Path(key.removeprefix("data/")).parents
        if parent.as_posix() != "."
    }
    if directories != expected_directories:
        raise ValueError("missing or unexpected installation directories")
    for key in ("control/postinst", "control/postrm"):
        if modes[key] != 0o755 or bytes((13,)) in contents[key]:
            raise ValueError("maintainer scripts must be LF and executable")
    control = contents["control/control"].decode()
    if (
        "Architecture: iphoneos-arm" not in control.splitlines()
        or "Package: com.smsrelay.webmessage" not in control.splitlines()
    ):
        raise ValueError("unexpected package identity")
    filter_value = plistlib.loads(
        contents[f"data/Library/MobileSubstrate/DynamicLibraries/{NAME}.plist"]
    )
    if filter_value["Filter"]["Executables"] != ["WebMessage"]:
        raise ValueError("tweak filter is not limited to WebMessage")
    voice_filter = plistlib.loads(
        contents[f"data/Library/MobileSubstrate/DynamicLibraries/{VOICE_ANSWER_NAME}.plist"]
    )
    if voice_filter["Filter"]["Executables"] != ["InCallService"]:
        raise ValueError("voice answer tweak filter is not limited to InCallService")
    for line in contents["control/md5sums"].decode().splitlines():
        checksum, path = line.split("  ", 1)
        if hashlib.md5(contents["data/" + path]).hexdigest() != checksum:
            raise ValueError("Debian content checksum mismatch")
    verify_dylib(contents["data" + VOICE_ANSWER_INSTALL_PATH], VOICE_ANSWER_INSTALL_PATH)
    return {
        **verify_dylib(contents["data" + INSTALL_PATH]),
        "files": sorted(contents),
        "bytes": len(data),
        "sha256": hashlib.sha256(data).hexdigest(),
    }


def tool(directory: Path, name: str) -> Path:
    for candidate in (directory / (name + ".exe"), directory / name):
        if candidate.is_file():
            return candidate.resolve()
    raise FileNotFoundError(f"missing build tool: {name}")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--toolchain", type=Path, help="LLVM bin directory")
    parser.add_argument("--sdk", type=Path)
    parser.add_argument("--ldid", type=Path)
    parser.add_argument("--output", type=Path)
    parser.add_argument(
        "--verify", type=Path, help="verify an existing .deb without rebuilding"
    )
    args = parser.parse_args()
    if args.verify:
        print(json.dumps(verify_deb(args.verify.read_bytes()), indent=2))
        return
    if not all((args.toolchain, args.sdk, args.ldid, args.output)):
        parser.error("building requires --toolchain, --sdk, --ldid and --output")
    sdk = args.sdk.resolve(strict=True)
    ldid = args.ldid.resolve(strict=True)
    clang = tool(args.toolchain, "clang")
    linker = tool(args.toolchain, "ld64.lld")
    sources = (ROOT / f"{NAME}Client.m", ROOT / "SMSRelayVoiceSync.m", ROOT / f"{NAME}.m")
    with tempfile.TemporaryDirectory(prefix="smsrelay-ios-build-") as temporary:
        work = Path(temporary)
        objects = []
        for source in sources:
            obj = work / (source.stem + ".o")
            subprocess.run(
                [
                    str(clang),
                    "-target",
                    "arm64-apple-ios12.0",
                    "-isysroot",
                    str(sdk),
                    "-fobjc-arc",
                    "-fblocks",
                    "-Os",
                    "-Wall",
                    "-Wextra",
                    "-Werror",
                    "-Wunguarded-availability-new",
                    "-c",
                    str(source),
                    "-o",
                    str(obj),
                ],
                check=True,
            )
            objects.append(str(obj))
        binary = work / (NAME + ".dylib")
        subprocess.run(
            [
                str(linker),
                "-dylib",
                "-arch",
                "arm64",
                "-platform_version",
                "ios",
                "12.0",
                "16.5",
                "-syslibroot",
                str(sdk),
                "-install_name",
                INSTALL_PATH,
                "-framework",
                "Foundation",
                "-framework",
                "CoreFoundation",
                "-framework",
                "CoreTelephony",
                "-lobjc",
                "-lSystem",
                "-lsqlite3",
                *objects,
                "-o",
                str(binary),
            ],
            check=True,
        )
        # Windows ldid constructs its temporary name from argv: use a basename.
        subprocess.run([str(ldid), "-S", binary.name], cwd=work, check=True)
        binary_data = binary.read_bytes()
        verify_dylib(binary_data)

        voice_obj = work / f"{VOICE_ANSWER_NAME}.o"
        subprocess.run(
            [
                str(clang),
                "-target",
                "arm64-apple-ios12.0",
                "-isysroot",
                str(sdk),
                "-fobjc-arc",
                "-fblocks",
                "-Os",
                "-Wall",
                "-Wextra",
                "-Werror",
                "-Wunguarded-availability-new",
                "-c",
                str(ROOT / f"{VOICE_ANSWER_NAME}.m"),
                "-o",
                str(voice_obj),
            ],
            check=True,
        )
        voice_binary = work / (VOICE_ANSWER_NAME + ".dylib")
        subprocess.run(
            [
                str(linker),
                "-dylib",
                "-arch",
                "arm64",
                "-platform_version",
                "ios",
                "12.0",
                "16.5",
                "-syslibroot",
                str(sdk),
                "-install_name",
                VOICE_ANSWER_INSTALL_PATH,
                "-framework",
                "Foundation",
                "-framework",
                "CoreFoundation",
                "-framework",
                "AVFoundation",
                "-lobjc",
                "-lSystem",
                str(voice_obj),
                "-o",
                str(voice_binary),
            ],
            check=True,
        )
        subprocess.run([str(ldid), "-S", voice_binary.name], cwd=work, check=True)
        voice_binary_data = voice_binary.read_bytes()
        verify_dylib(voice_binary_data, VOICE_ANSWER_INSTALL_PATH)

    control = (ROOT / "control").read_text(encoding="utf-8").strip() + chr(10)
    version_match = re.search(r"^Version: ([0-9.]+)$", control, re.MULTILINE)
    if (
        version_match is None
        or f'@"webmessage-relay-{version_match[1]}"'
        not in sources[0].read_text(encoding="utf-8")
    ):
        raise ValueError("package version differs from the client version")
    data_files = {
        INSTALL_PATH.lstrip("/"): (binary_data, 0o755),
        f"Library/MobileSubstrate/DynamicLibraries/{NAME}.plist": (
            (ROOT / (NAME + ".plist")).read_bytes(),
            0o644,
        ),
        VOICE_ANSWER_INSTALL_PATH.lstrip("/"): (voice_binary_data, 0o755),
        f"Library/MobileSubstrate/DynamicLibraries/{VOICE_ANSWER_NAME}.plist": (
            (ROOT / (VOICE_ANSWER_NAME + ".plist")).read_bytes(),
            0o644,
        ),
        "usr/share/doc/com.smsrelay.webmessage/README.md": (
            (ROOT / "README.md").read_bytes(),
            0o644,
        ),
    }
    md5sums = "".join(
        f"{hashlib.md5(value[0]).hexdigest()}  {name}{chr(10)}"
        for name, value in sorted(data_files.items())
    )
    control_files = {
        "control": (control.encode(), 0o644),
        "md5sums": (md5sums.encode(), 0o644),
    }
    for name in ("postinst", "postrm"):
        control_files[name] = (
            (ROOT / "layout" / "DEBIAN" / name).read_text(encoding="utf-8").encode(),
            0o755,
        )
    package = ar_archive(
        {
            "debian-binary": b"2.0" + bytes((10,)),
            "control.tar.gz": tar_gz(control_files),
            "data.tar.gz": tar_gz(data_files),
        }
    )
    report = verify_deb(package)
    output = args.output.resolve()
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_bytes(package)
    output.with_suffix(output.suffix + ".sha256").write_bytes(
        f"{report['sha256']}  {output.name}{chr(10)}".encode("ascii")
    )
    print(json.dumps({"package": output.name, **report}, indent=2))


if __name__ == "__main__":
    main()
