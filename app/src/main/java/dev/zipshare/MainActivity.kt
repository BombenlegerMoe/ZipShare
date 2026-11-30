package dev.zipshare

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.AndroidEntryPoint
import dev.zipshare.data.prefs.AppSettings
import dev.zipshare.data.prefs.SettingsStore
import dev.zipshare.security.AppLock
import dev.zipshare.ui.AppNav
import dev.zipshare.ui.SecureScreen
import dev.zipshare.ui.lock.LockScreen
import dev.zipshare.ui.theme.ZipShareTheme
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : FragmentActivity() {

    @Inject lateinit var appLock: AppLock

    @Inject lateinit var settingsStore: SettingsStore

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        appLock.start()

        // Launcher shortcuts and the QS tile relaunch with CLEAR_TASK, so onCreate always sees
        // the action; no onNewIntent handling needed.
        val startAction = intent?.action
            ?.takeIf { it == ACTION_UPLOAD_FILE || it == ACTION_UPLOAD_TEXT }

        setContent {
            // Null until read: with the defaults in its place the app was shown unlocked for a moment.
            val loaded by settingsStore.settings.collectAsStateWithLifecycle<AppSettings?>(null)
            val settings = loaded ?: AppSettings()
            val locked by appLock.locked.collectAsStateWithLifecycle()

            // Declared in the manifest but, on Android 13+, worthless until granted: every upload
            // notification is silently dropped otherwise. Asked once, on first launch.
            val notificationPermission = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission(),
            ) { /* denial is fine - Settings explains how to turn them back on */ }

            LaunchedEffect(Unit) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.POST_NOTIFICATIONS,
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }

            ZipShareTheme(themeMode = settings.themeMode, dynamicColor = settings.dynamicColor) {
                val showLock = locked && settings.appLockEnabled
                HideFromRecents(settings.appLockEnabled)
                // The lock replaces the app. Covering it is not enough: dialogs and sheets are
                // windows of their own and stay on top, usable, over anything drawn here. The
                // holder keeps the back stack and picker registrations for after the unlock.
                val app = rememberSaveableStateHolder()
                when {
                    loaded == null -> Unit
                    showLock -> LockScreen(activity = this@MainActivity, onUnlocked = appLock::unlock)
                    else -> app.SaveableStateProvider("app") { AppNav(startAction = startAction) }
                }
            }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) appLock.left() else appLock.returned()
    }

    /** Keeps the app's content out of the recents preview while the app lock is on. */
    @Composable
    private fun HideFromRecents(hide: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            LaunchedEffect(hide) { setRecentsScreenshotEnabled(!hide) }
        } else if (hide) {
            // Older versions only have FLAG_SECURE, which blocks screenshots as well.
            SecureScreen()
        }
    }

    companion object {
        const val ACTION_UPLOAD_FILE = "dev.zipshare.action.UPLOAD_FILE"
        const val ACTION_UPLOAD_TEXT = "dev.zipshare.action.UPLOAD_TEXT"
    }
}
