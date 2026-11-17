import { describe, expect, test } from "vitest";
import { buildWebMessageConfiguration } from "./webmessageConfig";

const token = "unit-test-device-token-0000000001";

describe("WebMessage local configuration", () => {
  test("contains the connection fields and a 90-second retry window", () => {
    const result = buildWebMessageConfiguration("https://relay.test/base/", token);
    expect(result).toContain("<key>Enabled</key><true/>");
    expect(result).toContain("<key>BaseURL</key><string>https://relay.test/base</string>");
    expect(result).toContain("<key>Token</key><string>" + token + "</string>");
    expect(result).toContain("<key>RetryWindowSeconds</key><integer>90</integer>");
    expect(result.match(/<key>/g)).toHaveLength(4);
    expect(result).not.toContain("device_id");
  });

  test.each(["http://localhost:8080", "http://127.0.0.1", "http://10.0.0.1", "http://172.16.0.1", "http://172.31.255.254", "http://192.168.1.1"])("permits private HTTP at %s", (url) => {
    expect(buildWebMessageConfiguration(url, token)).toContain("<key>Token</key>");
  });

  test.each(["http://relay.test", "http://8.8.8.8", "http://172.32.0.1", "ftp://relay.test", "https://user@relay.test", "https://relay.test/?token=secret", "https://relay.test/#fragment", "https://relay.test/api/v1/ingest/webmessage", ""])("rejects unsafe or non-root addresses at %s", (url) => {
    expect(() => buildWebMessageConfiguration(url, token)).toThrow();
  });

  test("rejects empty or whitespace-bearing credentials", () => {
    expect(() => buildWebMessageConfiguration("https://relay.test", "")).toThrow();
    expect(() => buildWebMessageConfiguration("https://relay.test", token + " internal space")).toThrow();
  });

  test("XML-escapes values rather than allowing extra configuration keys", () => {
    const result = buildWebMessageConfiguration("https://relay.test/a&b", token + "<&>");
    expect(result).toContain("https://relay.test/a&amp;b");
    expect(result).toContain(token + "&lt;&amp;&gt;");
    expect(result.match(/<key>/g)).toHaveLength(4);
  });
});
