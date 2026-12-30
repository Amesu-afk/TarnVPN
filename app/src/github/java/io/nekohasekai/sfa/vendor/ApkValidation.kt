package io.nekohasekai.sfa.vendor

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import android.util.Base64
import java.io.File

/** Validate every entry path, including an APK restored from the update cache. */
object ApkValidation {
    fun validate(context: Context, file: File) {
        require(file.isFile && file.length() in 1..(256L * 1024 * 1024)) { "Invalid APK size" }
        val manager = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        val candidate = manager.getPackageArchiveInfo(file.absolutePath, flags)
            ?: error("Downloaded file is not an APK")
        val installed = manager.getPackageInfo(context.packageName, flags)
        validatePackage(candidate, installed, context.packageName)
    }

    @Suppress("DEPRECATION")
    internal fun validatePackage(candidate: PackageInfo, installed: PackageInfo, packageName: String) {
        require(candidate.packageName == packageName) { "APK belongs to another application" }
        val candidateVersion = if (Build.VERSION.SDK_INT >= 28) candidate.longVersionCode else candidate.versionCode.toLong()
        val installedVersion = if (Build.VERSION.SDK_INT >= 28) installed.longVersionCode else installed.versionCode.toLong()
        require(candidateVersion > installedVersion) { "APK is not a newer version" }
        if (Build.VERSION.SDK_INT >= 24) {
            require((candidate.applicationInfo?.minSdkVersion ?: 0) <= Build.VERSION.SDK_INT) { "APK requires a newer Android version" }
        }
        require(matchesInstalledSigner(candidate, installed)) {
            "APK signing certificate does not match the installed application"
        }
    }

    @Suppress("DEPRECATION")
    private fun matchesInstalledSigner(candidate: PackageInfo, installed: PackageInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val candidateSigning = candidate.signingInfo
            val installedSigning = installed.signingInfo
            if (candidateSigning != null && installedSigning != null) {
                val candidateCurrent = signatureKeys(candidateSigning.apkContentsSigners)
                val candidateHistory = signatureKeys(
                    runCatching { candidateSigning.signingCertificateHistory }.getOrNull(),
                )
                val installedCurrent = signatureKeys(installedSigning.apkContentsSigners)
                return signerMatches(candidateCurrent, candidateHistory, installedCurrent)
            }
        }
        return signerMatches(
            signatureKeys(candidate.signatures),
            signatureKeys(candidate.signatures),
            signatureKeys(installed.signatures),
        )
    }

    /**
     * Accepts an exact current signer match, or a v3 rotation lineage that contains the
     * installed app's current signer as a past certificate. A lineage with an unrelated
     * past key or no past certificates is rejected.
     */
    internal fun signerMatches(
        candidateCurrent: Set<String>,
        candidateHistory: Set<String>,
        installedCurrent: Set<String>,
    ): Boolean {
        if (candidateCurrent.isEmpty() || installedCurrent.isEmpty()) return false
        if (candidateCurrent == installedCurrent) return true
        val past = candidateHistory - candidateCurrent
        return past.isNotEmpty() && installedCurrent.all { it in past }
    }

    private fun signatureKeys(signatures: Array<Signature>?): Set<String> = signatures
        ?.mapTo(mutableSetOf()) { signature ->
            Base64.encodeToString(signature.toByteArray(), Base64.NO_WRAP)
        }
        .orEmpty()
}
