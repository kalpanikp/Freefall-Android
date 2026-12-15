package com.freefall.android.device

import android.accessibilityservice.AccessibilityButtonController
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.freefall.android.agent.Box
import com.freefall.android.agent.Device
import com.freefall.android.agent.Frame
import com.freefall.android.agent.Node
import com.freefall.android.agent.Resolver
import com.freefall.android.agent.Screen
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Freefall's eyes and hands on the phone. Android's accessibility API gives
 * the on-screen tree (with password fields flagged), screenshots (no screen
 * recording consent, secure screens stay black), gestures and text input.
 */
class FreefallAccessibility : AccessibilityService(), Device {
    lateinit var overlay: Overlay
        private set
    private val shots = Executors.newSingleThreadExecutor()
    @Volatile private var latest: Frame? = null
    @Volatile private var live = HashMap<Int, AccessibilityNodeInfo>()
    private var volDownAt = 0L
    private var buttonCallback: AccessibilityButtonController.AccessibilityButtonCallback? = null

    override fun onServiceConnected() {
        instance = this
        overlay = Overlay(this)
        overlay.showBubble(Prefs(this).bubble)
        buttonCallback = object : AccessibilityButtonController.AccessibilityButtonCallback() {
            override fun onClicked(controller: AccessibilityButtonController) = toggleLive()
        }.also { accessibilityButtonController.registerAccessibilityButtonCallback(it) }
        State.changed()
    }

