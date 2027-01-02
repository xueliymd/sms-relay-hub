import { useEffect, useMemo, useRef, useState } from "react";
import {
  Activity,
  QrCode,
  Ban,
  BookOpen,
  Copy,
  CreditCard,
  Database,
  KeyRound,
  LogOut,
  Mail,
  MailOpen,
  PhoneCall,
  Plus,
  Pencil,
  RefreshCw,
  Radio,
  RotateCw,
  ShieldCheck,
  Search,
  Settings,
  Smartphone,
  Trash2,
  Undo2,
  X, Send } from "lucide-react";
import QRCode from "qrcode";
import type { ReleaseEntry, RuntimeInfo } from "./adminApi";
import { ForwardingPanel } from "./components/ForwardingPanel";
import { DeviceCommandsPanel } from "./components/DeviceCommandsPanel";
import { LiveMessagePanel } from "./components/LiveMessagePanel";
import { ReleaseHistoryPanel } from "./components/ReleaseHistoryPanel";
import { RuntimePanel } from "./components/RuntimePanel";
import { VoiceOtpPanel } from "./components/VoiceOtpPanel";
import { downloadWebMessageConfiguration, WEBMESSAGE_DEB_PATH } from "./webmessageConfig";
import { VE_OFFICIAL_DOWNLOADS, VE_OFFICIAL_RELEASE_URL, VE_OFFICIAL_VERSION } from "./veDownloads";
import "./App.css";

