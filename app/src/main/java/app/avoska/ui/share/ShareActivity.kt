package app.avoska.ui.share

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.viewmodel.compose.viewModel
import app.avoska.AvoskaApp
import app.avoska.DebugHooks
import app.avoska.ui.theme.AvoskaTheme

/**
 * The share target for `ACTION_SEND` and `ACTION_SEND_MULTIPLE` from any app. It runs in the
 * sharing app's task and ends with Done or Cancel, back in that app.
 */
class ShareActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val container = (application as AvoskaApp).container()
        setContent {
            AvoskaTheme {
                ShareScreen(viewModel { ShareViewModel(container.engine) { SharedSources.read(applicationContext, intent) }.also(DebugHooks::onShareViewModel) }, onClose = ::finish)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        (application as AvoskaApp).container().visibleActivities++
    }

    override fun onStop() {
        (application as AvoskaApp).container().visibleActivities--
        super.onStop()
    }
}
