package io.nekohasekai.sfa.ktx

import android.content.ClipData
import android.content.ClipDescription
import android.os.Build
import android.os.PersistableBundle
import io.nekohasekai.sfa.Application

/**
 * Copies text to the clipboard marked as sensitive. On Android 13+ the clipboard preview and
 * its accessibility announcement no longer reveal the content — share links, log lines and
 * error messages all contain credentials or hostnames.
 */
fun copySensitiveText(text: String, label: CharSequence? = null) {
    val clip = ClipData.newPlainText(label, text)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    Application.clipboard.setPrimaryClip(clip)
}

var clipboardText: String?
    get() = Application.clipboard.primaryClip?.getItemAt(0)?.text?.toString()
    set(plainText) {
        if (plainText != null) {
            copySensitiveText(plainText)
        }
    }