type Device = {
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

type Message = {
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
  read_at: string | null;
  metadata: Record<string, unknown>;
  redacted: boolean;
};

type AccessCode = {
  id: string;
  message_id: string;
  status: "available" | "delivering" | "claimed" | "expired";
  expires_at: string;
  // 以下为管理端来源摘要，旧后端不返回时保持可选，页面降级为占位符。
  created_at?: string;
  claimed_at?: string | null;
  sender?: string;
  body_preview?: string;
  source?: string;
  device_id?: string | null;
  received_at?: string;
};

type ApiClientRecord = {
  id: string;
  token: string | null;
  active: boolean;
  created_at: string;
};

type ApiClientListResponse = {
  clients: ApiClientRecord[];
};

type CredentialResponse = {
  device: Device;
  credential: { type: string; secret: string };
};

type EnrollmentQrResponse = {
  device: Pick<Device, "id" | "name" | "client_type" | "auth_kind">;
  qr_text: string;
  expires_at: string;
  ttl_seconds: number;
};

type ManagerLoginQrResponse = {
  qr_text: string;
  url: string;
  expires_at: string;
  ttl_seconds: number;
};

type AdminSessionResponse = {
  token: string;
  username: string;
  expires_at: string;
};

type SimProfileSource = "auto" | "manual" | "vendor";

type SimProfile = {
  device_id: string;
  slot_index: number;
  subscription_id: number | null;
  phone_number_masked: string | null;
  carrier_name: string | null;
  source: SimProfileSource;
  updated_at: string;
};

type MessagePhoneOption = {
  key: string;
  deviceId: string;
  slotIndex: number;
  phoneNumberMasked: string;
  label: string;
};

type Tab = "overview" | "devices" | "messages" | "codes" | "voice" | "forwarding" | "commands";

const tabs: { id: Tab; label: string; icon: typeof Activity }[] = [
  { id: "overview", label: "总览", icon: Activity },
  { id: "devices", label: "设备", icon: Smartphone },
  { id: "messages", label: "消息", icon: Mail },
  { id: "codes", label: "取码记录", icon: KeyRound },
  { id: "voice", label: "语音识别", icon: PhoneCall },
  { id: "forwarding", label: "转发规则", icon: Send },
  { id: "commands", label: "远程控制", icon: Radio },
];

const clientOptions: { value: Device["client_type"]; label: string; authKind: Device["auth_kind"] }[] = [
  { value: "android_app", label: "Android 应用", authKind: "hmac" },
  { value: "root_module", label: "Android Root", authKind: "hmac" },
  { value: "ios_shortcut", label: "iPhone 快捷指令", authKind: "bearer" },
  { value: "ios_webmessage", label: "iOS WebMessage", authKind: "bearer" },
  { value: "ve_tweak", label: "iOS Ve", authKind: "hmac" },
  { value: "air724", label: "合宙 724 取码", authKind: "script_api" },
  { value: "air724_mqtt", label: "合宙 724 MQTT 短信上报", authKind: "hmac" },
];

const authLabels: Record<Device["auth_kind"], string> = {
  hmac: "HMAC",
  bearer: "Bearer",
  script_api: "脚本 API 令牌",
};

const clientLabels = Object.fromEntries(clientOptions.map((option) => [option.value, option.label])) as Record<
  Device["client_type"],
  string
>;

async function adminRequest<T>(path: string, token: string, init: RequestInit = {}): Promise<T> {
  const response = await fetch(path, {
    ...init,
    headers: {
      ...(init.body ? { "Content-Type": "application/json" } : {}),
      ...init.headers,
      "X-Admin-Token": token,
    },
  });
  if (!response.ok) {
    let code = `http_${response.status}`;
    let detail = "";
    try {
      const payload = (await response.json()) as { error?: { code?: string; message?: string } };
      code = payload.error?.code ?? code;
      detail = typeof payload.error?.message === "string" ? payload.error.message.trim() : "";
    } catch {
      // Only surface structured backend error codes and messages, never raw HTML bodies.
    }
    if (code === "admin_auth_required" || !detail || detail === code) {
      throw new Error(code);
    }
    throw new Error(`${code}：${detail}`);
  }
  if (response.status === 204) return undefined as T;
  return (await response.json()) as T;
}

function formatTime(value: string | null): string {
  return value ? new Date(value).toLocaleString() : "尚未上报";
}

function isRuntimeInfo(value: unknown): value is RuntimeInfo {
  if (!value || typeof value !== "object") return false;
  const runtime = value as Partial<RuntimeInfo>;
  return (
    typeof runtime.platform_version === "string" &&
    typeof runtime.public_base_url === "string" &&
    typeof runtime.database_backend === "string" &&
    typeof runtime.database_fingerprint === "string" &&
    typeof runtime.http_port === "number" &&
    typeof runtime.https_port === "number" &&
    typeof runtime.app_port === "number" &&
    typeof runtime.https_enabled === "boolean" &&
    Boolean(runtime.services) &&
    typeof runtime.services === "object"
  );
}

function releaseEntries(value: unknown): ReleaseEntry[] {
  if (!value || typeof value !== "object") return [];
  const releases = (value as { releases?: unknown }).releases;
  return Array.isArray(releases) ? releases as ReleaseEntry[] : [];
}

// 教程里的下载按钮必须跟着发布目录走：写死版本号会在下次发版后立刻指向旧包。
// 发布目录不可用时返回 null，由调用方退化成“去发布历史里挑”的文案，而不是继续展示过期的链接。
function latestRelease(releases: ReleaseEntry[], platform: ReleaseEntry["platform"]): ReleaseEntry | null {
  let latest: ReleaseEntry | null = null;
  for (const entry of releases) {
    if (entry.platform !== platform) continue;
    if (!latest || entry.version_code > latest.version_code) latest = entry;
  }
  return latest;
}

export default function App() {
  const [adminToken, setAdminToken] = useState(() => sessionStorage.getItem("relay-admin-token") ?? "");
  const [adminUsername, setAdminUsername] = useState("");
  const [adminPassword, setAdminPassword] = useState("");
  const [accountCurrentPassword, setAccountCurrentPassword] = useState("");
  const [accountUsername, setAccountUsername] = useState("");
  const [accountPassword, setAccountPassword] = useState("");
  const [accountPasswordConfirm, setAccountPasswordConfirm] = useState("");
  const [showAccountSettings, setShowAccountSettings] = useState(false);
  const [connected, setConnected] = useState(false);
  const [activeTab, setActiveTab] = useState<Tab>("devices");
  const [devices, setDevices] = useState<Device[]>([]);
  const [messages, setMessages] = useState<Message[]>([]);
  const [codes, setCodes] = useState<AccessCode[]>([]);
  const [runtimeInfo, setRuntimeInfo] = useState<RuntimeInfo | null>(null);
  const [releaseHistory, setReleaseHistory] = useState<ReleaseEntry[]>([]);
  const [liveDeviceId, setLiveDeviceId] = useState("");
  const [liveSimSlot, setLiveSimSlot] = useState<number | null>(null);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState("等待连接");
  const [showCreate, setShowCreate] = useState(false);
  const [showTutorial, setShowTutorial] = useState(false);
  const [showApiDoc, setShowApiDoc] = useState(false);
  const [deviceName, setDeviceName] = useState("");
  const [clientType, setClientType] = useState<Device["client_type"]>("android_app");
  const [oneTimeSecret, setOneTimeSecret] = useState<string | null>(null);
  const [oneTimeSecretLabel, setOneTimeSecretLabel] = useState("设备鉴权密钥（仅显示一次）");
  const [oneTimeSecretClient, setOneTimeSecretClient] = useState<Device["client_type"] | null>(null);
  const [enrollmentQr, setEnrollmentQr] = useState<(EnrollmentQrResponse & { dataUrl: string }) | null>(null);
  const [managerLoginQr, setManagerLoginQr] = useState<(ManagerLoginQrResponse & { dataUrl: string }) | null>(null);
  const [apiClientToken, setApiClientToken] = useState<string | null>(null);
  const [purgeTarget, setPurgeTarget] = useState<Device | null>(null);
  const [purgeConfirmation, setPurgeConfirmation] = useState("");
  const [simTarget, setSimTarget] = useState<Device | null>(null);
  const [simProfiles, setSimProfiles] = useState<SimProfile[]>([]);
  const [simLoading, setSimLoading] = useState(false);
  const [simEditorOpen, setSimEditorOpen] = useState(false);
  const [simEditingSlot, setSimEditingSlot] = useState<number | null>(null);
  const [simSlot, setSimSlot] = useState("");
  const [simPhoneNumber, setSimPhoneNumber] = useState("");
  const [simClearPhone, setSimClearPhone] = useState(false);
  const [messagePhone, setMessagePhone] = useState("");
  const [messageSender, setMessageSender] = useState("");
  const [messageKeyword, setMessageKeyword] = useState("");
  const [messageDeviceId, setMessageDeviceId] = useState("");
  const [messageReadStatus, setMessageReadStatus] = useState("");
  const [messagePhoneFilterKey, setMessagePhoneFilterKey] = useState("");
  const [messagePhoneOptions, setMessagePhoneOptions] = useState<MessagePhoneOption[]>([]);
  const [bulkMessageMode, setBulkMessageMode] = useState(false);
  const [selectedMessageIds, setSelectedMessageIds] = useState<Set<string>>(new Set());
  const simRequestGeneration = useRef(0);

  const onlineDevices = useMemo(() => devices.filter((device) => device.online === true).length, [devices]);
  const availableCodes = useMemo(() => codes.filter((code) => code.status === "available").length, [codes]);
  const hasMessageFilters = Boolean(
    messagePhone.trim() ||
      messagePhoneFilterKey ||
      messageSender.trim() ||
      messageKeyword.trim() ||
      messageDeviceId ||
      messageReadStatus,
  );
  const visibleMessagePhoneOptions = useMemo(
    () =>
      messageDeviceId
        ? messagePhoneOptions.filter((option) => option.deviceId === messageDeviceId)
        : messagePhoneOptions,
    [messageDeviceId, messagePhoneOptions],
  );

  const deviceById = useMemo(() => {
    const map = new Map<string, Device>();
    for (const device of devices) map.set(device.id, device);
    return map;
  }, [devices]);

  useEffect(() => {
    if (!connected || !adminToken.trim() || hasMessageFilters) return undefined;
    let active = true;
    let refreshing = false;
    const refresh = async () => {
      if (refreshing) return;
      refreshing = true;
      try {
        const nextMessages = await adminRequest<Message[]>("/api/v1/admin/messages", adminToken);
        if (active) setMessages(nextMessages);
      } catch {
        // Quiet refreshes leave the last usable data on screen.
      } finally {
        refreshing = false;
      }
    };
    const interval = window.setInterval(() => void refresh(), 2_000);
    return () => {
      active = false;
      window.clearInterval(interval);
    };
  }, [adminToken, connected, hasMessageFilters]);

  useEffect(() => {
    if (!connected || !adminToken.trim() || (activeTab !== "codes" && activeTab !== "overview")) return undefined;
    let active = true;
    let refreshing = false;
    let refreshQueued = false;
    const refresh = async (): Promise<void> => {
      if (document.hidden) return;
      if (refreshing) { refreshQueued = true; return; }
      refreshing = true;
      do {
        refreshQueued = false;
        try {
          const nextCodes = await adminRequest<AccessCode[]>("/api/v1/admin/otps", adminToken);
          if (active && Array.isArray(nextCodes)) setCodes(nextCodes);
        } catch {
          // Preserve the last good snapshot; a failed request is not a claim.
        }
      } while (active && refreshQueued);
      refreshing = false;
    };
    const onVisible = (): void => { void refresh(); };
    void refresh();
    const interval = window.setInterval(onVisible, 2_000);
    window.addEventListener("focus", onVisible);
    document.addEventListener("visibilitychange", onVisible);
    return () => {
      active = false;
      window.clearInterval(interval);
      window.removeEventListener("focus", onVisible);
      document.removeEventListener("visibilitychange", onVisible);
    };
  }, [activeTab, adminToken, connected]);

  useEffect(() => {
    if (!connected || activeTab !== "messages" || !adminToken.trim() || devices.length === 0) {
      return undefined;
    }
    let active = true;
    const loadPhoneOptions = async () => {
      const nestedOptions = await Promise.all(
        devices.map(async (device) => {
          try {
            const profiles = await adminRequest<SimProfile[]>(
              `/api/v1/admin/devices/${device.id}/sim-profiles`,
              adminToken,
            );
            if (!Array.isArray(profiles)) return [];
            return profiles
              .filter((profile) => profile.phone_number_masked)
              .map((profile) => ({
                key: `${device.id}:${profile.slot_index}`,
                deviceId: device.id,
                slotIndex: profile.slot_index,
                phoneNumberMasked: profile.phone_number_masked as string,
                label: `${device.name} · SIM ${profile.slot_index + 1} · ${profile.phone_number_masked}`,
              }));
          } catch {
            return [];
          }
        }),
      );
      if (active) setMessagePhoneOptions(nestedOptions.flat());
    };
    void loadPhoneOptions();
    return () => {
      active = false;
    };
  }, [activeTab, adminToken, connected, devices]);

  useEffect(() => {
    if (!messageDeviceId) return;
    const matches = messagePhoneOptions.filter((option) => option.deviceId === messageDeviceId);
    if (matches.length === 1 && (!messagePhone.trim() || messagePhoneFilterKey)) {
      setMessagePhoneFilterKey(matches[0].key);
      setMessagePhone(matches[0].phoneNumberMasked);
      return;
    }
    if (messagePhoneFilterKey && !matches.some((option) => option.key === messagePhoneFilterKey)) {
      setMessagePhoneFilterKey("");
    }
  }, [messageDeviceId, messagePhoneFilterKey, messagePhoneOptions]);

  async function loadAll(token: string, successNotice = "数据已同步") {
    setBusy(true);
    try {
      const headers = { "X-Admin-Token": token };
      const [nextDevices, nextMessages, nextCodes] = await Promise.all([
        fetch("/api/v1/admin/devices", { headers }),
        fetch("/api/v1/admin/messages", { headers }),
        fetch("/api/v1/admin/otps", { headers }),
      ]);
      if (!nextDevices.ok || !nextMessages.ok || !nextCodes.ok) {
        throw new Error("admin_auth_required");
      }
      const loadedDevices = (await nextDevices.json()) as Device[];
      setDevices(loadedDevices);
      setMessages((await nextMessages.json()) as Message[]);
      setCodes((await nextCodes.json()) as AccessCode[]);
      setLiveDeviceId((current) => {
        if (loadedDevices.some((device) => device.id === current && device.active && device.client_type !== "air724")) {
          return current;
        }
        return "";
      });
      try {
        const apiClientsResponse = await fetch("/api/v1/admin/api-clients", { headers });
        if (apiClientsResponse.ok) {
          const apiClients = (await apiClientsResponse.json()) as Partial<ApiClientListResponse>;
          const clients = Array.isArray(apiClients.clients) ? apiClients.clients : [];
          setApiClientToken(clients.find((client) => client.active && client.token)?.token ?? null);
        } else {
          setApiClientToken(null);
        }
      } catch {
        setApiClientToken(null);
      }
      try {
        const runtime = await adminRequest<RuntimeInfo>("/api/v1/admin/runtime", token);
        setRuntimeInfo(isRuntimeInfo(runtime) ? runtime : null);
      } catch {
        setRuntimeInfo(null);
      }
      try {
        const platforms: ReleaseEntry["platform"][] = ["android", "manager", "root"];
        const histories = await Promise.all(platforms.map(async (platform) => {
          const response = await fetch("/api/v1/releases/" + platform + "/history?channel=stable");
          if (!response.ok) return [];
          return releaseEntries(await response.json());
        }));
        setReleaseHistory(histories.flat());
      } catch {
        setReleaseHistory([]);
      }
      sessionStorage.setItem("relay-admin-token", token);
      setConnected(true);
      setNotice(successNotice);
    } catch {
      setNotice("登录会话失效，请重新登录并检查服务状态");
    } finally {
      setBusy(false);
    }
  }

  async function loginAdmin() {
    if (!adminUsername.trim() || !adminPassword) return;
    setBusy(true);
    try {
      const response = await fetch("/api/v1/admin/login", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ username: adminUsername.trim(), password: adminPassword }),
      });
      if (!response.ok) throw new Error("admin_auth_required");
      const session = (await response.json()) as AdminSessionResponse;
      if (!session || typeof session.token !== "string" || !session.token.trim()) {
        throw new Error("invalid_admin_session");
      }
      setAdminPassword("");
      setAdminToken(session.token);
      await loadAll(session.token, "登录成功");
    } catch {
      setNotice("登录失败，请检查用户名、密码和服务状态");
      setBusy(false);
    }
  }

  async function updateAdminAccount() {
    if (!accountCurrentPassword) {
      setNotice("请输入当前管理员密码");
      return;
    }
    if (accountPassword && accountPassword !== accountPasswordConfirm) {
      setNotice("两次输入的新密码不一致");
      return;
    }
    if (!accountUsername.trim() && !accountPassword) {
      setNotice("请输入新的用户名或密码");
      return;
    }
    setBusy(true);
    try {
      const session = await adminRequest<AdminSessionResponse>("/api/v1/admin/account", adminToken, {
        method: "PUT",
        body: JSON.stringify({
          current_password: accountCurrentPassword,
          username: accountUsername.trim() || undefined,
          password: accountPassword || undefined,
        }),
      });
      setAdminToken(session.token);
      setShowAccountSettings(false);
      setAccountCurrentPassword("");
      setAccountUsername("");
      setAccountPassword("");
      setAccountPasswordConfirm("");
      await loadAll(session.token, "管理员账号已更新");
    } catch (error) {
      setNotice(`账号更新失败：${error instanceof Error ? error.message : "unknown_error"}`);
      setBusy(false);
    }
  }

  useEffect(() => {
    const savedToken = sessionStorage.getItem("relay-admin-token")?.trim();
    if (!savedToken) return;
    void loadAll(savedToken, "连接已恢复");
  }, []);

  async function createDevice() {
    if (!deviceName.trim()) {
      setNotice("请输入设备名称");
      return;
    }
    setBusy(true);
    try {
      const authKind = clientOptions.find((option) => option.value === clientType)?.authKind;
      if (!authKind) throw new Error("unsupported_client_type");
      const created = await adminRequest<CredentialResponse>("/api/v1/admin/devices", adminToken, {
        method: "POST",
        body: JSON.stringify({ name: deviceName.trim(), client_type: clientType, auth_kind: authKind }),
      });
      setOneTimeSecretLabel(created.credential.type === "script_api" ? "脚本 API 令牌（仅显示一次）" : "设备鉴权密钥（仅显示一次）");
      setOneTimeSecret(created.credential.secret);
      setOneTimeSecretClient(created.device.client_type);
      setShowCreate(false);
      setDeviceName("");
      await loadAll(adminToken, "设备已创建");
    } catch (error) {
      setNotice(`创建失败：${error instanceof Error ? error.message : "unknown_error"}`);
      setBusy(false);
    }
  }

  async function rotateCredential(device: Device) {
    setBusy(true);
    try {
      const rotated = await adminRequest<CredentialResponse>(
        `/api/v1/admin/devices/${device.id}/rotate-credential`,
        adminToken,
        { method: "POST" },
      );
      setOneTimeSecretLabel(rotated.credential.type === "script_api" ? "脚本 API 令牌（仅显示一次）" : "设备鉴权密钥（仅显示一次）");
      setOneTimeSecret(rotated.credential.secret);
      setOneTimeSecretClient(device.client_type);
      setNotice("设备密钥已轮换，请立即更新客户端配置");
    } catch (error) {
      setNotice(`轮换失败：${error instanceof Error ? error.message : "unknown_error"}`);
    } finally {
      setBusy(false);
    }
  }

  async function generateEnrollmentQr(device: Device) {
    setBusy(true);
    try {
      const response = await adminRequest<EnrollmentQrResponse>(
        `/api/v1/admin/devices/${device.id}/enrollment-qr`,
        adminToken,
        { method: "POST" },
      );
      const svg = await QRCode.toString(response.qr_text, {
        type: "svg",
        margin: 2,
        width: 280,
        errorCorrectionLevel: "M",
      });
      setEnrollmentQr({ ...response, dataUrl: `data:image/svg+xml;charset=utf-8,${encodeURIComponent(svg)}` });
      setNotice(`已生成“${device.name}”扫码配置，有效期 5 分钟`);
    } catch (error) {
      setNotice(`生成二维码失败：${error instanceof Error ? error.message : "unknown_error"}`);
    } finally {
      setBusy(false);
    }
  }

  async function generateManagerLoginQr() {
    setBusy(true);
    try {
      const response = await adminRequest<ManagerLoginQrResponse>(
        "/api/v1/admin/manager-login-qr",
        adminToken,
        { method: "POST" },
      );
      const svg = await QRCode.toString(response.qr_text, {
        type: "svg",
        margin: 2,
        width: 280,
        errorCorrectionLevel: "M",
      });
      setManagerLoginQr({ ...response, dataUrl: `data:image/svg+xml;charset=utf-8,${encodeURIComponent(svg)}` });
      setNotice("已生成管理端登录码，5 分钟内有效，扫码可直接登录");
    } catch (error) {
      setNotice(`生成管理端登录码失败：${error instanceof Error ? error.message : "unknown_error"}`);
    } finally {
      setBusy(false);
    }
  }


  async function revokeDevice(device: Device) {
    if (!window.confirm(`撤销设备“${device.name}”？`)) return;
    setBusy(true);
    try {
      await adminRequest<void>(`/api/v1/admin/devices/${device.id}`, adminToken, { method: "DELETE" });
      await loadAll(adminToken, "设备已撤销");
    } catch (error) {
      setNotice(`撤销失败：${error instanceof Error ? error.message : "unknown_error"}`);
      setBusy(false);
    }
  }

  async function restoreDevice(device: Device) {
    setBusy(true);
    try {
      const restored = await adminRequest<CredentialResponse>(
        `/api/v1/admin/devices/${device.id}/restore`,
        adminToken,
        { method: "POST" },
      );
      setOneTimeSecretLabel(restored.credential.type === "script_api" ? "脚本 API 令牌（仅显示一次）" : "设备鉴权密钥（仅显示一次）");
      setOneTimeSecret(restored.credential.secret);
      setOneTimeSecretClient(device.client_type);
      await loadAll(adminToken, "设备已恢复，旧凭据仍然失效");
    } catch (error) {
      setNotice(`恢复失败：${error instanceof Error ? error.message : "unknown_error"}`);
      setBusy(false);
    }
  }

  function openPurgeDialog(device: Device) {
    setPurgeTarget(device);
    setPurgeConfirmation("");
  }

  function downloadIosConfiguration(): void {
    if (!oneTimeSecret || oneTimeSecretClient !== "ios_webmessage") return;
    try {
      downloadWebMessageConfiguration(runtimeInfo?.public_base_url || window.location.origin, oneTimeSecret);
      setNotice("配置已在本机生成，含设备 Token；请安全传到手机，勿分享或上传 GitHub");
    } catch (error) {
      setNotice(error instanceof Error ? error.message : "配置下载失败");
    }
  }

  function closePurgeDialog() {
    setPurgeTarget(null);
    setPurgeConfirmation("");
  }

  async function purgeDevice() {
    if (!purgeTarget || purgeConfirmation !== purgeTarget.name) return;
    setBusy(true);
    try {
      await adminRequest<void>(`/api/v1/admin/devices/${purgeTarget.id}/purge`, adminToken, {
        method: "DELETE",
      });
      closePurgeDialog();
      await loadAll(adminToken, "设备及关联数据已永久删除");
    } catch (error) {
      setNotice(`永久删除失败：${error instanceof Error ? error.message : "unknown_error"}`);
      setBusy(false);
    }
  }

  function resetSimEditor() {
    setSimEditorOpen(false);
    setSimEditingSlot(null);
    setSimSlot("");
    setSimPhoneNumber("");
    setSimClearPhone(false);
  }

  async function openSimProfiles(device: Device) {
    const generation = ++simRequestGeneration.current;
    setSimTarget(device);
    setSimProfiles([]);
    resetSimEditor();
    setSimLoading(true);
    try {
      const profiles = await adminRequest<SimProfile[]>(
        `/api/v1/admin/devices/${device.id}/sim-profiles`,
        adminToken,
      );
      if (generation !== simRequestGeneration.current) return;
      setSimProfiles(profiles);
    } catch (error) {
      if (generation !== simRequestGeneration.current) return;
      setNotice(`手机号加载失败：${error instanceof Error ? error.message : "unknown_error"}`);
    } finally {
      if (generation === simRequestGeneration.current) setSimLoading(false);
    }
  }

  function closeSimProfiles() {
    simRequestGeneration.current += 1;
    setSimTarget(null);
    setSimProfiles([]);
    setSimLoading(false);
    resetSimEditor();
  }

  function createSimProfile() {
    resetSimEditor();
    const usedSlots = new Set(simProfiles.map((profile) => profile.slot_index));
    let nextSlot = 0;
    while (usedSlots.has(nextSlot)) nextSlot += 1;
    setSimSlot(String(nextSlot));
    setSimEditorOpen(true);
  }

  function editSimProfile(profile: SimProfile) {
    setSimEditorOpen(true);
    setSimEditingSlot(profile.slot_index);
    setSimSlot(String(profile.slot_index));
    setSimPhoneNumber("");
    setSimClearPhone(false);
  }

  async function saveSimProfile() {
    if (!simTarget) return;
    const generation = simRequestGeneration.current;
    const slot = Number(simSlot);
    if (!Number.isInteger(slot) || slot < 0 || !simSlot.trim()) {
      setNotice("槽位必须是非负整数");
      return;
    }
    const payload: {
      phone_number?: string | null;
      source: SimProfileSource;
    } = {
      source: "manual",
    };
    if (simClearPhone) payload.phone_number = null;
    else if (simPhoneNumber.trim()) payload.phone_number = simPhoneNumber;

    setSimLoading(true);
    try {
      const saved = await adminRequest<SimProfile>(
        `/api/v1/admin/devices/${simTarget.id}/sim-profiles/${slot}`,
        adminToken,
        { method: "PUT", body: JSON.stringify(payload) },
      );
      if (generation !== simRequestGeneration.current) return;
      setSimProfiles((current) =>
        [...current.filter((profile) => profile.slot_index !== saved.slot_index), saved].sort(
          (left, right) => left.slot_index - right.slot_index,
        ),
      );
      resetSimEditor();
      // 保存后平台会自动补算该设备此前「未设置」的短信接收号码，前端同步拉一次最新结果。
      try {
        const latestMessages = await adminRequest<Message[]>("/api/v1/admin/messages", adminToken);
        if (Array.isArray(latestMessages)) setMessages(latestMessages);
      } catch {
        // 列表稍后手动刷新也会更新，不影响保存结果。
      }
      setNotice("设备手机号已保存，该设备未设置号码的历史短信已按规则自动补算");
    } catch (error) {
      if (generation !== simRequestGeneration.current) return;
      setNotice(`手机号保存失败：${error instanceof Error ? error.message : "unknown_error"}`);
    } finally {
      if (generation === simRequestGeneration.current) setSimLoading(false);
    }
  }

  async function deleteSimProfile(profile: SimProfile) {
    if (!simTarget || !window.confirm("删除这个设备的手机号映射？")) return;
    const generation = simRequestGeneration.current;
    setSimLoading(true);
    try {
      await adminRequest<void>(
        `/api/v1/admin/devices/${simTarget.id}/sim-profiles/${profile.slot_index}`,
        adminToken,
        { method: "DELETE" },
      );
      if (generation !== simRequestGeneration.current) return;
      setSimProfiles((current) =>
        current.filter((item) => item.slot_index !== profile.slot_index),
      );
      if (simEditingSlot === profile.slot_index) resetSimEditor();
      setNotice("设备手机号映射已删除");
    } catch (error) {
      if (generation !== simRequestGeneration.current) return;
      setNotice(`手机号删除失败：${error instanceof Error ? error.message : "unknown_error"}`);
    } finally {
      if (generation === simRequestGeneration.current) setSimLoading(false);
    }
  }

  async function runRetention() {
    setBusy(true);
    try {
      const result = await adminRequest<{ redacted_messages: number }>(
        "/api/v1/admin/retention/run",
        adminToken,
        { method: "POST" },
      );
      await loadAll(adminToken, `已清理 ${result.redacted_messages} 条过期正文`);
    } catch (error) {
      setNotice(`清理失败：${error instanceof Error ? error.message : "unknown_error"}`);
      setBusy(false);
    }
  }

  async function filterMessages() {
    const rawPhoneInput = messagePhone.trim();
    const phoneLooksNonNumeric = Boolean(rawPhoneInput) && /[^\d+\-\s]/.test(rawPhoneInput);
    if (!messagePhoneFilterKey && phoneLooksNonNumeric && messageKeyword.trim()) {
      setNotice("接收手机号只能填写数字手机号（支持 +86），搜索文字请填「正文关键词」；请清空接收手机号后再筛选");
      return;
    }
    const redirectedKeyword = !messagePhoneFilterKey && phoneLooksNonNumeric && !messageKeyword.trim()
      ? rawPhoneInput
      : null;
    const params = new URLSearchParams({ limit: "100", offset: "0" });
    const selectedPhone = messagePhoneOptions.find((option) => option.key === messagePhoneFilterKey);
    if (selectedPhone) {
      params.set("device_id", selectedPhone.deviceId);
      params.set("sim_slot", String(selectedPhone.slotIndex));
    } else if (rawPhoneInput && !phoneLooksNonNumeric) {
      params.set("phone_number", rawPhoneInput);
    }
    if (messageSender.trim()) params.set("sender", messageSender.trim());
    const effectiveKeyword = redirectedKeyword ?? messageKeyword.trim();
    if (effectiveKeyword) params.set("keyword", effectiveKeyword);
    if (messageDeviceId && !selectedPhone) params.set("device_id", messageDeviceId);
    if (messageReadStatus) params.set("read", messageReadStatus);
    if (redirectedKeyword !== null) {
      setMessageKeyword(redirectedKeyword);
      setMessagePhone("");
      setMessagePhoneFilterKey("");
    }
    setBusy(true);
    try {
      const filtered = await adminRequest<Message[]>(
        `/api/v1/admin/messages?${params.toString()}`,
        adminToken,
      );
      setMessages(filtered);
      setSelectedMessageIds(new Set());
      setNotice(
        redirectedKeyword !== null
          ? `「${redirectedKeyword}」不是手机号，已转入正文关键词筛选，命中 ${filtered.length} 条消息`
          : `已筛选 ${filtered.length} 条消息`,
      );
    } catch (error) {
      const msg = error instanceof Error ? error.message : "unknown_error";
      if (msg === "admin_auth_required") {
        disconnect();
        setNotice("登录已过期，请重新登录");
        return;
      }
      setNotice(`筛选失败：${msg}`);
    } finally {
      setBusy(false);
    }
  }

  async function resetMessageFilters() {
    setMessagePhone("");
    setMessagePhoneFilterKey("");
    setMessageSender("");
    setMessageKeyword("");
    setMessageDeviceId("");
    setMessageReadStatus("");
    setSelectedMessageIds(new Set());
    setBusy(true);
    try {
      const nextMessages = await adminRequest<Message[]>("/api/v1/admin/messages", adminToken);
      setMessages(nextMessages);
      setNotice("消息筛选已清除");
    } catch (error) {
      setNotice(`刷新失败：${error instanceof Error ? error.message : "unknown_error"}`);
    } finally {
      setBusy(false);
    }
  }

  async function setMessageRead(message: Message, read: boolean) {
    setBusy(true);
    try {
      const updated = await adminRequest<Message>(
        `/api/v1/admin/messages/${message.id}/${read ? "read" : "unread"}`,
        adminToken,
        { method: "POST" },
      );
      setMessages((current) => current.map((item) => (item.id === updated.id ? updated : item)));
      setNotice(read ? "消息已标为已读" : "消息已标为未读");
    } catch (error) {
      setNotice(`状态更新失败：${error instanceof Error ? error.message : "unknown_error"}`);
    } finally {
      setBusy(false);
    }
  }

  async function deleteMessage(message: Message) {
    if (!window.confirm("确定删除这条消息及其取码记录？")) return;
    setBusy(true);
    try {
      await adminRequest<void>(`/api/v1/admin/messages/${message.id}`, adminToken, { method: "DELETE" });
      setMessages((current) => current.filter((item) => item.id !== message.id));
      setSelectedMessageIds((current) => {
        const next = new Set(current);
        next.delete(message.id);
        return next;
      });
      setNotice("消息已删除");
    } catch (error) {
      setNotice(`删除失败：${error instanceof Error ? error.message : "unknown_error"}`);
    } finally {
      setBusy(false);
    }
  }

  async function deleteSelectedMessages() {
    const ids = [...selectedMessageIds];
    if (!ids.length) return;
    if (!window.confirm(`确定删除已选的 ${ids.length} 条消息及其取码记录？`)) return;
    setBusy(true);
    try {
      const result = await adminRequest<{ deleted: number }>("/api/v1/admin/messages/bulk-delete", adminToken, {
        method: "POST",
        body: JSON.stringify({ message_ids: ids }),
      });
      const selected = new Set(ids);
      setMessages((current) => current.filter((item) => !selected.has(item.id)));
      setSelectedMessageIds(new Set());
      setNotice(`已删除 ${result.deleted} 条消息`);
    } catch (error) {
      setNotice(`批量删除失败：${error instanceof Error ? error.message : "unknown_error"}`);
    } finally {
      setBusy(false);
    }
  }

  function toggleMessageSelection(messageId: string) {
    setSelectedMessageIds((current) => {
      const next = new Set(current);
      if (next.has(messageId)) next.delete(messageId);
      else next.add(messageId);
      return next;
    });
  }

  function toggleAllVisibleMessages() {
    setSelectedMessageIds((current) => {
      const next = new Set(current);
      const allSelected = messages.length > 0 && messages.every((message) => next.has(message.id));
      messages.forEach((message) => {
        if (allSelected) next.delete(message.id);
        else next.add(message.id);
      });
      return next;
    });
  }

  function openMessageSimMapping(message: Message) {
    const device = devices.find((item) => item.id === message.device_id);
    if (!device) {
      setNotice("消息关联设备不存在");
      return;
    }
    void openSimProfiles(device);
  }

  async function createApiClient() {
    setBusy(true);
    try {
      const result = await adminRequest<{ token: string }>("/api/v1/admin/api-clients", adminToken, {
        method: "POST",
      });
      setApiClientToken(result.token);
      setNotice("脚本 API 令牌已创建");
    } catch (error) {
      setNotice(`创建失败：${error instanceof Error ? error.message : "unknown_error"}`);
    } finally {
      setBusy(false);
    }
  }

  function disconnect() {
    sessionStorage.removeItem("relay-admin-token");
    setConnected(false);
    setDevices([]);
    setMessages([]);
    setCodes([]);
    setRuntimeInfo(null);
    setReleaseHistory([]);
    setLiveDeviceId("");
    setLiveSimSlot(null);
    setMessagePhoneOptions([]);
    setMessagePhoneFilterKey("");
    setMessagePhone("");
    setSelectedMessageIds(new Set());
    setBulkMessageMode(false);
    closeSimProfiles();
    setOneTimeSecret(null);
    setApiClientToken(null);
    setAdminPassword("");
    setEnrollmentQr(null);
    setManagerLoginQr(null);
    setShowAccountSettings(false);
    setNotice("已断开");
  }

  function selectTab(tab: Tab) {
    setActiveTab(tab);
    if (tab === "messages") {
      setLiveDeviceId("");
      setLiveSimSlot(null);
    }
  }

  return (
    <main className="app-shell">
      <header className="topbar">
        <div className="brand-block">
          <ShieldCheck aria-hidden="true" size={24} />
          <div>
            <strong>Relay Hub</strong>
            <span>运营控制台</span>
          </div>
        </div>
        {connected && (
          <div className="topbar-actions">
            <button className="secondary-button topbar-login-qr-button" onClick={() => void generateManagerLoginQr()} disabled={busy} title="生成 iOS / 手机管理端扫码登录二维码" aria-label="管理端登录码">
              <QrCode size={16} /> 管理端登录码
            </button>
            <button className="icon-button" onClick={() => setShowAccountSettings(true)} disabled={busy} title="账号设置" aria-label="账号设置">
              <Settings size={18} />
            </button>
            <button className="icon-button" onClick={() => void loadAll(adminToken)} disabled={busy} title="刷新数据" aria-label="刷新数据">
              <RefreshCw size={18} />
            </button>
            <button className="icon-button" onClick={disconnect} title="断开连接" aria-label="断开连接">
              <LogOut size={18} />
            </button>
          </div>
        )}
      </header>

      {!connected ? (
        <section className="connect-panel" aria-labelledby="connect-title">
          <div>
            <p className="eyebrow">ADMIN ACCESS</p>
            <h1 id="connect-title">连接管理接口</h1>
          </div>
          <div className="connect-login-grid">
            <div>
              <label htmlFor="admin-username">管理员用户名</label>
              <input
                id="admin-username"
                value={adminUsername}
                onChange={(event) => setAdminUsername(event.target.value)}
                autoComplete="username"
              />
            </div>
            <div>
              <label htmlFor="admin-password">管理员密码</label>
              <input
                id="admin-password"
                type="password"
                value={adminPassword}
                onChange={(event) => setAdminPassword(event.target.value)}
                autoComplete="current-password"
                onKeyDown={(event) => {
                  if (event.key === "Enter") void loginAdmin();
                }}
              />
            </div>
          </div>
          <button className="primary-button login-button" onClick={() => void loginAdmin()} disabled={busy || !adminUsername.trim() || !adminPassword}>
            登录
          </button>
          <p role="status" className="status-line">{notice}</p>
        </section>
      ) : (
        <>
          <div className="workspace-heading">
            <div>
              <p className="eyebrow">OPERATIONS</p>
              <h1>消息中转</h1>
            </div>
            <p role="status" className="status-line">{busy ? "处理中" : notice}</p>
          </div>

          <nav className="tabs" role="tablist" aria-label="管理视图">
            {tabs.map((tab) => {
              const Icon = tab.icon;
              return (
                <button
                  key={tab.id}
                  role="tab"
                  aria-selected={activeTab === tab.id}
                  className={activeTab === tab.id ? "tab active" : "tab"}
                  onClick={() => selectTab(tab.id)}
                >
                  <Icon size={17} />
                  {tab.label}
                </button>
              );
            })}
          </nav>

          {oneTimeSecret && (
            <section className="credential-banner" aria-live="polite">
              <KeyRound size={20} aria-hidden="true" />
              <div>
                <strong>{oneTimeSecretLabel}</strong>
                <code>{oneTimeSecret}</code>
                {oneTimeSecretClient === "ios_webmessage" && <p className="credential-help">手机只需平台地址和本设备 Token；配置文件含凭据，请妥善保管。仅安装插件不会自动启用。</p>}
              </div>
              {oneTimeSecretClient === "ios_webmessage" && <button className="secondary-button" onClick={downloadIosConfiguration}>下载 WebMessage 配置</button>}
              <button className="icon-button" onClick={() => void navigator.clipboard?.writeText(oneTimeSecret)} title="复制凭据" aria-label="复制凭据">
                <Copy size={18} />
              </button>
              <button className="icon-button" onClick={() => setOneTimeSecret(null)} title="关闭" aria-label="关闭凭据">
                <X size={18} />
              </button>
            </section>
          )}

          {activeTab === "overview" && (
            <section aria-labelledby="overview-title">
              <div className="section-heading">
                <h2 id="overview-title">运行概况</h2>
                <button className="secondary-button" onClick={() => void runRetention()} disabled={busy}>
                  <Database size={17} /> 执行保留清理
                </button>
              </div>
              <div className="stats-grid">
                <Stat label="在线设备" value={onlineDevices} tone="green" />
                <Stat label="已接收消息" value={messages.length} tone="blue" />
                <Stat label="可领取取码" value={availableCodes} tone="amber" />
              </div>
              {runtimeInfo && <RuntimePanel runtime={runtimeInfo} devices={devices} baseUrl="" />}
              <div className="section-heading compact">
                <h2>接口凭据</h2>
                <div className="section-heading-actions">
                  <button className="secondary-button" onClick={() => setShowApiDoc(true)}>
                    <BookOpen size={17} /> API 调用说明
                  </button>
                  <button className="secondary-button" onClick={() => void createApiClient()} disabled={busy}>
                    <Plus size={17} /> 新建脚本令牌
                  </button>
                </div>
              </div>
              <p className="credential-help">
                脚本 API 令牌用于外部脚本调用取码接口；不用于设备上报，也不能填入手机模块。
              </p>
              {apiClientToken && (
                <div className="api-token-card" aria-label="脚本 API 令牌">
                  <div className="api-token-card-heading">
                    <strong>脚本 API 令牌</strong>
                    <span>长期有效，直到你停用或重新创建</span>
                  </div>
                  <div className="api-token-value">
                    <code>{apiClientToken}</code>
                    <button className="icon-button" onClick={() => void navigator.clipboard?.writeText(apiClientToken)} title="复制脚本 API 令牌" aria-label="复制脚本 API 令牌">
                      <Copy size={18} />
                    </button>
                  </div>
                  <p className="credential-help">服务端已加密保存，刷新页面或重启服务后仍可显示。旧令牌若未加密保存，需要重新创建。</p>
                </div>
              )}
              <div className="api-contract" aria-label="脚本 API 地址和调用方式">
                <div className="api-contract-heading">
                  <strong>脚本 API 地址</strong>
                  <code>{window.location.origin}</code>
                </div>
                <p>只用于外部脚本取码；设备上报仍由手机模块使用设备鉴权密钥完成。</p>
                <p className="credential-help">手机号填写规则：脚本传中国大陆 11 位手机号即可，例如 <code>13800138000</code>；平台内部会统一保存为 <code>+8613800138000</code>，三种写法可互相匹配。</p>
                <p className="credential-help">匹配规则（<code>phone_number</code> 手机号必填）：平台先精确匹配已识别号码的短信；精确池为空时（如模式三「未设置」），自动用手机号反查<strong>绑定了该号码的设备</strong>，取这台设备最新一条验证码推给脚本。</p>
                <div className="api-contract-row">
                  <code>{window.location.origin}/api/v1/otp/claim.txt?phone_number=%2B8613800138000</code>
                  <span>返回纯文本取码</span>
                </div>
                <div className="api-contract-row">
                  <code>{window.location.origin}/api/v1/otp/claim</code>
                  <span>返回 JSON 取码</span>
                </div>
                <div className="api-contract-row">
                  <code>{window.location.origin.replace(/^http/, "ws")}/api/v1/ws/otp</code>
                  <span>WebSocket 实时取码</span>
                </div>
                <code className="api-contract-header">Authorization: Bearer {apiClientToken ?? "&lt;脚本 API 令牌&gt;"}</code>
                <code className="api-contract-header">POST JSON: {'{"phone_number":"+8613800138000","sender":"1069","keyword":"验证码"}'}</code>
                <code className="api-contract-header">GET 纯文本（带发件人筛选）: {window.location.origin}/api/v1/otp/claim.txt?phone_number=%2B8613800138000&sender=1069</code>
                <p className="api-contract-example">
                  合宙 724 等外部脚本优先连接 WebSocket 等待推送；服务端只推送订阅手机号的新取码事件，不发送短信正文。WS 成功投递后平台自动消耗，无需回调，也不要再用 Claim 确认同一码。脚本 API 令牌只用于 WebSocket 鉴权和断线后的 HTTP Claim 补取；没有新码时 Claim 返回 404，不会返回已领取或已过期记录。
                </p>
              </div>
              <ReleaseHistoryPanel releases={releaseHistory} />
            </section>
          )}

          {activeTab === "devices" && (
            <section aria-labelledby="devices-title">
              <div className="section-heading">
                <div>
                  <h2 id="devices-title">设备</h2>
                  <span className="section-count">{devices.length} 条记录</span>
                </div>
                <div className="section-heading-actions">
                  <button className="secondary-button" onClick={() => setShowTutorial(true)}>
                    <BookOpen size={17} /> 演示教程
                  </button>
                  <button className="primary-button" onClick={() => setShowCreate(true)}>
                    <Plus size={17} /> 添加设备
                  </button>
                </div>
              </div>
              <DataTable headers={["名称", "客户端", "鉴权", "状态", "运行信息", "告警", "最近活动", "操作"]} empty="没有已注册设备">
                {devices.map((device) => (
                  <tr key={device.id}>
                    <td><strong>{device.name}</strong><small>{device.id}</small></td>
                    <td>{clientLabels[device.client_type]}</td>
                    <td><code>{authLabels[device.auth_kind]}</code></td>
                    <td>
                      <StatusBadge status={device.active ? "active" : "revoked"} />
                      {device.active && <span className={device.online ? "device-online" : "device-offline"}>{device.online ? "在线" : "离线"}</span>}
                    </td>
                    <td>
                      <strong>{device.client_version ?? "未上报版本"}</strong>
                      <small>{device.client_mode ?? clientLabels[device.client_type]}</small>
                      {device.client_instance_id && <code>{device.client_instance_id}</code>}
                    </td>
                    <td className="device-warning-cell">
                      {device.credential_reuse_warning && <span className="runtime-warning">凭据多实例</span>}
                      {device.duplicate_collection_warning && <span className="runtime-warning">重复采集</span>}
                      {!device.credential_reuse_warning && !device.duplicate_collection_warning && <span>无</span>}
                    </td>
                    <td>{formatTime(device.last_seen_at)}</td>
                    <td className="row-actions">
                      {(device.client_type === "android_app" || device.client_type === "root_module") && device.active && (
                        <button className="icon-button qr-action" onClick={() => void generateEnrollmentQr(device)} disabled={busy} title="生成扫码配置" aria-label={`生成扫码配置 ${device.name}`}>
                          <Radio size={17} />
                          <span>二维码</span>
                        </button>
                      )}
                      {device.client_type !== "air724" && (
                        <button className="icon-button" onClick={() => void openSimProfiles(device)} disabled={busy} title="设备手机号" aria-label={`设备手机号 ${device.name}`}>
                          <CreditCard size={17} />
                        </button>
                      )}
                      <button className="icon-button" onClick={() => void rotateCredential(device)} disabled={!device.active || busy} title="轮换凭据" aria-label={`轮换 ${device.name}`}>
                        <RotateCw size={17} />
                      </button>
                      <button className="icon-button danger" onClick={() => void revokeDevice(device)} disabled={!device.active || busy} title="撤销设备" aria-label={`撤销 ${device.name}`}>
                        <Ban size={17} />
                      </button>
                      {!device.active && (
                        <>
                          <button className="icon-button" onClick={() => void restoreDevice(device)} disabled={busy} title="恢复设备" aria-label={`恢复 ${device.name}`}>
                            <Undo2 size={17} />
                          </button>
                          <button className="icon-button danger" onClick={() => openPurgeDialog(device)} disabled={busy} title="永久删除" aria-label={`永久删除 ${device.name}`}>
                            <Trash2 size={17} />
                          </button>
                        </>
                      )}
                    </td>
                  </tr>
                ))}
              </DataTable>
            </section>
          )}

          {activeTab === "messages" && (
            <section aria-labelledby="messages-title">
              <div className="section-heading"><div><h2 id="messages-title">消息</h2><span className="section-count">{messages.length} 条记录</span></div></div>
              <LiveMessagePanel
                baseUrl=""
                token={adminToken}
                devices={devices}
                selectedDeviceId={liveDeviceId}
                selectedSimSlot={liveSimSlot}
                onDeviceChange={setLiveDeviceId}
                onSimSlotChange={setLiveSimSlot}
                onUnauthorized={disconnect}
              />
              <div className="message-filters">
                <label>
                  <span>接收手机号</span>
                  <input
                    value={messagePhone}
                    placeholder="填写数字手机号；搜文字请用右侧正文关键词"
                    onChange={(event) => {
                      setMessagePhoneFilterKey("");
                      setMessagePhone(event.target.value);
                    }}
                    autoComplete="off"
                  />
                </label>
                <label>
                  <span>选择已绑定手机号</span>
                  <select
                    value={messagePhoneFilterKey}
                    onChange={(event) => {
                      const key = event.target.value;
                      const option = messagePhoneOptions.find((item) => item.key === key);
                      setMessagePhoneFilterKey(key);
                      setMessagePhone(option?.phoneNumberMasked ?? "");
                    }}
                  >
                    <option value="">手动输入或不限定</option>
                    {visibleMessagePhoneOptions.map((option) => (
                      <option key={option.key} value={option.key}>{option.label}</option>
                    ))}
                  </select>
                </label>
                <label>
                  <span>发送方</span>
                  <input value={messageSender} onChange={(event) => setMessageSender(event.target.value)} autoComplete="off" />
                </label>
                <label>
                  <span>正文关键词</span>
                  <input value={messageKeyword} placeholder="搜索短信内容，如：驿站、取件码、123" onChange={(event) => setMessageKeyword(event.target.value)} autoComplete="off" />
                </label>
                <label>
                  <span>设备筛选</span>
                  <select
                    value={messageDeviceId}
                    onChange={(event) => {
                      const deviceId = event.target.value;
                      setMessageDeviceId(deviceId);
                      if (messagePhoneFilterKey) {
                        const selected = messagePhoneOptions.find((option) => option.key === messagePhoneFilterKey);
                        if (selected && selected.deviceId !== deviceId) {
                          setMessagePhoneFilterKey("");
                          setMessagePhone("");
                        }
                      }
                    }}
                  >
                    <option value="">全部设备</option>
                    {devices.map((device) => <option key={device.id} value={device.id}>{device.name}</option>)}
                  </select>
                </label>
                <label>
                  <span>已读状态</span>
                  <select value={messageReadStatus} onChange={(event) => setMessageReadStatus(event.target.value)}>
                    <option value="">全部</option>
                    <option value="false">未读</option>
                    <option value="true">已读</option>
                  </select>
                </label>
                <div className="message-filter-actions">
                  <button className="primary-button" onClick={() => void filterMessages()} disabled={busy} aria-label="筛选消息">
                    <Search size={17} /> 筛选
                  </button>
                  <button className="secondary-button" onClick={() => void resetMessageFilters()} disabled={busy} aria-label="清除消息筛选">
                    <X size={17} /> 清除
                  </button>
                </div>
              </div>
              <div className="bulk-message-toolbar">
                <button className="secondary-button" onClick={() => setBulkMessageMode((current) => !current)} disabled={busy}>
                  {bulkMessageMode ? "退出批量操作" : "批量操作"}
                </button>
                {bulkMessageMode && (
                  <>
                    <button className="secondary-button" onClick={toggleAllVisibleMessages} disabled={busy || messages.length === 0}>
                      {messages.length > 0 && messages.every((message) => selectedMessageIds.has(message.id)) ? "取消全选" : "全选"}
                    </button>
                    <span className="bulk-message-count">已选 {selectedMessageIds.size} 条</span>
                    <button className="danger-button" onClick={() => void deleteSelectedMessages()} disabled={busy || selectedMessageIds.size === 0}>
                      <Trash2 size={17} /> 批量删除
                    </button>
                  </>
                )}
              </div>
              <DataTable headers={[...(bulkMessageMode ? ["选择"] : []), "短信时间", "接收时间", "来源设备", "接收号码", "发送方", "内容", "状态", "操作"]} empty="暂无消息">
                {messages.map((message) => (
                  <tr key={message.id}>
                    {bulkMessageMode && (
                      <td>
                        <input
                          type="checkbox"
                          checked={selectedMessageIds.has(message.id)}
                          onChange={() => toggleMessageSelection(message.id)}
                          aria-label={`选择消息 ${message.id}`}
                        />
                      </td>
                    )}
                    <td>{formatTime(message.message_date ?? message.received_at)}</td>
                    <td>{formatTime(message.received_at)}</td>
                    <td>
                      {(() => {
                        const sourceDevice = deviceById.get(message.device_id);
                        const isRoot = sourceDevice?.client_type === "root_module" || message.source === "root_module";
                        const kind = isRoot ? "Root模块" : message.source === "android_app" ? "App" : (message.source || "设备");
                        return (
                          <>
                            <div>{sourceDevice ? sourceDevice.name : `${message.device_id.slice(0, 8)}…`}</div>
                            <small className="muted" title={`来源设备 ID：${message.device_id}`}>{kind}</small>
                          </>
                        );
                      })()}
                    </td>
                    <td><code>{message.receiving_phone_masked ?? "未设置"}</code></td>
                    <td>{message.sender}</td>
                    <td className="message-body">{message.body ?? "已按保留策略清理"}</td>
                    <td className="message-statuses">
                      {/* 取码状态与阅读状态是两个独立维度。旧实现把两者合并进一个
                          徽章，“取码可用”的消息只因未读就显示成“未读”，被误读成取码失效。 */}
                      {message.otp_status ? <CodeStatusBadge status={message.otp_status} /> : null}
                      <StatusBadge status={message.read_at ? "read" : "unread"} />
                    </td>
                    <td className="row-actions">
                      {message.receiving_identity_status !== "resolved" && (
                        <button className="icon-button" onClick={() => openMessageSimMapping(message)} disabled={busy} title="设置接收手机号" aria-label={`设置 ${message.id} 的接收手机号`}>
                          <CreditCard size={17} />
                        </button>
                      )}
                      <button className="icon-button" onClick={() => void setMessageRead(message, !message.read_at)} disabled={busy} title={message.read_at ? "标为未读" : "标为已读"} aria-label={`标记 ${message.id} 为${message.read_at ? "未读" : "已读"}`}>
                        {message.read_at ? <Mail size={17} /> : <MailOpen size={17} />}
                      </button>
                      <button className="icon-button danger" onClick={() => void deleteMessage(message)} disabled={busy} title="删除消息" aria-label={`删除消息 ${message.id}`}>
                        <Trash2 size={17} />
                      </button>
                    </td>
                  </tr>
                ))}
              </DataTable>
            </section>
          )}

          {activeTab === "codes" && (
            <section aria-labelledby="codes-title">
              <div className="section-heading"><div><h2 id="codes-title">取码记录</h2><span className="section-count">{codes.length} 条记录，{availableCodes} 条待领取</span></div></div>
              <p className="section-note">
                WebSocket 成功投递或 HTTP Claim 成功后，平台自动标记“已领取（已消耗）”，无需脚本回调。同一条验证码只交付一个领取端；没有匹配订阅或发送失败不记为已领取。列表每 2 秒自动同步。“已领取”仅表示平台已交付，与短信已读、第三方提交结果无关。
              </p>
              <DataTable headers={["状态", "来源短信", "过期时间", "取码记录 ID", "来源消息 ID"]} empty="暂无取码记录">
                {codes.map((code) => (
                  <tr key={code.id}>
                    <td><CodeStatusBadge status={code.status} /></td>
                    <td>
                      <div>{code.sender ?? "—"}</div>
                      <small className="muted">{code.body_preview ? `${code.body_preview}${code.body_preview.length >= 40 ? "…" : ""}` : "—"}</small>
                    </td>
                    <td>
                      <div>{formatTime(code.expires_at)}</div>
                      {code.claimed_at ? <small className="muted">领取于 {formatTime(code.claimed_at)}</small> : null}
                    </td>
                    <td><code>{code.id}</code></td>
                    <td><code>{code.message_id}</code></td>
                  </tr>
                ))}
              </DataTable>
            </section>
          )}
          {activeTab === "voice" && (
            <VoiceOtpPanel token={adminToken} devices={devices} />
          )}
          {activeTab === "forwarding" && (
            <ForwardingPanel token={adminToken} />
          )}
          {activeTab === "commands" && (
            <DeviceCommandsPanel token={adminToken} devices={devices} />
          )}
        </>
      )}

      {showCreate && (
        <div className="modal-backdrop" role="presentation" onMouseDown={() => setShowCreate(false)}>
          <section className="modal" role="dialog" aria-modal="true" aria-labelledby="create-device-title" onMouseDown={(event) => event.stopPropagation()}>
            <div className="section-heading compact">
              <h2 id="create-device-title">添加设备</h2>
              <button className="icon-button" onClick={() => setShowCreate(false)} title="关闭" aria-label="关闭窗口"><X size={18} /></button>
            </div>
            <label htmlFor="device-name">设备名称</label>
            <input id="device-name" value={deviceName} onChange={(event) => setDeviceName(event.target.value)} autoFocus />
            <label htmlFor="client-type">客户端</label>
            <select id="client-type" value={clientType} onChange={(event) => setClientType(event.target.value as Device["client_type"])}>
              {clientOptions.map((option) => (
                <option key={option.value} value={option.value}>{option.label}</option>
              ))}
            </select>
            <div className="modal-actions">
              <button className="secondary-button" onClick={() => setShowCreate(false)}>取消</button>
              <button className="primary-button" onClick={() => void createDevice()} disabled={busy}>创建设备</button>
            </div>
          </section>
        </div>
      )}

      {enrollmentQr && (
        <div className="modal-backdrop" role="presentation" onMouseDown={() => setEnrollmentQr(null)}>
          <section className="modal enrollment-qr-modal" role="dialog" aria-modal="true" aria-labelledby="enrollment-qr-title" onMouseDown={(event) => event.stopPropagation()}>
            <div className="section-heading compact">
              <h2 id="enrollment-qr-title">扫码配置设备</h2>
              <button className="icon-button" onClick={() => setEnrollmentQr(null)} title="关闭" aria-label="关闭扫码配置窗口"><X size={18} /></button>
            </div>
            <p className="credential-help">设备：{enrollmentQr.device.name}。Android 采集端请点击“扫描后台二维码自动配置”；Root 模块请按模块说明导入扫码内容完成接入。</p>
            <img className="enrollment-qr-image" src={enrollmentQr.dataUrl} alt={`${enrollmentQr.device.name}设备配置二维码`} />
            <p className="enrollment-qr-expiry">二维码仅有效 {Math.round(enrollmentQr.ttl_seconds / 60)} 分钟，且只能成功兑换一次；二维码中不包含长期 HMAC 密钥。</p>
            <details>
              <summary>查看扫码内容（排查网络时使用）</summary>
              <code className="enrollment-qr-text">{enrollmentQr.qr_text}</code>
            </details>
            <div className="modal-actions">
              <button className="secondary-button" onClick={() => void navigator.clipboard?.writeText(enrollmentQr.qr_text)}><Copy size={17} /> 复制扫码内容</button>
              <button className="primary-button" onClick={() => setEnrollmentQr(null)}>完成</button>
            </div>
          </section>
        </div>
      )}

      {managerLoginQr && (
        <div className="modal-backdrop" role="presentation" onMouseDown={() => setManagerLoginQr(null)}>
          <section className="modal enrollment-qr-modal" role="dialog" aria-modal="true" aria-labelledby="manager-login-qr-title" onMouseDown={(event) => event.stopPropagation()}>
            <div className="section-heading compact">
              <h2 id="manager-login-qr-title">管理端登录码</h2>
              <button className="icon-button" onClick={() => setManagerLoginQr(null)} title="关闭" aria-label="关闭管理端登录码窗口"><X size={18} /></button>
            </div>
            <p className="credential-help">
              用 iOS 管理端 App 登录页「平台地址」右侧的二维码图标扫描此码，会自动填入平台地址并直接登录，无需输入账号密码。
            </p>
            <img className="enrollment-qr-image" src={managerLoginQr.dataUrl} alt="管理端登录二维码" />
            <p className="enrollment-qr-expiry">
              二维码仅有效 {Math.round(managerLoginQr.ttl_seconds / 60)} 分钟，且只能成功兑换一次；不包含管理员密码或长期密钥。扫码登录后手机端会话有效期为 30 天。
            </p>
            <p className="enrollment-qr-expiry">
              本次填入的平台地址：<strong>{managerLoginQr.url}</strong>
            </p>
            {/localhost|127\.0\.0\.1/.test(managerLoginQr.url) && (
              <p className="credential-help" style={{ color: "#b91c1c" }}>
                注意：当前地址含 localhost / 127.0.0.1，手机扫码后无法访问本机回环地址！请改用公网域名或局域网 IP 打开后台后再生成。
              </p>
            )}
            <details>
              <summary>查看扫码内容（排查网络时使用）</summary>
              <code className="enrollment-qr-text">{managerLoginQr.qr_text}</code>
            </details>
            <div className="modal-actions">
              <button className="secondary-button" onClick={() => void navigator.clipboard?.writeText(managerLoginQr.qr_text)}><Copy size={17} /> 复制内容</button>
              <button className="secondary-button" onClick={() => void generateManagerLoginQr()} disabled={busy}><RefreshCw size={16} /> 重新生成</button>
              <button className="primary-button" onClick={() => setManagerLoginQr(null)}>完成</button>
            </div>
          </section>
        </div>
      )}

      {showTutorial && <DeviceTutorial onClose={() => setShowTutorial(false)} releases={releaseHistory} />}
      {showApiDoc && <ApiDocModal onClose={() => setShowApiDoc(false)} />}

      {showAccountSettings && (
        <div className="modal-backdrop" role="presentation" onMouseDown={() => setShowAccountSettings(false)}>
          <section className="modal" role="dialog" aria-modal="true" aria-labelledby="account-settings-title" onMouseDown={(event) => event.stopPropagation()}>
            <div className="section-heading compact">
              <h2 id="account-settings-title">管理员账号设置</h2>
              <button className="icon-button" onClick={() => setShowAccountSettings(false)} title="关闭" aria-label="关闭账号设置"><X size={18} /></button>
            </div>
            <p className="credential-help">修改后当前会话会自动更新，旧会话立即失效。</p>
            <label htmlFor="account-current-password">当前密码</label>
            <input id="account-current-password" type="password" value={accountCurrentPassword} onChange={(event) => setAccountCurrentPassword(event.target.value)} autoComplete="current-password" autoFocus />
            <label htmlFor="account-username">新用户名（可选）</label>
            <input id="account-username" value={accountUsername} onChange={(event) => setAccountUsername(event.target.value)} autoComplete="username" />
            <label htmlFor="account-password">新密码（可选，至少 12 位）</label>
            <input id="account-password" type="password" value={accountPassword} onChange={(event) => setAccountPassword(event.target.value)} autoComplete="new-password" />
            <label htmlFor="account-password-confirm">确认新密码</label>
            <input id="account-password-confirm" type="password" value={accountPasswordConfirm} onChange={(event) => setAccountPasswordConfirm(event.target.value)} autoComplete="new-password" />
            <div className="modal-actions">
              <button className="secondary-button" onClick={() => setShowAccountSettings(false)}>取消</button>
              <button className="primary-button" onClick={() => void updateAdminAccount()} disabled={busy}>保存设置</button>
            </div>
          </section>
        </div>
      )}

      {purgeTarget && (
        <div className="modal-backdrop" role="presentation" onMouseDown={closePurgeDialog}>
          <section className="modal" role="dialog" aria-modal="true" aria-labelledby="purge-device-title" onMouseDown={(event) => event.stopPropagation()}>
            <div className="section-heading compact">
              <h2 id="purge-device-title">永久删除设备</h2>
              <button className="icon-button" onClick={closePurgeDialog} title="关闭" aria-label="关闭永久删除窗口"><X size={18} /></button>
            </div>
            <p className="destructive-note">设备、关联消息和取码记录将被永久删除。</p>
            <label htmlFor="purge-confirmation">输入设备名称以确认</label>
            <div className="confirm-name-row">
              <input
                id="purge-confirmation"
                value={purgeConfirmation}
                onChange={(event) => setPurgeConfirmation(event.target.value)}
                autoComplete="off"
                autoFocus
              />
              <button
                type="button"
                className="secondary-button"
                onClick={() => setPurgeConfirmation(purgeTarget.name)}
              >
                <Copy size={17} /> 自动填入当前设备名称
              </button>
            </div>
            <div className="modal-actions">
              <button className="secondary-button" onClick={closePurgeDialog}>取消</button>
              <button
                className="danger-button"
                onClick={() => void purgeDevice()}
                disabled={busy || purgeConfirmation !== purgeTarget.name}
              >
                确认永久删除
              </button>
            </div>
          </section>
        </div>
      )}

      {simTarget && (
        <div className="modal-backdrop" role="presentation" onMouseDown={closeSimProfiles}>
          <section className="modal sim-modal" role="dialog" aria-modal="true" aria-labelledby="sim-profile-title" onMouseDown={(event) => event.stopPropagation()}>
            <div className="section-heading compact">
              <div>
                <h2 id="sim-profile-title">{simTarget.name} 手机号</h2>
                <span className="section-count">只保存接收手机号</span>
              </div>
              <button className="icon-button" onClick={closeSimProfiles} title="关闭" aria-label="关闭设备手机号窗口"><X size={18} /></button>
            </div>

            <div className="sim-toolbar">
              <button className="secondary-button" onClick={createSimProfile} disabled={simLoading}>
                <Plus size={17} /> 设置手机号
              </button>
            </div>

            {simLoading && simProfiles.length === 0 ? (
              <p className="empty-state">正在加载设备手机号</p>
            ) : (
              <DataTable headers={["SIM", "手机号", "运营商 / 来源", "操作"]} empty="尚未检测到设备 SIM">
                {simProfiles.map((profile) => (
                  <tr key={profile.slot_index}>
                    <td>
                      <strong>SIM {profile.slot_index + 1}</strong>
                      <small>
                        {profile.subscription_id === null
                          ? "Subscription 未识别"
                          : `Subscription ${profile.subscription_id}`}
                      </small>
                    </td>
                    <td><code>{profile.phone_number_masked ?? "未设置"}</code></td>
                    <td>
                      <div>{profile.carrier_name ?? "—"}</div>
                      <small className="muted">{profile.source === "manual" ? "手动绑定" : "自动识别"}</small>
                    </td>
                    <td className="row-actions">
                      <button className="icon-button" onClick={() => editSimProfile(profile)} disabled={simLoading} title="编辑手机号" aria-label={`编辑 SIM ${profile.slot_index + 1} 手机号`}>
                        <Pencil size={17} />
                      </button>
                      <button className="icon-button danger" onClick={() => void deleteSimProfile(profile)} disabled={simLoading} title="删除手机号" aria-label={`删除 SIM ${profile.slot_index + 1} 手机号`}>
                        <Trash2 size={17} />
                      </button>
                    </td>
                  </tr>
                ))}
              </DataTable>
            )}
            <p className="section-note" style={{ marginTop: 10 }}>
              说明：手机号与 SIM 档案按「来源设备」独立保存——同一台手机若同时跑了 Root 模块和安卓 App，会对应两条不同的设备记录，互不同步。
              采集端 App 会在首次配置及检测到卡槽或号码变化时自动上报 SIM；若设备在线但仍无 SIM 或号码为空，通常是 MIUI「获取手机信息 / 隐私保护（返回空数据）」未允许，
              可在手机 App 的「SIM 号码权限」里一键跳转开启。手动绑定手机号后，该设备历史「未设置」的短信会自动按卡槽补算。
            </p>

            {simEditorOpen && (
              <div className="sim-editor" aria-label={simEditingSlot === null ? "设置设备手机号" : "编辑设备手机号"}>
                <div className="section-heading compact">
                  <h3>
                    {simEditingSlot === null
                      ? `设置 SIM ${Number(simSlot) + 1} 手机号`
                      : `编辑 SIM ${simEditingSlot + 1} 手机号`}
                  </h3>
                  <button className="icon-button" onClick={resetSimEditor} title="关闭编辑" aria-label="关闭 SIM 编辑"><X size={17} /></button>
                </div>
                <div className="sim-form-grid">
                  <div className="sim-phone-field">
                    <label htmlFor="sim-phone">{simEditingSlot === null ? "设备手机号" : "手机号（留空保持不变）"}</label>
                    <input id="sim-phone" type="password" value={simPhoneNumber} onChange={(event) => setSimPhoneNumber(event.target.value)} disabled={simClearPhone} autoComplete="off" />
                    {simEditingSlot !== null && simProfiles.find((profile) => profile.slot_index === simEditingSlot)?.phone_number_masked && (
                      <span className="sim-current-phone">当前：{simProfiles.find((profile) => profile.slot_index === simEditingSlot)?.phone_number_masked}</span>
                    )}
                  </div>
                </div>
                {simEditingSlot !== null && simProfiles.find((profile) => profile.slot_index === simEditingSlot)?.phone_number_masked && (
                  <label className="checkbox-row">
                    <input type="checkbox" checked={simClearPhone} onChange={(event) => setSimClearPhone(event.target.checked)} />
                    清空现有手机号
                  </label>
                )}
                <div className="modal-actions">
                  <button className="secondary-button" onClick={resetSimEditor}>取消</button>
                  <button className="primary-button" onClick={() => void saveSimProfile()} disabled={simLoading}>保存映射</button>
                </div>
              </div>
            )}
          </section>
        </div>
      )}
    </main>
  );
}

