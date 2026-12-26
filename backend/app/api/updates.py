from typing import Any

from fastapi import APIRouter, Query, Request
from fastapi.responses import PlainTextResponse

from app.core.config import settings
from app.core.errors import RelayError
from app.services.release_catalog import releases_for

router = APIRouter(prefix="/api/v1/releases", tags=["releases"])
SUPPORTED_RELEASE_PLATFORMS = {"android", "manager", "root", "deploy"}


def android_releases(channel: str) -> list[dict[str, Any]]:
    return platform_releases("android", channel)


def platform_releases(platform: str, channel: str) -> list[dict[str, Any]]:
    if platform not in SUPPORTED_RELEASE_PLATFORMS:
        raise RelayError(
            404,
            "release_platform_not_supported",
            "Release platform is not supported",
        )
    try:
        return releases_for(platform, channel)
    except (OSError, ValueError, TypeError) as exc:
        raise RelayError(503, "release_catalog_invalid", "Release catalog is unavailable") from exc


@router.get("/android/latest")
def latest_android_release(
    channel: str = Query(default="stable", pattern=r"^[a-z0-9][a-z0-9_-]{0,31}$"),
    current_version_code: int = Query(default=0, ge=0, le=2_147_483_647),
) -> dict[str, Any]:
    releases = android_releases(channel)
    if not releases:
        raise RelayError(404, "release_not_found", "No Android release is available")
    latest = releases[0]
    return {
        "update_available": latest["version_code"] > current_version_code,
        "release": latest,
    }


@router.get("/root/latest")
def latest_root_release(
    channel: str = Query(default="stable", pattern=r"^[a-z0-9][a-z0-9_-]{0,31}$"),
    current_version_code: int = Query(default=0, ge=0, le=2_147_483_647),
) -> dict[str, Any]:
    releases = platform_releases("root", channel)
    if not releases:
        raise RelayError(404, "release_not_found", "No Root module release is available")
    latest = releases[0]
    return {
        "update_available": latest["version_code"] > current_version_code,
        "release": latest,
    }


def _latest_platform_release(
    platform: str,
    channel: str,
    current_version_code: int,
) -> dict[str, Any]:
    releases = platform_releases(platform, channel)
    if not releases:
        raise RelayError(404, "release_not_found", "No release is available for this platform")
    latest = releases[0]
    return {
        "update_available": latest["version_code"] > current_version_code,
        "release": latest,
    }


@router.get("/manager/latest")
def latest_manager_release(
    channel: str = Query(default="stable", pattern=r"^[a-z0-9][a-z0-9_-]{0,31}$"),
    current_version_code: int = Query(default=0, ge=0, le=2_147_483_647),
) -> dict[str, Any]:
    """Manager APK online-update endpoint (kept explicit for older clients/docs)."""
    return _latest_platform_release("manager", channel, current_version_code)


@router.get("/{platform}/latest")
def latest_generic_platform_release(
    platform: str,
    channel: str = Query(default="stable", pattern=r"^[a-z0-9][a-z0-9_-]{0,31}$"),
    current_version_code: int = Query(default=0, ge=0, le=2_147_483_647),
) -> dict[str, Any]:
    return _latest_platform_release(platform, channel, current_version_code)


def _public_origin_for_update(request: Request) -> str:
    if settings.public_base_url:
        return settings.public_base_url.rstrip("/")
    return str(request.base_url).rstrip("/")


@router.get("/root/update.json")
def root_manager_update_json(
    request: Request,
    channel: str = Query(default="stable", pattern=r"^[a-z0-9][a-z0-9_-]{0,31}$"),
) -> dict[str, Any]:
    """Magisk / KernelSU / APatch updateJson endpoint for the Root module."""
    releases = platform_releases("root", channel)
    if not releases:
        raise RelayError(404, "release_not_found", "No Root module release is available")
    latest = releases[0]
    origin = _public_origin_for_update(request)
    download_path = str(latest["download_url"])
    zip_url = (
        download_path
        if download_path.startswith(("http://", "https://"))
        else f"{origin}/{download_path.lstrip('/')}"
    )
    return {
        "version": str(latest["version_name"]),
        "versionCode": int(latest["version_code"]),
        "zipUrl": zip_url,
        "changelog": f"{origin}/api/v1/releases/root/changelog.md?channel={channel}",
    }


@router.get("/root/changelog.md", response_class=PlainTextResponse)
def root_manager_changelog(
    channel: str = Query(default="stable", pattern=r"^[a-z0-9][a-z0-9_-]{0,31}$"),
) -> PlainTextResponse:
    releases = platform_releases("root", channel)
    if not releases:
        return PlainTextResponse("# SMS Relay Root Adapter\n\n暂无发布记录。\n")
    lines = ["# SMS Relay Root Adapter 更新日志", ""]
    for entry in releases[:5]:
        lines.append(f"## {entry['version_name']} (versionCode {entry['version_code']})")
        lines.append(f"- 发布时间：{entry.get('published_at', '')}")
        lines.append(f"- SHA-256：`{entry.get('sha256', '')}`")
        notes = str(entry.get("notes") or "").strip()
        if notes:
            lines.append(f"- 更新内容：{notes}")
        lines.append("")
    return PlainTextResponse("\n".join(lines))


@router.get("/android/history")
def android_release_history(
    channel: str = Query(default="stable", pattern=r"^[a-z0-9][a-z0-9_-]{0,31}$"),
) -> dict[str, Any]:
    return {"releases": android_releases(channel)}


@router.get("/{platform}/history")
def release_history(
    platform: str,
    channel: str = Query(default="stable", pattern=r"^[a-z0-9][a-z0-9_-]{0,31}$"),
) -> dict[str, Any]:
    return {"releases": platform_releases(platform, channel)}
