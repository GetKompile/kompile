package ai.kompile.chat.local.android.harness;

/**
 * Direct JNI surface to {@code libjnikompile_harness.so} -> {@code libkompile_harness_android.so}
 * (stock-GraalVM 21 AOT Kompile CLI mobile harness).
 *
 * <p>Loaded exclusively inside the isolated {@code :kompile_harness} Android process so its
 * GraalVM isolate never shares global state with {@code libkompile_reasoning_android.so} or the
 * local SDX accelerator process.</p>
 */
public final class KompileHarnessNative {

    private static volatile boolean loaded;
    private static volatile Throwable loadError;

    private KompileHarnessNative() {
    }

    public static synchronized void ensureLoaded() {
        if (loaded) {
            return;
        }
        if (loadError != null) {
            throw new IllegalStateException("Kompile mobile AOT harness native libraries failed to load", loadError);
        }
        try {
            System.loadLibrary("kompile_harness_android");
            System.loadLibrary("jnikompile_harness");
            loaded = true;
        } catch (Throwable t) {
            loadError = t;
            throw new IllegalStateException(
                    "Kompile mobile AOT harness native libraries are not packaged in this APK: " + t.getMessage(),
                    t);
        }
    }

    public static boolean isAvailable() {
        try {
            ensureLoaded();
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static native int abiVersion(long threadHandle);

    public static native long createIsolate(long[] isolateOut);

    public static native int tearDownIsolate(long threadHandle);

    public static native int init(long threadHandle, String userHome, String workDir, String caCertsPem);

    public static native int shutdown(long threadHandle);

    public static native String callJson(long threadHandle, String method, String paramsJson);

    public static native String chatStart(long threadHandle, String paramsJson);

    public static native String chatPoll(long threadHandle, String turnId, long timeoutMs);

    public static native String chatToolResult(
            long threadHandle,
            String turnId,
            String callId,
            String resultJson,
            boolean isError);

    public static native String chatCancel(long threadHandle, String turnId);

    public static native String lastError(long threadHandle);
}