function Stat({ label, value, tone }: { label: string; value: number; tone: "green" | "blue" | "amber" }) {
  return <article className={`stat ${tone}`}><span>{label}</span><strong>{value}</strong></article>;
}

/** 取码交付状态与短信阅读状态相互独立。 */
function CodeStatusBadge({ status }: { status: "available" | "delivering" | "claimed" | "expired" }) {
  const labels: Record<string, string> = {
    available: "待领取",
    delivering: "投递中",
    claimed: "已领取（已消耗）",
    expired: "已过期",
  };
  return <span className={`status-badge ${status}`}>{labels[status] ?? status}</span>;
}

function StatusBadge({ status }: { status: string }) {
  const labels: Record<string, string> = {
    active: "启用",
    revoked: "已撤销",
    stored: "已保存",
    redacted: "已清理",
    available: "可用",
    claimed: "已领取",
    resolved: "已解析",
    unresolved: "未解析",
    conflict: "映射冲突",
    read: "已读",
    unread: "未读",
    expired: "已过期",
  };
  return <span className={`status-badge ${status}`}>{labels[status] ?? status}</span>;
}

function DataTable({ headers, empty, children }: { headers: string[]; empty: string; children: React.ReactNode }) {
  const rows = Array.isArray(children) ? children.length : children ? 1 : 0;
  return (
    <div className="table-wrap">
      <table>
        <thead><tr>{headers.map((header) => <th key={header}>{header}</th>)}</tr></thead>
        <tbody>{rows ? children : <tr><td className="empty-state" colSpan={headers.length}>{empty}</td></tr>}</tbody>
      </table>
    </div>
  );
}

