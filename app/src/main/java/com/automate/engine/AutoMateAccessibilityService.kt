package com.automate.engine

import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import com.automate.AutoMateApp
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.KeyguardManager
import android.app.ActivityManager
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.graphics.Path
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.WindowManager
import android.accessibilityservice.AccessibilityService
import com.automate.domain.model.Action
import com.automate.domain.model.ActionType
import kotlinx.coroutines.*
import java.util.concurrent.CopyOnWriteArrayList

class AutoMateAccessibilityService : AccessibilityService() {

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val eventListeners = CopyOnWriteArrayList<EventListener>()

    var isRunning = false
        private set

    val currentRootNode: AccessibilityNodeInfo?
        get() = rootInActiveWindow

    override fun onServiceConnected() {
        super.onServiceConnected()
        isRunning = true

        serviceInfo = serviceInfo.apply {
            eventTypes = AccessibilityEvent.TYPES_ALL_MASK
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                    AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            notificationTimeout = 100
            packageNames = null // Listen to all apps
        }

        instance = this
        appContext = this.applicationContext
        // Deliberately does not start KeepAliveService. The accessibility service is
        // always bound by the OS, so starting GPS from here would run location tracking
        // on every non-office day. The service is started by TaskRunner.armForToday() and
        // stopped again on disarm.
        Log.i(TAG, "AutoMate Accessibility Service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        eventListeners.forEach { it.onEvent(event) }
    }

    override fun onInterrupt() {
        Log.i(TAG, "AutoMate Accessibility Service interrupted")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        isRunning = false
        instance = null
        lastUnboundAtMs = System.currentTimeMillis()
        scope.cancel()
        Log.w(TAG, "AutoMate Accessibility Service unbound! Requesting rebind...")
        KeepAliveService.rebindAccessibility(this)
        return true // Return true to receive onRebind
    }

    override fun onRebind(intent: Intent?) {
        super.onRebind(intent)
        isRunning = true
        instance = this
        Log.i(TAG, "AutoMate Accessibility Service rebound")
    }

    fun addEventListener(listener: EventListener) {
        eventListeners.add(listener)
    }

    fun removeEventListener(listener: EventListener) {
        eventListeners.remove(listener)
    }

    // === UI Element Finding (scoped to package) ===

    fun findNodeByText(text: String, exact: Boolean = false, packageName: String? = null): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        if (packageName != null && root.packageName?.toString() != packageName) {
            return null
        }
        return findNodeByTextRecursive(root, text, exact)
    }

    fun findNodeByTextInApp(text: String, packageName: String, exact: Boolean = false): AccessibilityNodeInfo? {
        // Check if the target app is in the foreground
        val root = rootInActiveWindow ?: return null
        val rootPkg = root.packageName?.toString() ?: ""
        // NativeScript apps: root might show as the WebView package, check window list
        if (rootPkg != packageName) {
            // Try to find the window for the target package
            val windows = windows
            for (i in 0 until windows.size) {
                val windowRoot = windows[i].root ?: continue
                if (windowRoot.packageName?.toString() == packageName) {
                    return findNodeByTextRecursive(windowRoot, text, exact)
                }
            }
            return null
        }
        return findNodeByTextRecursive(root, text, exact)
    }

