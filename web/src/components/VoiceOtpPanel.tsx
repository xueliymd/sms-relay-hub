import { ChangeEvent, FormEvent, useCallback, useEffect, useMemo, useState } from "react";

import {
  AdminDevice,
  AdminMessage,
  DeviceVoicePolicy,
  VoiceAsrSettings,
  VoiceAsrTestResult,
  deleteVoiceMessage,
  getDeviceVoicePolicy,
  getVoiceAsrSettings,
  listVoiceMessages,
  openDeviceVoiceWindow,
  testVoiceAsrAudio,
  updateDeviceVoicePolicy,
  updateVoiceAsrSettings,
} from "../adminApi";

const MODE_LABELS: Record<DeviceVoicePolicy["mode"], string> = {
  off: "关闭自动接听",
  window: "按窗口接听（最安全，仅在窗口期内自动接）",
  always: "常驻规则接听（命中号段前缀即自动接听）",
  hybrid: "窗口 + 常驻号段混合",
};

function fileToBase64(file: File): Promise<string> {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => {
      const raw = typeof reader.result === "string" ? reader.result : "";
      const idx = raw.indexOf(",");
      resolve(idx >= 0 ? raw.slice(idx + 1) : raw);
    };
    reader.onerror = () => reject(new Error("读取音频文件失败"));
    reader.readAsDataURL(file);
  });
}

