package io.smsrelay.manager.update

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONException
import org.json.JSONObject
import java.net.URI

class ManagerUpdateException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

data class ManagerAppRelease(
    val versionCode: Long,
    val versionName: String,
    val sizeBytes: Long,
    val sha256: String,
    val signerSha256: String?,
    val downloadUrl: String,
    val channel: String = "stable",
    val minSdk: Int = 21,
    val notes: String = "",
)

data class ManagerReleaseCheck(
    val updateAvailable: Boolean,
    val release: ManagerAppRelease?,
)

object ManagerReleaseJson {
    fun parseCheck(raw: String): ManagerReleaseCheck {
        val root = try {
            JSONObject(raw)
        } catch (error: JSONException) {
            throw ManagerUpdateException("服务器返回的更新信息不是有效 JSON", error)
        }
        val updateAvailable = root.optBoolean(
            "update_available",
            root.optBoolean("updateAvailable", false),
        )
        val releaseObject = root.optJSONObject("release")
        val release = try {
            releaseObject?.let(::parseReleaseObject)
        } catch (error: ManagerUpdateException) {
            throw error
        } catch (error: Exception) {
            throw ManagerUpdateException("服务器版本信息无效：${error.message ?: "字段格式错误"}", error)
        }
        if (updateAvailable && release == null) {
            throw ManagerUpdateException("服务器提示有可用更新，但返回中缺少 release 版本信息")
        }
        return ManagerReleaseCheck(updateAvailable = updateAvailable, release = release)
    }

    fun parseRelease(raw: String): ManagerAppRelease = try {
        parseReleaseObject(JSONObject(raw))
    } catch (error: ManagerUpdateException) {
        throw error
    } catch (error: Exception) {
        throw ManagerUpdateException("版本信息无效：${error.message ?: "字段格式错误"}", error)
    }

    fun toJson(release: ManagerAppRelease): String = JSONObject()
        .put("platform", "manager")
        .put("channel", release.channel)
        .put("version_code", release.versionCode)
        .put("version_name", release.versionName)
        .put("min_sdk", release.minSdk)
        .put("size_bytes", release.sizeBytes)
        .put("sha256", release.sha256)
        .put("signer_sha256", release.signerSha256 ?: JSONObject.NULL)
        .put("download_url", release.downloadUrl)
        .toString()

    private fun parseReleaseObject(value: JSONObject): ManagerAppRelease {
        val platform = value.optString("platform", "manager").ifBlank { "manager" }
        if (platform != "manager") throw ManagerUpdateException("发布记录平台不是管理端：$platform")

        val versionCode = value.optLong("version_code", value.optLong("versionCode", -1L))
        val versionName = value.optString("version_name", value.optString("versionName", "")).trim()
        val sizeBytes = value.optLong("size_bytes", value.optLong("sizeBytes", 0L))
        val sha256 = ManagerUpdatePolicy.normalizeSha256(value.optString("sha256", ""), "APK SHA-256")
        val signerRaw = when {
            value.has("signer_sha256") && !value.isNull("signer_sha256") -> value.optString("signer_sha256", "")
            value.has("signerSha256") && !value.isNull("signerSha256") -> value.optString("signerSha256", "")
            else -> ""
        }.trim()
        val signerSha256 = if (signerRaw.isEmpty()) {
            null
        } else {
            ManagerUpdatePolicy.normalizeSha256(signerRaw, "签名证书 SHA-256")
        }
        val downloadUrl = value.optString("download_url", value.optString("downloadUrl", "")).trim()
        val channel = value.optString("channel", "stable").trim().ifEmpty { "stable" }
        val minSdk = value.optInt("min_sdk", value.optInt("minSdk", 21))

        if (versionCode <= 0L) throw ManagerUpdateException("版本号无效：$versionCode")
        if (versionName.isEmpty() || versionName.length > 80) throw ManagerUpdateException("版本名称无效")
        if (sizeBytes < 0L) throw ManagerUpdateException("安装包大小字段无效")
        if (downloadUrl.isEmpty()) throw ManagerUpdateException("发布信息缺少 download_url")
        if (!CHANNEL_REGEX.matches(channel)) throw ManagerUpdateException("发布通道格式无效：$channel")
        if (minSdk !in 1..100) throw ManagerUpdateException("最低系统版本字段无效：$minSdk")

        return ManagerAppRelease(
            versionCode = versionCode,
            versionName = versionName,
            sizeBytes = sizeBytes,
            sha256 = sha256,
            signerSha256 = signerSha256,
            downloadUrl = downloadUrl,
            channel = channel,
            minSdk = minSdk,
            notes = value.optString("notes", ""),
        )
    }

    private val CHANNEL_REGEX = Regex("[a-z0-9][a-z0-9_-]{0,31}")
}

object ManagerUpdatePolicy {
    fun normalizeBaseUrl(baseUrl: String): String {
        val normalized = baseUrl.trim().trimEnd('/')
        require(normalized.isNotEmpty()) { "平台地址为空" }
        val uri = try {
            URI(normalized)
        } catch (error: Exception) {
            throw IllegalArgumentException("平台地址格式无效", error)
        }
        val scheme = uri.scheme?.lowercase()
        require(scheme == "http" || scheme == "https") { "平台地址仅支持 HTTP 或 HTTPS" }
        require(!uri.host.isNullOrBlank()) { "平台地址缺少主机名或 IP" }
        require(uri.userInfo == null) { "平台地址不能包含账号密码" }
        require(uri.rawQuery == null && uri.rawFragment == null) { "平台地址不能包含查询参数或 Fragment" }
        require(uri.rawPath.isNullOrEmpty() || uri.rawPath == "/") { "平台地址不能包含路径" }
        return normalized
    }

    fun latestEndpoint(
        baseUrl: String,
        currentVersionCode: Int,
        channel: String = "stable",
    ): String {
        require(currentVersionCode >= 0) { "当前版本号无效" }
        require(CHANNEL_REGEX.matches(channel)) { "更新通道格式无效" }
        return "${normalizeBaseUrl(baseUrl)}/api/v1/releases/manager/latest".toHttpUrl()
            .newBuilder()
            .addQueryParameter("channel", channel)
            .addQueryParameter("current_version_code", currentVersionCode.toString())
            .build()
            .toString()
    }

    fun resolveDownloadUrl(baseUrl: String, downloadUrl: String): String {
        val base = normalizeBaseUrl(baseUrl)
        val raw = downloadUrl.trim()
        require(raw.isNotEmpty()) { "下载地址为空" }
        val resolved = try {
            URI("$base/").resolve(raw)
        } catch (error: Exception) {
            throw IllegalArgumentException("下载地址格式无效", error)
        }
        val scheme = resolved.scheme?.lowercase()
        require(scheme == "http" || scheme == "https") { "下载地址仅支持 HTTP 或 HTTPS" }
        require(!resolved.host.isNullOrBlank()) { "下载地址缺少主机名" }
        require(resolved.userInfo == null && resolved.rawFragment == null) { "下载地址不能包含凭据或 Fragment" }
        return resolved.toString()
    }

    fun normalizeSha256(value: String, label: String = "SHA-256"): String {
        val normalized = value.trim().lowercase().replace(":", "")
        require(normalized.matches(HEX_64_REGEX)) { "$label 格式无效（应为 64 位十六进制）" }
        return normalized
    }

    private val HEX_64_REGEX = Regex("[0-9a-f]{64}")
    private val CHANNEL_REGEX = Regex("[a-z0-9][a-z0-9_-]{0,31}")
}
