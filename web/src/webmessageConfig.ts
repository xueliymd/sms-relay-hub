export const WEBMESSAGE_DEB_PATH = "/assets/downloads/com.smsrelay.webmessage_0.1.1_iphoneos-arm.deb";
export const WEBMESSAGE_CONFIG_NAME = "com.smsrelay.webmessage.plist";

function escapeXml(value: string): string {
  return value.replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;").replace(/'/g, "&apos;");
}

function isPrivateHost(host: string): boolean {
  if (host === "localhost") return true;
  const octets = host.split(".");
  if (octets.length !== 4 || octets.some((part) => !/^[0-9]{1,3}$/.test(part) || Number(part) > 255)) return false;
  const [a, b] = octets.map(Number);
  return a === 10 || a === 127 || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168);
}

export function buildWebMessageConfiguration(baseURL: string, secret: string): string {
  let url: URL;
  try {
    url = new URL(baseURL.trim());
  } catch {
    throw new Error("平台根地址无效，请检查后台公网地址配置");
  }
  if (url.username || url.password || url.search || url.hash ||
      /\/api\/v1(?:\/|$)/.test(url.pathname) ||
      (url.protocol !== "https:" && !(url.protocol === "http:" && isPrivateHost(url.hostname)))) {
    throw new Error("请使用 HTTPS 平台根地址（仅私网允许 HTTP），不要带账号、查询参数或接口路径");
  }
  const token = secret.trim();
  if (token.length < 16 || token.length > 512 || /\s|[\u0000-\u001f\u007f]/.test(token)) {
    throw new Error("设备 Token 无效，请从该设备重新生成凭据");
  }
  return [
    '<?xml version="1.0" encoding="UTF-8"?>',
    '<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">',
    '<plist version="1.0"><dict>',
    '<key>Enabled</key><true/>',
    '<key>BaseURL</key><string>' + escapeXml(url.href.replace(/\/+$/, "")) + '</string>',
    '<key>Token</key><string>' + escapeXml(token) + '</string>',
    '<key>RetryWindowSeconds</key><integer>90</integer>',
    '</dict></plist>',
    '',
  ].join("\n");
}

// Called only from the user's explicit download action. The token never enters
// a network URL, a QR code, persistent browser storage or the public package.
export function downloadWebMessageConfiguration(baseURL: string, token: string): void {
  const configuration = buildWebMessageConfiguration(baseURL, token);
  const objectURL = URL.createObjectURL(new Blob([configuration], { type: "application/x-plist" }));
  const anchor = document.createElement("a");
  anchor.href = objectURL;
  anchor.download = WEBMESSAGE_CONFIG_NAME;
  document.body.appendChild(anchor);
  anchor.click();
  anchor.remove();
  setTimeout(() => URL.revokeObjectURL(objectURL), 1000);
}
