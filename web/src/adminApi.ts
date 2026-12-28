export type AdminDevice = {
  id: string;
  name: string;
  client_type: "android_app" | "root_module" | "ios_shortcut" | "ios_webmessage" | "ve_tweak" | "air724" | "air724_mqtt";
  auth_kind: "hmac" | "bearer" | "script_api";
  active: boolean;
  online?: boolean;
  last_seen_at: string | null;
  client_instance_id?: string | null;
  client_version?: string | null;
  client_mode?: string | null;
  runtime_updated_at?: string | null;
  credential_reuse_warning?: boolean;
  duplicate_collection_warning?: boolean;
};

export type AdminMessage = {
  id: string;
  device_id: string;
  client_message_id: string;
  received_at: string;
  created_at?: string;
  message_date?: string | null;
  sender: string;
  body: string | null;
  source: string;
  sim_slot: number | null;
  subscription_id: number | null;
  receiving_phone_masked: string | null;
  receiving_identity_status: "resolved" | "unresolved" | "conflict";
  otp_status: "available" | "delivering" | "claimed" | "expired" | null;
  otp_code?: string | null;
  read_at: string | null;
  metadata: Record<string, unknown>;
  redacted: boolean;
};

export type LatestRelease = {
  version_code: number;
  version_name: string;
  published_at: string;
  download_url: string;
  sha256: string;
};

export type RuntimeInfo = {
  database_backend: string;
  database_fingerprint: string;
  platform_version: string;
  // 发布清单里各平台 stable 的最新一条；清单不可读时后端返回空对象。
  latest_releases?: Record<string, LatestRelease>;
  // 证书由上游反代终结，容器内不持有证书，后端恒返回 null。
  certificate_expires_at?: string | null;
  public_base_url: string;
  relay_site: string;
  http_port: number;
  https_port: number;
  app_port: number;
  https_enabled: boolean;
  services: Record<string, string>;
  server_time: string;
};

export type ReleaseEntry = {
  platform: "android" | "manager" | "root";
  channel: string;
  version_code: number;
  version_name: string;
  published_at: string;
  min_sdk: number;
  mandatory: boolean;
  notes: string;
  size_bytes: number;
  sha256: string;
  signer_sha256: string | null;
  download_url: string;
};

export type MessageCursor = {
  createdAt: string;
  id: string;
};

export type MessageQueryFilters = {
  deviceId?: string;
  simSlot?: number | null;
  limit?: number;
};

export async function adminRequest<T>(
  path: string,
  token: string,
  init: RequestInit = {},
): Promise<T> {
  const headers: Record<string, string> = {};
  if (init.body) headers["Content-Type"] = "application/json";
  new Headers(init.headers).forEach((value, key) => {
    headers[key] = value;
  });
  headers["X-Admin-Token"] = token;
  const response = await fetch(path, { ...init, headers });
  if (!response.ok) {
    let code = "http_" + response.status;
    let detail = "";
    try {
      const payload = (await response.json()) as { error?: { code?: string; message?: string } };
      code = payload.error?.code ?? code;
      detail = typeof payload.error?.message === "string" ? payload.error.message.trim() : "";
    } catch {
      // keep http_<status> code when the error body is not JSON
    }
    // Keep `admin_auth_required` exact for existing session-expiry checks; include
    // the concrete server reason for other failures instead of bare "invalid_filter".
    if (code === "admin_auth_required" || !detail || detail === code) {
      throw new Error(code);
    }
    throw new Error(`${code}：${detail}`);
  }
  if (response.status === 204) return undefined as T;
  return (await response.json()) as T;
}

export function adminWebSocketUrl(baseUrl: string, path: string): string {
  const origin = new URL(baseUrl || window.location.origin, window.location.origin);
  origin.protocol = origin.protocol === "https:" ? "wss:" : "ws:";
  origin.pathname = path.startsWith("/") ? path : "/" + path;
  origin.search = "";
  origin.hash = "";
  return origin.toString();
}

export function messageCursorQuery(
  cursor: MessageCursor | null,
  filters: MessageQueryFilters = {},
): string {
  const params = new URLSearchParams();
  if (filters.deviceId) params.set("device_id", filters.deviceId);
  if (filters.simSlot !== null && filters.simSlot !== undefined) {
    params.set("sim_slot", String(filters.simSlot));
  }
  if (filters.limit !== undefined) params.set("limit", String(filters.limit));
  if (cursor) {
    params.set("created_after", cursor.createdAt);
    params.set("after_id", cursor.id);
  }
  const query = params.toString();
  return query ? "?" + query : "";
}

export type ForwardingChannel = { id: string; label: string };

export type ForwardingRule = {
  id: string;
  name: string;
  enabled: boolean;
  match_device_id: string | null;
  match_phone_masked: string;
  match_sender: string;
  match_keyword: string;
  channel: string;
  target_masked: string;
  template: string;
  created_at: string;
  updated_at: string;
};

