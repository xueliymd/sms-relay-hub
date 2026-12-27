package io.smsrelay.collector

import android.content.Context
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * SIM 档案主动上报器（严格事件驱动，不做任何定时轮询）：
 * - 首次配置 / App 启动 / 保存配置后：本地无成功指纹时上报一次；
 * - 返回 App（onResume）或用户完成权限开启：重新读取当前在用 SIM 与指纹比较，
 *   只有「卡槽列表、subId、运营商或本机号码」发生变化（或上次上报失败未确认）才真正发包；
 * - 短信广播解析出新的卡槽或号码时调用 [offerObserved]：本地缓存里还没有这个卡槽、
 *   或该卡槽新出现了以前没上报成功的手机号时，合并后触发一次上报；
 * - 平台对上报做幂等合并（绝不覆盖手动绑定手机号），返回 2xx 后才写入本地指纹缓存。
 */
object SimProfileReporter {
    private const val PREFS = "sim_profile_reporter"
    private const val KEY_LAST_SUCCESS_SIGNATURE = "last_success_signature"
    private const val KEY_LAST_SNAPSHOT_JSON = "last_snapshot_json"
    private const val KEY_LAST_SUCCESS_AT = "last_success_at"
    private val uploading = AtomicBoolean(false)
    private val lock = Any()
    private val pendingObserved = LinkedHashMap<Int, SubscriptionSnapshot>()

    fun scheduleCheck(context: Context, force: Boolean = false) {
        val appContext = context.applicationContext
        Thread {
            runCatching { runCheck(appContext, force) }
        }.apply {
            name = "sim-profile-report"
            isDaemon = true
            start()
        }
    }

    fun offerObserved(context: Context, snapshot: SubscriptionSnapshot?) {
        val slot = snapshot?.slotIndex?.takeIf { it in 0..15 } ?: return
        val appContext = context.applicationContext
        Thread {
            runCatching {
                val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val savedMap = readSavedSnapshots(prefs.getString(KEY_LAST_SNAPSHOT_JSON, null))
                val known = savedMap[slot]
                val isNewSlot = known == null
                val newPhone = !snapshot.phoneNumber.isNullOrBlank() &&
                    known?.phoneNumber != snapshot.phoneNumber
                if (!isNewSlot && !newPhone) return@runCatching
                synchronized(lock) {
                    val prev = pendingObserved[slot]
                    pendingObserved[slot] = SubscriptionSnapshot(
                        slotIndex = slot,
                        subscriptionId = snapshot.subscriptionId ?: prev?.subscriptionId,
                        carrierName = snapshot.carrierName ?: prev?.carrierName,
                        phoneNumber = snapshot.phoneNumber ?: prev?.phoneNumber,
                    )
                }
                runCheck(appContext, force = true)
            }
        }.apply {
            name = "sim-profile-observe"
            isDaemon = true
            start()
        }
    }

    private fun runCheck(context: Context, force: Boolean) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val config = SmsRelayConfigStore(context).load() ?: return
        val configKey = "${config.baseUrl}|${config.deviceId}|${config.hmacSecret.hashCode()}|${BuildConfig.VERSION_NAME}"

        val collected = runCatching {
            SubscriptionSnapshotProvider(context).captureActiveSimList()
        }.getOrDefault(emptyList())

        val merged = LinkedHashMap<Int, SubscriptionSnapshot>()
        synchronized(lock) {
            for ((slot, snap) in pendingObserved) merged[slot] = snap
            pendingObserved.clear()
        }
        for (snap in collected) {
            val slot = snap.slotIndex ?: continue
            val existing = merged[slot]
            merged[slot] = SubscriptionSnapshot(
                slotIndex = slot,
                subscriptionId = snap.subscriptionId ?: existing?.subscriptionId,
                carrierName = snap.carrierName ?: existing?.carrierName,
                phoneNumber = snap.phoneNumber ?: existing?.phoneNumber,
            )
        }
        val list = merged.values.sortedBy { it.slotIndex ?: 0 }
        runCatching {
            val summary = list.joinToString(",") {
                "slot=${it.slotIndex},sub=${it.subscriptionId},carrier=${it.carrierName},hasPhone=${!it.phoneNumber.isNullOrBlank()}"
            }
            android.util.Log.i("SimProfileReporter", "active sim check: count=${list.size} [$summary]")
        }

