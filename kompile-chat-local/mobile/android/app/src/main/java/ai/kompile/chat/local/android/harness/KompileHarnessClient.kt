package ai.kompile.chat.local.android.harness

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Main-process client for the isolated {@link KompileHarnessService} ({@code :kompile_harness}).
 */
class KompileHarnessClient(context: Context) : MobileHarnessGateway {

    private val appContext = context.applicationContext
    private val bindMutex = Mutex()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<String>>()

    private val replyThread = HandlerThread("KompileHarnessClientReply").apply { start() }
    private val replyMessenger = Messenger(
        object : Handler(replyThread.looper) {
            override fun handleMessage(msg: Message) {
                if (msg.what != HarnessIpc.EVENT_RESPONSE) return
                val requestId = msg.data.getString(HarnessIpc.KEY_REQUEST_ID, "")
                val responseFile = msg.data.getString(HarnessIpc.KEY_RESPONSE_FILE, "")
                val response = if (responseFile.isNotEmpty()) {
                    runCatching {
                        val file = File(responseFile)
                        val text = file.readText(Charsets.UTF_8)
                        runCatching { file.delete() }
                        text
                    }.getOrElse { err ->
                        val escaped = (err.message ?: "Failed to read spilled IPC response").replace("\"", "'")
                        "{\"ok\":false,\"error\":\"$escaped\"}"
                    }
                } else {
                    msg.data.getString(HarnessIpc.KEY_RESPONSE_JSON, "")
                }
                pending.remove(requestId)?.complete(response)
            }
        }
    )

    @Volatile
    private var remoteMessenger: Messenger? = null

    private var connection: ServiceConnection? = null

    private suspend fun ensureBound(): Messenger = bindMutex.withLock {
        remoteMessenger?.let { return it }
        val connected = CompletableDeferred<Messenger>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val m = Messenger(service)
                remoteMessenger = m
                if (!connected.isCompleted) connected.complete(m)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                remoteMessenger = null
                failAllPending("Kompile harness service disconnected")
            }

            override fun onBindingDied(name: ComponentName?) {
                remoteMessenger = null
                failAllPending("Kompile harness service process died")
            }
        }
        connection = conn
        val intent = Intent(appContext, KompileHarnessService::class.java)
        val ok = appContext.bindService(intent, conn, Context.BIND_AUTO_CREATE)
        if (!ok) {
            throw IllegalStateException("Could not bind KompileHarnessService")
        }
        withTimeout(15_000L) { connected.await() }
    }

    private suspend fun sendAndAwait(what: Int, payload: Bundle, timeoutMs: Long = 60_000L): String =
        withContext(Dispatchers.IO) {
            val messenger = ensureBound()
            val requestId = UUID.randomUUID().toString()
            val deferred = CompletableDeferred<String>()
            pending[requestId] = deferred
            payload.putString(HarnessIpc.KEY_REQUEST_ID, requestId)
            val msg = Message.obtain(null, what).apply {
                data = payload
                replyTo = replyMessenger
            }
            try {
                messenger.send(msg)
            } catch (e: Exception) {
                pending.remove(requestId)
                remoteMessenger = null
                throw IllegalStateException("Failed to dispatch harness IPC: ${e.message}", e)
            }
            try {
                withTimeout(timeoutMs) { deferred.await() }
            } finally {
                pending.remove(requestId)
            }
        }

    override suspend fun callJson(method: String, paramsJson: String): String =
        sendAndAwait(
            HarnessIpc.MSG_CALL_JSON,
            Bundle().apply {
                putString(HarnessIpc.KEY_METHOD, method)
                putString(HarnessIpc.KEY_PARAMS_JSON, paramsJson)
            },
        )

    override suspend fun chatStart(paramsJson: String): String =
        sendAndAwait(
            HarnessIpc.MSG_CHAT_START,
            Bundle().apply {
                putString(HarnessIpc.KEY_PARAMS_JSON, paramsJson)
            },
        )

    override suspend fun chatPoll(turnId: String, timeoutMs: Long): String =
        sendAndAwait(
            HarnessIpc.MSG_CHAT_POLL,
            Bundle().apply {
                putString(HarnessIpc.KEY_TURN_ID, turnId)
                putLong(HarnessIpc.KEY_TIMEOUT_MS, timeoutMs)
            },
            timeoutMs = (timeoutMs + 15_000L),
        )

    override suspend fun chatToolResult(
        turnId: String,
        callId: String,
        resultJson: String,
        isError: Boolean,
    ): String =
        sendAndAwait(
            HarnessIpc.MSG_CHAT_TOOL_RESULT,
            Bundle().apply {
                putString(HarnessIpc.KEY_TURN_ID, turnId)
                putString(HarnessIpc.KEY_CALL_ID, callId)
                putString(HarnessIpc.KEY_PARAMS_JSON, resultJson)
                putBoolean(HarnessIpc.KEY_IS_ERROR, isError)
            },
        )

    override suspend fun chatCancel(turnId: String): String =
        sendAndAwait(
            HarnessIpc.MSG_CHAT_CANCEL,
            Bundle().apply {
                putString(HarnessIpc.KEY_TURN_ID, turnId)
            },
        )

    fun close() {
        failAllPending("Kompile harness client closed")
        connection?.let { runCatching { appContext.unbindService(it) } }
        connection = null
        remoteMessenger = null
        replyThread.quitSafely()
    }

    private fun failAllPending(reason: String) {
        val snapshot = pending.entries.toList()
        pending.clear()
        val escaped = reason.replace("\"", "'")
        for ((_, deferred) in snapshot) {
            deferred.complete("{\"ok\":false,\"error\":\"$escaped\"}")
        }
    }
}