function DeviceTutorial({ onClose, releases }: { onClose: () => void; releases: ReleaseEntry[] }) {
  const [tutorialTab, setTutorialTab] = useState<"androidApp" | "androidRoot" | "ios" | "iosWebMessage" | "iosVe" | "air724">("androidApp");
  const latestAndroid = latestRelease(releases, "android");
  const latestRoot = latestRelease(releases, "root");
  return (
    <div className="modal-backdrop" role="presentation" onMouseDown={onClose}>
      <section className="modal tutorial-modal" role="dialog" aria-modal="true" aria-labelledby="device-tutorial-title" onMouseDown={(event) => event.stopPropagation()}>
        <div className="section-heading compact">
          <div>
            <h2 id="device-tutorial-title">设备接入演示教程</h2>
            <span className="section-count">Android、iOS 12 WebMessage、快捷指令、Ve 与合宙 724 接入</span>
          </div>
          <button className="icon-button" onClick={onClose} title="关闭教程" aria-label="关闭设备教程窗口"><X size={18} /></button>
        </div>
        <div className="tutorial-tabs" role="tablist" aria-label="设备教程类型">
          <button role="tab" aria-selected={tutorialTab === "androidApp"} className={tutorialTab === "androidApp" ? "tutorial-tab active" : "tutorial-tab"} onClick={() => setTutorialTab("androidApp")}><Smartphone size={16} /> Android 应用</button>
          <button role="tab" aria-selected={tutorialTab === "androidRoot"} className={tutorialTab === "androidRoot" ? "tutorial-tab active" : "tutorial-tab"} onClick={() => setTutorialTab("androidRoot")}><Smartphone size={16} /> Android Root 模块</button>
          <button role="tab" aria-selected={tutorialTab === "ios"} className={tutorialTab === "ios" ? "tutorial-tab active" : "tutorial-tab"} onClick={() => setTutorialTab("ios")}><Smartphone size={16} /> iPhone 快捷指令</button>
          <button role="tab" aria-selected={tutorialTab === "iosWebMessage"} className={tutorialTab === "iosWebMessage" ? "tutorial-tab active" : "tutorial-tab"} onClick={() => setTutorialTab("iosWebMessage")}><ShieldCheck size={16} /> iOS 12 WebMessage</button>
          <button role="tab" aria-selected={tutorialTab === "iosVe"} className={tutorialTab === "iosVe" ? "tutorial-tab active" : "tutorial-tab"} onClick={() => setTutorialTab("iosVe")}><ShieldCheck size={16} /> iOS Ve 通知 Hook</button>
          <button role="tab" aria-selected={tutorialTab === "air724"} className={tutorialTab === "air724" ? "tutorial-tab active" : "tutorial-tab"} onClick={() => setTutorialTab("air724")}><Radio size={16} /> 合宙 724 取码</button>
        </div>
        {tutorialTab === "androidApp" ? <AndroidAppTutorial latest={latestAndroid} /> : tutorialTab === "androidRoot" ? <AndroidRootTutorial latest={latestRoot} /> : tutorialTab === "ios" ? <IosTutorial /> : tutorialTab === "iosWebMessage" ? <IosWebMessageTutorial /> : tutorialTab === "iosVe" ? <IosVeTutorial /> : <Air724Tutorial />}
        <div className="modal-actions"><button className="secondary-button" onClick={onClose}>关闭</button></div>
      </section>
    </div>
  );
}

