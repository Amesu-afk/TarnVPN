package io.nekohasekai.sfa.bg

import io.nekohasekai.libbox.Libbox
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class CrashReport(
    val id: String,
    val date: Date,
    val directory: File,
    val isRead: Boolean,
)

data class CrashReportFile(
    val kind: Kind,
    val displayName: String,
    val file: File,
) {
    enum class Kind {
        METADATA,
        GO_LOG,
        JVM_LOG,
        CONFIG,
    }
}

object CrashReportManager {
    private const val METADATA_FILE_NAME = "metadata.json"
    private const val GO_LOG_FILE_NAME = "go.log"
    private const val JVM_LOG_FILE_NAME = "jvm.log"
    private const val CONFIG_FILE_NAME = "configuration.json"
    private const val READ_MARKER_FILE_NAME = ".read"
    internal const val CRASH_REPORTS_DIR_NAME = "crash_reports"
    private const val PENDING_JVM_CRASH_FILE_NAME = "CrashReport-JVM.log"
    private const val PENDING_JVM_METADATA_FILE_NAME = "CrashReport-JVM-metadata.json"
    private const val CACHE_MAX_AGE_MS = 24L * 60 * 60 * 1000

    // SimpleDateFormat is not thread-safe; refresh() runs on IO while report creation and
    // boot paths use it too. One instance per thread avoids corrupt dates and exceptions.
    // (Override initialValue() rather than ThreadLocal.withInitial — the latter is API 26.)
    private val timestampFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH-mm-ss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
    }

    private lateinit var workingDir: File
    private lateinit var baseDir: File

    private val _reports = MutableStateFlow<List<CrashReport>>(emptyList())
    val reports: StateFlow<List<CrashReport>> = _reports
    private val _unreadCount = MutableStateFlow(0)
    val unreadCount: StateFlow<Int> = _unreadCount

    fun install(workingDir: File, baseDir: File) {
        this.workingDir = workingDir
        this.baseDir = baseDir
        archivePendingJvmCrashReport()
        archivePendingNativeCrashReport()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            writePendingJvmCrashReport(thread, throwable)
            previous?.uncaughtException(thread, throwable)
        }
    }

    private fun writePendingJvmCrashReport(thread: Thread, throwable: Throwable) {
        try {
            val writer = StringWriter()
            throwable.printStackTrace(PrintWriter(writer))
            val pendingCrash = File(workingDir, PENDING_JVM_CRASH_FILE_NAME)
            pendingCrash.writeText(ConfigRedaction.redactLogText(writer.toString()))
            ConfigRedaction.restrictPermissions(pendingCrash)
            val metadata = JSONObject().apply {
                put("source", "Application")
                put("crashedAt", formatTimestampISO8601(Date()))
                put("exceptionName", throwable.javaClass.name)
                put(
                    "exceptionReason",
                    ConfigRedaction.redactLogText(throwable.message ?: ""),
                )
                put("processName", Application.application.packageName)
                put("appVersion", BuildConfig.VERSION_CODE.toString())
                put("appMarketingVersion", BuildConfig.VERSION_NAME)
                runCatching {
                    put("coreVersion", Libbox.version())
                    put("goVersion", Libbox.goVersion())
                }
            }
            val pendingMetadata = File(workingDir, PENDING_JVM_METADATA_FILE_NAME)
            pendingMetadata.writeText(metadata.toString())
            ConfigRedaction.restrictPermissions(pendingMetadata)
        } catch (_: Throwable) {
        }
    }

    suspend fun refresh() = withContext(Dispatchers.IO) {
        // Reports written by the core (native crash path) never pass through the app, so the
        // redaction happens here as well: whatever is on disk must not keep usable secrets.
        ConfigRedaction.redactReports(File(workingDir, CRASH_REPORTS_DIR_NAME))
        val reports = scanCrashReports()
        _reports.value = reports
        _unreadCount.value = reports.count { !it.isRead }
    }

    private fun archivePendingJvmCrashReport() {
        val crashFile = File(workingDir, PENDING_JVM_CRASH_FILE_NAME)
        val metadataFile = File(workingDir, PENDING_JVM_METADATA_FILE_NAME)
        val configFile = File(baseDir, CONFIG_FILE_NAME)
        if (!crashFile.exists()) return
        val content = crashFile.readText().trim()
        if (content.isEmpty()) {
            crashFile.delete()
            metadataFile.delete()
            configFile.delete()
            return
        }
        val crashDate = Date(crashFile.lastModified())
        val reportDir = nextAvailableReportDir(crashDate)
        reportDir.mkdirs()
        ConfigRedaction.restrictPermissions(reportDir, directory = true)
        val archivedLog = File(reportDir, JVM_LOG_FILE_NAME)
        crashFile.copyTo(archivedLog, overwrite = true)
        ConfigRedaction.restrictPermissions(archivedLog)
        crashFile.delete()
        if (metadataFile.exists()) {
            val archivedMetadata = File(reportDir, METADATA_FILE_NAME)
            metadataFile.copyTo(archivedMetadata, overwrite = true)
            ConfigRedaction.restrictPermissions(archivedMetadata)
            metadataFile.delete()
        }
        if (configFile.exists()) {
            val configContent = runCatching { configFile.readText() }.getOrNull()?.trim()
            if (!configContent.isNullOrEmpty()) {
                runCatching {
                    ConfigRedaction.writeRedactedConfig(reportDir, configContent)
                }
            }
            configFile.delete()
        }
    }

    private fun archivePendingNativeCrashReport() {
        val configFile = File(baseDir, CONFIG_FILE_NAME)
        if (!configFile.isFile) return
        val modifiedAt = configFile.lastModified()
        val content = runCatching { configFile.readText() }.getOrNull()?.trim()
        configFile.delete()
        if (content.isNullOrEmpty()) return
        val reportDir = nextAvailableReportDir(Date(modifiedAt))
        reportDir.mkdirs()
        ConfigRedaction.restrictPermissions(reportDir, directory = true)
        runCatching { ConfigRedaction.writeRedactedConfig(reportDir, content) }
    }

    private fun scanCrashReports(): List<CrashReport> {
        val crashReportsDir = File(workingDir, CRASH_REPORTS_DIR_NAME)
        if (!crashReportsDir.isDirectory) return emptyList()
        val directories = crashReportsDir.listFiles { file -> file.isDirectory } ?: return emptyList()
        return directories.mapNotNull { dir ->
            val date = parseTimestamp(dir.name) ?: return@mapNotNull null
            CrashReport(
                id = dir.name,
                date = date,
                directory = dir,
                isRead = File(dir, READ_MARKER_FILE_NAME).exists(),
            )
        }.sortedByDescending { it.date }
    }

    fun availableFiles(report: CrashReport): List<CrashReportFile> {
        val files = mutableListOf<CrashReportFile>()
        val metadataFile = File(report.directory, METADATA_FILE_NAME)
        if (metadataFile.exists()) {
            files.add(CrashReportFile(CrashReportFile.Kind.METADATA, "Metadata", metadataFile))
        }
        val goLogFile = File(report.directory, GO_LOG_FILE_NAME)
        if (goLogFile.exists()) {
            files.add(CrashReportFile(CrashReportFile.Kind.GO_LOG, "Go Crash Log", goLogFile))
        }
        val jvmLogFile = File(report.directory, JVM_LOG_FILE_NAME)
        if (jvmLogFile.exists()) {
            files.add(CrashReportFile(CrashReportFile.Kind.JVM_LOG, "JVM Crash Log", jvmLogFile))
        }
        val configFile = File(report.directory, CONFIG_FILE_NAME)
        if (configFile.exists()) {
            files.add(CrashReportFile(CrashReportFile.Kind.CONFIG, "Configuration", configFile))
        }
        return files
    }

    fun loadFileContent(file: CrashReportFile): String {
        if (!file.file.exists()) return ""
        val content = file.file.readText()
        if (file.kind == CrashReportFile.Kind.METADATA) {
            return runCatching {
                JSONObject(content).toString(2)
            }.getOrDefault(content)
        }
        return content
    }

    fun markAsRead(report: CrashReport) {
        File(report.directory, READ_MARKER_FILE_NAME).createNewFile()
        val updated = _reports.value.map {
            if (it.id == report.id) it.copy(isRead = true) else it
        }
        _reports.value = updated
        _unreadCount.value = updated.count { !it.isRead }
    }

    suspend fun delete(report: CrashReport) = withContext(Dispatchers.IO) {
        report.directory.deleteRecursively()
        deleteCachedReport(report.id)
        val updated = _reports.value.filter { it.id != report.id }
        _reports.value = updated
        _unreadCount.value = updated.count { !it.isRead }
    }

    suspend fun deleteAll() = withContext(Dispatchers.IO) {
        File(workingDir, CRASH_REPORTS_DIR_NAME).deleteRecursively()
        File(Application.application.cacheDir, CRASH_REPORTS_DIR_NAME).deleteRecursively()
        _reports.value = emptyList()
        _unreadCount.value = 0
    }

    fun hasConfigFile(report: CrashReport): Boolean = File(report.directory, CONFIG_FILE_NAME).exists()

    suspend fun createZipArchive(report: CrashReport, includeConfig: Boolean, includeLog: Boolean, useAgeEncryption: Boolean): File = withContext(Dispatchers.IO) {
        // Defensive: a report may be shared before the first refresh redacted it on disk.
        ConfigRedaction.redactReport(report.directory)
        val cacheDir = File(Application.application.cacheDir, CRASH_REPORTS_DIR_NAME)
        cacheDir.mkdirs()
        val zipFile = File(cacheDir, if (useAgeEncryption) "${report.id}.zip.age" else "${report.id}.zip")
        zipFile.delete()
        val strippedDir = File(cacheDir, report.id)
        strippedDir.deleteRecursively()
        ConfigRedaction.copyReportFiles(report.directory, strippedDir)
        File(strippedDir, READ_MARKER_FILE_NAME).delete()
        File(strippedDir, ".config-redacted").delete()
        File(strippedDir, ConfigRedaction.MARKER_FILE_NAME).delete()
        if (!includeConfig) {
            File(strippedDir, CONFIG_FILE_NAME).delete()
        }
        if (!includeLog) {
            File(strippedDir, GO_LOG_FILE_NAME).delete()
            File(strippedDir, JVM_LOG_FILE_NAME).delete()
        }
        try {
            Libbox.createZipArchive(strippedDir.path, zipFile.path, useAgeEncryption)
            ConfigRedaction.restrictPermissions(zipFile)
            pruneCacheArtifacts(cacheDir, keepName = zipFile.name)
            zipFile
        } finally {
            strippedDir.deleteRecursively()
        }
    }

    private fun deleteCachedReport(reportId: String) {
        val cacheDir = File(Application.application.cacheDir, CRASH_REPORTS_DIR_NAME)
        cacheDir.listFiles()?.forEach { file ->
            if (file.name == reportId || file.name.startsWith("$reportId.")) {
                runCatching { file.deleteRecursively() }
            }
        }
    }

    private fun pruneCacheArtifacts(cacheDir: File, keepName: String) {
        val cutoff = System.currentTimeMillis() - CACHE_MAX_AGE_MS
        cacheDir.listFiles()?.forEach { file ->
            if (file.name != keepName && file.lastModified() < cutoff) {
                runCatching { file.deleteRecursively() }
            }
        }
    }

    private fun nextAvailableReportDir(date: Date): File {
        val crashReportsDir = File(workingDir, CRASH_REPORTS_DIR_NAME)
        val baseName = timestampFormat.get()!!.format(date)
        var index = 0
        while (true) {
            val suffix = if (index == 0) "" else "-$index"
            val dir = File(crashReportsDir, baseName + suffix)
            if (!dir.exists()) return dir
            index++
        }
    }

    private fun parseTimestamp(name: String): Date? {
        val components = name.split("-")
        val baseName = if (components.size > 5 && components.last().toIntOrNull() != null) {
            components.dropLast(1).joinToString("-")
        } else {
            name
        }
        return try {
            timestampFormat.get()!!.parse(baseName)
        } catch (_: ParseException) {
            null
        }
    }

    private fun formatTimestampISO8601(date: Date): String {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return format.format(date)
    }
}
