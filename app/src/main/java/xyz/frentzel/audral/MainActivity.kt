package xyz.frentzel.audral

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.launch
import xyz.frentzel.audral.feature.AudralApp
import xyz.frentzel.audral.feature.nav.Screen
import xyz.frentzel.audral.ui.design.AudralTheme

class MainActivity : ComponentActivity() {
    /** The screen a notification asked for, until it is shown. */
    private val asked = mutableStateOf<Screen?>(null)

    // Refused, downloads still run; they just don't show outside Audral.
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Audral is always dark, whatever the system is.
        enableEdgeToEdge(SystemBarStyle.dark(Color.argb(0, 0, 0, 0)), SystemBarStyle.dark(Color.argb(0, 0, 0, 0)))
        if (savedInstanceState == null) handle(intent)
        setContent {
            AudralTheme {
                AudralApp(appContainer, asked.value, onShown = { asked.value = null }, askForNotifications = ::askForNotifications)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // Only from the screen may a transfer be started: see DownloadManager.schedule.
        appContainer.scope.launch {
            appContainer.library.musicFolders()
            appContainer.downloads.schedule()
        }
        appContainer.returns.value++
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent) {
        when (intent.action) {
            SHOW_PLAYER -> asked.value = Screen.Player
            SHOW_DOWNLOADS -> asked.value = Screen.Downloads
        }
    }

    /** With the first download, when it is plain what for. */
    private fun askForNotifications() {
        val permission = Manifest.permission.POST_NOTIFICATIONS
        if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) notifications.launch(permission)
    }

    companion object {
        const val SHOW_PLAYER = "xyz.frentzel.audral.SHOW_PLAYER"
        const val SHOW_DOWNLOADS = "xyz.frentzel.audral.SHOW_DOWNLOADS"
    }
}
