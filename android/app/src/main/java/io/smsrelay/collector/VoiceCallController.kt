package io.smsrelay.collector

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.util.Log
import java.io.File
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

class VoiceSettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isLocalEnabled(): Boolean = prefs.getBoolean(KEY_LOCAL_ENABLED, false)

    fun setLocalEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_LOCAL_ENABLED, enabled).apply()
    }

    fun customRecordDir(): String = prefs.getString(KEY_CUSTOM_RECORD_DIR, "").orEmpty()

    fun setCustomRecordDir(path: String) {
        prefs.edit().putString(KEY_CUSTOM_RECORD_DIR, path.trim()).apply()
    }

    fun lastVoiceStatus(): String =
        sanitizeVoiceStatus(prefs.getString(KEY_LAST_STATUS, "未触发语音识别").orEmpty())

    fun recordVoiceStatus(status: String) {
        prefs.edit().putString(KEY_LAST_STATUS, sanitizeVoiceStatus(status)).apply()
    }

    fun hasCachedPolicy(): Boolean = prefs.getBoolean(KEY_HAS_REMOTE_POLICY, false)

    fun policyFetchedAtMillis(): Long = prefs.getLong(KEY_POLICY_FETCHED_AT, 0L)

    fun saveRemotePolicy(policy: VoicePolicyState) {
        val arr = JSONArray()
        policy.callerPrefixes.forEach { arr.put(it) }
        prefs.edit()
            .putBoolean(KEY_HAS_REMOTE_POLICY, true)
            .putLong(KEY_POLICY_FETCHED_AT, System.currentTimeMillis())
            .putBoolean(KEY_POLICY_ENABLED, policy.enabled)
            .putString(KEY_POLICY_MODE, policy.mode)
            .putBoolean(KEY_POLICY_WINDOW_ACTIVE, policy.windowActive)
            .putLong(KEY_POLICY_WINDOW_EXPIRES, policy.windowExpiresEpoch ?: 0L)
            .putBoolean(KEY_POLICY_SHOULD_ANSWER, policy.shouldAutoAnswerNow)
            .putInt(KEY_POLICY_ANSWER_DELAY, policy.answerDelaySeconds)
            .putInt(KEY_POLICY_MAX_RECORD, policy.maxRecordSeconds)
            .putBoolean(KEY_POLICY_AUTO_HANGUP, policy.autoHangup)
            .putString(KEY_POLICY_PREFIXES, arr.toString())
            .putBoolean(KEY_POLICY_ALLOW_UNKNOWN, policy.allowUnknownCallers)
            .apply()
    }

    fun loadRemotePolicy(): VoicePolicyState {
        val prefixesJson = prefs.getString(KEY_POLICY_PREFIXES, null)
        val prefixes = mutableListOf<String>()
        if (prefixesJson != null) {
            runCatching {
                val arr = JSONArray(prefixesJson)
                for (i in 0 until arr.length()) {
                    val item = arr.optString(i).trim()
                    if (item.isNotEmpty()) prefixes.add(item)
                }
            }
        }
        val expires = prefs.getLong(KEY_POLICY_WINDOW_EXPIRES, 0L)
        return VoicePolicyState(
            enabled = prefs.getBoolean(KEY_POLICY_ENABLED, false),
            mode = prefs.getString(KEY_POLICY_MODE, "window").orEmpty(),
            windowActive = prefs.getBoolean(KEY_POLICY_WINDOW_ACTIVE, false),
            windowExpiresEpoch = expires.takeIf { it > 0L },
            shouldAutoAnswerNow = prefs.getBoolean(KEY_POLICY_SHOULD_ANSWER, false),
            answerDelaySeconds = prefs.getInt(KEY_POLICY_ANSWER_DELAY, 2).coerceIn(0, 15),
            maxRecordSeconds = prefs.getInt(KEY_POLICY_MAX_RECORD, 30).coerceIn(5, 120),
            autoHangup = prefs.getBoolean(KEY_POLICY_AUTO_HANGUP, true),
            callerPrefixes = if (prefixesJson == null) listOf("95", "400", "106", "0") else prefixes,
            allowUnknownCallers = prefs.getBoolean(KEY_POLICY_ALLOW_UNKNOWN, true),
        )
    }

    private companion object {
        const val PREFS_NAME = "sms_relay_voice_settings"
        const val KEY_LOCAL_ENABLED = "local_enabled"
        const val KEY_CUSTOM_RECORD_DIR = "custom_record_dir"
        const val KEY_LAST_STATUS = "last_status"
        const val KEY_HAS_REMOTE_POLICY = "policy_has_remote"
        const val KEY_POLICY_FETCHED_AT = "policy_fetched_at_ms"
        const val KEY_POLICY_ENABLED = "policy_enabled"
        const val KEY_POLICY_MODE = "policy_mode"
        const val KEY_POLICY_WINDOW_ACTIVE = "policy_window_active"
        const val KEY_POLICY_WINDOW_EXPIRES = "policy_window_expires_epoch"
        const val KEY_POLICY_SHOULD_ANSWER = "policy_should_answer"
        const val KEY_POLICY_ANSWER_DELAY = "policy_answer_delay"
        const val KEY_POLICY_MAX_RECORD = "policy_max_record"
        const val KEY_POLICY_AUTO_HANGUP = "policy_auto_hangup"
        const val KEY_POLICY_PREFIXES = "policy_prefixes"
        const val KEY_POLICY_ALLOW_UNKNOWN = "policy_allow_unknown"
    }
}