function ApiTutorial() {
  const wsUrl = window.location.origin.replace(/^http/, "ws");
  return (
    <div className="tutorial-content">
      <p className="tutorial-lead">脚本取码只用两个接口：WebSocket（/ws/otp）负责实时推送新验证码，HTTP Claim（/otp/claim、/otp/claim.txt）用于断线补取或主动领取最新一条并立即消耗。两者共用同一个脚本 API 令牌。</p>
      <p className="tutorial-result">WS 成功投递或 HTTP Claim 成功后，平台都会自动把取码记录标记为「已领取（已消耗）」并把来源短信标为「已读」，无需 ACK 或回调；后台「消息」与「取码记录」约 2 秒内自动同步。收到 WS 验证码后直接使用，不要再 Claim 同一码。</p>
      <div className="tutorial-warning">脚本 API 令牌只用于取码，不能填进手机应用或 Root 模块。<strong>手机号 <code>phone_number</code> 为必填项</strong>：脚本不需要传设备 ID，平台会自动根据手机号反查绑定的设备。手机号按中国大陆 11 位填写即可，平台内部统一保存为 <code>+86</code> 开头的 E.164 形式。</div>

      <section className="tutorial-section" aria-labelledby="api-match-title">
        <h3 id="api-match-title">0. 手机号匹配流程与「模式三 / 未设置」兜底</h3>
        <ol>
          <li><strong>脚本用号码 A 触发上游</strong>：脚本拿手机号 A 去上游提交任务/商品，上游给号码 A 下发短信。</li>
          <li><strong>手机上报到平台（带设备 ID）</strong>：手机收到短信后，采集端把「短信内容 + 本机 <code>device_id</code>」上报平台。模式三（纯通知直收）有时认不出卡槽，此时短信在平台的「接收号码」显示为「未设置」，但<strong>平台明确知道它是哪台设备上报的</strong>。</li>
          <li><strong>脚本传手机号 A 取码</strong>：脚本调 <code>/ws/otp</code> 或 <code>/otp/claim</code> 传 <code>phone_number=A</code>（必填，不用传 <code>device_id</code>）。</li>
          <li><strong>平台反查绑定设备并取码</strong>：平台先查「设备 SIM 绑定手机号」表，找到绑定了手机号 A 的设备；然后从这些设备的短信里按下面两级挑：
            <ul>
              <li><strong>第一优先 · 精确手机号匹配</strong>：已识别出接收号码等于 A 的短信，严格按手机号匹配；卡 2 已识别号码的验证码绝不会发给卡 1 的脚本。</li>
              <li><strong>第二优先 · 绑定设备「未设置」兜底</strong>：精确池为空时，从<strong>绑定了 A 的设备</strong>中取<strong>最新一条「未设置」的验证码短信</strong>交付给脚本。其他没绑定 A 的设备上的「未设置」短信不会被误取。</li>
            </ul>
          </li>
          <li><strong>自动消耗</strong>：交付成功后，平台把这条取码记录标为「已领取」，短信标为「已读」，不会重复发码。</li>
        </ol>
        <p className="tutorial-note"><strong>使用建议</strong>：① 必须先在后台「设备 → SIM 绑定」给该设备保存手机号 A；② 一台模式三手机最好同时只跑一个号码的任务（若卡1卡2同时跑且都是未设置，通知本身不含卡槽无法区分）；③ 若知道上游发件人或正文特征，订阅时附加 <code>sender</code> 或 <code>keyword</code> 筛选可进一步防串号；④ 语音通话识别记录（<code>source=voice_call</code>）严格按卡槽隔离、不参与跨卡槽兜底。</p>
      </section>

      <section className="tutorial-section" aria-labelledby="api-ws-title">
        <h3 id="api-ws-title">1. WebSocket 实时取码</h3>
        <p className="tutorial-note">连接地址 <code>{wsUrl}/api/v1/ws/otp</code>（就是当前后台域名，HTTPS 站点自动是 <code>wss://</code>）。不要自己拼服务端应用端口，对外只发布反向代理端口。连接后必须按顺序发两帧：先鉴权，再订阅。</p>
        <ol>
          <li><strong>鉴权帧</strong>：连接建立后 10 秒内发送，服务端回 <code>{"{"}"type":"auth_ok"{"}"}</code>。</li>
          <li><strong>订阅帧</strong>：鉴权成功后 10 秒内发送，必须带 <code>phone_number</code>，可选 <code>device_id</code> / <code>sim_slot</code> / <code>sender</code> / <code>keyword</code>，服务端回 <code>subscribed</code>。</li>
          <li><strong>等待推送</strong>：平台收到新短信并解析出验证码后，按「精确手机号优先 → 绑定设备未设置兜底」匹配推送；一条连接只允许一个订阅。</li>
          <li><strong>自动消耗</strong>：同一码只选一个匹配订阅并立即标记为已领取；发送失败或没有匹配订阅不算领取，原有效期不延长。</li>
          <li><strong>保活</strong>：空闲 3 分钟会被关闭，建议每 25 秒发 <code>{"{"}"type":"ping"{"}"}</code>，服务端回 <code>pong</code>。</li>
        </ol>
      </section>
      <pre className="tutorial-code"><code>{[
          '// 1. 鉴权帧',
          '{"type":"auth","token":"srh_api_你的令牌"}',
          '',
          '// 2A. 订阅帧：按手机号（必填，精确优先 + 绑定设备未设置兜底）',
          '{"type":"subscribe","phone_number":"13800138000"}',
          '',
          '// 2B. 订阅帧：手机号 + 可选发件人/关键词过滤（进一步防串号）',
          '{"type":"subscribe","phone_number":"13800138000","sender":"阿里巴巴","keyword":"验证码"}',
          '',
          '// 3. 保活帧（每 25 秒一次，3 分钟无活动会断开）',
          '{"type":"ping"}',
          '',
          '// 4. 服务端推送（新验证码到达时）',
          '{"type":"otp","otp_id":"...","message_id":"...","code":"583142",',
          ' "phone_number":"+8613800138000","device_id":"来源设备UUID","sim_slot":0,',
          ' "sender":"10687346...","created_at":"...","received_at":"...","expires_at":"..."}',
        ].join("\n")}</code></pre>

      <section className="tutorial-section" aria-labelledby="api-claim-title">
        <h3 id="api-claim-title">2. HTTP Claim 领取最新一条（JSON / 纯文本）</h3>
        <p className="tutorial-note">传手机号（必填），服务端按「精确手机号优先 → 绑定设备未设置兜底 → 入库时间倒序」原子领取最新一条，领到即标记已领取并标已读；断线重连补取也用它。</p>
        <ol>
          <li><code>POST /api/v1/otp/claim</code>，请求头 <code>Authorization: Bearer 你的令牌</code>、<code>Content-Type: application/json</code>。</li>
          <li>请求体 JSON（必填 <code>phone_number</code>，其余可选）：<code>{"{"}"phone_number":"13800138000"{"}"}</code> 或 <code>{"{"}"phone_number":"13800138000","sender":"阿里巴巴","keyword":"验证码"{"}"}</code>。</li>
          <li>返回 200 + <code>{"{"}"code":"583142","otp_id":"...","message_id":"...","device_id":"...","sim_slot":0,"expires_at":"..."{"}"}</code>。</li>
          <li>纯文本接口：<code>GET /api/v1/otp/claim.txt?phone_number=13800138000</code>（可选加 <code>&amp;sender=阿里巴巴&amp;keyword=验证码</code>），请求头同样带 <code>Authorization: Bearer 你的令牌</code>，直接返回验证码数字。</li>
          <li>缺少 <code>phone_number</code> 返回 422 <code>phone_number_required</code>；没有可领取记录返回 404 <code>otp_not_available</code>。</li>
        </ol>
        <pre className="tutorial-code"><code>{[
          '# Python requests 示例（传手机号即可，平台自动定位绑定设备）',
          'import requests',
          `r = requests.post("${window.location.origin}/api/v1/otp/claim",`,
          '    json={"phone_number": "13800138000"},',
          '    headers={"Authorization": "Bearer srh_api_你的令牌"}, timeout=10)',
          'if r.status_code == 200:',
          '    print("拿到验证码:", r.json()["code"])',
        ].join("\n")}</code></pre>
      </section>

      <section className="tutorial-section" aria-labelledby="api-py-title">
        <h3 id="api-py-title">3. Python WebSocket 完整示例（含 ping 保活）</h3>
        <pre className="tutorial-code"><code>{[
          'import asyncio, json, websockets',
          '',
          'TOKEN = "srh_api_你的令牌"',
          'PHONE = "13800138000"',
          `WS_URL = "${wsUrl}/api/v1/ws/otp"`,
          '',
          'async def get_code():',
          '    async with websockets.connect(WS_URL) as ws:',
          '        await ws.send(json.dumps({"type":"auth","token":TOKEN}))',
          '        auth_resp = json.loads(await ws.recv())',
          '        assert auth_resp["type"] == "auth_ok"',
          '',
          '        await ws.send(json.dumps({"type":"subscribe","phone_number":PHONE}))',
          '        sub_resp = json.loads(await ws.recv())',
          '        assert sub_resp["type"] == "subscribed"',
          '',
          '        # 等待平台推送新验证码（3 分钟空闲会断开，这里每轮 ping 保活，限时 170 秒）',
          '        while True:',
          '            await ws.send(json.dumps({"type":"ping"}))',
          '            frame = json.loads(await asyncio.wait_for(ws.recv(), timeout=170))',
          '            if frame.get("type") == "otp":',
          '                return frame["code"]',
          '',
          'code = asyncio.run(get_code())',
          'print("验证码:", code)',
        ].join("\n")}</code></pre>
      </section>

      <section className="tutorial-section" aria-labelledby="api-err-title">
        <h3 id="api-err-title">4. 常见返回与排查</h3>
        <ul>
          <li><strong>WS 立刻断开：</strong>令牌错误或已停用；或未带 <code>phone_number</code>（会收到 <code>invalid_subscription</code>）；或 10 秒内未发帧超时。</li>
          <li><strong>模式三显示「未设置」收不到推送：</strong>确认后台「设备 → SIM 绑定」里已把该手机号 A 绑定到这台设备（未绑定时平台无法反查这台设备属于哪个号码）。绑定后新到的「未设置」短信会自动作为兜底推给订阅 A 的脚本。</li>
          <li><strong>Claim 返回 404：</strong>没有新的可用验证码，或已经被 WS 投递消耗了。已领取或已过期的记录不会回退重发，属正常。</li>
          <li><strong>Claim 返回 422：</strong>没传 <code>phone_number</code>，或 <code>device_id</code>/<code>sim_slot</code> 格式不合法。</li>
          <li><strong>验证码有效期：</strong>默认 10 分钟，过期后自动清理，脚本需在有效期内取码。</li>
        </ul>
      </section>
    </div>
  );
}

function ApiDocModal({ onClose }: { onClose: () => void }) {
  return (
    <div className="modal-backdrop" role="presentation" onMouseDown={onClose}>
      <section className="modal tutorial-modal" role="dialog" aria-modal="true" aria-labelledby="api-doc-title" onMouseDown={(event) => event.stopPropagation()}>
        <div className="section-heading compact">
          <div>
            <h2 id="api-doc-title">API 调用说明</h2>
            <span className="section-count">WebSocket 实时取码、HTTP Claim 补取与脚本示例</span>
          </div>
          <button className="icon-button" onClick={onClose} title="关闭说明" aria-label="关闭 API 调用说明窗口"><X size={18} /></button>
        </div>
        <ApiTutorial />
        <div className="modal-actions"><button className="secondary-button" onClick={onClose}>关闭</button></div>
      </section>
    </div>
  );
}

function Air724Tutorial() {
  return (
    <div className="tutorial-content">
      <p className="tutorial-lead">合宙 Air724 支持两个独立脚本：WebSocket 取码，或 MQTT 短信上报。两者不要用同一个设备记录混配。</p>
      <div className="tutorial-warning">正常流程使用 WebSocket 等待新验证码，平台成功投递后自动消耗，不需要脚本回调。只有断线重连后才调用一次 HTTP Claim 补取；不能用 Claim 再次确认刚收到的同一码。</div>
      <section className="tutorial-section" aria-labelledby="air724-download-title">
        <h3 id="air724-download-title">1. 下载脚本</h3>
        <ol>
          <li><a className="tutorial-download" href="/assets/downloads/air724-otp-websocket.lua" download>下载 air724-otp-websocket.lua</a>。</li>
          <li>将脚本保存到合宙 Air724 的 Lua 脚本目录。</li>
          <li>使用合宙官方 Air724U 固件运行；脚本基于官方 <code>socket.tcp</code>、<code>http.request</code>、<code>json</code> 和 <code>crypto</code> 接口。</li>
        </ol>
      </section>
      <section className="tutorial-section" aria-labelledby="air724-mqtt-download-title">
        <h3 id="air724-mqtt-download-title">1.1 需要短信上报时下载 MQTT 脚本</h3>
        <ol>
          <li><a className="tutorial-download" href="/assets/downloads/air724-mqtt-ingest.lua" download>下载 air724-mqtt-ingest.lua</a>。</li>
          <li>在后台“设备”页添加“合宙 724 MQTT 短信上报”，复制一次性 HMAC 密钥和设备 UUID。</li>
          <li>MQTT 脚本只负责把 Air724 收到的短信上报到平台，不会订阅取码主题，也不会改变现有取码脚本。</li>
        </ol>
      </section>
      <section className="tutorial-section" aria-labelledby="air724-params-title">
        <h3 id="air724-params-title">2. 填写脚本参数</h3>
        <ol>
          <li>在“设备”页添加设备，客户端选择“合宙 724 取码”。</li>
          <li>创建设备后只显示一次脚本 API 令牌，把它填写到脚本参数中。</li>
          <li>在脚本顶部填写服务器 IP、端口、脚本 API 令牌和接收手机号。</li>
          <li>服务器地址填写根地址对应的主机和端口；局域网可使用 <code>ws://</code>，公网使用 <code>wss://</code> 并配置 TLS。</li>
          <li><code>device_id</code>、<code>sender</code>、<code>keyword</code> 可留空；手机号是必填筛选条件。</li>
        </ol>
        <pre className="tutorial-code"><code>{[
          'host = "服务器IP或域名",',
          'port = 39300,',
          'tls = false,',
          'script_api_token = "脚本 API 令牌",',
          'phone_number = "+8613800138000",',
          'device_id = nil,',
          'sender = nil,',
          'keyword = nil,',
        ].join("\n")}</code></pre>
      </section>
      <section className="tutorial-section" aria-labelledby="air724-flow-title">
        <h3 id="air724-flow-title">3. 运行与取码流程</h3>
        <ol>
          <li>脚本连接 <code>/api/v1/ws/otp</code>，先发送脚本 API 令牌，再订阅手机号。</li>
          <li>平台收到新短信并生成取码记录后，立即向匹配连接推送 <code>code</code>、<code>otp_id</code>、<code>message_id</code> 和时间字段。</li>
          <li>脚本按 <code>otp_id</code> 去重；同一验证码不会重复交付。</li>
          <li>连接断开重连时，脚本调用一次 <code>/api/v1/otp/claim</code> 补取最新可用记录，然后继续等待 WebSocket。</li>
        </ol>
      </section>
      <section className="tutorial-section" aria-labelledby="air724-check-title">
        <h3 id="air724-check-title">4. 验证</h3>
        <ol>
          <li>先确认后台“消息”页已有新短信记录。</li>
          <li>再发送一条新的验证码短信，观察脚本日志中的 <code>otp_received</code>。</li>
          <li>若脚本离线后重新上线，只允许执行一次 Claim 补取；没有可用新码时返回 404，继续保持 WebSocket 等待。</li>
          <li>MQTT 上报模式则观察后台消息页新增记录，并确认 MQTT 桥接服务日志只记录状态码、不记录短信正文。</li>
        </ol>
      </section>
    </div>
  );
}

