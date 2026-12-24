package app.avoska

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import app.avoska.transfer.RequestNotifications
import app.avoska.transfer.TransferIntents
import app.avoska.transfer.TransferNotifications
import app.avoska.ui.AppNavigation
import app.avoska.ui.startStack
import app.avoska.ui.reconcileStack
import app.avoska.ui.theme.AvoskaTheme

class MainActivity : ComponentActivity() {
    private lateinit var container: AppContainer
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (!allowed) container.notificationsDenied()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            TransferIntents.discardResume(intent)
            RequestNotifications.takeOpen(this, intent)
        }
        container = (application as AvoskaApp).container(demo = DebugHooks.wantsDemo(intent))
        val debugStack = if (savedInstanceState == null) DebugHooks.startStack(container, intent) else null
        val status = container.engine.status.value
        val setup = container.settings.preferences.value.setup
        val start = debugStack?.let { reconcileStack(it, status, setup) } ?: startStack(status, setup)
        setContent {
            AvoskaTheme {
                AppNavigation(container, startStack = start, onExit = ::finish)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        container.visibleActivities++
        TransferNotifications(this).clearBackgroundCompletions()
        RequestNotifications(this).clear()
    }

    override fun onStop() {
        container.visibleActivities--
        super.onStop()
    }

    override fun onPostResume() {
        super.onPostResume()
        container.requestNotificationPermission = ::askNotifications
        follow(intent)
    }

    override fun onPause() {
        container.requestNotificationPermission = {}
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) follow(intent)
    }

    /** What a tap on a notification asks for. */
    private fun follow(intent: Intent) {
        if (RequestNotifications.takeOpen(this, intent)) container.requestsTapped()
        val request = TransferIntents.takeResume(this, intent) ?: return
        container.transfers?.request(request)
    }

    private fun askNotifications() {
        if (container.settings.preferences.value.notificationPermissionAsked) return
        container.settings.markNotificationPermissionAsked()
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