        val signature = buildString {
            append(configKey)
            append('#')
            for (item in list) {
                append(item.slotIndex ?: -1).append(':')
                append(item.subscriptionId ?: -1).append(':')
                append(item.carrierName.orEmpty()).append(':')
                append(item.phoneNumber.orEmpty()).append(';')
            }
        }
        if (!force && prefs.getString(KEY_LAST_SUCCESS_SIGNATURE, null) == signature) return
        // 空列表（隐私保护拦截且完全读不到在用卡）且近期已成功上报过：避免每次 onResume 都空跑网络。
        if (list.isEmpty() && !force) {
            val lastAt = prefs.getLong(KEY_LAST_SUCCESS_AT, 0L)
            if (lastAt > 0L && System.currentTimeMillis() - lastAt < 10 * 60_000L &&
                prefs.getString(KEY_LAST_SUCCESS_SIGNATURE, null) != null
            ) {
                return
            }
        }
        if (!uploading.compareAndSet(false, true)) return
        try {
            val body = JSONObject().apply {
                put("client_version", BuildConfig.VERSION_NAME)
                put("client_mode", "android_app")
                put("collector_instance_id", CollectorIdentityStore(context).getOrCreate())
                put("sim_profiles", JSONArray().apply {
                    for (item in list) {
                        put(JSONObject().apply {
                            put("slot_index", item.slotIndex)
                            item.subscriptionId?.let { put("subscription_id", it) }
                            item.carrierName?.let { put("carrier_name", it) }
                            item.phoneNumber?.let { put("phone_number", it) }
                        })
                    }
                })
            }.toString()
            val timestamp = (System.currentTimeMillis() / 1000L).toString()
            val nonce = UUID.randomUUID().toString()
            val request = Request.Builder()
                .url("${config.baseUrl.trimEnd('/')}/api/v1/devices/self/sim-profiles")
                .header("X-Device-Id", config.deviceId)
                .header("X-Timestamp", timestamp)
                .header("X-Nonce", nonce)
                .header("X-Signature", SmsRelaySigner.sign(config.hmacSecret, timestamp, nonce, body))
                .post(body.toByteArray(Charsets.UTF_8).toRequestBody(JSON_MEDIA_TYPE))
                .build()
            RelayHttp.client.newCall(request).execute().use { response ->
                // 旧服务端没有此接口（404）或网络失败时：不写入指纹，下次事件再重试，不影响主链路。
                if (response.code in 200..299) {
                    prefs.edit()
                        .putString(KEY_LAST_SUCCESS_SIGNATURE, signature)
                        .putString(KEY_LAST_SNAPSHOT_JSON, snapshotsToJson(list))
                        .putLong(KEY_LAST_SUCCESS_AT, System.currentTimeMillis())
                        .apply()
                }
            }
        } catch (_: Exception) {
            // 静默失败：下次启动、返回前台或新短信触发时再尝试。
        } finally {
            uploading.set(false)
        }
    }

    private fun readSavedSnapshots(jsonText: String?): Map<Int, SubscriptionSnapshot> {
        if (jsonText.isNullOrBlank()) return emptyMap()
        val arr = runCatching { JSONArray(jsonText) }.getOrNull() ?: return emptyMap()
        val result = mutableMapOf<Int, SubscriptionSnapshot>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val slot = obj.optInt("slotIndex", -1).takeIf { it >= 0 } ?: continue
            result[slot] = SubscriptionSnapshot(
                slotIndex = slot,
                subscriptionId = if (obj.has("subscriptionId")) obj.optInt("subscriptionId") else null,
                carrierName = obj.optString("carrierName").takeIf { it.isNotBlank() && it != "null" },
                phoneNumber = obj.optString("phoneNumber").takeIf { it.isNotBlank() && it != "null" },
            )
        }
        return result
    }

    private fun snapshotsToJson(list: List<SubscriptionSnapshot>): String {
        val arr = JSONArray()
        for (item in list) {
            val obj = JSONObject()
            obj.put("slotIndex", item.slotIndex)
            item.subscriptionId?.let { obj.put("subscriptionId", it) }
            item.carrierName?.let { obj.put("carrierName", it) }
            item.phoneNumber?.let { obj.put("phoneNumber", it) }
            arr.put(obj)
        }
        return arr.toString()
    }

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
}