export type ForwardingLog = {
  id: number;
  rule_id: string | null;
  rule_name: string;
  message_id: string | null;
  channel: string;
  target_masked: string;
  status: string;
  attempts: number;
  error: string | null;
  created_at: string;
};

export type ForwardingRuleSpec = {
  name: string;
  enabled: boolean;
  channel: string;
  target: string;
  match_device_id?: string;
  match_phone?: string;
  match_sender?: string;
  match_keyword?: string;
  template?: string;
};

export function listForwardingRules(token: string): Promise<{ channels: ForwardingChannel[]; rules: ForwardingRule[] }> {
  return adminRequest("/api/v1/admin/forwarding/rules", token);
}

export function createForwardingRule(token: string, spec: ForwardingRuleSpec): Promise<{ rule: ForwardingRule }> {
  return adminRequest("/api/v1/admin/forwarding/rules", token, { method: "POST", body: JSON.stringify(spec) });
}

export function updateForwardingRule(token: string, ruleId: string, spec: Partial<ForwardingRuleSpec>): Promise<{ rule: ForwardingRule }> {
  return adminRequest(`/api/v1/admin/forwarding/rules/${encodeURIComponent(ruleId)}`, token, {
    method: "PUT",
    body: JSON.stringify(spec),
  });
}

export function deleteForwardingRule(token: string, ruleId: string): Promise<{ deleted: boolean }> {
  return adminRequest(`/api/v1/admin/forwarding/rules/${encodeURIComponent(ruleId)}`, token, { method: "DELETE" });
}

export function testForwardingRule(token: string, ruleId: string): Promise<{ ok: boolean; message: string; content?: string }> {
  return adminRequest(`/api/v1/admin/forwarding/rules/${encodeURIComponent(ruleId)}/test`, token, { method: "POST" });
}

export function listForwardingLogs(token: string, limit = 50): Promise<{ logs: ForwardingLog[] }> {
  return adminRequest(`/api/v1/admin/forwarding/logs?limit=${limit}`, token);
}

// ---------- 远程控制 v1：设备指令（查电量 / 查最近短信 / 触发立即上传） ----------

export type DeviceCommandType = "query_battery" | "query_recent_sms" | "trigger_upload";

export type DeviceCommand = {
  id: string;
  device_id: string;
  command_type: DeviceCommandType | string;
  status: "pending" | "sent" | "completed" | "expired";
  result: Record<string, unknown> | null;
  created_at: string;
  sent_at: string | null;
  completed_at: string | null;
};

export const DEVICE_COMMAND_LABELS: Record<string, string> = {
  query_battery: "查询电量",
  query_recent_sms: "查询最近短信",
  trigger_upload: "触发立即上传",
};

export function issueDeviceCommand(
  token: string,
  deviceId: string,
  commandType: DeviceCommandType,
): Promise<DeviceCommand> {
  return adminRequest(`/api/v1/admin/devices/${encodeURIComponent(deviceId)}/commands`, token, {
    method: "POST",
    body: JSON.stringify({ command_type: commandType }),
  });
}

export function listDeviceCommands(
  token: string,
  deviceId: string,
  limit = 30,
): Promise<DeviceCommand[]> {
  return adminRequest(
    `/api/v1/admin/devices/${encodeURIComponent(deviceId)}/commands?limit=${limit}`,
    token,
  );
}

export function deleteDeviceCommand(
  token: string,
  deviceId: string,
  commandId: string,
): Promise<{ deleted: boolean; command_id: string }> {
  return adminRequest(
    `/api/v1/admin/devices/${encodeURIComponent(deviceId)}/commands/${encodeURIComponent(commandId)}`,
    token,
    { method: "DELETE" },
  );
}

export function clearDeviceCommands(
  token: string,
  deviceId: string,
): Promise<{ deleted_count: number }> {
  return adminRequest(
    `/api/v1/admin/devices/${encodeURIComponent(deviceId)}/commands`,
    token,
    { method: "DELETE" },
  );
}

export function listVoiceMessages(
  token: string,
  limit = 30,
  deviceId?: string,
): Promise<AdminMessage[]> {
  const params = new URLSearchParams({
    source: "voice_call",
    limit: String(limit),
  });
  if (deviceId && deviceId.trim()) {
    params.set("device_id", deviceId.trim());
  }
  return adminRequest(
    `/api/v1/admin/messages?${params.toString()}`,
    token,
  );
}

export function deleteVoiceMessage(
  token: string,
  messageId: string,
): Promise<void> {
  return adminRequest(
    `/api/v1/admin/messages/${encodeURIComponent(messageId)}`,
    token,
    { method: "DELETE" },
  );
}

