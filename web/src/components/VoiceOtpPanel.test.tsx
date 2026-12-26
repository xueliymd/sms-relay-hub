import { render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { VoiceOtpPanel } from "./VoiceOtpPanel";

afterEach(() => {
  vi.restoreAllMocks();
});

describe("VoiceOtpPanel", () => {
  it("loads local-first voice ASR settings and device voice policy", async () => {
    const fetchMock = vi.spyOn(globalThis, "fetch").mockImplementation(async (input) => {
      const url = String(input);
      if (url.endsWith("/api/v1/admin/voice-asr")) {
        return new Response(
          JSON.stringify({
            enabled: true,
            primary_engine: "local",
            fallback_engine: "cloud",
            local_model_dir: "/data/voice-models/sensevoice-small-int8",
            cloud_api_url: "https://api.siliconflow.cn/v1/audio/transcriptions",
            cloud_model: "FunAudioLLM/SenseVoiceSmall",
            cloud_api_key_configured: true,
            language: "zh",
            fallback_on_low_confidence: true,
            local_runtime: {
              sherpa_onnx_installed: true,
              ffmpeg_available: true,
              model_dir: "/data/voice-models/sensevoice-small-int8",
              model_file: "model.int8.onnx",
              tokens_present: true,
              ready: true,
            },
            updated_at: "2026-12-23T00:00:00Z",
          }),
          { status: 200, headers: { "Content-Type": "application/json" } },
        );
      }
      if (url.includes("/voice-policy")) {
        return new Response(
          JSON.stringify({
            device_id: "dev-1",
            enabled: true,
            mode: "window",
            window_expires_at: null,
            window_active: false,
            window_remaining_seconds: 0,
            should_auto_answer_now: false,
            answer_delay_seconds: 2,
            max_record_seconds: 30,
            auto_hangup: true,
            caller_prefixes: ["95", "400", "0"],
            allow_unknown_callers: true,
            updated_at: null,
          }),
          { status: 200, headers: { "Content-Type": "application/json" } },
        );
      }
      return new Response("{}", { status: 404 });
    });

    render(
      <VoiceOtpPanel
        token="test-admin-token"
        devices={[
          {
            id: "dev-1",
            name: "Pixel-Voice",
            client_type: "android_app",
            auth_kind: "hmac",
            active: true,
            last_seen_at: null,
          },
        ]}
      />,
    );

    await waitFor(() => {
      expect(screen.getByText("本地 SenseVoice 已就绪")).toBeInTheDocument();
    });
    expect(screen.getByText("双引擎识别配置（本地优先 + 云端备选）")).toBeInTheDocument();
    expect(screen.getByText("设备自动接听策略与窗口")).toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalled();
  });
});