function AndroidAppTutorial({ latest }: { latest: ReleaseEntry | null }) {
  return (
    <div className="tutorial-content">
      <p className="tutorial-lead">适用于普通 Android 手机，不需要 Root（最低 Android 8.0）。只转发安装配置后新收到的短信；1.0.36 起默认走「短信广播极速通道 + 短信库新增监听补漏」双通道（通知兜底保留但默认关闭），自动跨通道去重。</p>
      <div className="tutorial-warning">后台运行依赖前台服务通知与厂商自启动/电池白名单。首次配置后请在底部「权限与设置」授予短信权限、后台通知权限并关闭电池优化。</div>
      <div className="tutorial-warning">关于 5G 消息 / RCS：开启运营商 RCS（5G 消息 / 增强信息）、小米「免费网络短信」或「MAAP 行业消息」时，部分验证码会走数据网络下发，不触发短信广播、也常不写入系统短信库。最省事的做法是用第 5 节的「本机检测」关闭 MAAP / 免费网络短信 / 5G 消息等开关，让验证码回归普通 SMS 广播与短信库（1.0.36 起通知兜底默认关闭，平时不用开）。只有确认某台设备是纯 RCS（完全不触发广播也不写短信库）时，才手动开启通知兜底（Android 15 需额外做一次敏感通知 ADB 授权）。</div>
      <section className="tutorial-section" aria-labelledby="android-app-download-title">
        <h3 id="android-app-download-title">1. 下载并安装 Android 应用</h3>
        <ol>
          <li>{latest
            ? <><a className="tutorial-download" href={latest.download_url} download>下载 Relay短信转发 {latest.version_name}.apk</a>。</>
            : <>先在“总览”页的“发布历史”里下载最新的 Android 采集端安装包。</>}</li>
          <li>在手机上安装 APK；系统提示允许安装未知来源时，按提示完成授权。</li>
          <li>打开应用；已经配置过的手机覆盖安装后，服务器地址、设备凭据和转发开关都会保留。旧版升级也可在 App 首页「检查更新」直接下载安装新版。</li>
        </ol>
      </section>
      <section className="tutorial-section" aria-labelledby="android-app-params-title">
        <h3 id="android-app-params-title">2. 添加设备与扫码自动配置（推荐）</h3>
        <ol>
          <li>在后台点击「添加设备」，客户端选择「Android 应用」；创建后在设备列表点击「生成扫码配置」（二维码 5 分钟有效、只能使用一次，不含长期 HMAC 明文）。</li>
          <li>手机 App 首页点「扫描后台二维码自动配置」（允许相机权限），对准后台二维码扫描；若二维码截图已经在手机相册里，点「从相册识别二维码」选图即可自动识别并兑换配置。</li>
          <li>扫码成功会自动写入平台地址、设备 UUID 与密钥并启动转发。手动填写作为备选：平台地址填服务器根地址（配置域名时建议填 <code>https://你的域名</code>，直连端口则填 <code>http://服务器IP:端口</code>），设备 ID 填 UUID，HMAC 密钥填后台密钥，再点「保存配置」。</li>
        </ol>
      </section>
      <section className="tutorial-section" aria-labelledby="android-app-background-title">
        <h3 id="android-app-background-title">3. 权限与后台保活（底部「权限与设置」页）</h3>
        <ol>
          <li>点底部「权限与设置」→「短信权限」：包含接收短信（RECEIVE_SMS）与读取短信（READ_SMS，用于远程查询最近短信和短信库监听兜底）；授权返回后按系统真实状态显示。</li>
          <li>点「SIM 号码权限」授予手机状态/号码权限（可选，用于自动读取卡槽与本机号码；运营商不返回号码时在平台手动绑定即可）。</li>
          <li>点「电池优化」设为不受限制/不优化，点「省电/自启动设置」在厂商菜单开启自启动与后台活动，点「后台通知权限」允许通知栏常驻。</li>
          <li>建议开启应用内的“无障碍保活”（可选）：配合系统心跳闹钟与周期看门狗，应用被杀后会在几分钟内自动唤醒重启服务；不上锁屏杀后台的场景可以不开。</li>
          <li>「后台隐藏」可按需开启（最近任务不显示卡片但后台照常转发）；通知栏快捷开关可添加「Relay短信转发」磁贴，磁贴状态与应用开关实时同步。</li>
        </ol>
        <p className="tutorial-note">小米/Redmi、华为/Honor、OPPO/OnePlus/realme、vivo、Samsung 等品牌的名称略有不同，目标都是开启自启动、后台活动和不限制电池。</p>
      </section>
      <section className="tutorial-section" aria-labelledby="android-app-verify-title">
        <h3 id="android-app-verify-title">4. 验证普通短信转发</h3>
        <ol>
          <li>确认应用页面显示“上报配置：已保存”“后台服务：已启动，通知栏常驻”。</li>
          <li>切到后台后发送一条新的测试短信。</li>
          <li>打开后台“消息”页面，确认收到完整短信内容。</li>
        </ol>
        <p className="tutorial-note">注意：普通短信不一定包含可提取的验证码，不生成「取码记录」是正常的；含验证码的新短信或成功识别出的语音验证码才会进入取码池。</p>
      </section>
      <section className="tutorial-section" aria-labelledby="android-app-rcs-title">
        <h3 id="android-app-rcs-title">5. 5G 消息 / RCS 与特定验证码收不到怎么排查（多机型）</h3>
        <ol>
          <li><strong>先看 App 自动检测结果：</strong>进入底部「权限与设置 → 5G 消息 / RCS 与验证码保护」，「本机 5G 消息 / 验证码保护检测」会直接读取本机真实系统开关键。显示“注意：…”时，点这一行会直达本机默认短信 App 的设置页（已限定包名，不会跳到日历/主题等无关应用）。</li>
          <li><strong>小米 / 红米重点查 MAAP：</strong>「5G 消息」主开关关了不代表全部关闭。若检测到 <code>MAAP 行业 5G 消息</code>（<code>pref_rcs_maap_enable</code>）仍开启，1069/商户/平台验证码仍可能走行业消息通道不进短信库；在短信设置里把「MAAP / 行业消息」「免费网络短信」及「验证码安全保护」按需关闭。</li>
          <li><strong>OPPO / 一加 / realme：</strong>App 内点检测行可直达「网络消息设置」（<code>NetworkMessageSettingsActivity</code>），核对 5G 消息/RCS 开关；若提示「禁止读取验证码保护」开启（<code>pref_key_forbid_read_verification_code=1</code>），请在短信设置里关闭它。</li>
          <li><strong>vivo / 华为 / 荣耀 / 三星 / Google 信息：</strong>在各自信息 App 设置里查找「增强信息 / 5G 消息 / RCS 聊天功能 / Chat features」关闭；不同品牌菜单名称不同，App 内的检测与通知兜底不依赖菜单名硬编码。</li>
          <li><strong>软件兜底分工（1.0.36 起通知兜底默认关闭）：</strong>「短信库新增监听兜底」默认开启（直接读系统短信库的 <code>sub_id</code>，卡槽与绑定手机号准确，只在广播丢失时补漏）；「5G 消息 / RCS 通知兜底」<strong>默认关闭</strong>，因为部分机型 5G 消息本来就会发普通短信广播（完整正文、卡槽准确、毫秒级响应），再开通知兜底会出现“摘要改写版慢几秒重复推送、SIM 显示未设置”干扰脚本按手机号领码。只有确认某台设备的消息完全不走广播也不进短信库时，才手动开启通知兜底并授予「通知使用权」。</li>
          <li><strong>仅当手动开启通知兜底且系统是 Android 15 时再做：</strong>Android 15（如一加 13 ColorOS 15）默认隐藏第三方敏感通知正文（通知兜底保持关闭时无需此步骤）。用电脑连手机 USB 调试执行一次 <code>adb shell appops set io.smsrelay.collector RECEIVE_SENSITIVE_NOTIFICATIONS allow</code>（点 App 内「敏感通知正文读取（Android 15）」可直接复制命令）。执行后该项会显示“已允许读取敏感通知正文”，覆盖安装升级也保留。</li>
          <li><strong>确认兜底效果：</strong>看「兜底捕获与去重统计」里的「通知兜底上报 / 库监听补漏 / 跨通道去重跳过 / 历史回放拦截 / 打码拦截」计数。1.0.36 起除正文与前缀比对外，还会比对验证码数字令牌：开启 5G 消息后若同一验证码既发普通短信广播、又弹「验证码: XXXX，请勿泄露…」摘要通知卡片（发件人显示品牌名），通知摘要版会被去重跳过，平台只收到带完整正文和准确手机号的短信主记录，只生成一条取码；刚开启通知使用权时通知栏原有的旧通知也只建基线不上传，旧验证码不会倒灌进取码池。</li>
        </ol>
        <p className="tutorial-note">方案来源（GitHub 上游核实）：<a href="https://github.com/pppscn/SmsForwarder/issues/756" target="_blank" rel="noreferrer">SmsForwarder #756</a>（作者确认纯 RCS 走 IP 数据网不发广播、无公开 API，只能监听信息 App 通知）、<a href="https://github.com/pppscn/SmsForwarder/issues/687" target="_blank" rel="noreferrer">#687</a>（作者建议关闭 5G 消息/免费网络短信/OPPO 服务信息）、<a href="https://github.com/pppscn/SmsForwarder/issues/651" target="_blank" rel="noreferrer">#651</a>（免费网络短信与 Android 15 敏感通知 AppOps）。固有边界：纯图片/视频无文字摘要的 RCS、信息 App 关闭系统通知或 ROM 把验证码打星时，文本通知无法还原完整正文，仍需关闭对应 RCS/MAAP 开关走普通 SMS。</p>
      </section>
    </div>
  );
}

function AndroidRootTutorial({ latest }: { latest: ReleaseEntry | null }) {
  return (
    <div className="tutorial-content">
      <p className="tutorial-lead">适用于 Magisk、KernelSU、APatch。第一版只保留 ARM 真机运行时：<strong>arm64-v8a / armeabi-v7a</strong>。</p>
      <div className="tutorial-warning">Root 模块只转发安装并启用模块后收到的新短信，不同步手机已有历史短信，也不会修改短信的已读、删除或归档状态。</div>
      <div className="tutorial-warning">Root 模块监控的是系统 Telephony 短信库（<code>mmssms.db</code> 与 <code>content://sms/inbox</code>），<strong>不是监听短信广播</strong>：5G 消息开启后若运营商仍下发普通 SMS 并写入短信库，Root 模块照常监控；纯 RCS 只走数据网络、不进 <code>mmssms.db</code> 时 Root 读库也拿不到。Root <code>0.3.21+</code> 已内置与采集端 App 同款的多机型动态识别：进控制台「高级」页「多机型 5G / RCS 与验证码保护检测」卡片（或在 Root 终端运行 <code>sms-relay-runtime rcs-probe</code>），自动识别本机 ROM、默认短信 App 及真实存在的 <code>pref_rcs_maap_enable</code>（小米 MAAP，主开关关了也可能单独开着）、<code>switch_key_rcs_message</code>、免费网络短信与验证码保护开关，只读不改设置，可一键复制关闭命令在 Root 终端执行。若必须使用纯 RCS 通知转发，建议改用「安卓采集端 App 1.0.36+」手动开启通知兜底（同一 SIM 不要同时跑 Root 模块和采集端 App，避免平台重复采集提醒）。</div>
      <section className="tutorial-section" aria-labelledby="android-install-title">
        <h3 id="android-install-title">1. 安装模块</h3>
        <ol>
          <li>{latest
            ? <><a className="tutorial-download" href={latest.download_url} download>下载 sms-relay-root-module-{latest.version_name}.zip</a>。</>
            : <>先在“总览”页的“发布历史”里下载最新的 Root 模块压缩包。</>}</li>
          <li>在 Magisk、KernelSU 或 APatch 的“模块”中选择“从存储安装”，选择 ZIP 后完成安装。</li>
          <li>首次安装模块，或从 <code>0.3.20</code> 之前的旧版本首次升级到 <code>0.3.20</code> 及更新版（如 <code>0.3.21</code>），请<strong>重启手机一次</strong>让新模块文件完整挂载生效（Root 模块不安装桌面 App，不存在“模块桌面应用图标”）。</li>
          <li>重启后在 Root 管理器的模块页点击「执行 / Action」按钮（运行模块 <code>action.sh</code>）：默认会启动本机 Web 控制台并自动调起浏览器打开 <code>http://127.0.0.1:35000/#令牌</code>。</li>
          <li>若管理器内置终端点击「执行」闪退：用 root 终端（Termux / MT 终端先执行 <code>su</code>）运行 <code>sh /data/adb/modules/sms-relay-root/action.sh web</code> 启动控制台（运行 <code>action.sh menu</code> 可看菜单、运行 <code>action.sh paths</code> 打印配置与目录路径），然后在浏览器手动打开 <code>http://127.0.0.1:35000/</code>，完整带令牌链接保存在 <code>/data/adb/sms-relay/run/web.url</code>。</li>
        </ol>
      </section>
      <section className="tutorial-section" aria-labelledby="android-config-title">
        <h3 id="android-config-title">2. 在后台创建设备并填写配置</h3>
        <ol>
          <li>点击本页“添加设备”，客户端选择“Android Root”，记录新生成且只显示一次的设备 UUID 和 HMAC 密钥。</li>
          <li>在 Root 管理器模块页点击「执行 / Action」启动控制台（Root 模块不装桌面 App）；默认地址是 <code>http://127.0.0.1:35000/</code>，也可以手动输入该地址（带令牌的完整链接见 <code>/data/adb/sms-relay/run/web.url</code>）。</li>
          <li>首次安装模块，或卸载后重新安装模块，都要重新填写服务器 IP 和端口、设备 UUID、HMAC 密钥；数据库路径留空，让模块自动检测 CE/DE Telephony 数据库。</li>
        </ol>
        <pre className="tutorial-code"><code>{[
          "/data/adb/sms-relay/config.json",
          "{",
          '  "schema_version": 2,',
          '  "enabled": true,',
          '  "base_url": "http://服务器IP:端口",',
          '  "allow_insecure_local_http": true,',
          '  "transport_mode": "http",',
          '  "fallback_to_http": true,',
          '  "mqtt_broker_url": "",',
          '  "mqtt_topic": "",',
          '  "mqtt_username": "",',
          '  "mqtt_password": "",',
          '  "device_id": "后台设备 UUID",',
          '  "hmac_secret": "后台生成的密钥",',
          '  "source": "root_module",',
          '  "android_user_id": 0,',
          '  "initial_sync_mode": "new_only",',
          '  "poll_interval_seconds": 3,',
          '  "watcher_idle_seconds": 1,',
          '  "command_poll_interval_seconds": 20,',
          '  "max_backoff_seconds": 300,',
          '  "sms_database_path": ""',
          "}",
        ].join("\n")}</code></pre>
        <p className="tutorial-note">默认使用 HTTP；把 transport_mode 改为 ws 或 mqtt 可切换通道，mqtt_topic 留空会自动生成标准设备主题。WS/MQTT 失败时由 fallback_to_http 回退 HTTP；command_poll_interval_seconds 是远程指令领取间隔（默认 20 秒，范围 5–300）。配置保存后会原子替换并唤醒 worker，不需要重启。</p>
        <p className="tutorial-note"><strong>在线更新边界：</strong>已经是 <code>0.3.20</code> 及以上（含 <code>0.3.20</code>）的模块，在服务器更新到本版本后，于控制台「模块在线更新 → 检查模块更新 → 下载并安装更新」即可升级到最新 Root 版本，支持多管理器自动刷入 + 免重启热切换 + 失败回滚（保留 <code>/data/adb/sms-relay/</code> 配置与游标，不重传历史短信）；<code>0.3.20</code> 之前的旧版控制台执行的是旧刷入逻辑，首次升级请用第 1 节的本地 ZIP 刷入并重启一次。</p>
      </section>
      <section className="tutorial-section" aria-labelledby="android-check-title">
        <h3 id="android-check-title">3. 验证读取、SIM 和上传</h3>
        <ol>
          <li>在手机 Root 终端执行自检：<code>sms-relay-runtime --self-test</code>。</li>
          <li>执行配置检查：<code>sms-relay-runtime check-config --config /data/adb/sms-relay/config.json</code>。</li>
          <li>在模块控制台查看状态，确认 worker 为运行中，数据库诊断显示实际命中路径。</li>
          <li>给手机下发一条全新的测试短信，再到后台“消息”页查看；不要用安装前旧短信判断转发是否成功。</li>
          <li>双卡识别优先使用短信 <code>sub_id</code>、<code>telephony/siminfo</code> 和活动订阅映射；号码被 ROM 隐藏时，在设备手机号里手动绑定。</li>
        </ol>
      </section>
      <section className="tutorial-section" aria-labelledby="android-troubleshoot-title">
        <h3 id="android-troubleshoot-title">4. 未收到或延迟时怎么查</h3>
        <ul>
          <li><strong>没有记录：</strong>先看设备是否启用、UUID/密钥是否来自同一条设备记录、手机是否能访问服务器 IP 和端口。</li>
          <li><strong>只有某个运营商或某类验证码收不到：</strong>先在模块控制台看短信库诊断里有没有这条记录——数据库有而没上报，查 worker/队列与网络；数据库没有但信息 App 里能看到，多半是 RCS（5G 消息）、小米 MAAP 行业消息或免费网络短信走了数据通道。关闭对应开关后可恢复普通 SMS；也可单独用采集端 App 的通知兜底转发这类消息。</li>
          <li><strong>401：</strong>后台凭据被轮换或撤销，重新轮换设备凭据并在模块控制台替换密钥。</li>
          <li><strong>SIM 未识别：</strong>先看诊断中的 subscription；必要时手动绑定手机号，不要修改短信数据库。</li>
          <li><strong>有记录但延迟：</strong>检查 watcher 是否可用；不可用时才依赖补偿扫描。网络退避只处理失败重试，不会阻塞新短信第一次上传。</li>
          <li><strong>重复或旧短信：</strong>检查是否残留旧 worker；先在模块控制台停止，再启动，避免多个进程竞争队列锁。</li>
        </ul>
      </section>
    </div>
  );
}

