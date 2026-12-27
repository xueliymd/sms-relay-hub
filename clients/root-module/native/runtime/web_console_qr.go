package main

import "strings"

// classifyEnrollmentParseError separates expired QR codes from malformed/foreign QR text
// so the web console can tell the user what actually went wrong.
func classifyEnrollmentParseError(_ string, err error) string {
	if err != nil && strings.Contains(err.Error(), "expired") {
		return "enrollment_expired"
	}
	return "enrollment_invalid"
}

// webConsoleQRPatchScript overrides the legacy BarcodeDetector-only scanner with a
// resilient jsQR canvas fallback and a visible, scroll-into-view preview box.
const webConsoleQRPatchScript = `(() => {
  if (window.__relayQrPatched) return;
  window.__relayQrPatched = true;

  Object.assign(errorLabels, {
    enrollment_expired: '二维码已过期（默认 5 分钟有效），请在后台重新生成后再扫',
    enrollment_rejected_or_expired: '二维码已被使用、已被同设备新生成的二维码替换或已过期。请在后台重新生成一张后再扫',
    enrollment_client_type_mismatch: '这是给「安卓采集端 App」生成的二维码，Root 模块不能导入，请在设备列表选「Android Root」类型的设备生成二维码',
    enrollment_invalid: '二维码格式不正确或不是 sms-relay-enroll 配置二维码，请重新生成完整二维码'
  });

  const qrStatus = (text, level) => {
    const banner = document.getElementById('qr_banner');
    if (banner) {
      banner.textContent = text;
      banner.style.display = 'block';
      banner.style.color = level === 'ok' ? '#15803D' : (level === 'err' ? '#DC2626' : '#1E293B');
      banner.style.background = level === 'ok' ? '#F0FDF4' : (level === 'err' ? '#FEF2F2' : '#F8FAFC');
      banner.style.borderColor = level === 'ok' ? '#BBF7D0' : (level === 'err' ? '#FECACA' : '#E2E8F0');
    }
    try { setStatus(text); } catch (e) {
      const st = document.getElementById('status');
      if (st) st.textContent = text;
    }
  };

  const canvas = document.createElement('canvas');
  const ctx = canvas.getContext('2d', { willReadFrequently: true });
  let stream = null;
  let timer = 0;
  let scanning = false;
  let importing = false;
  let nativeDetector = null;
  let nativeUsable = false;
  let nativeFailCount = 0;
  let jsqrFailCount = 0;
  let startedAt = 0;
  let lastFrameSignal = 0;
  let lastVideoTime = -1;

  function hardStop() {
    scanning = false;
    if (timer) { clearTimeout(timer); timer = 0; }
    if (stream) {
      try { stream.getTracks().forEach(t => t.stop()); } catch (e) {}
      stream = null;
    }
    try {
      if (typeof qrStream !== 'undefined' && qrStream) {
        qrStream.getTracks().forEach(t => t.stop());
        qrStream = null;
      }
      if (typeof qrScanTimer !== 'undefined' && qrScanTimer) {
        clearTimeout(qrScanTimer);
        qrScanTimer = 0;
      }
    } catch (e) {}
    const video = document.getElementById('qr_video');
    if (video) {
      try { video.pause(); } catch (e) {}
      video.srcObject = null;
      video.hidden = true;
      video.style.display = 'none';
    }
    const wrap = document.getElementById('qr_preview_wrap');
    if (wrap) wrap.style.display = 'none';
  }

  async function decodeCanvasFrame(video) {
    if (typeof jsQR !== 'function') throw new Error('jsQR 解码器未加载');
    const vw = video.videoWidth || 640;
    const vh = video.videoHeight || 480;
    if (vw <= 0 || vh <= 0) return null;
    const maxSide = 560;
    const scale = Math.min(1, maxSide / Math.max(vw, vh));
    const w = Math.max(1, Math.round(vw * scale));
    const h = Math.max(1, Math.round(vh * scale));
    if (canvas.width !== w || canvas.height !== h) { canvas.width = w; canvas.height = h; }
    ctx.drawImage(video, 0, 0, w, h);
    const img = ctx.getImageData(0, 0, w, h);
    const res = jsQR(img.data, w, h, { inversionAttempts: 'dontInvert' });
    if (res && res.data) return res.data;
    return null;
  }

  async function tick() {
    if (!scanning) return;
    const video = document.getElementById('qr_video');
    if (!video || !stream) return;
    try {
      if (video.currentTime !== lastVideoTime) { lastVideoTime = video.currentTime; lastFrameSignal = Date.now(); }
      if (video.readyState >= 2 && video.videoWidth > 0) {
        let found = '';
        if (nativeUsable && nativeDetector) {
          try {
            const results = await nativeDetector.detect(video);
            nativeFailCount = 0;
            if (results && results.length && results[0].rawValue) found = results[0].rawValue;
          } catch (e) {
            nativeFailCount++;
            if (nativeFailCount >= 3) {
              nativeUsable = false;
              qrStatus('系统相机识别接口异常，已自动切换内置识别引擎继续扫码…', 'info');
            }
          }
        }
        if (!found && (!nativeUsable || !nativeDetector || nativeFailCount > 0)) {
          try {
            found = (await decodeCanvasFrame(video)) || '';
            jsqrFailCount = 0;
          } catch (err) {
            jsqrFailCount++;
            if (jsqrFailCount === 6) {
              qrStatus('二维码识别出错：' + (err && err.message ? err.message : String(err)) + '。可改用「选择二维码图片」或粘贴内容', 'err');
            }
          }
        }
        if (found && scanning && !importing) {
          await importText(found, true);
          return;
        }
        if (!found && scanning) {
          const secs = Math.round((Date.now() - startedAt) / 1000);
          if (lastFrameSignal > 0 && Date.now() - lastFrameSignal < 5000) {
            qrStatus('正在扫码中（请将二维码对准框内、保持光线充足；已等待 ' + secs + ' 秒）。识别不到时可截图后点「选择二维码图片」', 'info');
          }
        }
      } else {
        const waited = Date.now() - startedAt;
        if (waited > 8000) {
          qrStatus('摄像头已打开但画面迟迟未出帧（可能被其它相机应用占用），请点「停止扫描」后重试，或改用「选择二维码图片」', 'err');
        } else {
          qrStatus('正在启动摄像头画面…', 'info');
        }
      }
    } catch (err) {
      qrStatus('扫码循环异常：' + (err && err.message ? err.message : String(err)) + '，可改用「选择二维码图片」', 'err');
    }
    if (scanning) timer = setTimeout(tick, 200);
  }

  async function startScan() {
    hardStop();
    importing = false;
    const panel = document.getElementById('qr_preview_wrap');
    const card = panel ? panel.closest('.console-card') : null;
    if (card && card.classList.contains('is-collapsed')) card.classList.remove('is-collapsed');
    if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
      qrStatus('当前浏览器不支持网页相机。请改用「选择二维码图片」或直接粘贴二维码原文后点「导入二维码配置」', 'err');
      return;
    }
    qrStatus('正在请求摄像头权限并启动相机…', 'info');
    try {
      try {
        stream = await navigator.mediaDevices.getUserMedia({ video: { facingMode: 'environment' }, audio: false });
      } catch (e) {
        stream = await navigator.mediaDevices.getUserMedia({ video: true, audio: false });
      }
    } catch (err) {
      hardStop();
      const name = err && err.name ? err.name : '';
      const hint = name === 'NotAllowedError' ? '浏览器相机权限被拒绝，请到系统设置给浏览器开启相机权限'
        : (name === 'NotReadableError' ? '摄像头被其它应用占用，请关闭其它相机/扫码页面后重试' : '无法打开摄像头');
      qrStatus('相机启动失败：' + hint + '（' + (err && err.message ? err.message : name) + '）。也可改用「选择二维码图片」', 'err');
      return;
    }
    const video = document.getElementById('qr_video');
    const wrap = document.getElementById('qr_preview_wrap');
    if (wrap) wrap.style.display = 'block';
    video.hidden = false;
    video.style.display = 'block';
    video.setAttribute('playsinline', '');
    video.muted = true;
    video.srcObject = stream;
    try { await video.play(); } catch (e) {}

    nativeDetector = null;
    nativeUsable = false;
    nativeFailCount = 0;
    jsqrFailCount = 0;
    if ('BarcodeDetector' in window) {
      try {
        let supported = true;
        if (typeof BarcodeDetector.getSupportedFormats === 'function') {
          const fmts = await BarcodeDetector.getSupportedFormats();
          supported = Array.isArray(fmts) && fmts.indexOf('qr_code') >= 0;
        }
        if (supported) {
          nativeDetector = new BarcodeDetector({ formats: ['qr_code'] });
          nativeUsable = true;
        }
      } catch (e) { nativeUsable = false; nativeDetector = null; }
    }
    scanning = true;
    startedAt = Date.now();
    lastFrameSignal = Date.now();
    lastVideoTime = -1;
    qrStatus('请将后台生成的二维码放入下方取景框（内置识别引擎已就绪）', 'info');
    try { wrap.scrollIntoView({ behavior: 'smooth', block: 'center' }); } catch (e) { try { wrap.scrollIntoView(); } catch (e2) {} }
    timer = setTimeout(tick, 200);
  }

  async function importText(raw, fromCamera) {
    const text = String(raw || '').trim();
    if (!text) { qrStatus('请先扫描、选择图片，或在下方粘贴完整的配置二维码 JSON 后再点「导入二维码配置」', 'err'); return; }
    if (importing) return;
    importing = true;
    if (fromCamera) hardStop();
    qrStatus('已识别到二维码，正在向平台兑换 Root 模块配置（请勿重复操作）…', 'info');
    try {
      const saved = await api('/api/enrollment', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ qr_text: text }) });
      document.getElementById('base_url').value = saved.base_url || '';
      document.getElementById('device_id').value = saved.device_id || '';
      document.getElementById('allow_insecure_local_http').checked = Boolean(saved.allow_insecure_local_http);
      document.getElementById('enabled').checked = Boolean(saved.enabled);
      document.getElementById('hmac_secret').value = '';
      document.getElementById('replace_hmac_secret').checked = false;
      document.getElementById('qr_text').value = '';
      await load();
      const msg = '配置导入成功！设备 ' + (saved.device_id || '').slice(0, 8) + '…，凭据已写入并热生效';
      qrStatus(msg, 'ok');
      try { appendLog('扫码导入', msg); } catch (e) {}
      loadStatus();
    } catch (err) {
      const code = err && err.message ? err.message : String(err || 'request_failed');
      const reason = errorLabels[code] || ('导入失败：' + code);
      qrStatus('导入失败：' + reason, 'err');
      try { appendLog('扫码失败', reason); } catch (e) {}
    } finally {
      importing = false;
    }
  }

  async function decodeImageFile(file) {
    if (!file) return;
    qrStatus('正在读取并识别图片中的二维码…', 'info');
    try {
      let source = null, w = 0, h = 0, cleanup = null;
      if (typeof createImageBitmap === 'function') {
        source = await createImageBitmap(file);
        w = source.width; h = source.height;
        cleanup = () => { try { source.close(); } catch (e) {} };
      } else {
        source = await new Promise((resolve, reject) => {
          const url = URL.createObjectURL(file);
          const img = new Image();
          img.onload = () => { URL.revokeObjectURL(url); resolve(img); };
          img.onerror = () => { URL.revokeObjectURL(url); reject(new Error('图片加载失败')); };
          img.src = url;
        });
        w = source.naturalWidth || source.width; h = source.naturalHeight || source.height;
      }
      const scale = Math.min(1, 1200 / Math.max(w, h));
      const cw = Math.max(1, Math.round(w * scale));
      const ch = Math.max(1, Math.round(h * scale));
      canvas.width = cw; canvas.height = ch;
      ctx.drawImage(source, 0, 0, cw, ch);
      if (cleanup) cleanup();
      const imgData = ctx.getImageData(0, 0, cw, ch);
      let found = null;
      if (typeof jsQR === 'function') {
        found = jsQR(imgData.data, cw, ch, { inversionAttempts: 'attemptBoth' });
      }
      if (found && found.data) { await importText(found.data, false); return; }
      qrStatus('这张图片里没有识别到清晰的二维码，请截一张包含完整二维码方框的原图，或直接点「复制扫码内容」后粘贴导入', 'err');
    } catch (err) {
      qrStatus('图片识别失败：' + (err && err.message ? err.message : String(err)) + '，可直接粘贴二维码原文导入', 'err');
    }
  }

  function rebind(id, handler) {
    const old = document.getElementById(id);
    if (!old) return;
    const fresh = old.cloneNode(true);
    old.parentNode.replaceChild(fresh, old);
    fresh.addEventListener('click', handler);
  }

  (function setupDom() {
    const video = document.getElementById('qr_video');
    if (!video) return;
    const panel = video.closest('.qr-panel') || video.parentElement;
    const btnRow = panel.querySelector('.button-row');
    let wrap = document.getElementById('qr_preview_wrap');
    if (!wrap) {
      wrap = document.createElement('div');
      wrap.id = 'qr_preview_wrap';
      wrap.style.cssText = 'display:none;margin:10px 0 12px 0;padding:8px;border-radius:14px;background:#0F172A;border:1px solid #1E293B;';
      const innerTitle = document.createElement('div');
      innerTitle.textContent = '相机取景框（把二维码放进框内，识别到会自动导入）';
      innerTitle.style.cssText = 'color:#CBD5E1;font-size:12px;margin:0 0 6px 2px;';
      wrap.appendChild(innerTitle);
      video.style.width = '100%';
      video.style.height = '260px';
      video.style.objectFit = 'cover';
      video.style.borderRadius = '10px';
      video.style.background = '#000000';
      video.style.display = 'block';
      wrap.appendChild(video);
      panel.insertBefore(wrap, btnRow || panel.firstChild);
    }
    let banner = document.getElementById('qr_banner');
    if (!banner) {
      banner = document.createElement('div');
      banner.id = 'qr_banner';
      banner.style.cssText = 'display:none;margin:10px 0;padding:10px 12px;border-radius:10px;border:1px solid #E2E8F0;background:#F8FAFC;font-size:13px;line-height:1.5;word-break:break-all;';
      panel.insertBefore(banner, wrap);
    }
    qrStatus('扫码提示：已内置离线二维码识别引擎（兼容小米等国产浏览器）。相机不方便时可点「选择二维码图片」或直接粘贴二维码原文导入。', 'info');
  })();

  // Ensure switching bottom tabs away from Config also stops our scanner.
  if (typeof activateTab === 'function') {
    const origActivate = activateTab;
    activateTab = function (name, opts) {
      if (name !== 'transport') hardStop();
      return origActivate(name, opts);
    };
  }
  window.addEventListener('beforeunload', hardStop);

  rebind('scan_qr', startScan);
  rebind('stop_qr', () => { hardStop(); qrStatus('已停止扫描并关闭摄像头', 'info'); });
  rebind('choose_qr_image', () => { document.getElementById('qr_image').click(); });
  rebind('import_qr', () => { importText(document.getElementById('qr_text').value, false); });

  const oldFile = document.getElementById('qr_image');
  if (oldFile) {
    const freshFile = oldFile.cloneNode(true);
    oldFile.parentNode.replaceChild(freshFile, oldFile);
    freshFile.value = '';
    freshFile.removeAttribute('capture');
    freshFile.addEventListener('change', (ev) => {
      const f = ev.target.files && ev.target.files[0];
      ev.target.value = '';
      if (f) decodeImageFile(f);
    });
  }
})();`
