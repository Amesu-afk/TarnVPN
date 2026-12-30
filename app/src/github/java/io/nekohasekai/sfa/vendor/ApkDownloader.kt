package io.nekohasekai.sfa.vendor

import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.update.UpdateState
import io.nekohasekai.sfa.utils.HTTPClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.io.Closeable
import java.io.File

class ApkDownloader : Closeable {
    private val client = HTTPClient()

    /**
     * Runs the blocking HTTP read in a child job and closes the client as soon as the caller
     * cancels. Without that, `downloadJob.cancel()` in the update dialog detached the dialog
     * while the IO thread kept reading up to 256 MB (and could still save the APK).
     */
    suspend fun download(url: String): File = coroutineScope {
        val job = async(Dispatchers.IO) { downloadBlocking(url) }
        try {
            job.await()
        } catch (e: CancellationException) {
            runCatching { client.close() }
            throw e
        }
    }

    private fun downloadBlocking(url: String): File {
        val cacheDir = File(Application.application.cacheDir, "updates")
        cacheDir.mkdirs()
        require(url.startsWith("https://")) { "APK download requires HTTPS" }
        val apkFile = File.createTempFile("update-", ".apk", cacheDir)
        try {
            apkFile.outputStream().use { output ->
                client.download(url, output, 256L * 1024 * 1024, 10L * 60 * 1000) { progress, total ->
                    UpdateState.downloadProgress.value = if (total > 0) progress.toFloat() / total.toFloat() else null
                }
            }
            ApkValidation.validate(Application.application, apkFile)
        } catch (error: Throwable) {
            apkFile.delete()
            throw error
        }

        UpdateState.saveApkPath(apkFile)
        return apkFile
    }

    override fun close() {
        client.close()
    }
}