class VoiceHttpException(val statusCode: Int, message: String) : RuntimeException(message)

object VoiceRelayClient {
    private const val TAG = "VoiceRelayClient"
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    private val policyClient = RelayHttp.client.newBuilder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .build()

    // 服务端本地模型最坏约 45s + 云端兜底约 25s，客户端读取预算必须大于该总预算。
    private val voiceUploadClient = RelayHttp.client.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(100, TimeUnit.SECONDS)
        .callTimeout(115, TimeUnit.SECONDS)
        .build()

    fun fetchPolicy(config: SmsRelayConfig): VoicePolicyState? {
        val timestamp = (System.currentTimeMillis() / 1000L).toString()
        val nonce = UUID.randomUUID().toString()
        val request = Request.Builder()
            .url("${config.baseUrl.trimEnd('/')}/api/v1/devices/${config.deviceId}/voice-policy")
            .header("X-Device-Id", config.deviceId)
            .header("X-Timestamp", timestamp)
            .header("X-Nonce", nonce)
            .header("X-Signature", SmsRelaySigner.sign(config.hmacSecret, timestamp, nonce, ""))
            .get()
            .build()
        return try {
            val body = policyClient.newCall(request).execute().use { response ->
                if (response.code !in 200..299) return null
                response.body?.string().orEmpty()
            }
            val obj = JSONObject(body)
            val prefixesArr = obj.optJSONArray("caller_prefixes")
            val prefixes = mutableListOf<String>()
            if (prefixesArr != null) {
                for (i in 0 until prefixesArr.length()) {
                    val item = prefixesArr.optString(i).trim()
                    if (item.isNotEmpty()) prefixes.add(item)
                }
            }
            val expires = obj.optLong("window_expires_epoch", 0L)
            VoicePolicyState(
                enabled = obj.optBoolean("enabled", false),
                mode = obj.optString("mode", "window"),
                windowActive = obj.optBoolean("window_active", false),
                windowExpiresEpoch = expires.takeIf { it > 0L },
                shouldAutoAnswerNow = obj.optBoolean("should_auto_answer_now", false),
                answerDelaySeconds = obj.optInt("answer_delay_seconds", 2).coerceIn(0, 15),
                maxRecordSeconds = obj.optInt("max_record_seconds", 30).coerceIn(5, 120),
                autoHangup = obj.optBoolean("auto_hangup", true),
                callerPrefixes = prefixes,
                allowUnknownCallers = obj.optBoolean("allow_unknown_callers", true),
            )
        } catch (error: Throwable) {
            Log.w(TAG, "拉取语音接听策略失败", error)
            null
        }
    }

    fun buildPayloadJson(
        recording: CapturedRecording,
        caller: String,
        durationSeconds: Double,
        simSlot: Int? = null,
        receivedAtIso: String? = null,
        subscriptionId: Int? = null,
    ): Pair<String, String> {
        val idempotencyKey = voiceAudioIdempotencyKey(recording.audioBytes)
        val payload = JSONObject()
            .put("schema_version", 1)
            .put("client_message_id", idempotencyKey)
            .put("sender", caller.ifBlank { "未知来电" })
            .put("received_at", receivedAtIso ?: Instant.ofEpochMilli(recording.modifiedAtMillis).toString())
            .put("audio_format", recording.extension.lowercase().ifBlank { "wav" })
            .put("audio_filename", recording.fileName)
            .put("duration_seconds", roundDurationSeconds(durationSeconds))
            .put("audio_base64", Base64.getEncoder().encodeToString(recording.audioBytes))
            .put(
                "metadata",
                JSONObject()
                    .put("capture_mode", "android_app")
                    .put("source", recording.sourceLabel)
                    .apply { if (subscriptionId != null) put("subscription_id", subscriptionId) },
            )
        val slot = normalizeSimSlot(simSlot)
        if (slot != null) payload.put("sim_slot", slot)
        return payload.toString() to idempotencyKey
    }