export function VoiceOtpPanel({
  token,
  devices,
}: {
  token: string;
  devices: AdminDevice[];
}) {
  const voiceDevices = useMemo(
    () =>
      devices.filter(
        (device) =>
          device.active &&
          (device.client_type === "android_app" ||
            device.client_type === "root_module" ||
            device.client_type === "ios_webmessage"),
      ),
    [devices],
  );

  const [asr, setAsr] = useState<VoiceAsrSettings | null>(null);
  const [asrEnabled, setAsrEnabled] = useState(true);
  const [primaryEngine, setPrimaryEngine] = useState<"local" | "cloud">("local");
  const [fallbackEngine, setFallbackEngine] = useState<"local" | "cloud" | "none">("cloud");
  const [localModelDir, setLocalModelDir] = useState("/data/voice-models/sensevoice-small-int8");
  const [cloudApiUrl, setCloudApiUrl] = useState("");
  const [cloudModel, setCloudModel] = useState("FunAudioLLM/SenseVoiceSmall");
  const [cloudApiKey, setCloudApiKey] = useState("");
  const [fallbackLowConf, setFallbackLowConf] = useState(true);
  const [asrNotice, setAsrNotice] = useState("默认以本地按需 SenseVoice-int8 为主，空闲内存占用 0 MB。");
  const [asrSaving, setAsrSaving] = useState(false);

  const [testBusy, setTestBusy] = useState(false);
  const [testResult, setTestResult] = useState<VoiceAsrTestResult | null>(null);
  const [testError, setTestError] = useState<string | null>(null);

  const [selectedDeviceId, setSelectedDeviceId] = useState<string>("");
  const [policy, setPolicy] = useState<DeviceVoicePolicy | null>(null);
  const [policyEnabled, setPolicyEnabled] = useState(false);
  const [policyMode, setPolicyMode] = useState<DeviceVoicePolicy["mode"]>("window");
  const [answerDelay, setAnswerDelay] = useState(2);
  const [maxRecord, setMaxRecord] = useState(30);
  const [autoHangup, setAutoHangup] = useState(true);
  const [allowUnknown, setAllowUnknown] = useState(true);
  const [prefixInput, setPrefixInput] = useState("95,400,106,0");
  const [windowTtl, setWindowTtl] = useState(180);
  const [policyNotice, setPolicyNotice] = useState("选择安卓设备后配置自动接听与录音时长。");
  const [policyBusy, setPolicyBusy] = useState(false);
  const [windowRemaining, setWindowRemaining] = useState(0);
  const [voiceRecords, setVoiceRecords] = useState<AdminMessage[]>([]);
  const [recordsLoading, setRecordsLoading] = useState(false);
  const [copiedId, setCopiedId] = useState<string | null>(null);
  const [recordsScope, setRecordsScope] = useState<"selected" | "all">("selected");

  const deviceNameMap = useMemo(() => {
    const map = new Map<string, string>();
    for (const dev of devices) {
      map.set(dev.id, dev.name);
    }
    return map;
  }, [devices]);

  const loadVoiceRecords = useCallback(async () => {
    if (!token.trim()) return;
    if (recordsScope === "selected" && !selectedDeviceId) {
      setVoiceRecords([]);
      return;
    }
    setRecordsLoading(true);
    try {
      const filterDeviceId = recordsScope === "selected" ? selectedDeviceId : undefined;
      const items = await listVoiceMessages(token, 30, filterDeviceId);
      setVoiceRecords(Array.isArray(items) ? items : []);
    } catch {
      // 忽略首次加载错误，保持页面可用
    } finally {
      setRecordsLoading(false);
    }
  }, [recordsScope, selectedDeviceId, token]);

  const handleDeleteVoiceRecord = useCallback(
    async (item: AdminMessage) => {
      if (!window.confirm("确认删除这条语音来电识别记录吗？")) return;
      try {
        await deleteVoiceMessage(token, item.id);
        setVoiceRecords((prev) => prev.filter((row) => row.id !== item.id));
      } catch (error) {
        setPolicyNotice(`删除记录失败：${error instanceof Error ? error.message : String(error)}`);
      }
    },
    [token],
  );

  const loadAsr = useCallback(async () => {
    if (!token.trim()) return;
    try {
      const data = await getVoiceAsrSettings(token);
      setAsr(data);
      setAsrEnabled(data.enabled);
      setPrimaryEngine(data.primary_engine);
      setFallbackEngine(data.fallback_engine);
      setLocalModelDir(data.local_model_dir);
      setCloudApiUrl(data.cloud_api_url);
      setCloudModel(data.cloud_model);
      setFallbackLowConf(data.fallback_on_low_confidence);
    } catch (error) {
      setAsrNotice(`加载语音识别配置失败：${error instanceof Error ? error.message : String(error)}`);
    }
  }, [token]);

  const loadPolicy = useCallback(
    async (devId: string) => {
      if (!token.trim() || !devId) return;
      try {
        const data = await getDeviceVoicePolicy(token, devId);
        setPolicy(data);
        setPolicyEnabled(data.enabled);
        setPolicyMode(data.mode);
        setAnswerDelay(data.answer_delay_seconds);
        setMaxRecord(data.max_record_seconds);
        setAutoHangup(data.auto_hangup);
        setAllowUnknown(data.allow_unknown_callers);
        setPrefixInput(data.caller_prefixes.join(","));
        setWindowRemaining(data.window_active ? Math.max(0, Math.round(data.window_remaining_seconds)) : 0);
      } catch (error) {
        setPolicyNotice(`读取设备接听策略失败：${error instanceof Error ? error.message : String(error)}`);
      }
    },
    [token],
  );

  useEffect(() => {
    void loadAsr();
  }, [loadAsr]);

  useEffect(() => {
    void loadVoiceRecords();
  }, [loadVoiceRecords]);

  // While the answer window is open, auto-refresh recognition records silently
  // every 4 seconds so newly uploaded voice OTPs appear without manual clicks.
  useEffect(() => {
    if (windowRemaining <= 0 || !token.trim()) return;
    const timer = window.setInterval(() => {
      void loadVoiceRecords();
    }, 4000);
    return () => window.clearInterval(timer);
  }, [windowRemaining > 0, loadVoiceRecords, token]);

  useEffect(() => {
    if (windowRemaining <= 0) return;
    const timer = window.setInterval(() => {
      setWindowRemaining((prev) => (prev > 1 ? prev - 1 : 0));
    }, 1000);
    return () => window.clearInterval(timer);
  }, [windowRemaining > 0]);

  useEffect(() => {
    if (!selectedDeviceId && voiceDevices.length > 0) {
      setSelectedDeviceId(voiceDevices[0].id);
    } else if (selectedDeviceId && !voiceDevices.some((d) => d.id === selectedDeviceId)) {
      setSelectedDeviceId(voiceDevices[0]?.id ?? "");
    }
  }, [selectedDeviceId, voiceDevices]);

  useEffect(() => {
    if (selectedDeviceId) {
      void loadPolicy(selectedDeviceId);
    }
  }, [loadPolicy, selectedDeviceId]);

  async function handleSaveAsr(event: FormEvent) {
    event.preventDefault();
    setAsrSaving(true);
    setAsrNotice("正在保存语音识别配置…");
    try {
      const updated = await updateVoiceAsrSettings(token, {
        enabled: asrEnabled,
        primary_engine: primaryEngine,
        fallback_engine: fallbackEngine,
        local_model_dir: localModelDir.trim(),
        cloud_api_url: cloudApiUrl.trim(),
        cloud_model: cloudModel.trim() || "FunAudioLLM/SenseVoiceSmall",
        ...(cloudApiKey.trim() ? { cloud_api_key: cloudApiKey.trim() } : {}),
        language: "zh",
        fallback_on_low_confidence: fallbackLowConf,
      });
      setAsr(updated);
      setCloudApiKey("");
      setAsrNotice("语音识别配置已保存。");
    } catch (error) {
      setAsrNotice(`保存失败：${error instanceof Error ? error.message : String(error)}`);
    } finally {
      setAsrSaving(false);
    }
  }

  async function handleTestAudio(event: ChangeEvent<HTMLInputElement>) {
    const file = event.target.files?.[0];
    if (!file) return;
    setTestBusy(true);
    setTestError(null);
    setTestResult(null);
    try {
      const base64 = await fileToBase64(file);
      const result = await testVoiceAsrAudio(token, {
        audio_base64: base64,
        audio_filename: file.name,
        content_type: file.type || "audio/wav",
      });
      setTestResult(result);
    } catch (error) {
      setTestError(error instanceof Error ? error.message : String(error));
    } finally {
      setTestBusy(false);
      event.target.value = "";
    }
  }

  async function handleSavePolicy(event: FormEvent) {
    event.preventDefault();
    if (!selectedDeviceId) return;
    setPolicyBusy(true);
    setPolicyNotice("正在保存接听策略…");
    try {
      const prefixes = prefixInput
        .split(/[,，\s]+/)
        .map((item) => item.trim())
        .filter(Boolean);
      const updated = await updateDeviceVoicePolicy(token, selectedDeviceId, {
        enabled: policyEnabled,
        mode: policyMode,
        answer_delay_seconds: answerDelay,
        max_record_seconds: maxRecord,
        auto_hangup: autoHangup,
        caller_prefixes: prefixes,
        allow_unknown_callers: allowUnknown,
      });
      setPolicy(updated);
      setWindowRemaining(updated.window_active ? Math.max(0, Math.round(updated.window_remaining_seconds)) : 0);
      setPolicyNotice("设备语音接听策略已保存。");
    } catch (error) {
      setPolicyNotice(`保存失败：${error instanceof Error ? error.message : String(error)}`);
    } finally {
      setPolicyBusy(false);
    }
  }

  async function handleOpenWindow() {
    if (!selectedDeviceId) return;
    setPolicyBusy(true);
    setPolicyNotice("正在开启语音验证码接听窗口…");
    try {
      const updated = await openDeviceVoiceWindow(token, selectedDeviceId, windowTtl);
      setPolicy(updated);
      setPolicyEnabled(updated.enabled);
      setPolicyMode(updated.mode);
      const remaining = updated.window_active ? Math.max(0, Math.round(updated.window_remaining_seconds)) : 0;
      setWindowRemaining(remaining);
      setPolicyNotice(
        `接听窗口已开启，剩余约 ${remaining} 秒。已通知手机立即同步窗口策略（响铃时手机也会实时拉取最新窗口），识别记录每 4 秒自动刷新。`,
      );
      void loadVoiceRecords();
    } catch (error) {
      setPolicyNotice(`开启窗口失败：${error instanceof Error ? error.message : String(error)}`);
    } finally {
      setPolicyBusy(false);
    }
  }

  return (
    <section aria-labelledby="voice-otp-title">
      <div className="section-heading">
        <div>
          <h2 id="voice-otp-title">语音验证码识别</h2>
          <span className="section-count">
            {asr?.local_runtime.ready ? "本地 SenseVoice 已就绪" : "待部署本地模型或配置云端备选"}
          </span>
        </div>
      </div>
      <p className="section-note">
        来电录音由安卓采集端、Root 模块或 iOS WebMessage 0.2.2 伴生插件上传到平台，经本地按需子进程（空闲 0 MB 内存）或云端中文 ASR 识别后，直接进入现有消息与取码管线。
      </p>

      <div className="panel-grid">
        <article className="panel-card">
          <h3>双引擎识别配置（本地优先 + 云端备选）</h3>
          <p className="field-hint">{asrNotice}</p>
          <div className="runtime-badges">
            <span className={asr?.local_runtime.sherpa_onnx_installed ? "badge ok" : "badge warn"}>
              sherpa-onnx：{asr?.local_runtime.sherpa_onnx_installed ? "已安装" : "未安装"}
            </span>
            <span className={asr?.local_runtime.ffmpeg_available ? "badge ok" : "badge warn"}>
              ffmpeg：{asr?.local_runtime.ffmpeg_available ? "可用" : "未安装"}
            </span>
            <span className={asr?.local_runtime.ready ? "badge ok" : "badge warn"}>
              本地模型：{asr?.local_runtime.model_file ? asr.local_runtime.model_file : "未找到"}
            </span>
          </div>

          <form className="stack-form" onSubmit={handleSaveAsr}>
            <label className="checkbox-row">
              <input
                type="checkbox"
                checked={asrEnabled}
                onChange={(e) => setAsrEnabled(e.target.checked)}
              />
              启用语音来电识别
            </label>
            <div className="form-row-2">
              <label>
                主引擎
                <select
                  value={primaryEngine}
                  onChange={(e) => setPrimaryEngine(e.target.value as "local" | "cloud")}
                >
                  <option value="local">本地按需识别（SenseVoice-int8，推荐）</option>
                  <option value="cloud">云端中文 ASR API</option>
                </select>
              </label>
              <label>
                备选引擎（失败或低置信度自动切换）
                <select
                  value={fallbackEngine}
                  onChange={(e) => setFallbackEngine(e.target.value as "local" | "cloud" | "none")}
                >
                  <option value="cloud">云端中文 ASR API</option>
                  <option value="local">本地按需识别</option>
                  <option value="none">不启用备选</option>
                </select>
              </label>
            </div>
            <label>
              本地模型目录（挂载卷路径，不打进镜像）
              <input
                type="text"
                value={localModelDir}
                onChange={(e) => setLocalModelDir(e.target.value)}
                placeholder="/data/voice-models/sensevoice-small-int8"
              />
            </label>
            <label>
              云端 ASR 接口地址（OpenAI 兼容 /v1/audio/transcriptions）
              <input
                type="url"
                value={cloudApiUrl}
                onChange={(e) => setCloudApiUrl(e.target.value)}
                placeholder="https://api.siliconflow.cn/v1/audio/transcriptions"
              />
            </label>
            <div className="form-row-2">
              <label>
                云端模型名
                <input
                  type="text"
                  value={cloudModel}
                  onChange={(e) => setCloudModel(e.target.value)}
                  placeholder="FunAudioLLM/SenseVoiceSmall"
                />
              </label>
              <label>
                云端 API Key（{asr?.cloud_api_key_configured ? "已加密保存，留空不改" : "未配置"}）
                <input
                  type="password"
                  value={cloudApiKey}
                  onChange={(e) => setCloudApiKey(e.target.value)}
                  placeholder="输入新的 API Key"
                />
              </label>
            </div>
            <label className="checkbox-row">
              <input
                type="checkbox"
                checked={fallbackLowConf}
                onChange={(e) => setFallbackLowConf(e.target.checked)}
              />
              主引擎未识别出高置信度重复验证码时自动调用备选引擎复核
            </label>
            <div className="action-row">
              <button type="submit" disabled={asrSaving}>
                {asrSaving ? "保存中…" : "保存语音识别配置"}
              </button>
              <label className="button-like secondary">
                {testBusy ? "识别测试中…" : "上传音频测试识别"}
                <input
                  type="file"
                  accept="audio/*,.wav,.m4a,.amr,.mp3,.ogg,.opus"
                  onChange={handleTestAudio}
                  hidden
                />
              </label>
            </div>
          </form>

          {testError && <p className="error-text">测试识别失败：{testError}</p>}
          {testResult && (
            <div className="test-result-box">
              <div>
                <strong>提取验证码：</strong>
                <code>{testResult.otp_code ?? "未提取到"}</code>
                {" · "}置信度：<strong>{testResult.confidence}</strong>
                {" · "}引擎：{testResult.engine_used ?? "无"}
              </div>
              <div>
                <strong>识别文本：</strong>
                {testResult.normalized_text || testResult.transcript || "（空）"}
              </div>
            </div>
          )}
        </article>

        <article className="panel-card">
          <h3>设备自动接听策略与窗口</h3>
          <p className="field-hint">{policyNotice}</p>
          {voiceDevices.length === 0 ? (
            <p className="section-note">暂无启用中的安卓采集端、Root 模块或 iOS WebMessage 设备。</p>
          ) : (
            <form className="stack-form" onSubmit={handleSavePolicy}>
              <label>
                选择支持语音接听的设备
                <select
                  value={selectedDeviceId}
                  onChange={(e) => setSelectedDeviceId(e.target.value)}
                >
                  {voiceDevices.map((dev) => (
                    <option key={dev.id} value={dev.id}>
                      {dev.name}（
                      {dev.client_type === "root_module"
                        ? "Root 模块"
                        : dev.client_type === "ios_webmessage"
                          ? "iOS WebMessage"
                          : "安卓 App"}
                      ）
                    </option>
                  ))}
                </select>
              </label>

              <div className="window-banner">
                <span>
                  当前窗口：
                  <strong>
                    {windowRemaining > 0
                      ? `已开启（剩 ${windowRemaining} 秒）`
                      : "未开启"}
                  </strong>
                </span>
                <div className="window-actions">
                  <input
                    type="number"
                    min={15}
                    max={900}
                    value={windowTtl}
                    onChange={(e) => setWindowTtl(Number(e.target.value) || 180)}
                    aria-label="窗口时长秒"
                  />
                  <button type="button" onClick={handleOpenWindow} disabled={policyBusy}>
                    立即开启接听窗口
                  </button>
                </div>
              </div>

              <label className="checkbox-row">
                <input
                  type="checkbox"
                  checked={policyEnabled}
                  onChange={(e) => setPolicyEnabled(e.target.checked)}
                />
                允许该设备执行语音来电自动接听与录音上传
              </label>
              <label>
                接听模式
                <select
                  value={policyMode}
                  onChange={(e) => setPolicyMode(e.target.value as DeviceVoicePolicy["mode"])}
                >
                  {(Object.keys(MODE_LABELS) as DeviceVoicePolicy["mode"][]).map((mode) => (
                    <option key={mode} value={mode}>
                      {MODE_LABELS[mode]}
                    </option>
                  ))}
                </select>
              </label>
              <div className="form-row-2">
                <label>
                  响铃延迟接听（秒）
                  <input
                    type="number"
                    min={0}
                    max={15}
                    value={answerDelay}
                    onChange={(e) => setAnswerDelay(Number(e.target.value) || 0)}
                  />
                </label>
                <label>
                  最长录音/自动挂断（秒）
                  <input
                    type="number"
                    min={10}
                    max={90}
                    value={maxRecord}
                    onChange={(e) => setMaxRecord(Number(e.target.value) || 30)}
                  />
                </label>
              </div>
              <label>
                常驻号段前缀白名单（逗号分隔，留空表示不限号段）
                <input
                  type="text"
                  value={prefixInput}
                  onChange={(e) => setPrefixInput(e.target.value)}
                  placeholder="95,400,106,0"
                />
              </label>
              <div className="form-row-2">
                <label className="checkbox-row">
                  <input
                    type="checkbox"
                    checked={autoHangup}
                    onChange={(e) => setAutoHangup(e.target.checked)}
                  />
                  到达最长时长后自动挂断
                </label>
                <label className="checkbox-row">
                  <input
                    type="checkbox"
                    checked={allowUnknown}
                    onChange={(e) => setAllowUnknown(e.target.checked)}
                  />
                  允许未知/隐藏号码
                </label>
              </div>
              <button type="submit" disabled={policyBusy}>
                {policyBusy ? "保存中…" : "保存设备接听策略"}
              </button>
            </form>
          )}
        </article>
      </div>

      <article className="panel-card" style={{ marginTop: "16px" }}>
        <div className="section-heading">
          <div>
            <h3>最近语音来电识别记录</h3>
            <span className="section-count">
              {recordsScope === "selected" && selectedDeviceId
                ? `当前接听设备：${deviceNameMap.get(selectedDeviceId) ?? selectedDeviceId.slice(0, 8)} · 共 ${voiceRecords.length} 条`
                : `全部设备 · 共 ${voiceRecords.length} 条`}
            </span>
          </div>
          <div className="action-row">
            <select
              aria-label="语音记录筛选范围"
              value={recordsScope}
              onChange={(e) => setRecordsScope(e.target.value as "selected" | "all")}
            >
              <option value="selected">仅看当前选中设备</option>
              <option value="all">查看全部设备</option>
            </select>
            <button
              type="button"
              className="secondary-button"
              onClick={() => void loadVoiceRecords()}
              disabled={recordsLoading}
            >
              {recordsLoading ? "刷新中…" : "刷新识别记录"}
            </button>
          </div>
        </div>
        {voiceRecords.length === 0 ? (
          <p className="section-note">
            暂无语音来电识别记录。挂断通话后，采集端会自动扫描系统通话录音并上传识别；如果一直为空，请先在手机 App 的「语音状态」里查看是否找到录音文件，并确认手机系统已开启通话自动录音。
          </p>
        ) : (
          <table aria-label="语音来电识别记录">
            <thead>
              <tr>
                <th>时间</th>
                <th>接听设备</th>
                <th>来电号码</th>
                <th>提取验证码</th>
                <th>识别内容</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              {voiceRecords.map((item) => (
                <tr key={item.id}>
                  <td>{new Date(item.received_at).toLocaleString()}</td>
                  <td>{deviceNameMap.get(item.device_id) ?? item.device_id.slice(0, 8)}</td>
                  <td>{item.sender}</td>
                  <td>
                    {item.otp_code ? <code>{item.otp_code}</code> : <span className="field-hint">未提取到</span>}
                  </td>
                  <td>{item.body ?? "（已清理）"}</td>
                  <td>
                    <div className="action-row">
                      {item.otp_code ? (
                        <button
                          type="button"
                          className="secondary-button"
                          onClick={() => {
                            void navigator.clipboard?.writeText(item.otp_code ?? "");
                            setCopiedId(item.id);
                            window.setTimeout(() => setCopiedId((cur) => (cur === item.id ? null : cur)), 2000);
                          }}
                        >
                          {copiedId === item.id ? "已复制" : "复制验证码"}
                        </button>
                      ) : null}
                      <button
                        type="button"
                        className="secondary-button"
                        onClick={() => void handleDeleteVoiceRecord(item)}
                      >
                        删除
                      </button>
                    </div>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </article>
    </section>
  );
}
