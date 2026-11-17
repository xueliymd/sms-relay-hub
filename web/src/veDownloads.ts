// Verified on the Releases page and /releases/tags/2.3.4 on 2026-11-18.
// /releases/latest omits this prerelease: never treat it as source-only.
// These are upstream binaries, NOT builds of this platform's integration patch.
export const VE_OFFICIAL_VERSION = "2.3.4";
export const VE_OFFICIAL_PRERELEASE = true;
export const VE_OFFICIAL_RELEASE_URL = "https://github.com/WingCH/Ve/releases/tag/2.3.4";
export const VE_OFFICIAL_DOWNLOADS = [
  {
    label: "标准 rootless",
    architecture: "iphoneos-arm64",
    url: "https://github.com/WingCH/Ve/releases/download/2.3.4/codes.wingchan.ve-enhanced_2.3.4_rootless_iphoneos-arm64.deb",
    bytes: 163052,
    sha256: "287bdb3e447a702c3ab2f2d0e603500b9d19deb9be171955b6657fbf5500766e",
  },
  {
    label: "RootHide / Relaxin",
    architecture: "iphoneos-arm64e",
    url: "https://github.com/WingCH/Ve/releases/download/2.3.4/codes.wingchan.ve-enhanced_2.3.4_roothide-relaxin_iphoneos-arm64e.deb",
    bytes: 158912,
    sha256: "8125c97dfec6d6bda83c2fc9ea969a427b46ee920579f0844c4228efba703e9d",
  },
] as const;