    fun uploadRecording(
        config: SmsRelayConfig,
        recording: CapturedRecording,
        caller: String,
        durationSeconds: Double,
        simSlot: Int? = null,
        receivedAtIso: String? = null,
        subscriptionId: Int? = null,
    ): Result<String> {
        val (payloadString, idempotencyKey) = buildPayloadJson(
            recording = recording,
            caller = caller,
            durationSeconds = durationSeconds,
            simSlot = simSlot,
            receivedAtIso = receivedAtIso,
            subscriptionId = subscriptionId,
        )
        return uploadRawPayload(config, payloadString, idempotencyKey, recording.fileName)
    }

    /** 重试时发送完全相同的 payloadString 字节，保证服务端 request_hash 一致只走 duplicate 去重。 */
    fun uploadRawPayload(
        config: SmsRelayConfig,
        payloadString: String,
        idempotencyKey: String,
        displayFileName: String = "voice",
    ): Result<String> {
        return runCatching {
            val payload = payloadString.toByteArray(Charsets.UTF_8)
            val timestamp = (System.currentTimeMillis() / 1000L).toString()
            val nonce = UUID.randomUUID().toString()
            val request = Request.Builder()
                .url("${config.baseUrl.trimEnd('/')}/api/v1/ingest/voice-call")
                .header("Content-Type", "application/json")
                .header("X-Device-Id", config.deviceId)
                .header("X-Timestamp", timestamp)
                .header("X-Nonce", nonce)
                .header("X-Signature", SmsRelaySigner.sign(config.hmacSecret, timestamp, nonce, payloadString))
                .header("X-Idempotency-Key", idempotencyKey)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            voiceUploadClient.newCall(request).execute().use { response ->
                val status = response.code
                val respText = runCatching { response.body?.string().orEmpty() }.getOrDefault("")
                if (status !in 200..299) {
                    val codeMsg = runCatching {
                        JSONObject(respText).optJSONObject("error")?.optString("code").orEmpty()
                    }.getOrDefault("")
                    throw VoiceHttpException(status, "HTTP $status${if (codeMsg.isNotBlank()) " ($codeMsg)" else ""}")
                }
                val respObj = runCatching { JSONObject(respText) }.getOrNull()
                val duplicate = respObj?.optBoolean("duplicate", false) == true
                val otp = if (respObj != null && !respObj.isNull("otp_code")) {
                    respObj.optString("otp_code").trim()
                } else {
                    ""
                }.takeUnless { it.equals("null", ignoreCase = true) }.orEmpty()
                val transcript = if (respObj != null && !respObj.isNull("transcript")) {
                    respObj.optString("transcript").trim()
                } else {
                    ""
                }
                val suffix = if (duplicate) "（重复请求已去重）" else ""
                when {
                    otp.isNotBlank() -> "识别成功（${displayFileName}），验证码 $otp$suffix"
                    transcript.isNotBlank() && !transcript.startsWith("[语音来电未识别出文字]") ->
                        "已转文字（${displayFileName}）${suffix}：${transcript.take(80)}"
                    else -> "录音已上传$suffix，未提取到语音验证码（${displayFileName}）"
                }
            }
        }
    }
}

data class CapturedRecording(
    val fileName: String,
    val extension: String,
    val modifiedAtMillis: Long,
    val audioBytes: ByteArray,
    val sourceLabel: String,
    val durationSecondsHint: Double? = null,
)

object SystemCallRecordingFinder {
    private val audioExtensions = setOf("wav", "m4a", "amr", "aac", "mp3", "ogg", "opus", "3gp", "awb", "flac")
    private const val MAX_AUDIO_BYTES = 10 * 1024 * 1024

    private class ScoredCandidate(
        val score: Int,
        val modifiedMillis: Long,
        val uri: Uri?,
        val file: File?,
        val displayName: String,
        val extension: String,
        val relativePath: String,
        val durationSecondsHint: Double?,
    )

    private fun candidateDirectories(customDir: String): List<File> {
        val ext = Environment.getExternalStorageDirectory()
        val dirs = mutableListOf<File>()
        if (customDir.isNotBlank()) dirs.add(File(customDir))
        listOf(
            "Music/Recordings/Call Recordings",
            "Music/Recordings/Call recordings",
            "Recordings/Call Recordings",
            "Recordings/Call recordings",
            "Recordings/Call",
            "Record/Call",
            "MIUI/sound_recorder/call_rec",
            "Sounds/CallRecord",
            "CallRecordings",
            "BCR",
        ).forEach { rel -> dirs.add(File(ext, rel)) }
        return dirs.distinctBy { it.absolutePath }.filter { it.isDirectory }
    }