    private fun findNodeByTextRecursive(
        node: AccessibilityNodeInfo,
        text: String,
        exact: Boolean
    ): AccessibilityNodeInfo? {
        val nodeText = node.text?.toString() ?: ""
        val match = if (exact) nodeText == text else nodeText.contains(text, ignoreCase = true)
        if (match) return node

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = findNodeByTextRecursive(child, text, exact)
            if (result != null) return result
        }
        return null
    }

    /**
     * Finds the best actionable node for [text].
     *
     * A plain text match is not enough: Beehive's tree contains labels and stubs such as
     * "HOME" with bounds [0,0][0,0] and zero-height rows. Clicking those silently does
     * nothing, which used to burn every retry and then relaunch the app. So we require the
     * node to be visible, non-degenerate, and prefer a clickable ancestor.
     */
    /**
     * The root node to inspect for [packageName].
     *
     * Reading only `rootInActiveWindow` is what made the automation look "blind": a
     * notification shade, a runtime permission dialog or any system window taking focus
     * made every lookup return null and the flow give up even though the target app was
     * fully rendered behind it. Scanning the window list for the target package keeps the
     * flow working whenever the app is visible at all.
     */
    fun rootForPackage(packageName: String): AccessibilityNodeInfo? {
        try {
            windows.forEach { w ->
                val root = w.root ?: return@forEach
                if (root.packageName?.toString() == packageName) return root
            }
        } catch (_: Exception) {
        }
        val active = rootInActiveWindow
        return if (active?.packageName?.toString() == packageName) active else null
    }

    fun findActionableNode(
        text: String,
        packageName: String? = null,
        exact: Boolean = true,
        excludeContaining: List<String> = emptyList()
    ): AccessibilityNodeInfo? {
        val root: AccessibilityNodeInfo = if (packageName != null) {
            rootForPackage(packageName) ?: return null
        } else {
            rootInActiveWindow ?: return null
        }

        val candidates = mutableListOf<AccessibilityNodeInfo>()
        collectActionable(root, text, exact, excludeContaining, candidates, 0)

        if (candidates.isEmpty()) return null

        // Prefer: clickable > enabled > on-screen > larger area (more likely the real control)
        return candidates.maxByOrNull { node ->
            val r = android.graphics.Rect()
            node.getBoundsInScreen(r)
            var score = 0L
            if (node.isClickable) score += 1_000_000_000L
            if (node.isEnabled) score += 100_000_000L
            score += r.width().toLong() * r.height().toLong()
            score
        }
    }

    private fun collectActionable(
        node: AccessibilityNodeInfo,
        text: String,
        exact: Boolean,
        excludeContaining: List<String>,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int
    ) {
        if (depth > 40) return

        val nodeText = node.text?.toString() ?: ""
        val match = if (exact) {
            nodeText.trim().equals(text, ignoreCase = true)
        } else {
            nodeText.contains(text, ignoreCase = true)
        }

        if (match && !excludeContaining.any { nodeText.contains(it, ignoreCase = true) }) {
            val r = android.graphics.Rect()
            node.getBoundsInScreen(r)
            // isVisibleToUser is deliberately ignored here. A transient overlay/top window
            // (even a 1x1, FLAG_NOT_TOUCHABLE one) makes the framework report every
            // underneath node as not visible, which would hide real, tappable WebView
            // buttons (e.g. Beehive's TIME IN) from the automation. Positive bounds on a
            // node whose text matches is enough to tap it safely.
            val onScreen = r.width() > 0 && r.height() > 0
            if (onScreen) {
                out.add(node)
                // A clickable ancestor is the real tap target; stop descending.
                if (node.isClickable) return
            }
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (child != null) {
                collectActionable(child, text, exact, excludeContaining, out, depth + 1)
            }
        }
    }

    private var stealthOverlay: View? = null

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /**
     * Attaches a 1x1 fully transparent overlay on the main thread and returns once it is
     * actually attached.
     *
     * Android 10+ refuses background activity starts ("Abort background activity starts")
     * unless the calling app is visible. A window the app actually owns satisfies that
     * visibility check, so attaching this around startActivity() is what makes the launch
     * stick. MIUI rejects the launch even for a bound AccessibilityService, and a
     * full-screen intent is only honoured while the screen is idle, so neither alone works.
     *
     * WindowManager.addView must run on a thread with a prepared Looper; callers are on a
     * coroutine dispatcher, so this hops to the main thread and waits for the result.
     */
    private fun attachStealthOverlay(): Boolean {
        if (stealthOverlay != null) return true
        val wm = try {
            getSystemService(WindowManager::class.java)
        } catch (_: Exception) {
            null
        } ?: return false

        val latch = java.util.concurrent.CountDownLatch(1)
        var attached = false
        mainHandler.post {
            try {
                val view = View(this)
                val params = WindowManager.LayoutParams(
                    1,
                    1,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    android.graphics.PixelFormat.TRANSLUCENT
                ).apply { alpha = 0.01f }
                wm.addView(view, params)
                stealthOverlay = view
                attached = true
            } catch (e: Exception) {
                Log.w(TAG, "stealth overlay attach failed: ${e.message}")
            }
            latch.countDown()
        }
        try {
            latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
        }
        return attached
    }

    private fun detachStealthOverlay() {
        val view = stealthOverlay ?: return
        stealthOverlay = null
        mainHandler.post {
            try {
                getSystemService(WindowManager::class.java)?.removeView(view)
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Keeps the overlay until [packageName] really owns the screen, then removes it.
     *
     * Tearing the window down on a fixed 1.5s timer raced the activity transition and
     * repeatedly wedged MIUI's SystemUI with the notification shade stuck open. Holding
     * the window until the switch has actually happened removes that race.
     */
    fun releaseStealthOverlayWhenSettled(packageName: String, timeoutMs: Long = 20_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (isPackageLive(packageName)) break
            Thread.sleep(300)
        }
        mainHandler.postDelayed({ detachStealthOverlay() }, 500)
    }

    // === Debug: tap marker + tap calibration capture ===

    private var tapMarker: View? = null
    private var captureView: View? = null
    private var captureTimeout: Runnable? = null

    /**
     * Briefly shows a red crosshair at the exact screen point the automation is about
     * to tap. Used to answer "where is it actually clicking?" on live runs.
     */
    fun showTapMarker(x: Float, y: Float, durationMs: Long = 2500L) {
        mainHandler.post {
            try {
                val wm = getSystemService(WindowManager::class.java) ?: return@post
                tapMarker?.let { runCatching { wm.removeView(it) } }
                val density = resources.displayMetrics.density
                val sizePx = (56 * density).toInt()

                val view = object : View(this) {
                    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                        color = 0xFFFF1744.toInt()
                        style = android.graphics.Paint.Style.STROKE
                        strokeWidth = 4f * density
                    }

                    override fun onDraw(canvas: android.graphics.Canvas) {
                        val cx = width / 2f
                        val cy = height / 2f
                        val r = width / 2f - paint.strokeWidth
                        canvas.drawCircle(cx, cy, r, paint)
                        canvas.drawLine(cx - r, cy, cx + r, cy, paint)
                        canvas.drawLine(cx, cy - r, cx, cy + r, paint)
                    }
                }

                val params = WindowManager.LayoutParams(
                    sizePx,
                    sizePx,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    android.graphics.PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = android.view.Gravity.TOP or android.view.Gravity.START
                    this.x = (x - sizePx / 2f).toInt()
                    this.y = (y - sizePx / 2f).toInt()
                }

                wm.addView(view, params)
                tapMarker = view
                mainHandler.postDelayed({
                    runCatching { wm.removeView(view) }
                    if (tapMarker === view) tapMarker = null
                }, durationMs)
            } catch (e: Exception) {
                Log.w(TAG, "tap marker failed: ${e.message}")
            }
        }
    }

    /**
     * Full-screen touch-capture overlay: the user taps the real button once and the
     * absolute screen coordinates are handed back. This is how a wrong tap point gets
     * replaced with the button's true position, no guessing.
     */
    fun startTapCapture(onCaptured: (Float, Float) -> Unit): Boolean {
        if (captureView != null) return false
        mainHandler.post {
            try {
                val wm = getSystemService(WindowManager::class.java) ?: return@post
                val view = View(this)
                view.setBackgroundColor(0x1AFF1744)
                view.setOnTouchListener { _, ev ->
                    if (ev.actionMasked == android.view.MotionEvent.ACTION_UP) {
                        val x = ev.rawX
                        val y = ev.rawY
                        endTapCapture()
                        onCaptured(x, y)
                    }
                    true
                }
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    android.graphics.PixelFormat.TRANSLUCENT
                )
                wm.addView(view, params)
                captureView = view
                val timeout = Runnable {
                    Log.i(TAG, "Tap capture timed out")
                    endTapCapture()
                }
                captureTimeout = timeout
                mainHandler.postDelayed(timeout, 120_000L)
            } catch (e: Exception) {
                Log.w(TAG, "tap capture failed: ${e.message}")
            }
        }
        return true
    }

    fun endTapCapture() {
        mainHandler.post {
            captureTimeout?.let { mainHandler.removeCallbacks(it) }
            captureTimeout = null
            captureView?.let { runCatching { getSystemService(WindowManager::class.java)?.removeView(it) } }
            captureView = null
        }
    }

    fun isTapCaptureActive(): Boolean = captureView != null

    /**
     * Wakes the screen and clears a non-secure keyguard.
     *
     * A geofence fires while the phone is in a pocket, so the screen is asleep and the
     * keyguard is up. In that state `rootInActiveWindow` is the lock screen, every
     * accessibility read comes back empty and no target app can be brought forward —
     * the automation silently fails. A secure (PIN/pattern) lockscreen cannot be
     * dismissed this way by design; the caller gets false and reports it.
     */
    /**
     * Turns the screen on and gets a non-secure keyguard out of the way.
     *
     * A geofence fires while the phone is in a pocket, so the screen is asleep and the
     * keyguard is up. In that state `rootInActiveWindow` is the lock screen, every
     * accessibility read comes back empty and no target app can be brought forward.
     *
     * Accessibility has no wake/unlock global action, and `requestDismissKeyguard()`
     * requires an Activity, so this launches a transparent [WakeActivity] that carries
     * the platform flags and finishes immediately. It is started with the same transient
     * overlay used for normal launches, so the background-activity-start check passes.
     * A PIN/pattern lockscreen cannot be cleared this way, by design.
     */
    /**
     * Gets a non-secure keyguard out of the way when the flow needs to see the screen.
     *
     * Deliberately lightweight. A full-screen intent and a bright screen wake lock were
     * both tried and both failed to lift the display on this MIUI device, while being
     * exactly the kind of aggressive behaviour MiuiMemoryService cleans up. The only
     * reliable wake on this device is the WakeActivity above the lock screen, so that is
     * what this uses; secure lockscreens are left alone.
     */
    @dagger.hilt.EntryPoint
    @dagger.hilt.InstallIn(dagger.hilt.components.SingletonComponent::class)
    interface ServiceEntryPoint {
        fun variableStore(): VariableStore
    }

    fun wakeAndUnlock(): Boolean {
        var started = false
        try {
            val pm = getSystemService(PowerManager::class.java)
            if (pm != null && !pm.isInteractive) {
                @Suppress("DEPRECATION")
                val wl = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "AutoMate:ScreenWake"
                ).apply {
                    setReferenceCounted(false)
                    acquire(5000L)
                }
                Thread.sleep(300)
            }

            val km = getSystemService(KeyguardManager::class.java)
            if (km != null && km.isKeyguardLocked) {
                val pin = runBlocking {
                    runCatching {
                        dagger.hilt.android.EntryPointAccessors.fromApplication(
                            applicationContext,
                            ServiceEntryPoint::class.java
                        ).variableStore().getScreenLockPin()
                    }.getOrDefault("")
                }
                if (pin.isNotBlank()) {
                    Log.i(TAG, "wakeAndUnlock: Unlocking keyguard with saved PIN")
                    return unlockWithPin(pin)
                }

                if (!km.isDeviceSecure) {
                    val overlaid = attachStealthOverlay()
                    startActivity(
                        Intent(this, WakeActivity::class.java).apply {
                            addFlags(
                                Intent.FLAG_ACTIVITY_NEW_TASK or
                                    Intent.FLAG_ACTIVITY_NO_ANIMATION or
                                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                            )
                        }
                    )
                    started = true
                    Log.i(TAG, "wakeAndUnlock started WakeActivity overlay=$overlaid")
                    mainHandler.postDelayed({ detachStealthOverlay() }, 3000)
                } else {
                    Log.w(TAG, "wakeAndUnlock: Secure lock screen detected but Screen Lock PIN not configured")
                }
            } else {
                Log.i(TAG, "wakeAndUnlock: screen usable; proceeding as-is")
                started = true
            }
        } catch (e: Exception) {
            Log.w(TAG, "wakeAndUnlock error: ${e.message}")
        }
        return started
    }

    fun unlockWithPin(pin: String): Boolean {
        if (pin.isBlank()) {
            Log.w(TAG, "unlockWithPin: PIN is blank")
            return false
        }
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km == null || !km.isKeyguardLocked) {
            Log.i(TAG, "unlockWithPin: Device is already unlocked")
            return true
        }

        try {
            // 1. Wake screen
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            @Suppress("DEPRECATION")
            val wl = pm?.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "AutoMate:KeyguardUnlock"
            )?.apply {
                setReferenceCounted(false)
                acquire(10000L)
            }
            Thread.sleep(300)

            // 2. Swipe up to bouncer
            val (w, h) = getScreenDimensions()
            performSwipe(w / 2, (h * 0.85f).toInt(), w / 2, (h * 0.20f).toInt(), 150)
            Thread.sleep(500)

            // 3. For each digit in PIN, tap the keyguard keypad
            for (ch in pin) {
                if (ch.isDigit()) {
                    tapPinDigit(ch, w, h)
                    Thread.sleep(120)
                }
            }

            // 4. Tap Enter / Checkmark if still locked
            Thread.sleep(150)
            if (km.isKeyguardLocked) {
                tapPinEnter(w, h)
                Thread.sleep(600)
            }

            val unlocked = !(km.isKeyguardLocked)
            Log.i(TAG, "unlockWithPin complete: isLocked=${km.isKeyguardLocked}")
            wl?.release()
            return unlocked
        } catch (e: Exception) {
            Log.e(TAG, "unlockWithPin error", e)
            return false
        }
    }

    private fun tapPinDigit(ch: Char, w: Int, h: Int) {
        val node = findNodeByText(ch.toString())
            ?: findNodeByTextContentDescription(ch.toString())
        if (node != null && clickNodeRobustly(node)) {
            Log.d(TAG, "Tapped PIN digit '$ch' via node")
            return
        }

        val (rx, ry) = when (ch) {
            '1' -> Pair(0.23f, 0.56f)
            '2' -> Pair(0.50f, 0.56f)
            '3' -> Pair(0.77f, 0.56f)
            '4' -> Pair(0.23f, 0.65f)
            '5' -> Pair(0.50f, 0.65f)
            '6' -> Pair(0.77f, 0.65f)
            '7' -> Pair(0.23f, 0.74f)
            '8' -> Pair(0.50f, 0.74f)
            '9' -> Pair(0.77f, 0.74f)
            '0' -> Pair(0.50f, 0.83f)
            else -> return
        }
        val x = (w * rx).toInt()
        val y = (h * ry).toInt()
        Log.d(TAG, "Tapped PIN digit '$ch' at ($x, $y)")
        tapAtCoordinates(x, y)
    }

    private fun tapPinEnter(w: Int, h: Int) {
        val enterNode = findNodeByText("Enter", exact = true)
            ?: findNodeByTextContentDescription("Enter")
            ?: findNodeByTextContentDescription("Done")
            ?: findNodeByTextContentDescription("Unlock")
        if (enterNode != null && clickNodeRobustly(enterNode)) {
            return
        }
        tapAtCoordinates((w * 0.77f).toInt(), (h * 0.83f).toInt())
    }

    private fun getScreenDimensions(): Pair<Int, Int> {
        return try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                val bounds = wm.maximumWindowMetrics.bounds
                Pair(bounds.width(), bounds.height())
            } else {
                val dm = android.util.DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(dm)
                Pair(dm.widthPixels, dm.heightPixels)
            }
        } catch (_: Exception) {
            val dm = resources.displayMetrics
            Pair(dm.widthPixels, 1650)
        }
    }


    /**
     * Dismisses a system overlay that is covering the target app.
     *
     * The MIUI notification shade can end up focused over a fully rendered app, which
     * makes every accessibility read come back empty. Pushing it away is far better than
     * declaring the target app missing.
     */
    fun dismissCoveringOverlay(): Boolean {
        val covering = try {
            val active = rootInActiveWindow?.packageName?.toString()
            active == "com.android.systemui"
        } catch (_: Exception) {
            false
        }
        if (!covering) return false
        return try {
            val done = performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
            Log.i(TAG, "dismissCoveringOverlay shade=$done")
            done
        } catch (e: Exception) {
            Log.w(TAG, "dismissCoveringOverlay failed: ${e.message}")
            false
        }
    }

    /**
     * Starts an app from the accessibility service context.
     *
     * Android 10+ blocks background activity launches: an app that is not in the
     * foreground gets "Abort background activity starts from <uid>" and the target app
     * never appears, which is exactly the reported "app closes and nothing opens"
     * symptom. An AccessibilityService is one of the few components exempt from that
     * restriction when acting on the user's behalf, so launching from here works.
     */
    fun launchPackage(packageName: String, activityClass: String? = null): Boolean {
        val pm = packageManager

        val intent = if (activityClass != null) {
            Intent().setComponent(ComponentName(packageName, activityClass))
        } else {
            pm.getLaunchIntentForPackage(packageName)
        } ?: run {
            Log.w(TAG, "No launch intent for $packageName")
            return false
        }

        intent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED or
            Intent.FLAG_ACTIVITY_CLEAR_TOP
        )

        return try {
            // Own a window first so the system treats us as visible and allows the start.
            val overlaid = attachStealthOverlay()
            startActivity(intent)
            Log.i(TAG, "launchPackage($packageName) overlay=$overlaid")
            true
        } catch (e: Exception) {
            Log.e(TAG, "launchPackage($packageName) failed", e)
            detachStealthOverlay()
            false
        }
    }

    /**
     * True when [packageName] owns the focused window. Screen text alone is not enough:
     * MIUI's launcher exposes plenty of text, so without this check "Beehive not detected"
     * would poll a home screen and eventually give up.
     */
    /**
     * True when the display is off or the keyguard is up, i.e. when accessibility reads
     * are meaningless.
     *
     * Checking only `isInteractive` is not enough: the display can be lit while the
     * lockscreen is still showing, which is exactly the state a geofence arrival leaves
     * behind. In that state every node lookup returns the lock screen and the flow stalls
     * with no error, so both conditions have to be covered.
     */
    fun needsWakeOrUnlock(): Boolean = try {
        val pm = getSystemService(PowerManager::class.java)
        val km = getSystemService(KeyguardManager::class.java)
        val displayOff = pm == null || !pm.isInteractive
        val locked = km?.isKeyguardLocked == true
        displayOff || locked
    } catch (e: Exception) {
        true
    }

    fun isPackageForeground(packageName: String): Boolean {        val root = rootInActiveWindow
        if (root?.packageName?.toString() == packageName) return true
        return try {
            windows.any { it.root?.packageName?.toString() == packageName }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Window lists lag behind a cold start, so a freshly launched app can own the screen
     * for seconds before accessibility reports it. [ActivityManager]'s importance for the
     * target process is an independent signal and covers that window. The package name is
     * logged because a mismatch here means we are tapping blind.
     */
    fun isPackageLive(packageName: String): Boolean {
        if (isPackageForeground(packageName)) return true
        return try {
            val am = getSystemService(ActivityManager::class.java) ?: return false
            val targetUid = packageManager.getApplicationInfo(packageName, 0).uid
            am.runningAppProcesses?.any {
                it.uid == targetUid &&
                    (it.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND ||
                        it.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE)
            } ?: false
        } catch (e: Exception) {
            Log.w(TAG, "isPackageLive($packageName) failed: ${e.message}")
            false
        }
    }

    /** True when the node is on screen with a usable tap area. */
    fun isTappable(node: AccessibilityNodeInfo): Boolean {
        val r = android.graphics.Rect()
        node.getBoundsInScreen(r)
        return node.isVisibleToUser && r.width() > 0 && r.height() > 0
    }

    /** Clicks a node, walking up to a clickable ancestor, then falling back to a tap. */
    fun clickNodeRobustly(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var hops = 0
        while (current != null && hops < 5) {
            if (current.isClickable) {
                if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
            current = current.parent
            hops++
        }
        val r = android.graphics.Rect()
        node.getBoundsInScreen(r)
        if (r.width() > 0 && r.height() > 0) {
            tapAtCoordinates(r.centerX(), r.centerY())
            return true
        }
        return false
    }

    fun findNodeById(resourceId: String): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val nodes = root.findAccessibilityNodeInfosByViewId(resourceId)
        return nodes.firstOrNull()
    }

    fun findNodesByText(text: String): List<AccessibilityNodeInfo> {
        val root = rootInActiveWindow ?: return emptyList()
        val results = mutableListOf<AccessibilityNodeInfo>()
        findNodesByTextRecursive(root, text, results)
        return results
    }

    private fun findNodesByTextRecursive(
        node: AccessibilityNodeInfo,
        text: String,
        results: MutableList<AccessibilityNodeInfo>
    ) {
        val nodeText = node.text?.toString() ?: ""
        if (nodeText.contains(text, ignoreCase = true)) {
            results.add(node)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findNodesByTextRecursive(child, text, results)
        }
    }

    fun findClickableNodes(): List<AccessibilityNodeInfo> {
        val root = rootInActiveWindow ?: return emptyList()
        val results = mutableListOf<AccessibilityNodeInfo>()
        findClickableNodesRecursive(root, results)
        return results
    }

    private fun findClickableNodesRecursive(
        node: AccessibilityNodeInfo,
        results: MutableList<AccessibilityNodeInfo>
    ) {
        if (node.isClickable) results.add(node)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findClickableNodesRecursive(child, results)
        }
    }

    fun findNodeByTextContentDescription(text: String): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        return findByContentDescription(root, text)
    }

    private fun findByContentDescription(node: AccessibilityNodeInfo, text: String): AccessibilityNodeInfo? {
        val desc = node.contentDescription?.toString() ?: ""
        if (desc.contains(text, ignoreCase = true)) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = findByContentDescription(child, text)
            if (result != null) return result
        }
        return null
    }

    // === Actions ===

    fun performClick(node: AccessibilityNodeInfo): Boolean {
        if (node.isClickable) {
            return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        var parent = node.parent
        while (parent != null) {
            if (parent.isClickable) {
                return parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            parent = parent.parent
        }
        return false
    }

    fun performLongClick(node: AccessibilityNodeInfo): Boolean {
        return node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
    }

    fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun performScrollForward(node: AccessibilityNodeInfo): Boolean {
        return node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
    }

    fun performScrollBackward(node: AccessibilityNodeInfo): Boolean {
        return node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
    }

    fun tapAtCoordinates(x: Int, y: Int) {
        val path = Path().apply {
            moveTo(x.toFloat(), y.toFloat())
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 100)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }

    fun performSwipe(startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Long = 500) {
        val path = Path().apply {
            moveTo(startX.toFloat(), startY.toFloat())
            lineTo(endX.toFloat(), endY.toFloat())
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }

    fun performGlobalBack() {
        performGlobalAction(GLOBAL_ACTION_BACK)
    }

    fun performGlobalHome() {
        performGlobalAction(GLOBAL_ACTION_HOME)
    }

    fun performGlobalRecents() {
        performGlobalAction(GLOBAL_ACTION_RECENTS)
    }

    // === Smart Element Finding with Fallback ===

    fun smartFindElement(action: Action): AccessibilityNodeInfo? {
        // Strategy 1: Find by resource ID
        if (action.targetId.isNotEmpty()) {
            val node = findNodeById(action.targetId)
            if (node != null) return node
        }

        // Strategy 2: Find by text
        if (action.target.isNotEmpty()) {
            val node = findNodeByText(action.target)
            if (node != null) return node
        }

        // Strategy 3: Find by content description
        if (action.target.isNotEmpty()) {
            val node = findNodeByTextContentDescription(action.target)
            if (node != null) return node
        }

        return null
    }

    // === Wait for Element ===

    suspend fun waitForElement(
        target: String,
        targetId: String = "",
        timeoutMs: Long = 10000,
        pollIntervalMs: Long = 500
    ): AccessibilityNodeInfo? {
        val startTime = System.currentTimeMillis()
        while (System.currentTimeMillis() - startTime < timeoutMs) {
            val action = Action(type = ActionType.CLICK_ELEMENT, target = target, targetId = targetId)
            val node = smartFindElement(action)
            if (node != null) return node
            delay(pollIntervalMs)
        }
        return null
    }

    // === Execute Action ===

    suspend fun executeAction(action: Action): Boolean {
        return withContext(Dispatchers.Default) {
            try {
                when (action.type) {
                    ActionType.CLICK_ELEMENT -> {
                        val node = smartFindElement(action)
                        if (node != null) {
                            performClick(node)
                        } else {
                            Log.w(TAG, "Element not found: ${action.target}")
                            false
                        }
                    }

                    ActionType.CLICK_COORDINATES -> {
                        val coords = action.coordinates
                        if (coords != null) {
                            tapAtCoordinates(coords.first, coords.second)
                            true
                        } else {
                            false
                        }
                    }

                    ActionType.TYPE_TEXT -> {
                        val node = smartFindElement(action)
                        if (node != null) {
                            setText(node, action.text)
                        } else {
                            false
                        }
                    }

                    ActionType.WAIT -> {
                        delay(action.seconds * 1000L)
                        true
                    }

                    ActionType.SWIPE -> {
                        val start = action.swipeStart
                        val end = action.swipeEnd
                        if (start != null && end != null) {
                            performSwipe(start.first, start.second, end.first, end.second, action.swipeDurationMs)
                            true
                        } else {
                            false
                        }
                    }

                    ActionType.GLOBAL_ACTION -> {
                        when (action.globalActionType) {
                            "back" -> { performGlobalBack(); true }
                            "home" -> { performGlobalHome(); true }
                            "recents" -> { performGlobalRecents(); true }
                            else -> false
                        }
                    }

                    ActionType.LAUNCH_APP,
                    ActionType.KILL_APP,
                    ActionType.SHOW_NOTIFICATION,
                    ActionType.SHOW_DIALOG,
                    ActionType.SET_VARIABLE,
                    ActionType.CHECK_VARIABLE,
                    ActionType.REFRESH_LOCATION,
                    ActionType.POPUP_HANDLER,
                    ActionType.SCHEDULE_TIME_OUT,
                    ActionType.HTTP_REQUEST,
                    ActionType.UPLOAD_FILE,
                    ActionType.CODESPACE_PIPELINE -> {
                        // These are handled by ActionExecutor, not the accessibility service
                        true
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error executing action: ${action.type}", e)
                false
            }
        }
    }

    // === Popup Detection ===

    fun detectPopup(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null

        // Common popup indicators
        val popupTexts = listOf(
            "OK", "Ok", "ok", "CANCEL", "Cancel",
            "ALLOW", "Allow", "DENY", "Deny",
            "CLOSE", "Close", "GOT IT", "Got it",
            "DISMISS", "Dismiss", "YES", "NO",
            "Location", "location", "GPS", "gps",
            "Update", "update", "Error", "error",
            "Permission", "permission"
        )

        for (text in popupTexts) {
            val node = findNodeByTextRecursive(root, text, false)
            if (node != null && node.isClickable) return node
        }

        return null
    }

    fun getScreenText(): String {
        val root = rootInActiveWindow ?: return ""
        val sb = StringBuilder()
        extractText(root, sb)
        return sb.toString()
    }

    /** Screen text belonging to [packageName], ignoring any system window in front. */
    /**
     * Every node of a package with text and bounds, so the real punch-card geometry
     * can be seen instead of guessed.
     */
    fun dumpTextNodes(packageName: String): String {
        val out = StringBuilder()
        val seenRoots = mutableSetOf<Int>()
        try {
            for (w in windows) {
                val root = w.root ?: continue
                if (root.packageName?.toString() != packageName) continue
                if (seenRoots.add(System.identityHashCode(root))) {
                    out.append("-- window root --\n")
                    collectText(root, out, 0)
                }
            }
            val active = rootInActiveWindow
            if (active != null && seenRoots.add(System.identityHashCode(active))) {
                out.append("-- active window root --\n")
                collectText(active, out, 0)
            }
        } catch (e: Exception) {
            out.append("ERR ").append(e.message)
        }
        return out.toString()
    }

    private fun collectText(node: AccessibilityNodeInfo, out: StringBuilder, depth: Int) {
        if (depth > 14) return
        try {
            val txt = (node.text?.toString() ?: "").trim()
            val desc = (node.contentDescription?.toString() ?: "").trim()
            if (txt.isNotEmpty() || desc.isNotEmpty()) {
                val r = android.graphics.Rect()
                node.getBoundsInScreen(r)
                out.append(node.className?.toString()?.substringAfterLast('.')).append(" click=")
                    .append(node.isClickable).append(" [").append(r.left).append(",").append(r.top)
                    .append("][").append(r.right).append(",").append(r.bottom).append("] '")
                    .append(txt.take(30)).append("' '").append(desc.take(30)).append("'\n")
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                collectText(child, out, depth + 1)
            }
        } catch (e: Exception) {
        }
    }

    /**
     * The bounds of the node whose text is exactly [text] (e.g. "IN TIME").
     * The punch card's caption is matched this way on purpose: the generic search can
     * return a wide container that spans both columns, which would make the other
     * column look "blocked".
     */
    fun findExactTextRect(packageName: String, text: String): android.graphics.Rect? {
        var best: android.graphics.Rect? = null
        var bestArea = Int.MAX_VALUE
        val roots = mutableListOf<AccessibilityNodeInfo>()
        try {
            for (w in windows) {
                val root = w.root ?: continue
                if (root.packageName?.toString() == packageName) roots.add(root)
            }
            rootInActiveWindow?.let { roots.add(it) }
        } catch (e: Exception) {
        }
        for (root in roots) {
            val found = findExactText(root, text, 0)
            if (found != null) {
                val area = found.width() * found.height()
                if (area in 1 until bestArea) {
                    bestArea = area
                    best = found
                }
            }
        }
        return best
    }

    private fun findExactText(
        node: AccessibilityNodeInfo,
        text: String,
        depth: Int
    ): android.graphics.Rect? {
        if (depth > 14) return null
        try {
            if (node.text?.toString()?.trim().equals(text, ignoreCase = true)) {
                val r = android.graphics.Rect()
                node.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0) return r
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                val hit = findExactText(child, text, depth + 1)
                if (hit != null) return hit
            }
        } catch (e: Exception) {
        }
        return null
    }

    /**
     * The recorded clock value of a punch card, e.g. "09:39 AM" above the "IN TIME"
     * caption. This is the exact spot the user taps by hand ("the same spot where
     * the OUT TIME is recorded"), and it is what the automation must hit.
     *
     * @param left/right the horizontal band of the card (from the caption bounds)
     * @param aboveY the caption's top edge: the value sits just above it
     */
    fun findPunchValueRect(
        packageName: String,
        left: Int,
        right: Int,
        captionTop: Int
    ): android.graphics.Rect? = findPunchValue(packageName, left, right, captionTop)?.first

    /**
     * Same lookup, but also returns the recorded time text ("09:39 AM"). The text is
     * what proves a punch landed: the clock on the card changes.
     */
    fun findPunchValue(
        packageName: String,
        left: Int,
        right: Int,
        captionTop: Int
    ): Pair<android.graphics.Rect, String>? {
        val pattern = Regex("""\b\d{1,2}:\d{2}\s?(AM|PM)?\b""", RegexOption.IGNORE_CASE)
        var best: Pair<android.graphics.Rect, String>? = null
        val roots = mutableListOf<AccessibilityNodeInfo>()
        try {
            for (w in windows) {
                val root = w.root ?: continue
                if (root.packageName?.toString() == packageName) roots.add(root)
            }
            rootInActiveWindow?.let { roots.add(it) }
        } catch (e: Exception) {
        }
        for (root in roots) {
            findPunchValueNode(root, pattern, left, right, captionTop, 0) { r, t ->
                if (best == null) best = r to t
            }
        }
        return best
    }

    private fun findPunchValueNode(
        node: AccessibilityNodeInfo,
        pattern: Regex,
        left: Int,
        right: Int,
        captionTop: Int,
        depth: Int,
        onFound: (android.graphics.Rect, String) -> Unit
    ) {
        if (depth > 14) return
        try {
            val txt = (node.text?.toString() ?: "").trim()
            if (txt.isNotEmpty() && pattern.matches(txt)) {
                val r = android.graphics.Rect()
                node.getBoundsInScreen(r)
                val inBand = r.right > left && r.left < right
                // The recorded punch sits right above the caption. The live clock
                // further up the card must not be mistaken for it.
                val justAbove = r.bottom <= captionTop + 4 && r.bottom >= captionTop - 34
                if (inBand && justAbove) {
                    onFound(r, txt)
                    return
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                findPunchValueNode(child, pattern, left, right, captionTop, depth + 1, onFound)
            }
        } catch (e: Exception) {
        }
    }

    fun getScreenTextFor(packageName: String): String {
        val root = rootForPackage(packageName) ?: return ""
        val sb = StringBuilder()
        extractText(root, sb)
        return sb.toString()
    }

    /**
     * Every clickable/button-like node of a package with its bounds. Used to work out
     * where the real punch card is: the label text ("IN TIME" / "OUT TIME") is only a
     * caption, the tappable card is a separate node.
     */
    fun dumpClickableNodes(packageName: String): String {
        val out = StringBuilder()
        val seenRoots = mutableSetOf<Int>()
        try {
            for (w in windows) {
                val root = w.root ?: continue
                if (root.packageName?.toString() != packageName) continue
                if (seenRoots.add(System.identityHashCode(root))) {
                    out.append("-- window root --\n")
                    collectClickable(root, out, 0)
                }
            }
            val active = rootInActiveWindow
            if (active != null && seenRoots.add(System.identityHashCode(active))) {
                out.append("-- active window root --\n")
                collectClickable(active, out, 0)
            }
        } catch (e: Exception) {
            out.append("ERR ").append(e.message)
        }
        return out.toString()
    }

    private fun collectClickable(node: AccessibilityNodeInfo, out: StringBuilder, depth: Int) {
        if (depth > 12) return
        try {
            val cls = node.className?.toString() ?: ""
            val clickable = node.isClickable
            if (clickable || cls.contains("Button")) {
                val r = android.graphics.Rect()
                node.getBoundsInScreen(r)
                val txt = (node.text?.toString() ?: "").take(24)
                val desc = (node.contentDescription?.toString() ?: "").take(24)
                out.append(cls).append(" clickable=").append(clickable)
                    .append(" bounds=[").append(r.left).append(",").append(r.top)
                    .append("][").append(r.right).append(",").append(r.bottom).append("]")
                    .append(" text='").append(txt).append("' desc='").append(desc).append("'")
                    .append('\n')
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                collectClickable(child, out, depth + 1)
            }
        } catch (e: Exception) {
            // A dead node while walking the tree is not fatal.
        }
    }

    private fun extractText(node: AccessibilityNodeInfo, sb: StringBuilder) {
        val text = node.text?.toString()
        if (!text.isNullOrBlank()) {
            sb.appendLine(text)
        }
        val desc = node.contentDescription?.toString()
        if (!desc.isNullOrBlank()) {
            sb.appendLine(desc)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            extractText(child, sb)
        }
    }

    interface EventListener {
        fun onEvent(event: AccessibilityEvent)
    }

    companion object {
        private const val WAKE_NOTIFICATION_ID = 4242
        private const val TAG = "AutoMateAccessibility"

        /** Application-level context, cached when the service binds. Never null while the
         *  service has been connected once, which is the only time automation can run. */
        @Volatile
        var appContext: Context? = null
            private set

        var instance: AutoMateAccessibilityService? = null
            private set

        /** Wall clock of the last unbind, so a watchdog can tell "still connecting"
         *  from "quietly dropped by the ROM". 0 when never bound this process. */
        @Volatile
        var lastUnboundAtMs: Long = 0L
            private set

        fun requireInstance(): AutoMateAccessibilityService {
            return instance ?: throw IllegalStateException(
                "Accessibility Service not running. Enable it in Settings > Accessibility > AutoMate."
            )
        }

        /**
         * Two distinct states matter and must not be conflated:
         *  - ENABLED: the user (or watchdog) turned the service on in the OS
         *  - BOUND:   the framework has called onServiceConnected() and we can drive the UI
         * Callers that need to tap the screen should check [isBound], not [isEnabled].
         */
        fun isEnabled(context: Context): Boolean {
            val serviceComponent = ComponentName(context, AutoMateAccessibilityService::class.java)

            // MIUI turns the master switch off (often after a reboot) while leaving the
            // service in the list. "Listed" is not "enabled": nothing binds with the
            // master switch off, so every tap would fail silently.
            val masterOn = try {
                Settings.Secure.getInt(
                    context.contentResolver,
                    Settings.Secure.ACCESSIBILITY_ENABLED,
                    0
                ) == 1
            } catch (_: SecurityException) {
                false
            }
            if (!masterOn) return false

            val enabledServices = try {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
            } catch (_: SecurityException) {
                null
            } ?: ""

            // Exact match per entry. A plain contains() would report a false positive for
            // sibling components such as "...AutoMateAccessibilityServiceExtra".
            if (enabledServices.split(':').any { entry ->
                    entry.equals(serviceComponent.flattenToShortString(), ignoreCase = true) ||
                        entry.equals(serviceComponent.flattenToString(), ignoreCase = true)
                }
            ) return true

            return try {
                val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE)
                    as android.view.accessibility.AccessibilityManager
                am.getEnabledAccessibilityServiceList(
                    android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_GENERIC
                ).any { info ->
                    info.resolveInfo?.serviceInfo?.let { si ->
                        si.packageName == context.packageName &&
                            si.name == serviceComponent.className
                    } ?: false
                }
            } catch (_: Exception) {
                false
            }
        }

        /** True once the OS has actually bound us, meaning UI automation can run. */
        val isBound: Boolean get() = instance != null

        /**
         * Forces the framework to re-bind an accessibility service that is still listed
         * as enabled but is no longer bound.
         *
         * Why this exists: MIUI/HyperOS (and aggressive battery managers) silently drop
         * the binding while leaving `enabled_accessibility_services` untouched. The app
         * then looks enabled, yet every tap fails until the user walks through the
         * Accessibility settings dialog again. Writing the same value back is a no-op for
         * the framework, so the component is briefly removed and re-added. Other enabled
         * services are preserved.
         *
         * Needs WRITE_SECURE_SETTINGS (granted once over adb:
         * `adb shell pm grant com.automate android.permission.WRITE_SECURE_SETTINGS`).
         */
        fun forceRebind(context: Context): Boolean {
            val componentName = ComponentName(context, AutoMateAccessibilityService::class.java)
            val component = componentName.flattenToShortString()
            val resolver = context.contentResolver

            fun entries(): List<String> = try {
                (Settings.Secure.getString(
                    resolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: "").split(':').map { it.trim() }.filter { it.isNotEmpty() }
            } catch (e: SecurityException) {
                Log.w(TAG, "forceRebind: cannot read accessibility settings", e)
                emptyList()
            }

            fun listed(): Boolean = entries().any {
                it.equals(component, ignoreCase = true) ||
                    it.equals(componentName.flattenToString(), ignoreCase = true)
            }

            fun waitFor(condition: () -> Boolean, timeoutMs: Long): Boolean {
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    if (condition()) return true
                    Thread.sleep(100)
                }
                return condition()
            }

            // A service the framework has marked as "crashed" (MIUI killed the process,
            // or the service threw) is never re-bound while it stays in the enabled
            // list — not even after a reboot. Writing the same value back is a no-op.
            // Only a real off/on cycle clears that state, so: remove, wait until the
            // removal is observed, pause, re-add, then wait for an actual binding.
            repeat(3) { attempt ->
                try {
                    val others = entries().filterNot {
                        it.equals(component, ignoreCase = true) ||
                            it.equals(componentName.flattenToString(), ignoreCase = true)
                    }
                    Settings.Secure.putString(
                        resolver,
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                        others.joinToString(":")
                    )
                    waitFor({ !listed() }, 2_000)
                    Thread.sleep(400L + 800L * attempt)
                    Settings.Secure.putString(
                        resolver,
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                        (others + component).joinToString(":")
                    )
                    Settings.Secure.putInt(
                        resolver,
                        Settings.Secure.ACCESSIBILITY_ENABLED,
                        1
                    )
                    Log.i(TAG, "forceRebind: attempt ${attempt + 1} toggled, waiting for bind")
                    if (waitFor({ instance != null }, 5_000)) {
                        Log.i(TAG, "forceRebind: bound on attempt ${attempt + 1}")
                        return true
                    }
                    Log.w(TAG, "forceRebind: attempt ${attempt + 1} did not bind")
                    Thread.sleep(1_000L * (attempt + 1))
                } catch (e: SecurityException) {
                    Log.w(TAG, "forceRebind: WRITE_SECURE_SETTINGS not granted", e)
                    return false
                } catch (e: Exception) {
                    Log.w(TAG, "forceRebind attempt ${attempt + 1} failed", e)
                }
            }
            return instance != null
        }

        /**
         * Kicks the service back to life when it is enabled but not bound.
         * Returns the live instance when one is already available.
         */
        fun ensureBound(context: Context): AutoMateAccessibilityService? {
            instance?.let { return it }
            forceRebind(context)
            return instance
        }

        /**
         * Whether [packageName] currently owns a window, checked without needing a bound
         * service instance. Used while waiting for a full-screen intent to land.
         */
        fun isPackageForegroundStatic(packageName: String): Boolean {
            val svc = instance
            if (svc != null) {
                try {
                    if (svc.isPackageLive(packageName)) return true
                } catch (_: Exception) {
                }
            }
            // A11y is momentarily dead/recovering: fall back to usage stats (granted via
            // GET_USAGE_STATS). Approximation of "owner of the last resume event" is good
            // enough to avoid declaring a launch failure while the service re-binds.
            return isPackageForegroundByUsage(packageName)
        }

        private fun isPackageForegroundByUsage(packageName: String): Boolean {
            val ctx = appContext ?: return false
            return try {
                val um = ctx.getSystemService(Context.USAGE_STATS_SERVICE)
                    as android.app.usage.UsageStatsManager
                val end = System.currentTimeMillis()
                val events = um.queryEvents(end - 2000L, end)
                val ev = android.app.usage.UsageEvents.Event()
                var foregrounding: String? = null
                while (events.hasNextEvent()) {
                    events.getNextEvent(ev)
                    if (ev.eventType == android.app.usage.UsageEvents.Event.MOVE_TO_FOREGROUND ||
                        ev.eventType == android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED
                    ) {
                        foregrounding = ev.packageName
                    }
                }
                packageName == foregrounding
            } catch (_: Exception) {
                false
            }
        }

        /** Window package names currently visible, for diagnostics. */
        fun visiblePackages(): List<String> {
            val svc = instance ?: return emptyList()
            val names = mutableListOf<String>()
            try {
                svc.rootInActiveWindow?.packageName?.toString()?.let { names.add("active:$it") }
                svc.windows.forEach { w ->
                    w.root?.packageName?.toString()?.let { names.add(it) }
                }
            } catch (_: Exception) {
            }
            return names.distinct()
        }
    }
}
