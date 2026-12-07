package ai.kompile.chat.local.android.harness

import android.util.Log
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * Process-lifetime, thread-affine owner of the single GraalVM AOT harness isolate inside the
 * {@code :kompile_harness} Android process.
 *
 * <p>Every native {@code kmh_*} call executes on one dedicated OS thread so GraalVM's
 * {@code graal_isolatethread_t*} handle is never crossed across threads.</p>
 */
internal object KompileHarnessRuntime {

    private const val TAG = "KompileHarnessRuntime"

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "kompile-harness-isolate").apply { isDaemon = true }
    }

    @Volatile
    private var isolateHandle: Long = 0L

    @Volatile
    private var threadHandle: Long = 0L

    @Volatile
    private var initialized: Boolean = false

    @Volatile
    private var isolateCreationAttempted: Boolean = false

    fun ensureInitialized(userHomeDir: File, workDir: File): Result<Unit> = runOnIsolateThread {
        if (initialized && threadHandle != 0L) {
            return@runOnIsolateThread Unit
        }
        KompileHarnessNative.ensureLoaded()
        userHomeDir.mkdirs()
        workDir.mkdirs()
        if (threadHandle == 0L) {
            if (isolateCreationAttempted) {
                throw IllegalStateException("Kompile mobile harness isolate creation previously failed")
            }
            isolateCreationAttempted = true
            val isoOut = LongArray(1)
            val th = KompileHarnessNative.createIsolate(isoOut)
            if (th == 0L) {
                throw IllegalStateException("Failed to create Kompile mobile harness GraalVM isolate")
            }
            isolateHandle = isoOut[0]
            threadHandle = th
            val abi = KompileHarnessNative.abiVersion(th)
            Log.i(TAG, "Created mobile harness isolate (abiVersion=$abi)")
        }
        val pemBundle = AndroidCaCertificateBundle.exportPemBundle()
        val rc = KompileHarnessNative.init(
            threadHandle,
            userHomeDir.absolutePath,
            workDir.absolutePath,
            pemBundle,
        )
        if (rc != 0) {
            val err = KompileHarnessNative.lastError(threadHandle)
            Log.e(TAG, "kmh_init failed rc=$rc err=$err")
            throw IllegalStateException("kmh_init failed (rc=$rc): $err")
        }
        initialized = true
        Log.i(TAG, "Initialized mobile harness home=${userHomeDir.absolutePath} pemBytes=${pemBundle.length}")
    }

    fun callJson(method: String, paramsJson: String): String =
        runOnIsolateThread {
            requireInitialized()
            KompileHarnessNative.callJson(threadHandle, method, paramsJson)
        }.getOrElse { errorJson(it) }

    fun chatStart(paramsJson: String): String =
        runOnIsolateThread {
            requireInitialized()
            KompileHarnessNative.chatStart(threadHandle, paramsJson)
        }.getOrElse { errorJson(it) }

    fun chatPoll(turnId: String, timeoutMs: Long): String =
        runOnIsolateThread {
            requireInitialized()
            KompileHarnessNative.chatPoll(threadHandle, turnId, timeoutMs)
        }.getOrElse { errorJson(it) }

    fun chatToolResult(turnId: String, callId: String, resultJson: String, isError: Boolean): String =
        runOnIsolateThread {
            requireInitialized()
            KompileHarnessNative.chatToolResult(threadHandle, turnId, callId, resultJson, isError)
        }.getOrElse { errorJson(it) }

    fun chatCancel(turnId: String): String =
        runOnIsolateThread {
            requireInitialized()
            KompileHarnessNative.chatCancel(threadHandle, turnId)
        }.getOrElse { errorJson(it) }

    fun shutdown() {
        runOnIsolateThread {
            if (threadHandle != 0L && initialized) {
                KompileHarnessNative.shutdown(threadHandle)
                initialized = false
            }
        }
    }

    private fun requireInitialized() {
        if (!initialized || threadHandle == 0L) {
            throw IllegalStateException("Kompile mobile harness is not initialized")
        }
    }

    private fun <T> runOnIsolateThread(block: () -> T): Result<T> = runCatching {
        executor.submit(Callable { block() }).get()
    }

    private fun errorJson(t: Throwable): String {
        val msg = (t.message ?: t.javaClass.simpleName)
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
        return "{\"ok\":false,\"error\":\"$msg\"}"
    }
}
