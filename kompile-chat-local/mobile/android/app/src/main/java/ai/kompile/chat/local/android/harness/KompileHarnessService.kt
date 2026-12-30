package ai.kompile.chat.local.android.harness

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.util.Log
import java.io.File
import java.util.concurrent.Executors

internal object HarnessIpc {
    const val MSG_CALL_JSON = 1
    const val MSG_CHAT_START = 2
    const val MSG_CHAT_POLL = 3
    const val MSG_CHAT_TOOL_RESULT = 4
    const val MSG_CHAT_CANCEL = 5
    const val EVENT_RESPONSE = 100

    const val KEY_REQUEST_ID = "request_id"
    const val KEY_METHOD = "method"
    const val KEY_PARAMS_JSON = "params_json"
    const val KEY_TURN_ID = "turn_id"
    const val KEY_CALL_ID = "call_id"
    const val KEY_TIMEOUT_MS = "timeout_ms"
    const val KEY_IS_ERROR = "is_error"
    const val KEY_RESPONSE_JSON = "response_json"
    const val KEY_RESPONSE_FILE = "response_file"
    const val MAX_INLINE_BINDER_CHARS = 128_000
}

/**
 * Isolated Android service running in {@code android:process=":kompile_harness"}.
 *
 * <p>Hosts the stock-GraalVM AOT mobile Kompile CLI harness ({@code libkompile_harness_android.so})
 * cleanly separated from the main UI/graph-reasoning process and local SDX accelerator runtime.</p>
 */
class KompileHarnessService : Service() {

    private val workerPool = Executors.newCachedThreadPool { r ->
        Thread(r, "kompile-harness-ipc-worker").apply { isDaemon = true }
    }
    private lateinit var handlerThread: HandlerThread
    private lateinit var messenger: Messenger

    override fun onCreate() {
        super.onCreate()
        handlerThread = HandlerThread("KompileHarnessService").apply { start() }
        messenger = Messenger(
            object : Handler(handlerThread.looper) {
                override fun handleMessage(msg: Message) {
                    val replyTo = msg.replyTo ?: return
                    val data = Bundle(msg.data)
                    val what = msg.what
                    workerPool.execute {
                        val responseJson = handleRequest(what, data)
                        sendReply(replyTo, data.getString(HarnessIpc.KEY_REQUEST_ID, ""), responseJson)
                    }
                }
            }
        )
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onDestroy() {
        KompileHarnessRuntime.shutdown()
        workerPool.shutdownNow()
        handlerThread.quitSafely()
        super.onDestroy()
    }

    private fun handleRequest(what: Int, data: Bundle): String {
        val userHome = File(filesDir, "kompile-user-home")
        val workDir = File(filesDir, "kompile-workspace")
        val initResult = KompileHarnessRuntime.ensureInitialized(userHome, workDir)
        if (initResult.isFailure) {
            val err = initResult.exceptionOrNull()?.message ?: "Harness initialization failed"
            return "{\"ok\":false,\"error\":\"${escapeJson(err)}\"}"
        }
        return when (what) {
            HarnessIpc.MSG_CALL_JSON -> KompileHarnessRuntime.callJson(
                data.getString(HarnessIpc.KEY_METHOD, ""),
                data.getString(HarnessIpc.KEY_PARAMS_JSON, "{}"),
            )
            HarnessIpc.MSG_CHAT_START -> KompileHarnessRuntime.chatStart(
                data.getString(HarnessIpc.KEY_PARAMS_JSON, "{}"),
            )
            HarnessIpc.MSG_CHAT_POLL -> KompileHarnessRuntime.chatPoll(
                data.getString(HarnessIpc.KEY_TURN_ID, ""),
                data.getLong(HarnessIpc.KEY_TIMEOUT_MS, 250L),
            )
            HarnessIpc.MSG_CHAT_TOOL_RESULT -> KompileHarnessRuntime.chatToolResult(
                data.getString(HarnessIpc.KEY_TURN_ID, ""),
                data.getString(HarnessIpc.KEY_CALL_ID, ""),
                data.getString(HarnessIpc.KEY_PARAMS_JSON, ""),
                data.getBoolean(HarnessIpc.KEY_IS_ERROR, false),
            )
            HarnessIpc.MSG_CHAT_CANCEL -> KompileHarnessRuntime.chatCancel(
                data.getString(HarnessIpc.KEY_TURN_ID, ""),
            )
            else -> "{\"ok\":false,\"error\":\"Unknown harness IPC message: $what\"}"
        }
    }

    private fun sendReply(replyTo: Messenger, requestId: String, responseJson: String) {
        val bundle = Bundle().apply {
            putString(HarnessIpc.KEY_REQUEST_ID, requestId)
        }
        if (responseJson.length > HarnessIpc.MAX_INLINE_BINDER_CHARS) {
            val spillResult = runCatching {
                val spillDir = File(cacheDir, "harness-ipc").apply { mkdirs() }
                val spillFile = File(spillDir, "resp-$requestId.json")
                spillFile.writeText(responseJson, Charsets.UTF_8)
                spillFile.absolutePath
            }
            if (spillResult.isSuccess) {
                bundle.putString(HarnessIpc.KEY_RESPONSE_FILE, spillResult.getOrThrow())
            } else {
                val err = escapeJson(spillResult.exceptionOrNull()?.message ?: "Failed to spill large IPC response")
                bundle.putString(HarnessIpc.KEY_RESPONSE_JSON, "{\"ok\":false,\"error\":\"$err\"}")
            }
        } else {
            bundle.putString(HarnessIpc.KEY_RESPONSE_JSON, responseJson)
        }
        val reply = Message.obtain(null, HarnessIpc.EVENT_RESPONSE).apply {
            data = bundle
        }
        try {
            replyTo.send(reply)
        } catch (e: Exception) {
            Log.w("KompileHarnessService", "Failed to send IPC reply for $requestId", e)
            // Fallback: notify client with error JSON so caller does not hang until IPC timeout.
            val fallback = Message.obtain(null, HarnessIpc.EVENT_RESPONSE).apply {
                data = Bundle().apply {
                    putString(HarnessIpc.KEY_REQUEST_ID, requestId)
                    putString(
                        HarnessIpc.KEY_RESPONSE_JSON,
                        "{\"ok\":false,\"error\":\"IPC reply delivery failed: ${escapeJson(e.message ?: e.javaClass.simpleName)}\"}"
                    )
                }
            }
            runCatching { replyTo.send(fallback) }
        }
    }

    private fun escapeJson(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "")
}
