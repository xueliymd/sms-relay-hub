package io.smsrelay.manager.update

import android.content.Context
import java.io.File

data class StoredManagerUpdate(
    val file: File,
    val release: ManagerAppRelease,
)

class ManagerAppUpdateStore(context: Context) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    fun saveDownloaded(file: File, release: ManagerAppRelease) {
        preferences.edit()
            .putString(KEY_PATH, file.absolutePath)
            .putString(KEY_RELEASE, ManagerReleaseJson.toJson(release))
            .apply()
    }

    fun downloaded(): StoredManagerUpdate? {
        val path = preferences.getString(KEY_PATH, null) ?: return null
        val releaseRaw = preferences.getString(KEY_RELEASE, null) ?: return null
        val release = runCatching { ManagerReleaseJson.parseRelease(releaseRaw) }.getOrNull() ?: return null
        val file = File(path)
        val updatesDir = runCatching { File(appContext.filesDir, "updates").canonicalFile }.getOrNull() ?: return null
        val canonicalFile = runCatching { file.canonicalFile }.getOrNull() ?: return null
        if (canonicalFile.parentFile != updatesDir) return null
        return StoredManagerUpdate(canonicalFile, release)
    }

    fun clearDownloaded(deleteFile: Boolean = false) {
        if (deleteFile) downloaded()?.file?.delete()
        preferences.edit().remove(KEY_PATH).remove(KEY_RELEASE).apply()
    }

    private companion object {
        const val PREFERENCES = "manager_app_update_state"
        const val KEY_PATH = "downloaded_path"
        const val KEY_RELEASE = "downloaded_release"
    }
}
