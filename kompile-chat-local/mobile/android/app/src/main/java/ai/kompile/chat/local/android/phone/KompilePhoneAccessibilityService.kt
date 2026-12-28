package ai.kompile.chat.local.android.phone

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import ai.kompile.chat.local.android.harness.HarnessJsonParser
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Opt-in on-device Android AccessibilityService exposing native phone-use actions
 * ({@code snapshot}, {@code screenshot}, {@code tap}, {@code long_press}, {@code swipe},
 * {@code type}, {@code key}, {@code open_app}, {@code takeover}) to Kompile's embedded
 * {@code MobileHarnessEngine} host-tool bridge.
 *
 * <p>Disabled by default; remains inactive until the user explicitly enables
 * "Kompile Phone Control" in Android Accessibility Settings.</p>
 */
class KompilePhoneAccessibilityService : AccessibilityService() {

    data class UiRef(
        val ref: String,
        val role: String,
        val text: String,
        val contentDesc: String,
        val bounds: Rect,
        val clickable: Boolean,
        val editable: Boolean,
        val scrollable: Boolean,
    ) {
        val centerX: Int get() = (bounds.left + bounds.right) / 2
        val centerY: Int get() = (bounds.top + bounds.bottom) / 2
    }

    private val lastRefs = ConcurrentHashMap<String, UiRef>()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Pull-based snapshots on demand; no background logging of user activity.
    }

    override fun onInterrupt() {
        // No continuous feedback stream to interrupt.
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) {
            instance = null
        }
        lastRefs.clear()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        lastRefs.clear()
        super.onDestroy()
    }

    fun executeToolCall(argsJson: String): Result<String> {
        val args = runCatching { HarnessJsonParser.parseObject(argsJson) }.getOrDefault(emptyMap())
        val action = HarnessJsonParser.str(args, "action", "snapshot").trim().lowercase(Locale.ROOT)
        return runCatching {
            when (action) {
                "status" -> {
                    val dm = resources.displayMetrics
                    HarnessJsonParser.writeJson(
                        mapOf(
                            "ok" to true,
                            "connected" to true,
                            "backend" to "android-accessibility",
                            "sdkInt" to Build.VERSION.SDK_INT,
                            "screenWidth" to dm.widthPixels,
                            "screenHeight" to dm.heightPixels,
                            "refCount" to lastRefs.size,
                        )
                    )
                }

                "takeover" -> {
                    val reason = HarnessJsonParser.str(args, "reason", "Sensitive or FLAG_SECURE screen")
                    "[HUMAN TAKEOVER REQUIRED] $reason\n" +
                        "Please complete this step directly on the device, then tell the assistant to continue."
                }

                "snapshot" -> {
                    val includeScreenshot = HarnessJsonParser.bool(args, "with_screenshot", true)
                    val elements = collectUiElements()
                    val sb = StringBuilder()
                    val dm = resources.displayMetrics
                    sb.append("Android Accessibility Snapshot (${dm.widthPixels}x${dm.heightPixels}, ${elements.size} elements):\n")
                    for (el in elements) {
                        sb.append(el.ref).append(" [").append(el.role).append("]")
                        if (el.text.isNotBlank()) sb.append(" \"").append(el.text.take(80)).append("\"")
                        else if (el.contentDesc.isNotBlank()) sb.append(" desc=\"").append(el.contentDesc.take(80)).append("\"")
                        sb.append(" bounds=[").append(el.bounds.left).append(",").append(el.bounds.top)
                            .append("][").append(el.bounds.right).append(",").append(el.bounds.bottom).append("]")
                        if (el.clickable) sb.append(" clickable")
                        if (el.editable) sb.append(" editable")
                        if (el.scrollable) sb.append(" scrollable")
                        sb.append('\n')
                    }
                    if (includeScreenshot) {
                        buildMultimodalResult(sb.toString().trimEnd())
                    } else {
                        sb.toString().trimEnd()
                    }
                }

                "screenshot" -> buildMultimodalResult("Captured Android screen.")

                "tap", "long_press" -> {
                    val (x, y) = resolvePoint(args)
                    val durationMs = if (action == "long_press") {
                        HarnessJsonParser.longVal(args, "duration_ms", 650L).coerceIn(300L, 3000L)
                    } else {
                        60L
                    }
                    val ok = dispatchTapGesture(x, y, durationMs)
                    if (!ok) error("Android Accessibility gesture '$action' at ($x,$y) was not completed.")
                    val msg = "Performed $action at ($x, $y)."
                    if (HarnessJsonParser.bool(args, "with_screenshot", true)) {
                        Thread.sleep(250L)
                        buildMultimodalResult(msg)
                    } else {
                        msg
                    }
                }

                "swipe" -> {
                    val dm = resources.displayMetrics
                    val w = dm.widthPixels.coerceAtLeast(360)
                    val h = dm.heightPixels.coerceAtLeast(640)
                    val dir = HarnessJsonParser.str(args, "direction").trim().lowercase(Locale.ROOT)
                    val (x1, y1, x2, y2) = when (dir) {
                        "up" -> listOf(w / 2, (h * 0.78f).roundToInt(), w / 2, (h * 0.24f).roundToInt())
                        "down" -> listOf(w / 2, (h * 0.24f).roundToInt(), w / 2, (h * 0.78f).roundToInt())
                        "left" -> listOf((w * 0.82f).roundToInt(), h / 2, (w * 0.18f).roundToInt(), h / 2)
                        "right" -> listOf((w * 0.18f).roundToInt(), h / 2, (w * 0.82f).roundToInt(), h / 2)
                        else -> {
                            val (sx, sy) = resolvePoint(args)
                            val ex = resolveCoord(args["end_x"], w, args)
                            val ey = resolveCoord(args["end_y"], h, args)
                            listOf(sx, sy, ex, ey)
                        }
                    }
                    val durationMs = HarnessJsonParser.longVal(args, "duration_ms", 300L).coerceIn(100L, 2000L)
                    val ok = dispatchSwipeGesture(x1, y1, x2, y2, durationMs)
                    if (!ok) error("Android Accessibility swipe ($x1,$y1)->($x2,$y2) failed.")
                    val msg = "Swiped ($x1, $y1) -> ($x2, $y2)."
                    if (HarnessJsonParser.bool(args, "with_screenshot", true)) {
                        Thread.sleep(300L)
                        buildMultimodalResult(msg)
                    } else {
                        msg
                    }
                }

                "type" -> {
                    val text = HarnessJsonParser.str(args, "text")
                    val ref = HarnessJsonParser.str(args, "ref")
                    if (ref.isNotBlank()) {
                        val target = lastRefs[ref]
                        if (target != null) {
                            dispatchTapGesture(target.centerX, target.centerY, 60L)
                            Thread.sleep(150L)
                        }
                    }
                    val root = rootInActiveWindow ?: error("No active window available for typing.")
                    val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                        ?: findFirstEditable(root)
                        ?: error("No focused or editable field found. Tap an EditText first or pass ref='@eN'.")
                    val bundle = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                    }
                    val ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)
                    if (!ok) error("ACTION_SET_TEXT was rejected by the focused view.")
                    val msg = "Typed ${text.length} character(s)."
                    if (HarnessJsonParser.bool(args, "with_screenshot", true)) {
                        Thread.sleep(200L)
                        buildMultimodalResult(msg)
                    } else {
                        msg
                    }
                }

                "key" -> {
                    val key = HarnessJsonParser.str(args, "key").trim().uppercase(Locale.ROOT)
                    val globalAction = when (key) {
                        "BACK" -> GLOBAL_ACTION_BACK
                        "HOME" -> GLOBAL_ACTION_HOME
                        "RECENTS", "APP_SWITCH" -> GLOBAL_ACTION_RECENTS
                        "NOTIFICATIONS" -> GLOBAL_ACTION_NOTIFICATIONS
                        "QUICK_SETTINGS" -> GLOBAL_ACTION_QUICK_SETTINGS
                        else -> error("Unsupported Android global key '$key'. Use BACK, HOME, RECENTS, NOTIFICATIONS, QUICK_SETTINGS.")
                    }
                    val ok = performGlobalAction(globalAction)
                    if (!ok) error("Global action $key failed.")
                    "Pressed global key $key."
                }

                "open_app" -> {
                    val pkg = HarnessJsonParser.str(args, "package", HarnessJsonParser.str(args, "app")).trim()
                    if (pkg.isBlank()) error("Missing 'package' for open_app.")
                    val launch = packageManager.getLaunchIntentForPackage(pkg)
                        ?: error("App package '$pkg' not found or not launchable.")
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(launch)
                    "Launched $pkg."
                }

                "wait" -> {
                    val ms = HarnessJsonParser.longVal(args, "ms", 1000L).coerceIn(100L, 10_000L)
                    Thread.sleep(ms)
                    "Waited ${ms}ms."
                }

                else -> error("Unknown phone action '$action'.")
            }
        }
    }

    private fun collectUiElements(): List<UiRef> {
        val root = rootInActiveWindow ?: return emptyList()
        val found = mutableListOf<UiRef>()
        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null || found.size >= MAX_ELEMENTS) return
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val clickable = node.isClickable
            val editable = node.isEditable
            val scrollable = node.isScrollable
            if (!rect.isEmpty && (clickable || editable || scrollable || text.isNotBlank() || desc.isNotBlank())) {
                val cls = node.className?.toString().orEmpty()
                val role = cls.substringAfterLast('.').ifBlank { "View" }
                found.add(
                    UiRef(
                        ref = "@e${found.size + 1}",
                        role = role,
                        text = text,
                        contentDesc = desc,
                        bounds = rect,
                        clickable = clickable,
                        editable = editable,
                        scrollable = scrollable,
                    )
                )
            }
            for (i in 0 until node.childCount) {
                walk(node.getChild(i))
                if (found.size >= MAX_ELEMENTS) break
            }
        }
        walk(root)
        lastRefs.clear()
        for (el in found) {
            lastRefs[el.ref] = el
        }
        return found
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable) return node
        for (i in 0 until node.childCount) {
            val child = findFirstEditable(node.getChild(i))
            if (child != null) return child
        }
        return null
    }

    private fun resolvePoint(args: Map<String, Any?>): Pair<Int, Int> {
        val ref = HarnessJsonParser.str(args, "ref").trim()
        if (ref.isNotBlank()) {
            val target = lastRefs[ref]
                ?: error("Unknown ref '$ref'. Run action='snapshot' first.")
            return target.centerX to target.centerY
        }
        val dm = resources.displayMetrics
        val x = resolveCoord(args["x"], dm.widthPixels.coerceAtLeast(360), args)
        val y = resolveCoord(args["y"], dm.heightPixels.coerceAtLeast(640), args)
        return x to y
    }

    private fun resolveCoord(raw: Any?, dim: Int, args: Map<String, Any?>): Int {
        val num = (raw as? Number)?.toDouble() ?: raw?.toString()?.toDoubleOrNull()
            ?: error("Missing numeric coordinate (or pass ref='@eN').")
        val mode = HarnessJsonParser.str(args, "coord_mode", "pixel").trim().lowercase(Locale.ROOT)
        return if (mode.startsWith("norm") || mode == "1000") {
            ((num.coerceIn(0.0, 1000.0) / 1000.0) * dim).roundToInt().coerceIn(0, max(0, dim - 1))
        } else {
            num.roundToInt().coerceIn(0, max(0, dim - 1))
        }
    }

    private fun dispatchTapGesture(x: Int, y: Int, durationMs: Long): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
            .build()
        return dispatchBlocking(gesture)
    }

    private fun dispatchSwipeGesture(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
            .build()
        return dispatchBlocking(gesture)
    }

    private fun dispatchBlocking(gesture: GestureDescription): Boolean {
        val latch = CountDownLatch(1)
        val ok = AtomicReference(false)
        val accepted = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    ok.set(true)
                    latch.countDown()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    ok.set(false)
                    latch.countDown()
                }
            },
            null,
        )
        if (!accepted) return false
        latch.await(5, TimeUnit.SECONDS)
        return ok.get()
    }

    private fun buildMultimodalResult(outputText: String): String {
        val shot = captureScreenshotJpeg() ?: return outputText
        val (jpegB64, secureBlack) = shot
        val finalText = if (secureBlack) {
            "$outputText\n[WARNING: FLAG_SECURE / black screenshot detected. Do NOT guess coordinates — call action='takeover' so the user can handle this protected screen directly.]"
        } else {
            outputText
        }
        return HarnessJsonParser.writeJson(
            mapOf(
                "output" to finalText,
                "_kompileImages" to listOf(
                    mapOf(
                        "mimeType" to "image/jpeg",
                        "base64Data" to jpegB64,
                        "filename" to "android-phone.jpg",
                    )
                ),
            )
        )
    }

    private fun captureScreenshotJpeg(): Pair<String, Boolean>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<Pair<String, Boolean>?>(null)
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val hwBuf = screenshot.hardwareBuffer
                        try {
                            val hwBitmap = Bitmap.wrapHardwareBuffer(hwBuf, screenshot.colorSpace)
                            val swBitmap = hwBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                            hwBitmap?.recycle()
                            if (swBitmap != null) {
                                try {
                                    val scaled = scaleDown(swBitmap, 1080)
                                    val secureBlack = isLikelySecureBlackBitmap(scaled)
                                    val baos = ByteArrayOutputStream()
                                    scaled.compress(Bitmap.CompressFormat.JPEG, 80, baos)
                                    if (scaled !== swBitmap) scaled.recycle()
                                    val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                                    resultRef.set(b64 to secureBlack)
                                } finally {
                                    swBitmap.recycle()
                                }
                            }
                        } catch (_: Throwable) {
                        } finally {
                            hwBuf.close()
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        latch.countDown()
                    }
                },
            )
            latch.await(5, TimeUnit.SECONDS)
        } catch (_: Throwable) {
            return null
        }
        return resultRef.get()
    }

    private fun scaleDown(src: Bitmap, maxLongEdge: Int): Bitmap {
        val longEdge = max(src.width, src.height)
        if (longEdge <= maxLongEdge) return src
        val scale = maxLongEdge.toFloat() / longEdge.toFloat()
        val w = (src.width * scale).roundToInt().coerceAtLeast(1)
        val h = (src.height * scale).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, w, h, true)
    }

    companion object {
        private const val MAX_ELEMENTS = 120

        @Volatile
        var instance: KompilePhoneAccessibilityService? = null
            private set

        fun isConnected(): Boolean = instance != null

        fun isLikelySecureBlackBitmap(bitmap: Bitmap): Boolean {
            val w = bitmap.width
            val h = bitmap.height
            if (w <= 0 || h <= 0) return true
            val stepX = max(1, w / 24)
            val stepY = max(1, h / 24)
            var samples = 0
            var dark = 0
            var y = 0
            while (y < h) {
                var x = 0
                while (x < w) {
                    val px = bitmap.getPixel(x, y)
                    val lum = (Color.red(px) * 299 + Color.green(px) * 587 + Color.blue(px) * 114) / 1000
                    if (lum <= 8) dark++
                    samples++
                    x += stepX
                }
                y += stepY
            }
            return samples > 0 && (dark.toDouble() / samples.toDouble()) >= 0.985
        }

        fun phoneToolDefinition(): Map<String, Any?> = mapOf(
            "name" to "phone",
            "description" to (
                "On-device Android Accessibility phone-use tool. Actions: 'status', 'snapshot' " +
                    "(@e1..@e120 UI tree + inline screenshot), 'screenshot', 'tap' (ref or x,y), " +
                    "'long_press', 'swipe' (direction='up'|'down'|'left'|'right' or x,y->end_x,end_y), " +
                    "'type' (text, optional ref), 'key' (BACK|HOME|RECENTS|NOTIFICATIONS), " +
                    "'open_app' (package), 'wait' (ms), 'takeover' (pause for login/2FA/FLAG_SECURE)."
                ),
            "inputSchema" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "action" to mapOf("type" to "string", "description" to "status|snapshot|screenshot|tap|long_press|swipe|type|key|open_app|wait|takeover"),
                    "ref" to mapOf("type" to "string", "description" to "Element ref from snapshot, e.g. @e3"),
                    "x" to mapOf("type" to "number"),
                    "y" to mapOf("type" to "number"),
                    "end_x" to mapOf("type" to "number"),
                    "end_y" to mapOf("type" to "number"),
                    "coord_mode" to mapOf("type" to "string", "description" to "pixel or normalized-1000"),
                    "direction" to mapOf("type" to "string", "description" to "up|down|left|right"),
                    "text" to mapOf("type" to "string"),
                    "key" to mapOf("type" to "string"),
                    "package" to mapOf("type" to "string"),
                    "reason" to mapOf("type" to "string"),
                    "with_screenshot" to mapOf("type" to "boolean"),
                ),
                "required" to listOf("action"),
            ),
        )
    }
}
