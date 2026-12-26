package io.smsrelay.collector

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

object VoiceUploadQueue {
    private const val QUEUE_DIR_NAME = "voice-upload-queue"
    private const val META_FILE = "meta.json"
    private const val PAYLOAD_FILE = "payload.json"
    private const val KEY_FILE = "idempotency.txt"
    private const val DISPLAY_NAME_FILE = "display_name.txt"
    private const val PERMANENT_FAIL_FILE = "failed_permanent"
    private const val MAX_JOB_AGE_MS = 24L * 60L * 60L * 1000L
    private val JOB_NAME_REGEX = Regex("""job-\d+-[a-f0-9]{8}""")

    private val networkConstraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()

    private fun queueRoot(context: Context): File =
        File(context.applicationContext.filesDir, QUEUE_DIR_NAME).apply { mkdirs() }

    private fun writeTextAtomic(target: File, content: String) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }

    fun enqueueCompletedCall(
        context: Context,
        caller: String,
        simSlot: Int?,
        subscriptionId: Int? = null,
        callStartMillis: Long,
        idleAtMillis: Long,
        durationSeconds: Double,
        customRecordDir: String,
        fallbackFile: File?,
    ): String {
        val appCtx = context.applicationContext
        sweepStaleJobs(appCtx)
        val jobName = "job-$idleAtMillis-${UUID.randomUUID().toString().take(8)}"
        val jobDir = File(queueRoot(appCtx), jobName)
        jobDir.mkdirs()

        if (fallbackFile != null && fallbackFile.isFile && fallbackFile.length() > 1024L) {
            val ext = fallbackFile.extension.lowercase().ifBlank { "m4a" }
            val target = File(jobDir, "fallback.$ext")
            runCatching {
                fallbackFile.inputStream().use { input -> target.outputStream().use { out -> input.copyTo(out) } }
            }
            runCatching { fallbackFile.delete() }
        }

        val meta = JSONObject()
            .put("caller", caller)
            .put("callStartMillis", callStartMillis)
            .put("idleAtMillis", idleAtMillis)
            .put("durationSeconds", roundDurationSeconds(durationSeconds))
            .put("customRecordDir", customRecordDir)
            .put("enqueuedAtMillis", System.currentTimeMillis())
        normalizeSimSlot(simSlot)?.let { meta.put("simSlot", it) }
        subscriptionId?.takeIf { it >= 0 }?.let { meta.put("subscriptionId", it) }
        writeTextAtomic(File(jobDir, META_FILE), meta.toString())

        enqueueJobWork(appCtx, jobName, initialDelayMillis = 0L)
        return jobName
    }

    /** 应用启动、网络恢复、看门狗唤醒时调用：补排所有未完成的语音上传任务，并清理超期目录。 */
    fun enqueuePendingSweep(context: Context) {
        val appCtx = context.applicationContext
        sweepStaleJobs(appCtx)
        val root = queueRoot(appCtx)
        val jobs = root.listFiles { file -> file.isDirectory && File(file, META_FILE).isFile }
            ?.sortedBy { it.lastModified() }
            .orEmpty()
        for (dir in jobs.take(8)) {
            if (File(dir, PERMANENT_FAIL_FILE).exists()) continue
            enqueueJobWork(appCtx, dir.name, initialDelayMillis = 0L)
        }
    }

    private fun sweepStaleJobs(context: Context) {
        val now = System.currentTimeMillis()
        val root = queueRoot(context)
        root.listFiles { file -> file.isDirectory }?.forEach { dir ->
            val meta = runCatching { JSONObject(File(dir, META_FILE).readText(Charsets.UTF_8)) }.getOrNull()
            val enqueuedAt = meta?.optLong("enqueuedAtMillis", dir.lastModified()) ?: dir.lastModified()
            if (now - enqueuedAt > MAX_JOB_AGE_MS) {
                runCatching { dir.deleteRecursively() }
            }
        }
        val fallbackDir = File(context.applicationContext.filesDir, "voice-fallback")
        fallbackDir.listFiles()?.forEach { file ->
            if (now - file.lastModified() > MAX_JOB_AGE_MS) runCatching { file.delete() }
        }
    }

    private fun workNameFor(jobName: String): String = "voice-upload-$jobName"

    private fun enqueueJobWork(context: Context, jobName: String, initialDelayMillis: Long) {
        if (!JOB_NAME_REGEX.matches(jobName)) return
        val request = OneTimeWorkRequestBuilder<VoiceUploadWorker>()
            .setInputData(workDataOf(KEY_JOB_NAME to jobName))
            .setConstraints(networkConstraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.SECONDS)
            .setInitialDelay(initialDelayMillis, TimeUnit.MILLISECONDS)
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(workNameFor(jobName), ExistingWorkPolicy.KEEP, request)
    }

    internal fun findSystemRecordingWithRetry(
        context: Context,
        meta: JSONObject,
        runAttemptCount: Int,
        isStopped: () -> Boolean,
        sleeper: (Long) -> Unit = { ms -> if (ms > 0) Thread.sleep(ms) },
    ): CapturedRecording? {
        val callStart = meta.optLong("callStartMillis", meta.optLong("idleAtMillis"))
        val caller = meta.optString("caller", "")
        val customDir = meta.optString("customRecordDir", "")
        // 首次执行最多等到挂断后约 20 秒，给 ColorOS/MIUI 的 MP3 编码与 MediaStore 入库留时间；
        // 重试时录音早已落盘或不存在，只做一次即时查询，不重复空等。
        val delays = if (runAttemptCount == 0) longArrayOf(0L, 3_000L, 5_000L, 6_000L, 6_000L) else longArrayOf(0L)
        for (delay in delays) {
            if (delay > 0L) sleeper(delay)
            if (isStopped()) return null
            val found = SystemCallRecordingFinder.captureLatestSince(
                context = context,
                customDir = customDir,
                callStartMillis = callStart,
                caller = caller,
                nowMillis = System.currentTimeMillis(),
            )
            if (found != null) return found
        }
        return null
    }

    internal fun findFallbackRecording(jobDir: File, meta: JSONObject): CapturedRecording? {
        val fallback = jobDir.listFiles { file ->
            file.isFile && file.name.startsWith("fallback.") && file.length() > 1024L
        }?.firstOrNull() ?: return null
        val bytes = runCatching { fallback.readBytes() }.getOrNull() ?: return null
        if (bytes.size <= 1024) return null
        val idleAt = meta.optLong("idleAtMillis", System.currentTimeMillis())
        return CapturedRecording(
            fileName = "app_mic_$idleAt.${fallback.extension.lowercase().ifBlank { "m4a" }}",
            extension = fallback.extension.lowercase().ifBlank { "m4a" },
            modifiedAtMillis = idleAt,
            audioBytes = bytes,
            sourceLabel = "app:mic_fallback",
            durationSecondsHint = meta.optDouble("durationSeconds", 0.0).takeIf { it > 0.0 },
        )
    }

    internal const val KEY_JOB_NAME = "job_name"

    /** 供 Worker 执行单个任务目录；返回值交给 WorkManager 调度。 */
    internal suspend fun runJob(
        appContext: Context,
        jobName: String,
        runAttemptCount: Int,
        isStopped: () -> Boolean,
    ): androidx.work.ListenableWorker.Result = withContext(Dispatchers.IO) {
        if (!JOB_NAME_REGEX.matches(jobName)) return@withContext androidx.work.ListenableWorker.Result.success()
        val jobDir = File(queueRoot(appContext), jobName)
        if (!jobDir.isDirectory) return@withContext androidx.work.ListenableWorker.Result.success()
        val metaFile = File(jobDir, META_FILE)
        val meta = runCatching { JSONObject(metaFile.readText(Charsets.UTF_8)) }.getOrNull()
        if (meta == null) {
            runCatching { jobDir.deleteRecursively() }
            return@withContext androidx.work.ListenableWorker.Result.success()
        }
        val store = VoiceSettingsStore(appContext)
        val now = System.currentTimeMillis()
        val enqueuedAt = meta.optLong("enqueuedAtMillis", now)
        if (now - enqueuedAt > MAX_JOB_AGE_MS) {
            runCatching { jobDir.deleteRecursively() }
            store.recordVoiceStatus("语音上传任务超过 24 小时未完成，已清理本地暂存")
            return@withContext androidx.work.ListenableWorker.Result.success()
        }
        if (File(jobDir, PERMANENT_FAIL_FILE).exists()) {
            return@withContext androidx.work.ListenableWorker.Result.failure()
        }

        val payloadFile = File(jobDir, PAYLOAD_FILE)
        val keyFile = File(jobDir, KEY_FILE)
        val displayNameFile = File(jobDir, DISPLAY_NAME_FILE)

        if (!payloadFile.isFile || payloadFile.length() == 0L || !keyFile.isFile) {
            val systemRecording = findSystemRecordingWithRetry(appContext, meta, runAttemptCount, isStopped)
            if (isStopped()) return@withContext androidx.work.ListenableWorker.Result.retry()
            val chosen = systemRecording ?: findFallbackRecording(jobDir, meta)
            if (chosen == null) {
                runCatching { jobDir.deleteRecursively() }
                store.recordVoiceStatus(
                    "通话已结束，未找到系统通话录音且本机录音不可用（请在电话设置开启所有通话录音，并授予麦克风与音频读取权限）",
                )
                return@withContext androidx.work.ListenableWorker.Result.success()
            }
            val duration = chosen.durationSecondsHint?.takeIf { it > 0.5 }
                ?: meta.optDouble("durationSeconds", 1.0)
            val simSlot = if (meta.has("simSlot") && !meta.isNull("simSlot")) meta.optInt("simSlot") else null
            val subscriptionId = if (meta.has("subscriptionId") && !meta.isNull("subscriptionId")) meta.optInt("subscriptionId") else null
            val (payloadString, idemKey) = VoiceRelayClient.buildPayloadJson(
                recording = chosen,
                caller = meta.optString("caller", ""),
                durationSeconds = duration,
                simSlot = simSlot,
                receivedAtIso = java.time.Instant.ofEpochMilli(chosen.modifiedAtMillis).toString(),
                subscriptionId = subscriptionId,
            )
            // 先落盘固定请求体再上传：此后任何重试/进程重启发送的都是逐字节相同的内容。
            writeTextAtomic(payloadFile, payloadString)
            writeTextAtomic(keyFile, idemKey)
            writeTextAtomic(displayNameFile, chosen.fileName)
            store.recordVoiceStatus("已捕获录音（${chosen.fileName}），正在上传识别…")
        }

        val config = SmsRelayRuntime.config(appContext)
        if (config == null) {
            store.recordVoiceStatus("平台连接配置未保存，录音已暂存本地，配置恢复后自动重试")
            return@withContext androidx.work.ListenableWorker.Result.retry()
        }

        val payloadString = runCatching { payloadFile.readText(Charsets.UTF_8) }.getOrNull()
            ?: return@withContext androidx.work.ListenableWorker.Result.retry()
        val idemKey = runCatching { keyFile.readText(Charsets.UTF_8).trim() }.getOrNull()
            ?: return@withContext androidx.work.ListenableWorker.Result.retry()
        val displayName = runCatching { displayNameFile.readText(Charsets.UTF_8).trim() }.getOrNull()
            ?.ifBlank { null } ?: "voice.m4a"

        val result = VoiceRelayClient.uploadRawPayload(config, payloadString, idemKey, displayName)
        val error = result.exceptionOrNull()
        if (error == null) {
            val msg = result.getOrThrow()
            runCatching { jobDir.deleteRecursively() }
            store.recordVoiceStatus(msg)
            return@withContext androidx.work.ListenableWorker.Result.success()
        }

        val httpStatus = (error as? VoiceHttpException)?.statusCode
        if (!isRetryableVoiceHttpStatus(httpStatus)) {
            runCatching { File(jobDir, PERMANENT_FAIL_FILE).writeText("1") }
            store.recordVoiceStatus("语音上传被拒绝（HTTP $httpStatus），录音保留 24 小时内备查且不再自动重试")
            return@withContext androidx.work.ListenableWorker.Result.failure()
        }

        store.recordVoiceStatus("语音上传暂未完成（${error.message ?: "网络异常"}），已本地暂存，将自动重试")
        androidx.work.ListenableWorker.Result.retry()
    }
}

class VoiceUploadWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): androidx.work.ListenableWorker.Result {
        val jobName = inputData.getString(VoiceUploadQueue.KEY_JOB_NAME)
            ?: return Result.success()
        return VoiceUploadQueue.runJob(applicationContext, jobName, runAttemptCount, ::isStopped)
    }
}
