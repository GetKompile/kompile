package ai.kompile.chat.local.android

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import ai.kompile.chat.local.android.notifications.KourierNotificationManager
import ai.kompile.chat.local.android.ui.navigation.AppNavigation
import ai.kompile.chat.local.android.ui.theme.KompileChatTheme
import ai.kompile.chat.local.android.viewmodel.ChatViewModel
import ai.kompile.chat.local.android.viewmodel.HarnessViewModel

/**
 * Single-activity host. Navigation is handled entirely inside Compose via
 * [AppNavigation]. No fragments.
 */
class MainActivity : ComponentActivity() {

    private val chatViewModel: ChatViewModel by viewModels()
    private val harnessViewModel: HarnessViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        dispatchNotificationIntent(intent)
        setContent {
            KompileChatTheme {
                AppNavigation(vm = chatViewModel, harnessVm = harnessViewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        dispatchNotificationIntent(intent)
    }

    private fun dispatchNotificationIntent(intent: Intent?) {
        val route = intent?.getStringExtra(KourierNotificationManager.EXTRA_NAV_ROUTE) ?: return
        val peer = intent.getStringExtra(KourierNotificationManager.EXTRA_KOURIER_PEER).orEmpty()
        val sessionId = intent.getStringExtra(KourierNotificationManager.EXTRA_KOURIER_SESSION_ID).orEmpty()
        val source = intent.getStringExtra(KourierNotificationManager.EXTRA_KOURIER_SOURCE).orEmpty()
        harnessViewModel.handleNotificationDeepLink(route, peer, sessionId, source)
    }
}
