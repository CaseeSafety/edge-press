package com.edgepress

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo

/**
 * 1) Volume keys: always drive the edge dent. When the liquid glass HUD is active the key is consumed here
 *    (so One UI's stock volume panel never starts) and [VolumeOverlayService] adjusts the stream silently.
 *    The key is passed through untouched when the HUD is off, the overlay service is not running, the screen
 *    is off or locked, a call is ringing, or a camera / pass-through app is in front (shutter, zoom, record).
 * 2) Power-hold / assistant: KEYCODE_POWER is NOT delivered to third-party apps, so we infer the hold
 *    from the assistant window appearing (typeWindowStateChanged) and disappearing.
 *
 * Verify package/class names on your device:   adb logcat -s EdgePressA11y
 */
class EdgeAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: EdgeAccessibilityService? = null
            private set

        private const val TAG = "EdgePressA11y"
        private const val LOG_EVENTS = true // set false once you know your assistant's package

        // Windows that must never count as "the assistant closed"
        private val IGNORED_PACKAGES = setOf(
            "com.android.systemui", "android"
        )
    }

    private val handler = Handler(Looper.getMainLooper())
    private val keyHeld = BooleanArray(3)

    // Keys whose ACTION_DOWN we consumed. Their ACTION_UP (and repeats) must be consumed too, otherwise the
    // app in front sees an UP without a DOWN.
    private val consumed = BooleanArray(3)
    private var assistantHeld = false

    /** Last real app in front (system UI, IMEs and ourselves excluded). */
    private var foregroundPkg: String? = null

    private val defaultCameraPkg: String? by lazy {
        runCatching {
            packageManager.resolveActivity(
                Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA),
                PackageManager.MATCH_DEFAULT_ONLY
            )?.activityInfo?.packageName
        }.getOrNull()?.takeIf { it != "android" }
    }

    private val verifyClosed = Runnable {
        if (assistantHeld && !assistantWindowPresent()) setAssistant(false)
    }

    private fun overlay() = VolumeOverlayService.instance

    /**
     * One screenshot of the display (API 30+, canTakeScreenshot). The HUD blurs and refracts a crop of it, so the
     * glass is a real blur of what is behind it. Calls back on the main thread with null if unavailable (rate
     * limit, secure content, old Android).
     */
    fun captureScreen(onResult: (Bitmap?) -> Unit) {
        if (Build.VERSION.SDK_INT < 30) {
            onResult(null)
            return
        }
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    val buffer = screenshot.hardwareBuffer
                    val bmp = try {
                        Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                    } catch (e: Exception) {
                        null
                    } finally {
                        buffer.close()
                    }
                    onResult(bmp)
                }

                override fun onFailure(errorCode: Int) = onResult(null)
            })
        } catch (e: Exception) {
            onResult(null)
        }
    }

    /**
     * Live backdrop frame: a screenshot of the foreground *app window only* (Android 14+). Unlike a full-display
     * capture it never contains our own overlays, so blurring it cannot feed the HUD back into itself. [onResult]
     * gets the frame plus the window's origin on the screen (main thread), or (null, 0, 0) when unavailable.
     * Rate limited by the system to roughly one capture per 330 ms.
     */
    fun captureAppWindow(onResult: (Bitmap?, Int, Int) -> Unit) {
        if (Build.VERSION.SDK_INT < 34) {
            onResult(null, 0, 0)
            return
        }
        try {
            val target = windows.firstOrNull { w ->
                w.type == AccessibilityWindowInfo.TYPE_APPLICATION && w.root?.packageName != packageName
            }
            if (target == null) {
                onResult(null, 0, 0)
                return
            }
            val bounds = Rect()
            target.getBoundsInScreen(bounds)
            takeScreenshotOfWindow(target.id, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    val buffer = screenshot.hardwareBuffer
                    val bmp = try {
                        Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                    } catch (e: Exception) {
                        null
                    } finally {
                        buffer.close()
                    }
                    onResult(bmp, bounds.left, bounds.top)
                }

                override fun onFailure(errorCode: Int) = onResult(null, 0, 0)
            })
        } catch (e: Exception) {
            onResult(null, 0, 0)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        overlay()?.rehostOverlay() // move the dent into a trusted accessibility overlay (true black)
        // A (re)connect starts from a clean slate: nothing held, nothing consumed
        resetKeyState(notify = true)
        foregroundPkg = null
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val idx = when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> EdgeOverlayView.UP
            KeyEvent.KEYCODE_VOLUME_DOWN -> EdgeOverlayView.DOWN
            else -> return false
        }
        val direction = if (idx == EdgeOverlayView.UP) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                // Auto-repeat from the system: our own repeater (VolumeController) drives holds.
                if (event.repeatCount > 0) return consumed[idx]
                if (keyHeld[idx]) return consumed[idx]

                keyHeld[idx] = true
                val svc = overlay()
                val take = svc != null && shouldIntercept(svc)
                consumed[idx] = take
                if (take) svc?.onVolumeKeyDown(direction, idx) else svc?.press(idx)
                return take
            }
            KeyEvent.ACTION_UP -> {
                keyHeld[idx] = false
                val wasConsumed = consumed[idx]
                consumed[idx] = false
                val svc = overlay()
                if (wasConsumed) {
                    svc?.onVolumeKeyUp(idx)
                    // Both keys can be down at once: keep the other one's hold alive.
                    val other = if (idx == EdgeOverlayView.UP) EdgeOverlayView.DOWN else EdgeOverlayView.UP
                    if (consumed[other]) {
                        val otherDir = if (other == EdgeOverlayView.UP) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                        svc?.resumeVolumeHold(otherDir)
                    }
                } else {
                    svc?.release(idx)
                }
                return wasConsumed
            }
        }
        return false
    }

    private fun shouldIntercept(svc: VolumeOverlayService): Boolean {
        if (!svc.isHudActive()) return false
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (!pm.isInteractive) return false
        val km = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
        if (km.isKeyguardLocked) return false // lock screen: the stock panel is the only thing visible there
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        if (am.mode == AudioManager.MODE_RINGTONE) return false // volume key silences an incoming call
        return !isPassthroughForeground()
    }

    private fun isPassthroughForeground(): Boolean {
        val pkg = foregroundPkg ?: return false
        return pkg == defaultCameraPkg || pkg in Prefs.getPassthroughPackages(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val pkg = event.packageName?.toString() ?: return
                if (LOG_EVENTS) Log.d(TAG, "WINDOW_STATE pkg=$pkg class=${event.className}")
                if (!isIgnored(pkg)) foregroundPkg = pkg
                val assistants = Prefs.getAssistantPackages(this)
                when {
                    pkg in assistants -> {
                        handler.removeCallbacks(verifyClosed)
                        setAssistant(true)
                    }
                    assistantHeld && !isIgnored(pkg) -> setAssistant(false)
                }
            }
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                if (assistantHeld) {
                    // debounce: windows churn while the sheet animates away
                    handler.removeCallbacks(verifyClosed)
                    handler.postDelayed(verifyClosed, 150)
                }
            }
        }
    }

    private fun isIgnored(pkg: String): Boolean =
        pkg == packageName ||
            pkg in IGNORED_PACKAGES ||
            pkg.contains("inputmethod") ||
            pkg.contains("keyboard")

    private fun assistantWindowPresent(): Boolean {
        val assistants = Prefs.getAssistantPackages(this)
        val list = windows ?: return true // can't tell; keep holding
        if (LOG_EVENTS) {
            Log.d(TAG, "WINDOWS: " + list.joinToString { "[${it.root?.packageName} type=${it.type} title=${it.title}]" })
        }
        return list.any { it.root?.packageName?.toString() in assistants }
    }

    private fun setAssistant(held: Boolean) {
        if (held == assistantHeld) return
        assistantHeld = held
        // The power key itself is invisible to apps, so the dent is a stand-in: when the assistant appears it pushes
        // in and slides straight back out (the view keeps a quick press in for ~220 ms first), instead of staying
        // in for as long as the assistant is open.
        overlay()?.let {
            if (held) it.press(EdgeOverlayView.POWER)
            it.release(EdgeOverlayView.POWER)
        }
    }

    /** Release every key we think is down (and stop the volume repeater). */
    private fun resetKeyState(notify: Boolean) {
        val svc = overlay()
        for (i in 0..2) {
            keyHeld[i] = false
            consumed[i] = false
            if (notify) svc?.release(i)
        }
        if (notify) svc?.onVolumeKeysReleased()
        assistantHeld = false
    }

    override fun onInterrupt() {
        // release everything if the system interrupts us
        resetKeyState(notify = true)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        handler.removeCallbacks(verifyClosed)
        resetKeyState(notify = true)
        overlay()?.rehostOverlay()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
