package io.nekohasekai.sfa

import android.content.Context
import android.os.Build
import java.io.File

/**
 * The core's working directory (runtime sockets, logs, crash/OOM report archives) lives in
 * app-private storage. It used to sit in getExternalFilesDir(), where another app with storage
 * access on older Android versions could read or plant symlinks; the DocumentsProvider still
 * exposes it deliberately through SAF (and hides the sensitive report folders in its listing).
 */
object WorkingDirectory {
    private const val DIRECTORY_NAME = "work"

    fun resolve(baseDir: File): File = File(baseDir, DIRECTORY_NAME).apply { mkdirs() }

    fun resolve(context: Context): File = resolve(context.filesDir)

    /**
     * Moves regular entries from the old external working directory into the internal one
     * without following symlinks. Anything that resolves outside the legacy root is treated as
     * a link and deleted rather than copied or followed. Best-effort: a failure leaves the
     * modern internal directory intact.
     */
    fun migrateLegacyDirectory(legacy: File?, target: File) {
        val legacyRoot = legacy?.let { runCatching { it.canonicalFile }.getOrNull() } ?: return
        val targetRoot = runCatching { target.canonicalFile }.getOrNull() ?: return
        if (!legacyRoot.isDirectory || legacyRoot == targetRoot) return
        targetRoot.mkdirs()
        legacyRoot.listFiles()?.forEach { child ->
            moveEntry(child, legacyRoot, targetRoot, child.name)
        }
        runCatching { legacyRoot.delete() }
    }

    private fun moveEntry(source: File, legacyRoot: File, targetRoot: File, relativePath: String) {
        if (isSymlink(source)) {
            runCatching { source.delete() }
            return
        }
        val canonical = runCatching { source.canonicalFile }.getOrNull() ?: return
        if (canonical != legacyRoot && !canonical.path.startsWith(legacyRoot.path + File.separator)) {
            runCatching { source.delete() }
            return
        }
        if (canonical.isDirectory) {
            File(targetRoot, relativePath).mkdirs()
            canonical.listFiles()?.forEach { child ->
                moveEntry(child, legacyRoot, targetRoot, File(relativePath, child.name).path)
            }
            runCatching { canonical.delete() }
        } else if (canonical.isFile) {
            val destination = File(targetRoot, relativePath)
            destination.parentFile?.mkdirs()
            if (!destination.exists()) {
                runCatching { canonical.copyTo(destination, overwrite = false) }
            }
            runCatching { canonical.delete() }
        }
    }

    @Suppress("DEPRECATION")
    private fun isSymlink(file: File): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        runCatching { java.nio.file.Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)
    } else {
        runCatching { file.absoluteFile.canonicalFile != file.absoluteFile }.getOrDefault(false)
    }
}
