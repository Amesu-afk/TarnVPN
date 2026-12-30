package io.nekohasekai.sfa.update

import androidx.compose.runtime.mutableStateOf
import io.nekohasekai.sfa.BuildConfig
import io.nekohasekai.sfa.database.Settings
import java.io.File

object UpdateState {
    val hasUpdate = mutableStateOf(false)
    val updateInfo = mutableStateOf<UpdateInfo?>(null)
    val isChecking = mutableStateOf(false)

    val isDownloading = mutableStateOf(false)
    val downloadProgress = mutableStateOf<Float?>(null)
    val downloadError = mutableStateOf<String?>(null)

    val cachedApkFile = mutableStateOf<File?>(null)

    sealed class InstallStatus {
        data object Idle : InstallStatus()
        data object Installing : InstallStatus()
        data object Success : InstallStatus()
        data class Failed(val error: String) : InstallStatus()
    }

    val installStatus = mutableStateOf<InstallStatus>(InstallStatus.Idle)

    fun setUpdate(info: UpdateInfo?) {
        if (info?.versionCode != updateInfo.value?.versionCode || info?.downloadUrl != updateInfo.value?.downloadUrl) {
            // Drop the stale APK along with the pointer, or every new release leaves another
            // copy in cacheDir/updates until the user clears storage.
            cachedApkFile.value?.let { old -> runCatching { if (old.exists()) old.delete() } }
            cachedApkFile.value = null
            Settings.cachedApkPath = ""
        }
        updateInfo.value = info
        hasUpdate.value = info != null
        saveToCache(info)
    }

    fun setInstallStatus(status: InstallStatus) {
        installStatus.value = status
    }

    fun clear() {
        hasUpdate.value = false
        updateInfo.value = null
        isDownloading.value = false
        downloadProgress.value = null
        downloadError.value = null
        installStatus.value = InstallStatus.Idle
        clearCache()
    }

    fun resetDownload() {
        isDownloading.value = false
        downloadProgress.value = null
        downloadError.value = null
    }

    fun loadFromCache() {
        val json = Settings.cachedUpdateInfo
        if (json.isBlank()) return

        val info = UpdateInfo.fromJson(json) ?: return
        if (info.versionCode <= BuildConfig.VERSION_CODE) {
            clearCache()
            return
        }

        updateInfo.value = info
        hasUpdate.value = true

        val apkPath = Settings.cachedApkPath
        if (apkPath.isNotBlank()) {
            val apkFile = File(apkPath)
            if (apkFile.exists() && apkFile.length() > 0) {
                cachedApkFile.value = apkFile
            } else {
                Settings.cachedApkPath = ""
            }
        }
    }

    private fun saveToCache(info: UpdateInfo?) {
        Settings.cachedUpdateInfo = info?.toJson() ?: ""
    }

    fun saveApkPath(file: File) {
        Settings.cachedApkPath = file.absolutePath
        cachedApkFile.value = file
    }

    private fun clearCache() {
        // Delete the cached APK too, not just the pointer — otherwise an outdated update
        // file stays in cacheDir/updates until the user clears app storage.
        val old = cachedApkFile.value ?: Settings.cachedApkPath.takeIf { it.isNotBlank() }?.let(::File)
        old?.let { file -> runCatching { if (file.exists()) file.delete() } }
        cachedApkFile.value = null
        Settings.cachedUpdateInfo = ""
        Settings.cachedApkPath = ""
        Settings.lastShownUpdateVersion = 0
    }
}
