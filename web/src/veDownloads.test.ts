import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { describe, expect, test } from "vitest";
import { VE_OFFICIAL_DOWNLOADS, VE_OFFICIAL_PRERELEASE, VE_OFFICIAL_RELEASE_URL, VE_OFFICIAL_VERSION } from "./veDownloads";

describe("public Ve downloads", () => {
  test("keeps the reviewed upstream package architectures separate", () => {
    expect(VE_OFFICIAL_VERSION).toBe("2.3.4");
    expect(VE_OFFICIAL_PRERELEASE).toBe(true);
    expect(VE_OFFICIAL_RELEASE_URL).toBe("https://github.com/WingCH/Ve/releases/tag/2.3.4");
    expect(VE_OFFICIAL_DOWNLOADS.map((entry) => entry.architecture)).toEqual([
      "iphoneos-arm64", "iphoneos-arm64e",
    ]);
    expect(VE_OFFICIAL_DOWNLOADS.map((entry) => entry.label)).toEqual([
      "标准 rootless", "RootHide / Relaxin",
    ]);
  });

  test.each(VE_OFFICIAL_DOWNLOADS)("$label links to an official deb with no credentials", (entry) => {
    const url = new URL(entry.url);
    expect(url.origin).toBe("https://github.com");
    const scheme = entry.architecture === "iphoneos-arm64" ? "rootless" : "roothide-relaxin";
    expect(url.pathname).toBe("/WingCH/Ve/releases/download/2.3.4/codes.wingchan.ve-enhanced_2.3.4_" + scheme + "_" + entry.architecture + ".deb");
    expect(url.username + url.password + url.search + url.hash).toBe("");
    expect(entry.sha256).toMatch(/^[a-f0-9]{64}$/);
  });

  test("keeps the downloadable instructions aligned with the official links and limitations", () => {
    const guide = readFileSync(resolve("public/assets/downloads/ve-relay-README.md"), "utf8");
    for (const entry of VE_OFFICIAL_DOWNLOADS) {
      expect(guide).toContain(entry.url);
      expect(guide).toContain(entry.sha256);
    }
    expect(guide).toContain("官方 deb 不自带此通道");
    expect(guide).toContain("没有本次 90 秒内存重试队列");
    expect(guide).toContain("不使用 Ve");
  });
});