    private fun listAudioFilesRecursive(dir: File, depth: Int): List<File> {
        if (depth < 0 || !dir.isDirectory) return emptyList()
        val children = dir.listFiles() ?: return emptyList()
        val result = mutableListOf<File>()
        for (child in children) {
            if (child.isFile) {
                result.add(child)
            } else if (child.isDirectory && depth > 0) {
                result.addAll(listAudioFilesRecursive(child, depth - 1))
            }
        }
        return result
    }

    fun captureLatestSince(
        context: Context,
        customDir: String,
        callStartMillis: Long,
        caller: String = "",
        nowMillis: Long = System.currentTimeMillis(),
    ): CapturedRecording? {
        val candidates = mutableListOf<ScoredCandidate>()
        collectMediaStoreCandidates(context, callStartMillis, caller, nowMillis, candidates)
        if (Build.VERSION.SDK_INT < 29 || customDir.isNotBlank()) {
            collectFileCandidates(customDir, callStartMillis, caller, nowMillis, candidates)
        }
        val ordered = candidates.sortedWith(
            compareByDescending<ScoredCandidate> { it.score }.thenByDescending { it.modifiedMillis },
        )
        for (candidate in ordered) {
            val bytes = readCandidateBytes(context, candidate) ?: continue
            if (bytes.size <= 1024 || bytes.size > MAX_AUDIO_BYTES) continue
            return CapturedRecording(
                fileName = candidate.displayName,
                extension = candidate.extension.ifBlank { "wav" },
                modifiedAtMillis = candidate.modifiedMillis,
                audioBytes = bytes,
                sourceLabel = "system:${candidate.relativePath.take(40)}",
                durationSecondsHint = candidate.durationSecondsHint,
            )
        }
        return null
    }

    private fun readCandidateBytes(context: Context, candidate: ScoredCandidate): ByteArray? {
        return runCatching {
            if (candidate.uri != null) {
                context.contentResolver.openInputStream(candidate.uri)?.use { input ->
                    input.readBytes()
                }
            } else {
                candidate.file?.takeIf { it.isFile && it.canRead() }?.readBytes()
            }
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    private fun collectMediaStoreCandidates(
        context: Context,
        callStartMillis: Long,
        caller: String,
        nowMillis: Long,
        out: MutableList<ScoredCandidate>,
    ) {
        val hasPermission = if (Build.VERSION.SDK_INT >= 33) {
            context.checkSelfPermission(Manifest.permission.READ_MEDIA_AUDIO) == PackageManager.PERMISSION_GRANTED
        } else {
            context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }
        if (!hasPermission) return

        val sinceSeconds = ((callStartMillis - 30_000L).coerceAtLeast(0L)) / 1000L
        val projection = buildList {
            add(MediaStore.Audio.Media._ID)
            add(MediaStore.Audio.Media.DISPLAY_NAME)
            add(MediaStore.Audio.Media.DATE_MODIFIED)
            add(MediaStore.Audio.Media.SIZE)
            add(MediaStore.Audio.Media.DURATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.Audio.Media.RELATIVE_PATH)
            }
        }.toTypedArray()

        val selection = "(${MediaStore.Audio.Media.DATE_MODIFIED} >= ?)"
        val selectionArgs = arrayOf(sinceSeconds.toString())
        val sortOrder = "${MediaStore.Audio.Media.DATE_MODIFIED} DESC"

        runCatching {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder,
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val nameIdx = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val modIdx = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_MODIFIED)
                val sizeIdx = cursor.getColumnIndex(MediaStore.Audio.Media.SIZE)
                val durIdx = cursor.getColumnIndex(MediaStore.Audio.Media.DURATION)
                val relIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Audio.Media.RELATIVE_PATH)
                } else {
                    -1
                }
                var scanned = 0
                while (cursor.moveToNext() && scanned < 300) {
                    scanned++
                    val name = cursor.getString(nameIdx).orEmpty()
                    val ext = name.substringAfterLast('.', "").lowercase()
                    if (ext !in audioExtensions) continue
                    val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
                    val modMillis = cursor.getLong(modIdx) * 1000L
                    val relPath = if (relIdx >= 0) cursor.getString(relIdx).orEmpty() else ""
                    val score = scoreSystemRecordingCandidate(
                        displayName = name,
                        relativePath = relPath,
                        modifiedMillis = modMillis,
                        sizeBytes = if (size > 0) size else 2_048L,
                        caller = caller,
                        callStartMillis = callStartMillis,
                        nowMillis = nowMillis,
                    )
                    if (score <= 0) continue
                    val id = cursor.getLong(idIdx)
                    val durMs = if (durIdx >= 0) cursor.getLong(durIdx) else 0L
                    out.add(
                        ScoredCandidate(
                            score = score,
                            modifiedMillis = modMillis,
                            uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id),
                            file = null,
                            displayName = name,
                            extension = ext,
                            relativePath = relPath,
                            durationSecondsHint = if (durMs > 0) durMs / 1000.0 else null,
                        ),
                    )
                }
            }
        }
    }

    private fun collectFileCandidates(
        customDir: String,
        callStartMillis: Long,
        caller: String,
        nowMillis: Long,
        out: MutableList<ScoredCandidate>,
    ) {
        runCatching {
            candidateDirectories(customDir)
                .flatMap { dir -> listAudioFilesRecursive(dir, 2) }
                .forEach { file ->
                    val relPath = file.parentFile?.absolutePath.orEmpty()
                    val score = scoreSystemRecordingCandidate(
                        displayName = file.name,
                        relativePath = relPath,
                        modifiedMillis = file.lastModified(),
                        sizeBytes = file.length(),
                        caller = caller,
                        callStartMillis = callStartMillis,
                        nowMillis = nowMillis,
                    )
                    if (score > 0) {
                        out.add(
                            ScoredCandidate(
                                score = score - 5,
                                modifiedMillis = file.lastModified(),
                                uri = null,
                                file = file,
                                displayName = file.name,
                                extension = file.extension.lowercase(),
                                relativePath = relPath,
                                durationSecondsHint = null,
                            ),
                        )
                    }
                }
        }
    }
}

