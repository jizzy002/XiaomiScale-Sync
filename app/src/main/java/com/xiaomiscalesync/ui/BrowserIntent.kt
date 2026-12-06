package com.xiaomiscalesync.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.xiaomiscalesync.update.UpdateChecker

/**
 * Opens an external GitHub release URL in the user's preferred browser.
 * Ignores untrusted URLs and swallows ActivityNotFoundException on headless devices.
 */
fun openExternalUrl(context: Context, url: String): Boolean {
    if (!UpdateChecker.isTrustedReleaseUrl(url)) return false
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return runCatching { context.startActivity(intent) }.isSuccess
}