/** 把指令结果渲染为一行摘要文本（未完成/无结果时给出状态说明）。 */
export function describeCommandResult(command: DeviceCommand): string {
  if (command.status === "completed" && command.result) {
    const result = command.result;
    if (command.command_type === "query_battery") {
      const percent = result.battery_percent;
      const charging = result.charging;
      return `电量 ${percent ?? "未知"}%${charging === true ? " · 充电中" : charging === false ? " · 未充电" : ""}`;
    }
    if (command.command_type === "query_recent_sms") {
      const items = Array.isArray(result.messages) ? result.messages.length : 0;
      return `设备返回 ${items} 条短信`;
    }
    if (command.command_type === "trigger_upload") {
      const queued = result.queued;
      return typeof queued === "number" ? `已触发上报，队列 ${queued} 条` : "已触发上报";
    }
    return JSON.stringify(result);
  }
  if (command.status === "completed") return "已完成（无结果数据）";
  if (command.status === "expired") return "设备未领取或回传超时，指令已过期";
  if (command.status === "sent") return "设备已领取，等待回传";
  return "等待设备轮询";
}

export type VoiceAsrLocalRuntime = {
  sherpa_onnx_installed: boolean;
  ffmpeg_available: boolean;
  model_dir: string;
  model_file: string | null;
  tokens_present: boolean;
  ready: boolean;
};

export type VoiceAsrSettings = {
  enabled: boolean;
  primary_engine: "local" | "cloud";
  fallback_engine: "local" | "cloud" | "none";
  local_model_dir: string;
  cloud_api_url: string;
  cloud_model: string;
  cloud_api_key_configured: boolean;
  language: string;
  fallback_on_low_confidence: boolean;
  local_runtime: VoiceAsrLocalRuntime;
  updated_at: string | null;
};

export type VoiceAsrUpdatePayload = {
  enabled: boolean;
  primary_engine: "local" | "cloud";
  fallback_engine: "local" | "cloud" | "none";
  local_model_dir: string;
  cloud_api_url: string;
  cloud_model: string;
  cloud_api_key?: string;
  clear_cloud_api_key?: boolean;
  language: string;
  fallback_on_low_confidence: boolean;
};

export type VoiceAsrTestResult = {
  transcript: string;
  normalized_text: string;
  otp_code: string | null;
  confidence: "high" | "medium" | "low";
  engine_used: string | null;
  repeat_count: number;
  attempts: {
    engine: string;
    ok: boolean;
    otp_code: string | null;
    confidence: string;
    elapsed_ms: number;
    error: string | null;
  }[];
};

export type DeviceVoicePolicy = {
  device_id: string;
  enabled: boolean;
  mode: "off" | "window" | "always" | "hybrid";
  window_expires_at: string | null;
  window_active: boolean;
  window_remaining_seconds: number;
  should_auto_answer_now: boolean;
  answer_delay_seconds: number;
  max_record_seconds: number;
  auto_hangup: boolean;
  caller_prefixes: string[];
  allow_unknown_callers: boolean;
  updated_at: string | null;
};

export function getVoiceAsrSettings(token: string): Promise<VoiceAsrSettings> {
  return adminRequest("/api/v1/admin/voice-asr", token);
}

export function updateVoiceAsrSettings(
  token: string,
  payload: VoiceAsrUpdatePayload,
): Promise<VoiceAsrSettings> {
  return adminRequest("/api/v1/admin/voice-asr", token, {
    method: "PUT",
    body: JSON.stringify(payload),
  });
}

export function testVoiceAsrAudio(
  token: string,
  payload: { audio_base64: string; audio_filename: string; content_type: string },
): Promise<VoiceAsrTestResult> {
  return adminRequest("/api/v1/admin/voice-asr/test", token, {
    method: "POST",
    body: JSON.stringify(payload),
  });
}

export function getDeviceVoicePolicy(token: string, deviceId: string): Promise<DeviceVoicePolicy> {
  return adminRequest(`/api/v1/admin/devices/${encodeURIComponent(deviceId)}/voice-policy`, token);
}

export function updateDeviceVoicePolicy(
  token: string,
  deviceId: string,
  payload: {
    enabled: boolean;
    mode: "off" | "window" | "always" | "hybrid";
    answer_delay_seconds: number;
    max_record_seconds: number;
    auto_hangup: boolean;
    caller_prefixes: string[];
    allow_unknown_callers: boolean;
    clear_window?: boolean;
  },
): Promise<DeviceVoicePolicy> {
  return adminRequest(`/api/v1/admin/devices/${encodeURIComponent(deviceId)}/voice-policy`, token, {
    method: "PUT",
    body: JSON.stringify(payload),
  });
}

export function openDeviceVoiceWindow(
  token: string,
  deviceId: string,
  ttlSeconds = 180,
): Promise<DeviceVoicePolicy> {
  return adminRequest(`/api/v1/admin/devices/${encodeURIComponent(deviceId)}/voice-window`, token, {
    method: "POST",
    body: JSON.stringify({ ttl_seconds: ttlSeconds }),
  });
}