    override fun onDestroy() {
        LiveSession.current?.end(null)
        if (::overlay.isInitialized) overlay.destroy()
        instance = null
        shots.shutdownNow()
        State.changed()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START) LiveSession.current?.userTouched()
    }

    override fun onInterrupt() {}

    /** Volume down twice within a second: stop everything (Freefall's Esc twice). */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && event.action == KeyEvent.ACTION_DOWN && LiveSession.current != null) {
            val now = SystemClock.uptimeMillis()
            if (now - volDownAt < 1000) {
                volDownAt = 0
                LiveSession.current?.stopEverything()
                return true
            }
            volDownAt = now
        }
        return false
    }

    fun toggleLive() {
        if (LiveSession.current != null) LiveSession.current?.end(null)
        else startActivity(Intent(this, StartLiveActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    // ------------------------------------------------------------------ eyes
    override fun screen(): Screen? {
        val wins = try { windows } catch (e: Exception) { emptyList<AccessibilityWindowInfo>() }
        val roots = wins
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION || it.type == AccessibilityWindowInfo.TYPE_SYSTEM || it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            .sortedBy { it.layer }
            .mapNotNull { it.root }
            .filter { it.packageName?.toString() != packageName }
            .ifEmpty { listOfNotNull(rootInActiveWindow) }
        if (roots.isEmpty()) return null
        val nodes = ArrayList<Node>()
        val map = HashMap<Int, AccessibilityNodeInfo>()
        var pkg = ""
        for (r in roots) {
            if (pkg.isEmpty()) pkg = r.packageName?.toString().orEmpty()
            walk(r, nodes, map, 0)
        }
        live = map
        val sorted = nodes.sortedWith(compareBy({ it.box.top / 24 }, { it.box.left }))
            .mapIndexed { i, n -> n.copy(order = i) }
        val dm = resources.displayMetrics
        return Screen(dm.widthPixels, dm.heightPixels, sorted, pkg)
    }

    private fun walk(n: AccessibilityNodeInfo, out: ArrayList<Node>, map: HashMap<Int, AccessibilityNodeInfo>, depth: Int) {
        if (depth > 60 || out.size > 600) return
        if (!n.isVisibleToUser) return
        val r = Rect().also { n.getBoundsInScreen(it) }
        val cls = n.className?.toString().orEmpty()
        val role = when {
            n.isEditable || cls.endsWith("EditText") -> "field"
            cls.endsWith("Switch") || cls.endsWith("SwitchCompat") || cls.endsWith("SwitchMaterial") -> "switch"
            n.isCheckable || cls.endsWith("CheckBox") -> "check"
            cls.contains("Tab") -> "tab"
            cls.endsWith("ImageButton") || cls.endsWith("Button") -> "button"
            cls.endsWith("ImageView") -> if (n.isClickable) "button" else "image"
            n.isClickable && (n.text != null || n.contentDescription != null) -> "button"
            cls.endsWith("TextView") -> "text"
            else -> "view"
        }
        val text = if (n.isPassword) "" else n.text?.toString().orEmpty()
        val id = n.viewIdResourceName?.substringAfter(":id/").orEmpty()
        val useful = text.isNotBlank() || !n.contentDescription.isNullOrBlank() || !n.hintText.isNullOrBlank() ||
            n.isClickable || n.isEditable || n.isScrollable || n.isCheckable
        if (useful && r.width() > 0 && r.height() > 0) {
            val key = out.size
            map[key] = n
            out.add(
                Node(
                    id = key,
                    role = role,
                    text = text.take(200),
                    desc = n.contentDescription?.toString().orEmpty().take(200),
                    hint = n.hintText?.toString().orEmpty().take(120),
                    viewId = id,
                    box = Box(r.left, r.top, r.right, r.bottom),
                    clickable = n.isClickable,
                    longClickable = n.isLongClickable,
                    editable = n.isEditable,
                    scrollable = n.isScrollable,
                    password = n.isPassword,
                    enabled = n.isEnabled,
                    focused = n.isFocused,
                    checked = if (n.isCheckable) n.isChecked else null,
                    pkg = n.packageName?.toString().orEmpty(),
                ),
            )
        }
        for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, out, map, depth + 1) }
    }

    /** The newest screenshot, at most ~1 s old (taken now if needed). */
    override fun frame(): Frame? {
        latest?.let { if (System.currentTimeMillis() - it.at < 1200) return it }
        return capture()
    }

    /** Screenshot as a JPEG, 768 px wide. Secure screens come back black. */
    fun capture(): Frame? {
        val done = CountDownLatch(1)
        var out: Frame? = null
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, shots, object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(s: AccessibilityService.ScreenshotResult) {
                    try {
                        val hw = Bitmap.wrapHardwareBuffer(s.hardwareBuffer, s.colorSpace)
                        if (hw != null) {
                            val w = 768
                            val h = (hw.height.toLong() * w / hw.width).toInt()
                            val soft = hw.copy(Bitmap.Config.ARGB_8888, false)
                            val small = Bitmap.createScaledBitmap(soft, w, h, true)
                            val bos = ByteArrayOutputStream()
                            small.compress(Bitmap.CompressFormat.JPEG, 70, bos)
                            out = Frame(bos.toByteArray(), w, h, System.currentTimeMillis())
                            if (small !== soft) small.recycle()
                            soft.recycle()
                            hw.recycle()
                        }
                    } finally {
                        s.hardwareBuffer.close() // only after the pixels were copied out
                        done.countDown()
                    }
                }

                override fun onFailure(errorCode: Int) {
                    done.countDown()
                }
            })
            done.await(2, TimeUnit.SECONDS)
        } catch (e: Exception) {
            return latest
        }
        out?.let { latest = it }
        return out ?: latest
    }

    // ------------------------------------------------------------------ hands
    private fun liveNode(n: Node?): AccessibilityNodeInfo? = n?.let { live[it.id] }?.takeIf { it.refresh() }

    private fun gesture(path: Path, durationMs: Long): Boolean {
        val done = CountDownLatch(1)
        var ok = false
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, durationMs.coerceAtLeast(1))).build()
        val sent = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) { ok = true; done.countDown() }
            override fun onCancelled(d: GestureDescription?) { done.countDown() }
        }, null)
        if (!sent) return false
        done.await(durationMs + 2000, TimeUnit.MILLISECONDS)
        return ok
    }

    override fun tap(x: Int, y: Int, node: Node?, durationMs: Long): Boolean {
        // A real click on the control when Android exposes one (works even if
        // something is drawn over it); otherwise a touch at the point.
        liveNode(node)?.let { if (it.isClickable && it.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true }
        return gesture(Path().apply { moveTo(x.toFloat(), y.toFloat()) }, durationMs)
    }

    override fun longPress(x: Int, y: Int, node: Node?): Boolean {
        liveNode(node)?.let { if (it.isLongClickable && it.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) return true }
        return gesture(Path().apply { moveTo(x.toFloat(), y.toFloat()) }, 650)
    }

    override fun doubleTap(x: Int, y: Int): Boolean =
        gesture(Path().apply { moveTo(x.toFloat(), y.toFloat()) }, 40) &&
            gesture(Path().apply { moveTo(x.toFloat(), y.toFloat()) }, 40)

    override fun focused(): Node? {
        val f = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return null
        val r = Rect().also { f.getBoundsInScreen(it) }
        val key = -1
        live[key] = f
        return Node(
            id = key, role = if (f.isEditable) "field" else "view",
            text = if (f.isPassword) "" else f.text?.toString().orEmpty(),
            desc = f.contentDescription?.toString().orEmpty(), hint = f.hintText?.toString().orEmpty(),
            viewId = f.viewIdResourceName?.substringAfter(":id/").orEmpty(),
            box = Box(r.left, r.top, r.right, r.bottom), editable = f.isEditable, password = f.isPassword,
            focused = true, pkg = f.packageName?.toString().orEmpty(),
        )
    }

    override fun setText(node: Node?, text: String, append: Boolean): Boolean {
        val n = liveNode(node) ?: findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        if (n.isPassword) return false
        val current = if (append) (n.text?.toString().orEmpty()).let { if (it == n.hintText?.toString()) "" else it } else ""
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, current + text)
        }
        return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    override fun key(key: String): Boolean = when (key) {
        "back" -> performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        "home" -> performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        "recents" -> performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
        "notifications" -> performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
        "quick" -> performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
        "enter" -> findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) ?: false
        "search" -> false
        else -> false
    }

    override fun scroll(dir: String, node: Node?, durationMs: Long): Boolean {
        val n = liveNode(node)?.let { scrollableAncestor(it) }
        if (n != null) {
            val action = when (dir) {
                "down", "right" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                else -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            }
            if (n.performAction(action)) return true
        }
        // "scroll down" moves the content up: the finger goes up.
        return swipe(mapOf("down" to "up", "up" to "down", "left" to "right", "right" to "left")[dir] ?: "up", durationMs)
    }

    private fun scrollableAncestor(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = n
        var hops = 0
        while (cur != null && hops++ < 12) {
            if (cur.isScrollable) return cur
            cur = cur.parent
        }
        return null
    }

    override fun swipe(dir: String, durationMs: Long): Boolean {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()
        val (x0, y0, x1, y1) = when (dir) {
            "up" -> listOf(w / 2, h * 0.72f, w / 2, h * 0.30f)
            "down" -> listOf(w / 2, h * 0.30f, w / 2, h * 0.72f)
            "left" -> listOf(w * 0.85f, h / 2, w * 0.15f, h / 2)
            else -> listOf(w * 0.15f, h / 2, w * 0.85f, h / 2)
        }
        return gesture(Path().apply { moveTo(x0, y0); lineTo(x1, y1) }, durationMs)
    }

    override fun openApp(name: String): String? {
        val pm = packageManager
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(main, PackageManager.MATCH_ALL)
        val want = Resolver.words(name).joinToString(" ")
        val best = apps.map { it to Resolver.words(it.loadLabel(pm).toString()).joinToString(" ") }
            .map { (ri, label) ->
                ri to when {
                    label == want -> 3
                    label.startsWith(want) || want.startsWith(label) -> 2
                    label.contains(want) || want.split(' ').all { w -> label.contains(w) } -> 1
                    else -> 0
                }
            }
            .filter { it.second > 0 }
            .maxByOrNull { it.second }?.first ?: return "no app called \"$name\" is installed"
        val intent = pm.getLaunchIntentForPackage(best.activityInfo.packageName)
            ?: return "\"$name\" can't be opened"
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
        Thread.sleep(400)
        return null
    }

    companion object {
        @Volatile var instance: FreefallAccessibility? = null
            private set
    }
}