object VoicePolicySync {
    private val running = AtomicBoolean(false)
    @Volatile private var lastFetchAt = 0L
    @Volatile private var lastRingFetchAt = 0L

    fun refreshAsync(context: Context, force: Boolean = false) {
        val appCtx = context.applicationContext
        val store = VoiceSettingsStore(appCtx)
        if (!store.isLocalEnabled()) return
        val now = System.currentTimeMillis()
        if (!force && now - lastFetchAt < 10_000L) return
        if (!running.compareAndSet(false, true)) return
        lastFetchAt = now
        Thread {
            try {
                val config = SmsRelayRuntime.config(appCtx) ?: return@Thread
                VoiceRelayClient.fetchPolicy(config)?.let { store.saveRemotePolicy(it) }
            } finally {
                running.set(false)
            }
        }.apply {
            name = "voice-policy-sync"
            isDaemon = true
            start()
        }
    }

    /** Called when a ringing call was NOT matched by cached policy (or cache is stale). */
    fun shouldRingFetch(nowMillis: Long): Boolean {
        if (nowMillis - lastRingFetchAt < 4_000L) return false
        lastRingFetchAt = nowMillis
        return true
    }
}

/**
 * 监听系统来电状态：
 * 1) RINGING：本地缓存策略立即判定（0 网络延迟），过期窗口绝不自动接听；
 * 2) OFFHOOK：真正接通后才启动兜底录音、并从接通时刻起算自动挂断倒计时；
 * 3) IDLE：无条件停止并释放录音器、取消全部延迟回调；仅已接通的受管通话进入持久上传队列。
 */
class VoiceCallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val appCtx = context.applicationContext
        val store = VoiceSettingsStore(appCtx)
        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        @Suppress("DEPRECATION")
        val incomingFromIntent = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
        val simSlot = extractSlotFromIntent(intent)
        val simSubscriptionId = extractSubscriptionFromIntent(intent)

        when (state) {
            TelephonyManager.EXTRA_STATE_RINGING -> handleRinging(appCtx, store, incomingFromIntent, simSlot, simSubscriptionId)
            TelephonyManager.EXTRA_STATE_OFFHOOK -> handleOffhook(appCtx, store)
            TelephonyManager.EXTRA_STATE_IDLE -> handleIdle(appCtx, store)
        }
    }

    private fun handleRinging(
        appCtx: Context,
        store: VoiceSettingsStore,
        incomingFromIntent: String?,
        simSlot: Int?,
        simSubscriptionId: Int?,
    ) {
        val now = System.currentTimeMillis()
        val caller = incomingFromIntent.orEmpty().trim()
        val cachedPolicy = store.loadRemotePolicy()
        val plan: RingPlan
        synchronized(guardLock) {
            plan = guard.beginRinging(
                caller = caller,
                simSlot = simSlot,
                nowMillis = now,
                policy = cachedPolicy,
                localEnabled = store.isLocalEnabled(),
                relayEnabled = RelaySwitch.isEnabled(appCtx),
                simSubscriptionId = simSubscriptionId,
            )
            pendingRingToken = plan.generation
        }

        if (plan.shouldAutoAnswer) {
            acquireCallWakeLock(appCtx, cachedPolicy.maxRecordSeconds)
            store.recordVoiceStatus(
                "匹配语音来电（${maskCommandSender(caller.ifBlank { "未知来电" })}），约 ${plan.delayMillis / 1000} 秒后自动接听",
            )
            scheduleAnswer(appCtx, store, plan.generation, plan.delayMillis)
        }

        // When cached policy says "do not answer", scripts may have JUST opened the
        // answer window via POST /voice/window. Fetch fresh policy immediately so
        // ringing is answered within ~0.3s instead of missing the whole call.
        val cacheStale = !store.hasCachedPolicy() || now - store.policyFetchedAtMillis() > 30_000L
        val shouldFetchNow = !plan.shouldAutoAnswer &&
            store.isLocalEnabled() &&
            RelaySwitch.isEnabled(appCtx) &&
            VoicePolicySync.shouldRingFetch(now)
        if (cacheStale || shouldFetchNow) {
            val ringGeneration = plan.generation
            val config = SmsRelayRuntime.config(appCtx)
            if (config != null) {
                Thread {
                    val fresh = VoiceRelayClient.fetchPolicy(config) ?: return@Thread
                    store.saveRemotePolicy(fresh)
                    mainHandler.post {
                        val newPlan: RingPlan? = synchronized(guardLock) {
                            val stillPending = pendingRingToken == ringGeneration &&
                                guard.canRunDelayed(ringGeneration, VoiceCallPhase.RINGING_HANDLED, VoiceCallPhase.IDLE) &&
                                guard.phase != VoiceCallPhase.OFFHOOK_HANDLED &&
                                guard.phase != VoiceCallPhase.ANSWER_SCHEDULED
                            val stillRinging = System.currentTimeMillis() - now < 20_000L
                            if (stillPending && stillRinging) {
                                val checkNow = System.currentTimeMillis()
                                if (fresh.shouldAutoAnswer(caller, checkNow / 1000L)) {
                                    guard.beginRinging(
                                        caller = caller,
                                        simSlot = simSlot,
                                        nowMillis = checkNow,
                                        policy = fresh,
                                        localEnabled = store.isLocalEnabled(),
                                        relayEnabled = RelaySwitch.isEnabled(appCtx),
                                        simSubscriptionId = simSubscriptionId,
                                    ).takeIf { it.shouldAutoAnswer }
                                } else {
                                    null
                                }
                            } else {
                                null
                            }
                        }
                        if (newPlan != null) {
                            acquireCallWakeLock(appCtx, fresh.maxRecordSeconds)
                            store.recordVoiceStatus(
                                "匹配语音来电（${maskCommandSender(caller.ifBlank { "未知来电" })}），准备自动接听",
                            )
                            scheduleAnswer(appCtx, store, newPlan.generation, 500L)
                        }
                    }
                }.apply {
                    name = "voice-policy-ring-fetch"
                    isDaemon = true
                    start()
                }
            }
        }
    }

    private fun scheduleAnswer(
        appCtx: Context,
        store: VoiceSettingsStore,
        generation: Long,
        delayMillis: Long,
    ) {
        scheduleForGeneration(answerCallbacks, generation, delayMillis) {
            val allowed = synchronized(guardLock) {
                if (!guard.canRunDelayed(generation, VoiceCallPhase.RINGING_HANDLED)) {
                    false
                } else {
                    guard.markAnswerScheduled(generation)
                }
            }
            if (!allowed) return@scheduleForGeneration
            synchronized(guardLock) {
                if (pendingRingToken == generation) pendingRingToken = null
            }
            acceptCall(appCtx)
            store.recordVoiceStatus("已执行自动接听，等待通话接通…")
            scheduleForGeneration(answerCallbacks, generation, 1_500L) {
                val shouldEnsure = synchronized(guardLock) { guard.isOffhookGeneration(generation) }
                if (shouldEnsure) startFallbackCallRecorder(appCtx, store, generation)
            }
        }
    }

    private fun handleOffhook(appCtx: Context, store: VoiceSettingsStore) {
        val now = System.currentTimeMillis()
        val gen: Long
        val policy: VoicePolicyState
        synchronized(guardLock) {
            val resolvedGen = guard.onOffhook(now) ?: return
            gen = resolvedGen
            pendingRingToken = null
            policy = store.loadRemotePolicy()
        }
        cancelCallbacksForGeneration(answerCallbacks, gen)
        startFallbackCallRecorder(appCtx, store, gen)
        store.recordVoiceStatus("通话已接通，本机同步录音中（最长 ${policy.maxRecordSeconds} 秒自动挂断）")

        if (policy.autoHangup) {
            scheduleForGeneration(hangupCallbacks, gen, policy.maxRecordSeconds.coerceIn(5, 120) * 1_000L) {
                val stillActive = synchronized(guardLock) { guard.isOffhookGeneration(gen) }
                if (stillActive) {
                    endCall(appCtx)
                    store.recordVoiceStatus("已到时自动挂断（${policy.maxRecordSeconds} 秒），等待录音上传识别…")
                }
            }
        }
    }

    private fun handleIdle(appCtx: Context, store: VoiceSettingsStore) {
        val now = System.currentTimeMillis()
        val session: EndedVoiceSession
        synchronized(guardLock) {
            session = guard.onIdle(now)
            pendingRingToken = null
        }
        cancelAllCallbacks()
        val fallbackFile = stopFallbackCallRecorder(appCtx)
        releaseCallWakeLock()

        if (!session.handled) {
            runCatching { fallbackFile?.delete() }
            return
        }
        if (!session.wasOffhook) {
            runCatching { fallbackFile?.delete() }
            store.recordVoiceStatus("来电在接通前已结束，未上传录音（避免误传未接通电话）")
            return
        }

        val durationSec = roundDurationSeconds(
            (session.idleAtMillis - session.offhookAtMillis).coerceAtLeast(1_000L) / 1_000.0,
        )
        store.recordVoiceStatus("通话结束（${durationSec.toInt()} 秒），录音已加入上传识别队列…")
        val pending = goAsync()
        Thread {
            try {
                VoiceUploadQueue.enqueueCompletedCall(
                    context = appCtx,
                    caller = session.caller,
                    simSlot = session.simSlot,
                    subscriptionId = session.simSubscriptionId,
                    callStartMillis = session.offhookAtMillis,
                    idleAtMillis = session.idleAtMillis,
                    durationSeconds = durationSec,
                    customRecordDir = store.customRecordDir(),
                    fallbackFile = fallbackFile,
                )
            } catch (error: Throwable) {
                Log.w(TAG, "语音入队失败", error)
                store.recordVoiceStatus("语音入队失败：${error.message ?: "存储异常"}")
            } finally {
                pending.finish()
            }
        }.apply {
            name = "voice-enqueue"
            isDaemon = true
            start()
        }
    }

    private fun extractSlotFromIntent(intent: Intent): Int? {
        val extras: Bundle = intent.extras ?: return null
        val map = HashMap<String, Any?>()
        for (key in SmsSubscriptionHintResolver.relevantKeys()) {
            map[key] = runCatching { extras.get(key) }.getOrNull()
        }
        return extractVoiceSimSlot(map)
    }

    private fun extractSubscriptionFromIntent(intent: Intent): Int? {
        val extras: Bundle = intent.extras ?: return null
        val map = HashMap<String, Any?>()
        for (key in SmsSubscriptionHintResolver.relevantKeys()) {
            map[key] = runCatching { extras.get(key) }.getOrNull()
        }
        return extractVoiceSubscriptionId(map)
    }

    @Synchronized
    private fun startFallbackCallRecorder(context: Context, store: VoiceSettingsStore, generation: Long) {
        if (fallbackRecorder != null && fallbackRecorderGeneration == generation) return
        if (fallbackRecorder != null) stopFallbackCallRecorder(context)
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            store.recordVoiceStatus("未授予麦克风权限：将仅尝试获取系统通话录音（可点「接听与录音权限」授权）")
            return
        }
        val dir = File(context.filesDir, "voice-fallback").apply { mkdirs() }
        val outFile = File(dir, "fallback_${generation}_${System.currentTimeMillis()}.m4a")
        val audioManager = context.getSystemService(AudioManager::class.java)
        if (audioManager != null) {
            previousSpeakerState = audioManager.isSpeakerphoneOn
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = true
        }
        val sources = listOf(
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        )
        var started = false
        for (source in sources) {
            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            val ok = runCatching {
                recorder.setAudioSource(source)
                recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                recorder.setAudioSamplingRate(16_000)
                recorder.setAudioEncodingBitRate(32_000)
                recorder.setOutputFile(outFile.absolutePath)
                recorder.prepare()
                recorder.start()
                true
            }.getOrDefault(false)
            if (ok) {
                fallbackRecorder = recorder
                fallbackRecorderFile = outFile
                fallbackRecorderGeneration = generation
                started = true
                break
            } else {
                runCatching { recorder.reset() }
                runCatching { recorder.release() }
            }
        }
        if (!started) {
            runCatching { outFile.delete() }
            previousSpeakerState?.let { prev ->
                runCatching {
                    @Suppress("DEPRECATION")
                    audioManager?.isSpeakerphoneOn = prev
                }
                previousSpeakerState = null
            }
            Log.w(TAG, "本机麦克风兜底录音启动失败，将依赖系统通话录音")
        }
    }

    @Synchronized
    private fun stopFallbackCallRecorder(context: Context): File? {
        val recorder = fallbackRecorder
        val outFile = fallbackRecorderFile
        fallbackRecorder = null
        fallbackRecorderFile = null
        fallbackRecorderGeneration = 0L
        if (recorder != null) {
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
        }
        previousSpeakerState?.let { prev ->
            runCatching {
                val audioManager = context.getSystemService(AudioManager::class.java)
                @Suppress("DEPRECATION")
                audioManager?.isSpeakerphoneOn = prev
            }
            previousSpeakerState = null
        }
        if (outFile == null) return null
        return if (outFile.isFile && outFile.length() > 1024L) outFile else {
            runCatching { outFile.delete() }
            null
        }
    }

    private fun scheduleForGeneration(
        bucket: HashMap<Long, MutableList<Runnable>>,
        generation: Long,
        delayMillis: Long,
        action: () -> Unit,
    ) {
        lateinit var wrapper: Runnable
        wrapper = Runnable {
            synchronized(callbackLock) {
                bucket[generation]?.remove(wrapper)
            }
            try {
                action()
            } catch (error: Throwable) {
                Log.w(TAG, "语音定时任务执行异常", error)
            }
        }
        synchronized(callbackLock) {
            bucket.getOrPut(generation) { mutableListOf() }.add(wrapper)
        }
        mainHandler.postDelayed(wrapper, delayMillis)
    }

    private fun cancelCallbacksForGeneration(
        bucket: HashMap<Long, MutableList<Runnable>>,
        generation: Long,
    ) {
        val toRemove: List<Runnable> = synchronized(callbackLock) {
            bucket.remove(generation).orEmpty()
        }
        toRemove.forEach { mainHandler.removeCallbacks(it) }
    }

    private fun cancelAllCallbacks() {
        val all = synchronized(callbackLock) {
            val copy = answerCallbacks.values.flatten() + hangupCallbacks.values.flatten()
            answerCallbacks.clear()
            hangupCallbacks.clear()
            copy
        }
        all.forEach { mainHandler.removeCallbacks(it) }
    }

    private fun acceptCall(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (context.checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) return
        runCatching {
            val tm = context.getSystemService(TelecomManager::class.java)
            @Suppress("DEPRECATION")
            tm?.acceptRingingCall()
        }
    }

    private fun endCall(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        if (context.checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) return
        runCatching {
            val tm = context.getSystemService(TelecomManager::class.java)
            @Suppress("DEPRECATION")
            tm?.endCall()
        }
    }

    private fun acquireCallWakeLock(context: Context, maxRecordSeconds: Int) {
        runCatching {
            releaseCallWakeLock()
            val pm = context.getSystemService(PowerManager::class.java) ?: return
            val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "smsrelay:voice_call")
            lock.setReferenceCounted(false)
            lock.acquire((maxRecordSeconds.coerceIn(5, 120) + 60L) * 1_000L)
            callWakeLock = lock
        }
    }

    private fun releaseCallWakeLock() {
        runCatching {
            callWakeLock?.let { if (it.isHeld) it.release() }
        }
        callWakeLock = null
    }

    companion object {
        private const val TAG = "VoiceCallReceiver"
        private val mainHandler = Handler(Looper.getMainLooper())
        private val guardLock = Any()
        private val callbackLock = Any()
        private val guard = VoiceCallSessionGuard()
        private val answerCallbacks = HashMap<Long, MutableList<Runnable>>()
        private val hangupCallbacks = HashMap<Long, MutableList<Runnable>>()
        @Volatile private var pendingRingToken: Long? = null

        private var fallbackRecorder: MediaRecorder? = null
        private var fallbackRecorderFile: File? = null
        private var fallbackRecorderGeneration: Long = 0L
        private var previousSpeakerState: Boolean? = null
        private var callWakeLock: PowerManager.WakeLock? = null
    }
}
