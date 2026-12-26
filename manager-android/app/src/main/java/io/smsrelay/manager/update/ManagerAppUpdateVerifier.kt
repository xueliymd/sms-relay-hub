package io.smsrelay.manager.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import java.io.File
import java.security.MessageDigest

class ManagerAppUpdateVerifier(private val context: Context) {
    fun verify(file: File, release: ManagerAppRelease) {
        if (!file.isFile) throw ManagerUpdateException("更新安装包文件不存在")
        if (release.sizeBytes > 0L && file.length() != release.sizeBytes) {
            throw ManagerUpdateException("更新安装包大小与发布信息不一致")
        }
        val fileSha256 = runCatching { computeSha256(file) }
            .getOrElse { throw ManagerUpdateException("读取更新安装包失败：${it.message}", it) }
        if (!fileSha256.equals(release.sha256, ignoreCase = true)) {
            throw ManagerUpdateException("更新安装包 SHA-256 校验失败")
        }
        if (release.minSdk > Build.VERSION.SDK_INT) {
            throw ManagerUpdateException("该版本要求更高的 Android 系统版本（API ${release.minSdk}），当前设备不支持")
        }

        val packageManager = context.packageManager
        val flags = packageInfoFlags()
        val archive = loadArchiveInfo(packageManager, file.absolutePath, flags)
            ?: throw ManagerUpdateException("下载的文件不是有效的 Android 安装包")
        if (archive.packageName != context.packageName) {
            throw ManagerUpdateException("安装包包名不匹配（实际 ${archive.packageName}），已拒绝安装")
        }
        val expectedVersionCode = release.versionCode
        if (versionCode(archive) != expectedVersionCode) {
            throw ManagerUpdateException("安装包版本号与发布信息不一致，已拒绝安装")
        }

        val installed = loadInstalledInfo(packageManager, context.packageName, flags)
            ?: throw ManagerUpdateException("无法读取当前已安装应用信息")
        val archiveSigners = currentSignerDigests(archive)
        val installedSigners = currentSignerDigests(installed)
        if (archiveSigners.isEmpty() || archiveSigners != installedSigners) {
            throw ManagerUpdateException("安装包签名证书与当前已安装应用不一致，已拒绝安装")
        }
        val releaseSigner = release.signerSha256
        if (!releaseSigner.isNullOrBlank()) {
            val normalizedExpected = try {
                ManagerUpdatePolicy.normalizeSha256(releaseSigner, "signer_sha256")
            } catch (error: Exception) {
                throw ManagerUpdateException("发布信息中的签名指纹无效", error)
            }
            if (archiveSigners != setOf(normalizedExpected)) {
                throw ManagerUpdateException("安装包签名证书与发布信息 signer_sha256 不一致，已拒绝安装")
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun packageInfoFlags(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        PackageManager.GET_SIGNING_CERTIFICATES
    } else {
        PackageManager.GET_SIGNATURES
    }

    @Suppress("DEPRECATION")
    private fun loadArchiveInfo(packageManager: PackageManager, path: String, flags: Int): PackageInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageArchiveInfo(path, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            packageManager.getPackageArchiveInfo(path, flags)
        }

    @Suppress("DEPRECATION")
    private fun loadInstalledInfo(packageManager: PackageManager, packageName: String, flags: Int): PackageInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            packageManager.getPackageInfo(packageName, flags)
        }

    private fun versionCode(info: PackageInfo): Long = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        info.longVersionCode
    } else {
        @Suppress("DEPRECATION")
        info.versionCode.toLong()
    }

    @Suppress("DEPRECATION")
    private fun currentSignerDigests(info: PackageInfo): Set<String> {
        val signers: List<Signature> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners?.toList().orEmpty()
        } else {
            info.signatures?.toList().orEmpty()
        }
        return signers.mapTo(mutableSetOf()) { signature ->
            MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).toHexLower()
        }
    }
}