function IosWebMessageTutorial() {
  const [downloadQr, setDownloadQr] = useState("");
  useEffect(() => {
    let active = true;
    QRCode.toDataURL(window.location.origin + WEBMESSAGE_DEB_PATH, {
      width: 220, margin: 1, errorCorrectionLevel: "M",
    }).then((value) => {
      if (active) setDownloadQr(value);
    }).catch(() => {
      if (active) setDownloadQr("");
    });
    return () => { active = false; };
  }, []);

  return (
    <div className="tutorial-content">
      <p className="tutorial-lead">适用于 iPhone 6 / iOS 12 / Chimera rootful 越狱。官方 WebMessage 提供新短信事件，本伴生插件通过 HTTPS 主动上报，不需要电脑常开、同一 Wi-Fi、隧道或 WebSocket 客户端。</p>
      <div className="tutorial-warning"><strong>预编译 deb，非源码包。</strong>0.1.x 已在 iPhone 6 / iOS 12.5.8 / Chimera 核对安装、配置及收到新短信；0.2.4 起改为在沙箱内 Library/Phone 读写；0.2.5 修复桥接目录属主为 root 导致“能自动接听挂断、但 mobile 写不进录音”的问题（安装及运行全程自动 chown 为 mobile:mobile），并支持窗口关闭后继续上传已录文件；多触发点覆盖控制器复用场景，原生 answerCall: 接听、disconnectCall:withReason: 30 秒挂断，并继承 SIM 号码上报与重传去重。不要把 rootful 包安装到 rootless / RootHide。</div>
      <div className="tutorial-download-panel">
        <div>
          <span className="tutorial-badge">iOS 12 · rootful · 0.2.5 · 短信 SIM 归属 + 语音验证码</span>
          <h3>SMS Relay for WebMessage</h3>
          <p>仅含伴生插件和说明；官方 WebMessage 及越狱依赖由 Sileo 安装。首次安装默认关闭，不读取历史短信。</p>
          <a className="tutorial-download" href={WEBMESSAGE_DEB_PATH} download>下载 WebMessage 伴生插件 .deb</a>
          <p><a href="/assets/downloads/webmessage-relay-README.md" download>下载完整安装说明</a></p>
        </div>
        <div className="tutorial-qr-panel">
          {downloadQr ? <img className="tutorial-qr" src={downloadQr} alt="WebMessage deb 下载二维码" /> : <div className="tutorial-qr-placeholder">二维码生成中</div>}
          <span>只包含安装包链接<br />不包含 Token 或配置</span>
        </div>
      </div>
      <p className="tutorial-note">扫码手机必须能访问当前后台地址；localhost / 127.0.0.1 是电脑本机地址，不能给手机扫码使用。二维码用于下载，不会自动配置。</p>
      <p className="tutorial-result">从 0.1.x / 0.2.0–0.2.4 升级请直接安装 0.2.5 deb，保留现有配置、Token 和手机号，不卸载官方 WebMessage。使用语音验证码需服务器为 1.2.5 及以上版本且本地识别模型就绪；升级服务器不会自动升级手机插件。</p>
      <section className="tutorial-section" aria-labelledby="webmessage-files-title">
        <h3 id="webmessage-files-title">先分清两个文件：安装包与配置</h3>
        <div className="tutorial-file-grid">
          <article className="tutorial-file-card">
            <span className="tutorial-badge">第 1 步 · 安装程序</span>
            <h4>.deb 是插件安装包</h4>
            <p>来源：上方“下载 WebMessage 伴生插件 .deb”或公开下载二维码。</p>
            <p>操作：Filza 打开后点击“安装”。仅安装它还没有填写你的平台地址和凭据。</p>
          </article>
          <article className="tutorial-file-card">
            <span className="tutorial-badge">第 2 步 · 连接你的平台</span>
            <h4>.plist 是平台连接配置</h4>
            <p>来源：添加 iOS WebMessage 设备后，在一次性凭据区点击“下载 WebMessage 配置”。</p>
            <p>操作：用 Filza 复制到下面的 Preferences 目录，设置权限；不是点击安装，也不是在系统设置中安装描述文件。</p>
          </article>
        </div>
        <p className="tutorial-note"><strong>一句话：</strong>先安装 deb，再放入 plist。二维码只下载公开 deb，含设备 Token 的 plist 必须从你自己的后台下载并私下传到手机。</p>
      </section>
      <section className="tutorial-section">
        <h3>1. 先准备官方依赖</h3>
        <ol>
          <li>Sileo 添加 <a href="https://sgtaziz.github.io/repo" target="_blank" rel="noreferrer">WebMessage 官方源</a>，安装 WebMessage 0.6.2，让 Sileo 处理依赖。</li>
          <li>在“设置 → WebMessage”设置独立的非空访问密码。官方进程仍监听 8180；不要填平台 Token，不要把 8180 映射到公网。</li>
          <li>官方 WebMessage 和伴生插件都没有独立桌面 App 图标；官方入口是“设置 → WebMessage”，伴生插件在后台运行。</li>
          <li>官方包若要求注销，按 Sileo 提示完成。伴生包只重载 WebMessage 并请求通话界面进程（InCallService）重新加载，不自动注销或重启整机。<strong>Chimera 半越狱千万不要点“重启整机”（会掉越狱）</strong>；如需手动刷新，只做“注销 / respring”。</li>
        </ol>
      </section>
      <section className="tutorial-section">
        <h3>2. 安装伴生插件</h3>
        <p>手机用 Filza 打开上方 deb 并安装，或通过 OpenSSH 上传后执行：</p>
        <pre className="tutorial-code"><code>dpkg -i /var/mobile/Documents/com.smsrelay.webmessage_0.2.5_iphoneos-arm.deb</code></pre>
        <p className="tutorial-note">deb 是越狱安装包，不是 ipa，不用爱思助手安装。没有 App 图标正常，也不需要启动 SMServer12 或 smsrelay3。</p>
      </section>
      <section className="tutorial-section">
        <h3>3. 下载并导入本机配置</h3>
        <p>配置会自动填写，准确时机是点击“下载 WebMessage 配置”时，不是安装 deb 时。页面使用平台地址和刚生成的设备凭据，不扫描服务器 IP，也不需要服务器 SSH 账号。</p>
        <ul>
          <li><code>Enabled</code>：自动设为 true，启用上报。</li>
          <li><code>BaseURL</code>：优先使用服务器的 <code>PUBLIC_BASE_URL</code>；未配置或页面尚未取得运行信息时，使用当前浏览器打开后台的协议、域名及端口，不带页面路径。</li>
          <li><code>Token</code>：自动填写本次新建或轮换的 iOS WebMessage 设备上报凭据，不是脚本取码令牌或官方 WebMessage 的访问密码。</li>
          <li><code>RetryWindowSeconds</code>：自动填写整数 90，控制手机端上传失败重试的最长时间；以后可用 Filza 单独修改，不用重新生成凭据。</li>
        </ul>
        <p className="tutorial-note">请用手机可访问的 HTTPS 域名打开后台，或在服务器正确设置 PUBLIC_BASE_URL 并重建/更新容器，刷新页面后下载。不要把 localhost、127.0.0.1 或 Docker 内部地址导入手机；手机上的回环地址指向手机自身。</p>
        <ol>
          <li>后台“设备 → 添加设备 → iOS WebMessage”。不需要 UUID、HMAC、IMEI 或 SIM 鉴权参数。</li>
          <li>在一次性凭据区点击“下载 WebMessage 配置”，得到 <code>com.smsrelay.webmessage.plist</code>。这就是手动导入的文件，不是 deb；内容已由后台页面填写，不用自己再手写 Token。</li>
          <li>把这个 plist 私下传到手机（例如用已开启的 Filza Web 服务上传到 Documents）。仅在可信局域网使用文件服务，用完关闭，不映射到公网。</li>
          <li>无需 SSH 也可配置：在 Filza 复制该文件，进入 <code>/var/mobile/Library/Preferences/</code> 后粘贴，最终文件完整路径必须是：</li>
        </ol>
        <pre className="tutorial-code"><code>/var/mobile/Library/Preferences/com.smsrelay.webmessage.plist</code></pre>
        <ol start={5}>
          <li>仅在首次配置或确实更换平台地址/凭据时覆盖这个同名文件。若下载后名称带有 (1)、(2) 或 .txt 后缀，请先改回准确文件名；不要复制成子文件夹。</li>
          <li>打开该文件的属性（不同 Filza 版本入口名称可能不同），设置所有者 root、组 wheel、权限 0600：只勾选所有者“读、写”，其余权限全部关闭。不使用 0777。</li>
          <li>保存后等一条新短信触发即可，不需要反复安装 deb、注销或重启整机。已经能正常上报的手机跳过本节，不覆盖现有配置。</li>
          <li>已有 OpenSSH 登录的用户也可用 root 导入，完整命令见上方安装说明。OpenSSH 只是连接服务，不代表自动免密码；plist 不是 SSH 登录文件。</li>
          <li>新配置包含 Enabled、BaseURL、Token、RetryWindowSeconds。旧三字段配置在 0.1.1 及以上版本默认使用 90 秒，无需重填。公网地址必须 HTTPS；私网 IP 可 HTTP 测试，不要填写接口完整路径。</li>
          <li>配置不必填手机号。当前核对的 WebMessage / Ve 没有现成本机 SIM 号码读取功能，在平台手动绑定即可；不要把含 Token 的配置发给他人或上传 GitHub，安装后清理多余副本。</li>
        </ol>
        <div className="tutorial-warning">不要覆盖官方的 <code>com.sgtaziz.webmessage.plist</code>，那是 WebMessage 自身设置；平台连接配置是 <code>com.smsrelay.webmessage.plist</code>。官方 Password、设备上报 Token、脚本取码令牌是三种不同凭据，不能混填。</div>
        <p className="tutorial-note">下载按钮只在新建或轮换设备凭据后出现。配置丢失且确实需要重新连接时，轮换该设备凭据再下载并导入；轮换会让旧 Token 失效，不要为了查看教程而轮换。</p>
        <p className="tutorial-note">已下载的 plist 不会自动更新。更换域名或轮换 Token 后需要更新手机配置；只改域名且原 Token 有效时，可私下只改 BaseURL。正常升级平台但地址、凭据未变，不用重新导入配置或重装 deb。</p>
      </section>
      <section className="tutorial-section">
        <h3>4. 手动绑定接收手机号</h3>
        <ol>
          <li>打开“设备”，找到这台 iOS WebMessage，进入“设备手机号”；也可在“消息”的对应记录点击卡片图标“设置手机号”。</li>
          <li>iPhone 6 单卡选择 SIM 1，填自己的接收手机号并保存映射；不是短信发送方号码。手机不用填写 subscription_id。</li>
          <li>脚本订阅相同手机号，可再用设备 ID / 发件人 / 关键词缩小范围。手动绑定后只修复仍在原有效期内的记录，不复活过期或已消耗验证码。</li>
        </ol>
      </section>
      <section className="tutorial-section">
        <h3>5. 新短信与默认 90 秒窗口</h3>
        <ul>
          <li>只处理启用后实时回调给出的单条入站文本，不扫描、不补发历史，不转发出站或附件。</li>
          <li>失败只在内存保留 GUID，默认 90 秒，从首次事件起算，包含休眠，重试不续期；成功立即移除，进程重启不恢复。</li>
          <li>平台取码默认 10 分钟；WS 成功投递或 HTTP Claim 成功自动消耗，无需脚本回调。平台窗口不保证第三方仍接受该码，与手机端的上传重试时间无关。</li>
          <li>发一条新测试短信，在“消息”页核对接收，再测试取码。本插件没有心跳和远程指令，“离线”仅表示近期没有上报。</li>
          <li>取码页每 2 秒同步。已领取记录保留作核对，但不会再次发码；短信已读和第三方提交结果不参与领取判断。</li>
        </ul>
        <h4>自己修改重试时间（无需重装）</h4>
        <ol>
          <li>先确认伴生插件版本为 0.1.1 及以上（当前推荐 0.2.5）。旧 0.1.0 / 0.1.0-1 的 180 秒写在程序内，只改配置无效。</li>
          <li>Filza 打开自己的 <code>com.smsrelay.webmessage.plist</code>，在原字典中添加或修改 <code>RetryWindowSeconds</code>，类型选整数，不要选择文本、布尔或浮点。</li>
          <li>允许整数 1–180：90 秒填 90，1 分钟填 60，3 分钟填 180。缺失、非法值或超出范围回退 90 秒；0 不代表无限重试。</li>
          <li>只改这个键，保留地址和 Token，保存后保持 root:wheel / 0600。新值从下条新短信起生效，已经排队的短信不续期，过期不复活。</li>
        </ol>
        <pre className="tutorial-code"><code>{'<key>RetryWindowSeconds</key>\n<integer>90</integer>'}</code></pre>
        <p className="tutorial-note">这里只是要加入原配置的片段，不能覆盖整个 plist。改完不需注销、重启手机或更新服务器。安装后无凭据报告在 <code>/var/mobile/Documents/sms-relay-webmessage-status.txt</code>；其中默认值不是自定义配置的实时读数。</p>
      </section>
      <section className="tutorial-section" aria-labelledby="webmessage-voice-title">
        <h3 id="webmessage-voice-title">5.1 语音验证码：自动接听、录音与识别结果位置</h3>
        <ol>
          <li><strong>更新服务器：</strong>语音验证码依赖平台 1.2.5 及以上版本的语音识别服务。更新后在后台「语音识别」页确认本地识别模型已就绪（未就绪时可在服务器运行 155MB INT8 流式下载脚本，见更新说明），或配置云端 ASR 兜底。</li>
          <li><strong>开启接听策略：</strong>在「语音识别」页开启接听窗口（或配置 always / hybrid 与主叫号段），设置接听延迟和自动挂断秒数（默认 30 秒）。手机每 15 秒同步一次策略，<strong>改完请等 15–20 秒再拨打测试电话</strong>。</li>
          <li><strong>装完刷新：</strong>0.2.5 的 deb 内含通话接听 dylib（<code>SMSRelayVoiceAnswer</code>），没有桌面图标是正常的。Filza 安装后脚本会自动重载 WebMessage 并请求 InCallService 重新加载；为稳妥起见可在 Sileo 或 Filza 点一次「注销（respring）」。<strong>Chimera 不要点“重启整机”，注销不会掉越狱，整机重启会掉越狱。</strong></li>
          <li><strong>通话与上传：</strong>匹配策略的来电会自动接听、切免提录音并在设定时间自动挂断；录音在挂断保存后由伴生插件每 15 秒扫描上传（失败在 10 分钟有效期内重试，服务端按内容哈希去重，不会重复生成记录）。</li>
          <li><strong>结果在哪里看：</strong>识别出的文字和验证码可在① 后台「语音识别 → 最近语音来电识别记录」查看；② 进入「取码」池（<strong>默认 10 分钟有效，WS 投递成功或领取一次立即消耗</strong>，规则与短信验证码一致）；③ 安卓管理端底部「语音」页同步查看。</li>
          <li><strong>录音效果边界：</strong>iOS 12 采用免提外放 + 本机麦克风录制（不 Hook mediaserverd 底层守护进程，避免半越狱白苹果风险）。对方播报清晰度受免提音量和环境噪声影响，请先打一通真实电话在「语音识别」记录里核对识别出的文字和验证码。</li>
        </ol>
      </section>
      <section className="tutorial-section" aria-labelledby="webmessage-check-title">
        <h3 id="webmessage-check-title">6. 按顺序检查，不重复安装</h3>
        <ol>
          <li><strong>手机先收到：</strong>用另一台设备发送一条新的普通 SMS。手机“信息”里都没收到时，先查 SIM、信号和运营商，不是转发插件配置能解决的。</li>
          <li><strong>平台消息出现：</strong>打开“消息”核对来源为 ios_webmessage。手机收到但平台没有时，检查是否仍处于越狱状态、两个插件是否安装、plist 路径/权限、平台地址和设备凭据。</li>
          <li><strong>取码自动消耗：</strong>手动绑定好接收手机号，现有脚本完成 WS 订阅，再发含验证码的新测试短信；脚本收到后，取码页约 2 秒内显示“已领取（已消耗）”。普通短信不一定生成取码记录。</li>
        </ol>
      </section>
    </div>
  );
}

