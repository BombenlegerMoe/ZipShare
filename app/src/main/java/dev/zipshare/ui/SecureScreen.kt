package dev.zipshare.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext

/**
 * Counts how many screens currently need `FLAG_SECURE`.
 *
 * The flag is one window-wide toggle, but several screens can hold it: the app lock below Android
 * 13 holds it for the whole app, and the lock screen, server editor and two-factor QR hold it on
 * top. Setting and clearing it directly makes the *first* one to leave clear it for everyone still
 * showing a credential.
 *
 * Composition is single-threaded on the main thread, so a plain Int needs no synchronisation.
 */
internal object SecureWindow {

    private var active = 0

    fun acquire() {
        active++
    }

    /** True when that was the last holder and the flag should be cleared. */
    fun release(): Boolean {
        // Never below zero: a stray release must not make the next acquire look like the first.
        active = (active - 1).coerceAtLeast(0)
        return active == 0
    }

    internal fun activeCount(): Int = active

    internal fun reset() {
        active = 0
    }
}

/** FLAG_SECURE while this composable is on screen: no screenshots, no recents thumbnail. */
@Composable
fun SecureScreen() {
    val context = LocalContext.current
    DisposableEffect(Unit) {
        val window = context.findActivity()?.window
        SecureWindow.acquire()
        // Set unconditionally rather than only for the first holder: it is idempotent, and if the
        // activity was recreated the new window needs the flag even though the count is already up.
        window?.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE,
        )
        onDispose {
            if (SecureWindow.release()) {
                window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
    }
}

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
