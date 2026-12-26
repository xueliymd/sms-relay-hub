package io.smsrelay.collector

import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import okhttp3.Request

class AppUpdateClient {
    fun check(baseUrl: String, currentVersionCode: Long, channel: String = "stable"): AppReleaseCheck {
        val endpoint = "${SmsRelayConfig.validateBaseUrl(baseUrl)}/api/v1/releases/android/latest" +
            "?channel=$channel&current_version_code=$currentVersionCode"
        val request = Request.Builder()
            .url(endpoint)
            .header("Accept", "application/json")
            .get()
            .build()
        RelayHttp.client.newCall(request).execute().use { response ->
            require(response.code == 200) { "update check failed with HTTP ${response.code}" }
            val body = response.body?.string().orEmpty()
            return AppReleaseJson.parseCheck(body)
        }
    }

    fun download(baseUrl: String, release: AppRelease, directory: File): File {
        directory.mkdirs()
        require(directory.isDirectory) { "update directory is unavailable" }
        val finalFile = File(directory, "Relay-SMS-Forwarder-${release.versionCode}.apk")
        val temporaryFile = File(directory, "${finalFile.name}.part")
        temporaryFile.delete()
        val request = Request.Builder()
            .url(AppUpdatePolicy.resolveDownloadUrl(baseUrl, release.downloadUrl))
            .get()
            .build()
        try {
            RelayHttp.downloadClient.newCall(request).execute().use { response ->
                require(response.code == 200) { "update download failed with HTTP ${response.code}" }
                val body = response.body ?: throw IllegalStateException("empty update body")
                val declaredLength = body.contentLength()
                require(declaredLength < 0 || declaredLength == release.sizeBytes) { "update size mismatch" }
                val digest = MessageDigest.getInstance("SHA-256")
                var copied = 0L
                body.byteStream().use { input ->
                    FileOutputStream(temporaryFile).use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            copied += count
                            require(copied <= release.sizeBytes) { "update is larger than declared" }
                            digest.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                        }
                        output.fd.sync()
                    }
                }
                require(copied == release.sizeBytes) { "update size mismatch" }
                val actualHash = digest.digest().toHexLower()
                require(actualHash == release.sha256) { "update hash mismatch" }
                finalFile.delete()
                require(temporaryFile.renameTo(finalFile)) { "cannot finalize update download" }
                return finalFile
            }
        } catch (error: Exception) {
            temporaryFile.delete()
            throw error
        }
    }
}
