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
        dispatchLaunchIntent(intent)
        setContent {
            KompileChatTheme {
                AppNavigation(vm = chatViewModel, harnessVm = harnessViewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        dispatchLaunchIntent(intent)
    }

    private fun dispatchLaunchIntent(intent: Intent?) {
        if (intent == null) return
        val dataUri = intent.dataString
        if (!dataUri.isNullOrBlank() && harnessViewModel.handleIncomingDeepLink(dataUri)) {
            return
        }
        val extraChatId = intent.getStringExtra("chat_id")
            ?: intent.getStringExtra("session_id")
            ?: ""
        if (extraChatId.isNotBlank()) {
            val peer = intent.getStringExtra("peer").orEmpty()
            val source = intent.getStringExtra("source").orEmpty().ifBlank { "kompile" }
            harnessViewModel.openChatById(extraChatId, peer = peer, source = source)
            return
        }
        val route = intent.getStringExtra(KourierNotificationManager.EXTRA_NAV_ROUTE) ?: return
        val peer = intent.getStringExtra(KourierNotificationManager.EXTRA_KOURIER_PEER).orEmpty()
        val sessionId = intent.getStringExtra(KourierNotificationManager.EXTRA_KOURIER_SESSION_ID).orEmpty()
        val source = intent.getStringExtra(KourierNotificationManager.EXTRA_KOURIER_SOURCE).orEmpty()
        harnessViewModel.handleNotificationDeepLink(route, peer, sessionId, source)
    }
}
