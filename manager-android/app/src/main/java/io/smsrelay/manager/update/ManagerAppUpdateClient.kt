package io.smsrelay.manager.update

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

class ManagerAppUpdateClient(
    private val httpClient: OkHttpClient = OkHttpClient(),
) {
    fun check(
        baseUrl: String,
        currentVersionCode: Int,
        channel: String = "stable",
        adminToken: String? = null,
    ): ManagerReleaseCheck {
        val endpoint = try {
            ManagerUpdatePolicy.latestEndpoint(baseUrl, currentVersionCode, channel)
        } catch (error: Exception) {
            throw ManagerUpdateException("平台地址无效：${error.message}", error)
        }
        val requestBuilder = Request.Builder()
            .url(endpoint)
            .header("Accept", "application/json")
            .get()
        if (!adminToken.isNullOrBlank()) requestBuilder.header(ADMIN_HEADER, adminToken)

        val response = try {
            httpClient.newCall(requestBuilder.build()).execute()
        } catch (error: IOException) {
            throw ManagerUpdateException("检查更新网络失败：${error.message ?: "无法连接服务器"}", error)
        }
        response.use {
            if (!it.isSuccessful) {
                val detail = when (it.code) {
                    404 -> "服务器上暂无管理端发布版本"
                    401, 403 -> "没有权限读取更新信息"
                    in 500..599 -> "服务器更新服务暂时不可用"
                    else -> "请稍后重试"
                }
                throw ManagerUpdateException("检查更新失败（HTTP ${it.code}）：$detail")
            }
            val body = try {
                it.body?.string() ?: throw ManagerUpdateException("服务器返回了空的更新信息")
            } catch (error: IOException) {
                throw ManagerUpdateException("读取更新信息失败：${error.message}", error)
            }
            return try {
                ManagerReleaseJson.parseCheck(body)
            } catch (error: ManagerUpdateException) {
                throw error
            } catch (error: Exception) {
                throw ManagerUpdateException("解析更新信息失败：${error.message}", error)
            }
        }
    }

    fun download(
        baseUrl: String,
        release: ManagerAppRelease,
        directory: File,
        adminToken: String? = null,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): File {
        if (!directory.exists() && !directory.mkdirs()) {
            throw ManagerUpdateException("无法创建更新下载目录：${directory.absolutePath}")
        }
        if (!directory.isDirectory) {
            throw ManagerUpdateException("更新下载路径不是目录")
        }

        val finalFile = File(directory, "manager-${release.versionCode}.apk")
        val partFile = File(directory, "${finalFile.name}.part")
        if (finalFile.isFile) {
            if (matchesIntegrity(finalFile, release)) {
                onProgress(finalFile.length(), release.sizeBytes)
                return finalFile
            }
            finalFile.delete()
        }
        partFile.delete()

        val downloadUrl = try {
            ManagerUpdatePolicy.resolveDownloadUrl(baseUrl, release.downloadUrl)
        } catch (error: Exception) {
            throw ManagerUpdateException("更新下载地址无效：${error.message}", error)
        }
        val normalizedBase = try {
            ManagerUpdatePolicy.normalizeBaseUrl(baseUrl)
        } catch (error: Exception) {
            throw ManagerUpdateException("平台地址无效：${error.message}", error)
        }

        val requestBuilder = Request.Builder()
            .url(downloadUrl)
            .header("Accept", "application/vnd.android.package-archive, application/octet-stream")
            .get()
        if (!adminToken.isNullOrBlank() && downloadUrl.startsWith("$normalizedBase/")) {
            requestBuilder.header(ADMIN_HEADER, adminToken)
        }

        try {
            val response = try {
                httpClient.newCall(requestBuilder.build()).execute()
            } catch (error: IOException) {
                throw ManagerUpdateException("下载更新包网络失败：${error.message ?: "连接中断"}", error)
            }
            response.use {
                if (!it.isSuccessful) {
                    throw ManagerUpdateException("下载更新包失败（HTTP ${it.code}）")
                }
                val body = it.body ?: throw ManagerUpdateException("下载接口返回了空内容")
                val declaredLength = body.contentLength()
                if (release.sizeBytes > 0L && declaredLength >= 0L && declaredLength != release.sizeBytes) {
                    throw ManagerUpdateException(
                        "下载文件大小与发布信息不一致（预期 ${release.sizeBytes} 字节，实际 $declaredLength 字节）",
                    )
                }

                val digest = MessageDigest.getInstance("SHA-256")
                var copied = 0L
                onProgress(0L, release.sizeBytes)
                body.byteStream().use { input ->
                    FileOutputStream(partFile).use { output ->
                        val buffer = ByteArray(DOWNLOAD_BUFFER_SIZE)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            copied += count
                            if (release.sizeBytes > 0L && copied > release.sizeBytes) {
                                throw ManagerUpdateException("下载文件超过发布声明的大小（${release.sizeBytes} 字节）")
                            }
                            digest.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                            onProgress(copied, release.sizeBytes)
                        }
                        output.flush()
                        output.fd.sync()
                    }
                }

                if (release.sizeBytes > 0L && copied != release.sizeBytes) {
                    throw ManagerUpdateException("下载文件大小不正确（预期 ${release.sizeBytes} 字节，实际 $copied 字节）")
                }
                val actualSha256 = digest.digest().toHexLower()
                if (!actualSha256.equals(release.sha256, ignoreCase = true)) {
                    throw ManagerUpdateException("更新包 SHA-256 校验失败，文件可能损坏或被篡改")
                }

                moveAtomically(partFile, finalFile)
                if (!finalFile.isFile) {
                    throw ManagerUpdateException("保存更新安装包失败")
                }
                return finalFile
            }
        } catch (error: Exception) {
            partFile.delete()
            if (error is ManagerUpdateException) throw error
            throw ManagerUpdateException("下载更新包失败：${error.message ?: error.javaClass.simpleName}", error)
        }
    }

    private fun matchesIntegrity(file: File, release: ManagerAppRelease): Boolean {
        if (release.sizeBytes > 0L && file.length() != release.sizeBytes) return false
        val digest = runCatching { computeSha256(file) }.getOrNull() ?: return false
        return digest.equals(release.sha256, ignoreCase = true)
    }

    private fun moveAtomically(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        private const val ADMIN_HEADER = "X-Admin-Token"
        private const val DOWNLOAD_BUFFER_SIZE = 16 * 1024
    }
}

internal fun computeSha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().toHexLower()
}

internal fun ByteArray.toHexLower(): String = joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
