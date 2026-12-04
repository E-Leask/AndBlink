package com.andblink.displayoffset.shizuku

import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.Process

/**
 * UID-aware ContextWrapper used inside the Shizuku UserService.
 *
 * When Shizuku runs via ADB (UID 2000), Android's DisplayManagerService validates that the
 * calling package matches UID 2000 ("com.android.shell"). If Shizuku runs as root (UID 0),
 * forcing "com.android.shell" can fail the reverse UID check, so we preserve the base identity.
 */
internal class ShellContextWrapper(base: Context) : ContextWrapper(base) {

    private val isShellUid: Boolean = Process.myUid() == SHELL_UID
    private val effectivePackage: String = if (isShellUid) SHELL_PACKAGE else base.packageName

    override fun getPackageName(): String = effectivePackage

    override fun getOpPackageName(): String = effectivePackage

    override fun getAttributionSource(): AttributionSource {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && isShellUid) {
            AttributionSource.Builder(Process.myUid())
                .setPackageName(SHELL_PACKAGE)
                .build()
        } else {
            super.getAttributionSource()
        }
    }

    companion object {
        private const val SHELL_UID = 2000
        private const val SHELL_PACKAGE = "com.android.shell"
    }
}