function IosVeTutorial() {
  const downloadPath = "/assets/downloads/ve-tweak-source.zip";
  const [downloadQr, setDownloadQr] = useState("");
  const [officialQrs, setOfficialQrs] = useState<string[]>([]);
  useEffect(() => {
    let active = true;
    QRCode.toDataURL(`${window.location.origin}${downloadPath}`, {
      width: 220,
      margin: 1,
      errorCorrectionLevel: "M",
    }).then((value) => {
      if (active) setDownloadQr(value);
    }).catch(() => {
      if (active) setDownloadQr("");
    });
    return () => { active = false; };
  }, []);
  useEffect(() => {
    let active = true;
    Promise.all(VE_OFFICIAL_DOWNLOADS.map((entry) => QRCode.toDataURL(entry.url, {
      width: 220, margin: 1, errorCorrectionLevel: "M",
    }))).then((values) => {
      if (active) setOfficialQrs(values);
    }).catch(() => {
      if (active) setOfficialQrs([]);
    });
    return () => { active = false; };
  }, []);

  return (
    <div className="tutorial-content">
      <p className="tutorial-lead">WingCH/Ve（VE Enhanced）是越狱通知记录与转发插件。下面分别提供官方 deb 的下载/安装步骤，以及本平台 SMS Relay 对接的源码构建步骤，两条路线不要混用。</p>
      <div className="tutorial-warning">适用边界：iOS 14+ 的标准 rootless 或 RootHide / Relaxin；不适用于 iPhone 6 / iOS 12 / Chimera。当前这台 iPhone 请继续使用“iOS 12 WebMessage”，不为本教程换装 Ve。</div>
      <section className="tutorial-section" aria-labelledby="ios-ve-routes-title">
        <h3 id="ios-ve-routes-title">先选用途：官方功能与平台对接不是一回事</h3>
        <div className="tutorial-file-grid">
          <article className="tutorial-file-card">
            <span className="tutorial-badge">路线 A · 现成官方安装包</span>
            <h4>使用官方通知记录 / Bark</h4>
            <p>下面的官方 2.3.4 deb 可在匹配的越狱环境中安装。官方 deb 不含本平台的 SMS Relay 通道；Bark 地址或 API Key 也不是短信平台的设备凭据。</p>
          </article>
          <article className="tutorial-file-card">
            <span className="tutorial-badge">路线 B · 接入 SMS Relay Hub</span>
            <h4>需要带本平台补丁的构建</h4>
            <p>本平台当前提供 GPL-3.0 源码集成包，不是预编译 deb。它固定适配 Ve 2.3.4 源码；不能只给官方包导入本平台 plist 就认为接入成功。</p>
          </article>
        </div>
        <p className="tutorial-note">2026-11-18 已核对全部 Releases 页面与 2.3.4 Assets：2.3.4 标为 Pre-release，但确实提供两个可下载的官方 deb，不是只有源码。GitHub 的 latest 只返回非预发布 2.2，不能据此忽略 2.3.4。暂无本平台 Ve 集成版的真机验收 deb，不将官方包冒充集成版。</p>
        <p><a href="/assets/downloads/ve-relay-README.md" download>下载 Ve 完整安装与对接说明</a></p>
      </section>
      <section className="tutorial-section" aria-labelledby="ios-ve-official-title">
        <h3 id="ios-ve-official-title">路线 A：下载并安装官方 Ve</h3>
        <p>按越狱环境选择，不按手机 CPU 是否叫 arm64e 猜包。手机终端中的 <code>dpkg --print-architecture</code> 和官方说明应一致；不确定时先停下核对，禁止用 --force-architecture 强装。</p>
        {VE_OFFICIAL_DOWNLOADS.map((entry, index) => (
          <div className="tutorial-download-panel" key={entry.architecture}>
            <div>
              <span className="tutorial-badge">官方 {VE_OFFICIAL_VERSION} · Pre-release · {entry.label}</span>
              <h4>{entry.architecture}</h4>
              <p>官方原包，{(entry.bytes / 1024).toFixed(1)} KiB；仅适用于对应越狱环境，不代表已通过所有物理机测试。</p>
              <a className="tutorial-download" href={entry.url} target="_blank" rel="noreferrer">下载官方 Ve {VE_OFFICIAL_VERSION} · {entry.label} .deb</a>
              <details><summary>SHA-256 校验值</summary><code>{entry.sha256}</code></details>
            </div>
            <div className="tutorial-qr-panel">
              {officialQrs[index] ? <img className="tutorial-qr" src={officialQrs[index]} alt={"官方 Ve " + entry.label + " deb 下载二维码"} /> : <div className="tutorial-qr-placeholder">可直接使用下载链接</div>}
              <span>跳转 GitHub 官方 deb<br />不含平台配置或凭据</span>
            </div>
          </div>
        ))}
        <p className="tutorial-note">直链打不开或想核对新版本时，打开 <a href={VE_OFFICIAL_RELEASE_URL} target="_blank" rel="noreferrer">官方 2.3.4 发布说明与 Assets</a> 或 <a href="https://github.com/WingCH/Ve/releases" target="_blank" rel="noreferrer">全部官方发布（含预发布）</a>。选择 Assets 下的 .deb，不是 Source code.zip / tar.gz；二维码仅帮助下载，不自动安装。</p>
        <details>
          <summary>2.2 之后的新功能及使用提醒</summary>
          <ul>
            <li>2.2.3 修复 Respring 后通知重复转发；2.3.0 增加可选 AI 分类、观察/过滤和人工修正；2.3.3 改善通知列表背景加载与 API 数据分页。</li>
            <li>2.3.4 保存完整 API 原文并补充诈骗/钓鱼判断规则；观察模式仍转发，过滤模式可能拦截。若只想忠实转发短信，不要无意启用 AI 过滤。</li>
            <li>完整 API 原文可能包含凭据和明文正文，不要直接截图或分享导出。官方提供 BUILD-INFO / RUNTIME-VERIFICATION，但声明的指定 RootHide vphone 测试不等于本平台集成版或所有物理机均通过。</li>
          </ul>
        </details>
        <ol>
          <li>在支持的手机上下载匹配的 deb，选择“在 Filza 中打开”并安装；也可交给支持导入本地 deb 的 Sileo / Zebra。爱思助手的 IPA 安装入口不适用于 deb。</li>
          <li>通过已有软件源让包管理器安装 mobilesubstrate 兼容框架、PreferenceLoader 等声明依赖。缺依赖先解决依赖，不强制忽略。</li>
          <li>按包管理器提示 Respring（注销 / 重启用户空间界面），不是整机重启。官方入口为“设置 → VE Enhanced”，没有独立桌面图标不等于未安装。</li>
          <li>只用官方功能时，在 VE Enhanced 设置通知记录 / Bark 转发；Bark 使用自己的 API Key。若目的就是本短信平台，则还需要路线 B 的集成构建，不能把平台 Token 填进 Bark。</li>
        </ol>
      </section>
      <h3>路线 B：接入本短信平台（开发者构建）</h3>
      <div className="tutorial-download-panel">
        <div>
          <span className="tutorial-badge">源码包</span>
          <h3>Ve SMS Relay 2.3.4 集成源码</h3>
          <p>包含 Ve 补丁、SMSRelayClient、独立 tweak 示例、Makefile 与 GPL-3.0 许可文件。</p>
          <a className="tutorial-download" href={downloadPath} download>下载 ve-tweak-source.zip</a>
        </div>
        <div className="tutorial-qr-panel">
          {downloadQr ? <img className="tutorial-qr" src={downloadQr} alt="Ve 插件源码包下载二维码" /> : <div className="tutorial-qr-placeholder">二维码生成中</div>}
          <span>扫码下载源码包<br />不是 deb 安装包</span>
        </div>
      </div>
      <p className="tutorial-note">二维码使用当前后台地址生成。扫码手机必须能访问这个地址；若浏览器打开的是 <code>127.0.0.1</code> 或 <code>localhost</code>，请改用服务器局域网/公网地址重新打开后台，否则手机无法下载。</p>

      <section className="tutorial-section" aria-labelledby="ios-ve-prereq-title">
        <h3 id="ios-ve-prereq-title">1. 确认前置条件</h3>
        <ol>
          <li>iPhone 已越狱，并能使用 Sileo、Zebra 或 Filza；系统必须支持当前 Ve 版本的注入方式。</li>
          <li>标准 rootless 越狱使用上游 Theos；RootHide / Relaxin 使用 <code>roothide/theos</code>，两种包不能混装。</li>
          <li>准备 SSH/NewTerm、<code>git</code>、<code>make</code>、<code>ldid</code> 和可用的签名环境。iOS 12 没有“信息”自动化，不能改用快捷指令自动转发；本机应使用 WebMessage。新系统是否能无确认自动运行以系统设置为准。</li>
          <li>当前上游没有自动查询本机 SIM 手机号的接入；如需按号码取码，在平台给设备手动绑定，不要求手机自动读取。</li>
        </ol>
        <p className="tutorial-note">上游基准：<a href="https://github.com/WingCH/Ve" target="_blank" rel="noreferrer">WingCH/Ve</a>，版本 <code>2.3.4</code>，提交 <code>a69204defc3e7fb6b14638f32dc8225807655aa9</code>，许可证 GPL-3.0。</p>
      </section>

      <section className="tutorial-section" aria-labelledby="ios-ve-device-title">
        <h3 id="ios-ve-device-title">2. 在后台创建设备</h3>
        <ol>
          <li>进入“设备”页，点击“添加设备”，客户端选择“<strong>iOS Ve</strong>”，鉴权方式应为 HMAC。</li>
          <li>复制只显示一次的 Device UUID 和 HMAC 密钥。不要把这两个值发到群聊、截图或公共仓库。</li>
          <li>服务器根地址必须是手机可访问的 HTTPS 根地址，不带接口路径。Ve 客户端不接受 HTTP，也不接受 URL 中带账号、查询参数或片段。</li>
          <li>Ve 配置目前需手动填写，不是 WebMessage 的“下载配置”按钮。不要复用 WebMessage 的 Token 或 plist，也不要把脚本取码令牌当成设备 HMAC 密钥。</li>
        </ol>
      </section>

      <section className="tutorial-section" aria-labelledby="ios-ve-build-title">
        <h3 id="ios-ve-build-title">3. 合并补丁并编译 Ve</h3>
        <ol>
          <li>先下载上方源码包并解压，在装好对应 Theos 工具链的构建机上，进入含 SMSRelayClient.m 的源码目录。以下是构建命令，不是在当前 iPhone 6 或服务器更新终端执行。</li>
          <li>从该目录克隆 Ve 到子目录，切换到已审查的固定提交，再复制两个客户端文件并应用补丁。官方 2.3.4 deb 是二进制成品，不能直接打这个源码补丁。</li>
        </ol>
        <pre className="tutorial-code"><code>{[
          'RELAY_SRC="$(pwd)"',
          'test -f "$RELAY_SRC/SMSRelayClient.m" || exit 1',
          'git clone https://github.com/WingCH/Ve.git ve-upstream',
          'cd ve-upstream',
          'git checkout a69204defc3e7fb6b14638f32dc8225807655aa9',
          '',
          'cp "$RELAY_SRC/SMSRelayClient.h" Manager/',
          'cp "$RELAY_SRC/SMSRelayClient.m" Manager/',
          'git apply --check "$RELAY_SRC/patches/ve-core-2.3.4-sms-relay.patch"',
          'git apply "$RELAY_SRC/patches/ve-core-2.3.4-sms-relay.patch"',
          'git diff --check',
        ].join("\n")}</code></pre>
        <p className="tutorial-note">补丁失败时不要强行修改：先确认提交号完全一致。补丁会保留 Ve 原有日志、拦截名单、Bark 和 AI 功能，并额外安装短信中转 Hook。</p>
        <pre className="tutorial-code"><code>{[
          '# 标准 rootless',
          'make clean package FINALPACKAGE=1 THEOS_PACKAGE_SCHEME=rootless',
          '',
          '# RootHide / Relaxin',
          'THEOS=/absolute/path/to/roothide-theos \\',
          '  make clean package FINALPACKAGE=1 THEOS_PACKAGE_SCHEME=roothide',
        ].join("\n")}</code></pre>
        <p className="tutorial-note">编译结果通常位于 <code>packages/</code>。安装前核对包架构和越狱类型；不要同时安装独立 <code>VeSMSRelay</code> 与集成版，否则同一通知可能被处理两次。</p>
      </section>

      <section className="tutorial-section" aria-labelledby="ios-ve-config-title">
        <h3 id="ios-ve-config-title">4. 写入中转配置</h3>
        <p className="tutorial-note">仅在带本平台补丁的构建安装完成后配置。路径固定为 <code>/var/mobile/Library/Preferences/com.smsrelay.ve.plist</code>，与官方偏好及 WebMessage 配置不同。下方是默认关闭的空模板，不是可直接连接的成品；用 Filza 的 plist 编辑器填写真实平台 HTTPS 根地址、该 Ve 设备的 UUID 和 HMAC 密钥，再将 Enabled 改为 true。</p>
        <pre className="tutorial-code"><code>{[
          '<?xml version="1.0" encoding="UTF-8"?>',
          '<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">',
          '<plist version="1.0">',
          '<dict>',
          '    <key>Enabled</key>',
          '    <false/>',
          '    <key>BaseURL</key>',
          '    <string></string>',
          '    <key>DeviceID</key>',
          '    <string></string>',
          '    <key>HMACSecret</key>',
          '    <string></string>',
          '</dict>',
          '</plist>',
        ].join("\n")}</code></pre>
        <pre className="tutorial-code"><code>{[
          'chown mobile:mobile /var/mobile/Library/Preferences/com.smsrelay.ve.plist',
          'chmod 0600 /var/mobile/Library/Preferences/com.smsrelay.ve.plist',
          '# 修改后 Respring，让 SpringBoard 重新加载 Hook',
        ].join("\n")}</code></pre>
        <p className="tutorial-note">必须同时修正所有者与权限。SMSRelayClient 只接受由 SpringBoard 有效用户拥有、且组和其他用户没有任何权限的普通文件。</p>
        <p className="tutorial-note">Filza 中所有者与组均选 mobile，权限 0600，只给所有者读写。不要照抄 WebMessage 的 root:wheel；也不要手写 RootHide 的随机 jbroot 路径。密钥是解码后 32 字节的 base64url，复制后台原值即可，不用自己生成。</p>
        <div className="tutorial-warning">密钥必须保持私密。不要开启 Ve 的“完整 API 捕获”来排查中转问题：该功能可能保存请求头、Token 和明文正文。</div>
      </section>

      <section className="tutorial-section" aria-labelledby="ios-ve-verify-title">
        <h3 id="ios-ve-verify-title">5. 验证与排查</h3>
        <ol>
          <li>Respring 后，用另一台手机向这台 iPhone 发送一条<strong>新的</strong>普通短信，不要用 RCS / iMessage。</li>
          <li>打开后台“消息”页，确认出现该短信记录，来源为 <code>ve_tweak</code>，且发送方与正文已按平台规则加密保存。</li>
          <li>设备详情应能看到最近活动时间。首次测试不要用安装前的旧短信判断 Hook 是否生效。</li>
          <li>没有记录时依次检查：配置路径、文件权限、BaseURL 是否为 HTTPS、UUID/密钥是否属于同一条设备、补丁是否编译进当前 Ve 包、Respring 是否完成。</li>
          <li>返回 401/403 时，后台轮换或重新创建凭据后更新 plist，再次 Respring；不要把已撤销密钥继续重试。</li>
          <li>补丁或编译失败时回到固定提交和对应工具链，不要混用 rootless 与 RootHide 包。</li>
        </ol>
        <p className="tutorial-result">隐私边界：客户端只处理短信通知的发送方、正文和通知时间；不上传附件，不查询“信息”数据库，不记录密钥、签名或短信正文。</p>
        <p className="tutorial-note">这不是短信数据库读取器：通知未产生，或通知正文被系统隐藏或截断时，不能承诺读到完整短信。Ve 不使用 WebMessage 的 RetryWindowSeconds，也没有本次 90 秒队列功能。平台提取验证码后的默认 10 分钟与 WS 自动消耗逻辑仍相同。</p>
        <p className="tutorial-warning">当前本平台 Ve 对接仅完成源码与补丁层核验，尚未完成兼容真机的构建安装和新短信端到端验收；官方 Release 的测试声明不等于本平台补丁已验收。没有匹配工具链或设备时，不要把安装官方包当成对接完成。</p>
      </section>
    </div>
  );
}
function IosTutorial() {
  const [iosFlow, setIosFlow] = useState<"import" | "manual">("import");

  return (
    <div className="tutorial-content">
      <div className="tutorial-warning">iOS 12 没有“自动化 / 信息触发器”，这条路线不能用于 iPhone 6 / iOS 12 的自动转发；请使用“iOS 12 WebMessage”。较新系统也要核对是否支持无确认执行，不同版本能力不同。</div>
      <div className="tutorial-tabs tutorial-flow-tabs" role="tablist" aria-label="快捷指令配置方式">
        <button role="tab" aria-selected={iosFlow === "import"} className={iosFlow === "import" ? "tutorial-tab active" : "tutorial-tab"} onClick={() => setIosFlow("import")}>导入现成快捷指令</button>
        <button role="tab" aria-selected={iosFlow === "manual"} className={iosFlow === "manual" ? "tutorial-tab active" : "tutorial-tab"} onClick={() => setIosFlow("manual")}>手动创建快捷指令</button>
      </div>

      {iosFlow === "import" ? (
        <section className="tutorial-section" aria-labelledby="ios-import-title">
          <h3 id="ios-import-title">1. 导入快捷指令并修改配置</h3>
          <ol>
            <li><a className="tutorial-download" href="/assets/downloads/ios-sms-config.shortcut" download>下载 ios-sms-config.shortcut</a>，上传到微信后选择“用快捷指令打开”，再导入快捷指令。</li>
            <li>在后台“添加设备”中选择“iPhone 快捷指令”，复制创建后显示一次的 Token。</li>
            <li>打开已导入的快捷指令，替换第一个“文本”动作中的 Token。</li>
            <li>打开“获取 URL 内容”动作，把地址改为 <code>http://服务器IP:端口/api/v1/ingest/shortcut</code>，保存快捷指令。</li>
            <li>打开“快捷指令”App 的“自动化”，选择“信息”触发，设置收到信息时运行这个快捷指令；系统询问时允许使用输入内容。</li>
            <li>发送一条新的测试短信，确认后台“消息”页收到记录。</li>
          </ol>
          <img className="tutorial-image" src="/assets/tutorial/ios/shortcut-automation.jpg" alt="信息自动化触发配置示例" />
        </section>
      ) : (
        <section className="tutorial-section" aria-labelledby="ios-manual-title">
          <h3 id="ios-manual-title">1. 手动创建快捷指令和自动化</h3>
          <ol>
            <li>打开“快捷指令”App，点击右上角“+”新建快捷指令。</li>
            <li>添加“文本”动作，填入后台“iPhone 快捷指令”设备创建后显示一次的 Token。</li>
            <li>添加“获取 URL 内容”动作，地址填写 <code>http://服务器IP:端口/api/v1/ingest/shortcut</code>。</li>
            <li>点击“显示更多”，方法选择 <strong>POST</strong>。</li>
            <li>请求头添加 <code>Authorization: Bearer &lt;设备Token&gt;</code> 和 <code>Content-Type: application/json</code>。</li>
            <li>请求体选择 JSON，只保留 <code>message</code> 字段，值选择“输入快捷指令的信息”。</li>
            <li>保存快捷指令并手动运行一次。</li>
            <li>打开“自动化”，选择“信息”触发，设置收到信息时运行这个快捷指令；系统询问时允许使用输入内容。</li>
            <li>发送一条新的测试短信，确认后台“消息”页收到记录。</li>
          </ol>
          <img className="tutorial-image" src="/assets/tutorial/ios/shortcut-automation.jpg" alt="信息自动化触发配置示例" />
        </section>
      )}

      <section className="tutorial-section" aria-labelledby="ios-received-at-title">
        <h3 id="ios-received-at-title">2. 可选：显示手机上的真实接收时间（received_at）</h3>
        <p className="tutorial-note">不配置也能正常转发（平台用服务器时间，偏差约 1 分钟内）；配置后消息显示 iPhone 收到短信的真实时间。重发同一条短信平台会自动去重，不会重复。</p>
        <ol>
          <li>在快捷指令里、<strong>“获取 URL 内容”之前</strong>添加「日期」动作，选择<strong>当前日期</strong>。</li>
          <li>再添加「格式化日期」动作，日期格式选<strong>自定义</strong>，格式串填 <code>yyyy-MM-dd&apos;T&apos;HH:mm:ssZZZZZ</code>（T 两边有单引号、结尾是五个 Z）。配置正确时预览显示 <code>2026-09-07T22:15:30+08:00</code>。</li>
          <li>回到「获取 URL 内容」→ 请求体 JSON 点“添加新字段”：键名填 <code>received_at</code>，值选择<strong>“格式化的日期”变量</strong>。</li>
        </ol>
        <pre className="tutorial-code"><code>{[
          "message     = 输入快捷指令的信息",
          "received_at = 格式化的日期",
        ].join("\n")}</code></pre>
        <p className="tutorial-note">格式串抄错不会报错——平台自动回退服务器时间。自动化模式下找不到“输入快捷指令的信息”变量时，保持“自动化 → 运行快捷指令”两层结构，该变量只在快捷指令内部可用。</p>
      </section>
    </div>
  );
}
