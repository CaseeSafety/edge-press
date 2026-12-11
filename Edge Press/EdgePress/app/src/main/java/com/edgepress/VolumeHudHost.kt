package com.edgepress

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Dialog
import android.graphics.Bitmap
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Log
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import java.util.function.Consumer
import kotlin.math.roundToInt

/**
 * Owns the HUD's window and its whole lifetime. Nothing exists while the HUD is hidden:
 * the window, the glass view (and its AGSL shader), the blur listener and the volume receiver are all created
 * on the first volume change and destroyed once the fade-out has finished.
 *
 * Window: a small TYPE_APPLICATION_OVERLAY *Dialog* window, not the full-screen pass-through one. A Dialog gets
 * a PhoneWindow, which is the only public route to Window.setBackgroundBlurRadius(): the blur is clipped to
 * the window background's outline (a pill), so it follows the glass. Touches: FLAG_NOT_TOUCH_MODAL plus a window
 * that is only as big as the pill and its push/stretch margins, so everything else reaches the app below. In the
 * hairline / fading phases the window is also FLAG_NOT_TOUCHABLE.
 */
class VolumeHudHost(
    private val context: Context,
    private val edge: EdgeOverlayView,
    private val callbacks: Callbacks
) {

    interface Callbacks {
        fun onHudScrub(fraction: Float)
        fun onExternalVolumeChange()

        /** A hardware key is held or a finger is down: do not shrink the HUD yet. */
        fun isBusy(): Boolean

        /** Steps taken in the current key hold (0 when no key is held). */
        fun holdSteps(): Int
    }

    private enum class Phase { HIDDEN, ACTIVE, HAIRLINE, FADING }

    companion object {
        private const val TAG = "EdgePressHud"
        private const val INACTIVITY_MS = 1600L
        private const val HAIRLINE_MS = 1000L
        private const val CAPTURE_TIMEOUT_MS = 170L
        private const val LIVE_INTERVAL_MS = 340L
        private const val DIM_ALPHA = 0.18f
        private const val FADE_IN_MS = 140L
        private const val FADE_OUT_MS = 220L
        private const val BLUR_DP = 26f
        private const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"

        private const val FLAGS = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        private const val FLAGS_MASK = FLAGS or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
            WindowManager.LayoutParams.FLAG_DIM_BEHIND
    }

    private val handler = Handler(Looper.getMainLooper())
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val density = context.resources.displayMetrics.density

    private var phase = Phase.HIDDEN
    private var dialog: Dialog? = null
    private var view: VolumeHudView? = null
    private var fade: ValueAnimator? = null
    private var fadeCancelled = false

    private var snapshot: Bitmap? = null
    private var pendingToken = 0
    private var tokenCounter = 0
    private var pendingState: VolumeState? = null
    private var pendingSource = VolumeController.Source.KEY

    private val depth = FloatArray(2)
    private var hudRight = true
    private var landscape = false
    private var baseX = 0
    private var baseY = 0
    private var shiftPx = 0f
    private var blurEnabled = false
    private var lastBlur = -1
    private var receiverRegistered = false
    private var blurListener: Consumer<Boolean>? = null

    // Live backdrop: the foreground app window re-captured (without our overlays) while the HUD is up
    private var live: Bitmap? = null
    private var liveInFlight = false
    private val liveTick = Runnable { requestLiveFrame() }

    // Screen dimmer shown while a finger holds the pill. A separate non-touchable window created *before* the HUD
    // window, so the HUD stays above it.
    private var dim: View? = null

    private val toHairline = Runnable { enterHairline() }
    private val toFade = Runnable { fadeOut() }

    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            callbacks.onExternalVolumeChange()
        }
    }

    // ---- API used by VolumeOverlayService ------------------------------------------------------------

    fun onState(s: VolumeState, source: VolumeController.Source) {
        if (view == null) {
            if (source == VolumeController.Source.EXTERNAL) return // never pop up for changes we did not make
            beginShow(s, source)
            return
        }
        applyToView(s, source, first = false)
    }

    /** Grab the screen once (so the glass can truly blur it), then show. Falls back to native blur on timeout. */
    private fun beginShow(s: VolumeState, source: VolumeController.Source) {
        pendingState = s
        pendingSource = source
        if (pendingToken != 0) return // already waiting for the capture; the latest state wins
        val token = ++tokenCounter
        pendingToken = token
        val svc = EdgeAccessibilityService.instance
        val liveBlur = Build.VERSION.SDK_INT >= 31 && wm.isCrossWindowBlurEnabled && !Prefs.isSnapshotBlur(context)
        Log.i(TAG, "blur mode = " + if (liveBlur) "live window blur" else "screen snapshot")
        if (liveBlur || svc == null) {
            finishShow(token, null)
            return
        }
        handler.postDelayed({ finishShow(token, null) }, CAPTURE_TIMEOUT_MS)
        svc.captureScreen { bmp -> finishShow(token, bmp) }
    }

    private fun finishShow(token: Int, bmp: Bitmap?) {
        if (pendingToken != token) { // timed out earlier, torn down, or superseded: drop the late result
            bmp?.recycle()
            return
        }
        pendingToken = 0
        val s = pendingState
        pendingState = null
        if (s == null || view != null) {
            bmp?.recycle()
            return
        }
        if (!show(bmp)) {
            bmp?.recycle()
            return
        }
        applyToView(s, pendingSource, first = true)
    }

    private var lastLimitBuzz = 0L

    /** A short double buzz: the volume just reached (or was pushed against) its minimum or maximum. */
    private fun limitBuzz() {
        if (!Prefs.isLimitHaptic(context)) return
        val now = SystemClock.uptimeMillis()
        if (now - lastLimitBuzz < 500L) return // arriving at the end and the follow-up press count once
        lastLimitBuzz = now
        val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        if (vibrator == null || !vibrator.hasVibrator()) return
        runCatching {
            vibrator.vibrate(
                VibrationEffect.createWaveform(longArrayOf(0, 26, 45, 34), intArrayOf(0, 255, 0, 255), -1)
            )
        }
    }

    private fun applyToView(s: VolumeState, source: VolumeController.Source, first: Boolean) {
        val v = view ?: return
        if (source != VolumeController.Source.EXTERNAL &&
            (s.volume <= s.min || s.volume >= s.max) &&
            (s.volume != s.previousVolume || s.overscroll != 0)
        ) {
            limitBuzz()
        }
        val holding = callbacks.holdSteps() >= 2
        v.setFast(holding)
        v.applyState(s, first)
        wake()
        // Held key (from the second step on): collapse to the thin line, like iOS. A fresh tap or a touch expands again.
        // Sideways, the HUD is always the slim slider (the iOS landscape look), held key or not.
        val thin = landscape || (source == VolumeController.Source.KEY && callbacks.holdSteps() >= 2)
        v.setMorphTarget(if (thin) VolumeHudView.MORPH_THIN else VolumeHudView.MORPH_ACTIVE)
    }

    /** Hardware key let go: a limit pose held by the key ends now. */
    fun onKeysReleased() {
        view?.onKeysReleased()
    }

    fun setEdgeDepth(index: Int, d: Float) {
        if (index in 0..1) depth[index] = d
        view?.setEdgeDepth(index, d)
    }

    /** Edge side / ratios / enabled flag changed: simply start over next time. */
    fun onPrefsChanged() = teardown()

    /** Rotation, density or display change: geometry is recomputed on the next show. */
    fun onConfigurationChanged() = teardown()

    fun destroy() = teardown()

    // ---- show / wake / hide --------------------------------------------------------------------------

    private fun show(bmp: Bitmap?): Boolean {
        if (!Settings.canDrawOverlays(context)) return false
        val land = edge.isLandscape
        val screenW = if (edge.width > 0) edge.width else context.resources.displayMetrics.widthPixels
        val screenH = if (edge.height > 0) edge.height else context.resources.displayMetrics.heightPixels
        val centerRatio = (Prefs.getRatio(context, EdgeOverlayView.UP) + Prefs.getRatio(context, EdgeOverlayView.DOWN)) / 2f

        // Where the physical buttons are on the screen right now (the dent uses the same mapping): which edge, and
        // how far along it. Works in every rotation.
        val buttons = edge.buttonPointOnScreen(centerRatio)
        val right: Boolean // which side of the VIEW's own (vertical) frame hugs the screen edge
        val x: Int
        val y: Int
        val v: VolumeHudView
        val winW: Int
        val winH: Int
        if (!land) {
            right = buttons[0] > screenW / 2f
            v = VolumeHudView(context, right, edge.bulgeWidthPx)
            winW = v.windowWidthPx
            winH = v.windowHeightPx
            y = (buttons[1] - winH / 2f).roundToInt().coerceIn(0, (screenH - winH).coerceAtLeast(0))
            x = if (right) screenW - winW else 0
        } else {
            // Sideways: the same slim pill, turned 90 degrees clockwise so it fills left to right. It hugs the top or
            // bottom edge (whichever has the buttons): turned that way, the view's own left edge faces up.
            val top = buttons[1] < screenH / 2f
            right = !top
            v = VolumeHudView(context, right, edge.bulgeWidthPx, landscape = true)
            winW = v.windowHeightPx // the rotated pill is as wide as it is tall
            winH = v.windowWidthPx
            x = (buttons[0] - winW / 2f).roundToInt().coerceIn(0, (screenW - winW).coerceAtLeast(0))
            y = if (top) 0 else screenH - winH
        }
        v.listener = viewListener
        hudRight = right
        landscape = land
        baseX = x
        baseY = y
        shiftPx = 0f

        val d = Dialog(context, R.style.Theme_EdgePress_Hud)
        try {
            d.requestWindowFeature(Window.FEATURE_NO_TITLE)
            d.setCancelable(false)
            d.setCanceledOnTouchOutside(false)
            if (!land) {
                d.setContentView(v, ViewGroup.LayoutParams(winW, winH))
            } else {
                // A rotated child keeps its unrotated layout box, so it sits centred in a box of the rotated size
                val box = android.widget.FrameLayout(context)
                box.clipChildren = false
                v.rotation = VolumeHudView.LANDSCAPE_DEG
                box.addView(
                    v,
                    android.widget.FrameLayout.LayoutParams(v.windowWidthPx, v.windowHeightPx, Gravity.CENTER)
                )
                d.setContentView(box, ViewGroup.LayoutParams(winW, winH))
            }
            val w = d.window ?: error("Dialog has no window")
            w.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
            w.setBackgroundDrawable(blurOutline(right, land))
            w.decorView.clipToOutline = false // the outline shapes the blur only; never clip the pill to it
            (w.decorView as? ViewGroup)?.let { // decorView is typed View; it is a FrameLayout in practice
                it.clipChildren = false
                it.clipToPadding = false
            }
            w.setFormat(PixelFormat.TRANSLUCENT)
            w.setWindowAnimations(0)
            w.setFlags(FLAGS, FLAGS_MASK)
            w.setGravity(Gravity.TOP or Gravity.START)
            if (Build.VERSION.SDK_INT >= 30) w.setDecorFitsSystemWindows(false)
            val lp = w.attributes
            lp.x = x // the first dent depth below moves it; applyShift() runs once the dialog is registered
            lp.y = y
            lp.width = winW
            lp.height = winH
            lp.alpha = 1f
            lp.title = "EdgePressVolumeHud"
            if (Build.VERSION.SDK_INT >= 28) {
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            w.attributes = lp

            // initial visual state before the window becomes visible
            v.alpha = 0f
            v.snapMorph(if (land) VolumeHudView.MORPH_THIN else VolumeHudView.MORPH_COMPACT)
            v.setEdgeDepth(0, depth[0])
            v.setEdgeDepth(1, depth[1])
            v.interactive = true
            snapshot = bmp
            registerBlur(v)
            v.setBackdrop(bmp, x, y)

            addDim()
            d.show()
        } catch (e: Exception) {
            Log.w(TAG, "HUD window could not be shown", e)
            runCatching { d.dismiss() }
            removeDim()
            v.release()
            unregisterBlur()
            snapshot = null
            return false
        }

        dialog = d
        view = v
        phase = Phase.ACTIVE
        shiftPx = v.windowShift
        applyShift()
        registerVolumeReceiver()
        handler.postDelayed(liveTick, LIVE_INTERVAL_MS)
        fadeTo(1f, FADE_IN_MS, endTeardown = false)
        return true
    }

    /**
     * Native window blur does not exist on One UI, so "live" means: re-capture the app window behind the pill about
     * three times a second (the system's own limit) and let the lens re-blur it. The capture is of that window
     * only, so it never contains the HUD.
     */
    private fun requestLiveFrame() {
        val v = view ?: return
        val svc = EdgeAccessibilityService.instance
        if (svc == null || Build.VERSION.SDK_INT < 34 || snapshot == null || liveInFlight || phase == Phase.FADING) {
            return
        }
        liveInFlight = true
        val owner = v
        svc.captureAppWindow { bmp, x, y ->
            liveInFlight = false
            val cur = view
            if (cur == null || cur !== owner) {
                bmp?.recycle()
                return@captureAppWindow
            }
            if (bmp != null) {
                val old = live
                live = bmp
                cur.setLiveFrame(bmp, x, y)
                old?.let { runCatching { it.recycle() } }
            }
            handler.removeCallbacks(liveTick)
            handler.postDelayed(liveTick, LIVE_INTERVAL_MS)
        }
    }

    /** Any volume activity: bring the HUD back to full and restart the inactivity countdown. */
    private fun wake() {
        val v = view ?: return
        handler.removeCallbacks(toFade)
        if (phase == Phase.HAIRLINE || phase == Phase.FADING) {
            phase = Phase.ACTIVE
            setTouchable(true)
            fadeTo(1f, 100L, endTeardown = false)
            v.setMorphTarget(VolumeHudView.MORPH_ACTIVE)
        }
        armTimer()
    }

    private fun armTimer() {
        handler.removeCallbacks(toHairline)
        handler.postDelayed(toHairline, INACTIVITY_MS)
    }

    private fun enterHairline() {
        val v = view ?: return
        if (callbacks.isBusy() || v.isScrubbing) {
            armTimer()
            return
        }
        phase = Phase.HAIRLINE
        setTouchable(false)
        v.setMorphTarget(VolumeHudView.MORPH_HAIRLINE)
        handler.postDelayed(toFade, HAIRLINE_MS)
    }

    private fun fadeOut() {
        if (view == null) return
        phase = Phase.FADING
        fadeTo(0f, FADE_OUT_MS, endTeardown = true)
    }

    private fun fadeTo(target: Float, duration: Long, endTeardown: Boolean) {
        val v = view ?: return
        fadeCancelled = true
        fade?.cancel()
        fadeCancelled = false
        val a = ValueAnimator.ofFloat(v.alpha, target).setDuration(duration)
        a.addUpdateListener {
            v.alpha = it.animatedValue as Float
            applyBlur()
        }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationCancel(animation: Animator) {
                fadeCancelled = true
            }

            override fun onAnimationEnd(animation: Animator) {
                if (fade !== animation) return
                fade = null
                if (endTeardown && !fadeCancelled) teardown()
            }
        })
        fade = a
        a.start()
    }

    /**
     * The whole HUD window is shoved away from the dent (toward the screen centre), so the glass, its blur region
     * and its touch area all travel together. Only the x position changes: no resize, no new buffer.
     */
    private fun applyShift() {
        val w = dialog?.window ?: return
        val d = shiftPx.roundToInt()
        val delta = if (hudRight) -d else d // away from the dent: left/right in portrait, up/down sideways
        val lp = w.attributes
        val nx = if (landscape) baseX else baseX + delta
        val ny = if (landscape) baseY + delta else baseY
        if (lp.x == nx && lp.y == ny) return
        lp.x = nx
        lp.y = ny
        w.attributes = lp
    }

    private fun addDim() {
        if (dim != null) return
        val dv = View(context).apply {
            setBackgroundColor(Color.BLACK)
            alpha = 0f
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            title = "EdgePressVolumeDim"
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        runCatching {
            wm.addView(dv, lp)
            dim = dv
        }
    }

    /** Slightly darken everything but the HUD while a finger is on the pill. */
    private fun setDim(on: Boolean) {
        val dv = dim ?: return
        dv.animate().cancel()
        dv.animate().alpha(if (on) DIM_ALPHA else 0f).setDuration(if (on) 180L else 260L).start()
    }

    private fun removeDim() {
        val dv = dim ?: return
        dim = null
        dv.animate().cancel()
        runCatching { wm.removeView(dv) }
    }

    private fun setTouchable(touchable: Boolean) {
        view?.interactive = touchable
        dialog?.window?.setFlags(
            if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        )
    }

    private fun teardown() {
        handler.removeCallbacksAndMessages(null)
        fadeCancelled = true
        fade?.let { fade = null; it.cancel() }
        val d = dialog
        val v = view
        dialog = null
        view = null
        phase = Phase.HIDDEN
        pendingToken = 0
        pendingState = null
        lastBlur = -1
        unregisterVolumeReceiver()
        unregisterBlur()
        removeDim()
        if (d != null) runCatching { d.dismiss() }
        v?.release()
        snapshot?.let { runCatching { it.recycle() } }
        snapshot = null
        live?.let { runCatching { it.recycle() } }
        live = null
        liveInFlight = false
    }

    // ---- native blur ---------------------------------------------------------------------------------

    /**
     * Window background whose outline (a pill, inset to the resting pill rect) shapes the native blur area.
     * It deliberately has NO padding: a padded background (an InsetDrawable, say) is applied by the window as
     * padding on its content, which shrank the view and clipped the pill and its stretch.
     */
    private fun blurOutline(right: Boolean, sideways: Boolean): Drawable {
        val gap = (VolumeHudView.EDGE_GAP_DP * density).roundToInt()
        val inner = (VolumeHudView.INNER_MARGIN_DP * density).roundToInt()
        val vm = (VolumeHudView.V_MARGIN_DP * density).roundToInt()
        val radius = VolumeHudView.PILL_W_DP * density / 2f
        if (sideways) { // turned 90 degrees: the view's "right" edge faces down, its "left" edge faces up
            return if (right) OutlineDrawable(vm, inner, vm, gap, radius) else OutlineDrawable(vm, gap, vm, inner, radius)
        }
        return if (right) OutlineDrawable(inner, vm, gap, vm, radius) else OutlineDrawable(gap, vm, inner, vm, radius)
    }

    private class OutlineDrawable(
        private val l: Int, private val t: Int, private val r: Int, private val b: Int,
        private val radius: Float
    ) : Drawable() {
        override fun draw(canvas: Canvas) {}
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Suppress("OVERRIDE_DEPRECATION")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        override fun getOutline(outline: Outline) {
            val bnds = bounds
            outline.setRoundRect(bnds.left + l, bnds.top + t, bnds.right - r, bnds.bottom - b, radius)
            outline.alpha = 1f
        }
    }

    private fun registerBlur(v: VolumeHudView) {
        if (Build.VERSION.SDK_INT < 31) {
            blurEnabled = false
            v.setBlurAvailable(false)
            return
        }
        blurEnabled = wm.isCrossWindowBlurEnabled
        v.setBlurAvailable(blurEnabled)
        val l = Consumer<Boolean> { enabled ->
            blurEnabled = enabled
            view?.setBlurAvailable(enabled)
            lastBlur = -1
            applyBlur()
        }
        blurListener = l
        wm.addCrossWindowBlurEnabledListener(context.mainExecutor, l)
    }

    private fun unregisterBlur() {
        if (Build.VERSION.SDK_INT >= 31) {
            blurListener?.let { runCatching { wm.removeCrossWindowBlurEnabledListener(it) } }
        }
        blurListener = null
        blurEnabled = false
    }

    /** Blur follows how much of the pill is really there: gone in hairline, pushed and fading states. */
    private fun applyBlur() {
        if (Build.VERSION.SDK_INT < 31) return
        val v = view ?: return
        val w = dialog?.window ?: return
        val r = if (blurEnabled && v.needsNativeBlur()) {
            ((BLUR_DP * density * v.blurStrength() * v.alpha) / 2f).roundToInt() * 2
        } else 0
        if (r == lastBlur) return
        lastBlur = r
        w.setBackgroundBlurRadius(r)
    }

    // ---- external volume sync (only while visible) ---------------------------------------------------

    private fun registerVolumeReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter(VOLUME_CHANGED_ACTION)
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(volumeReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(volumeReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun unregisterVolumeReceiver() {
        if (!receiverRegistered) return
        receiverRegistered = false
        runCatching { context.unregisterReceiver(volumeReceiver) }
    }

    // ---- view callbacks ------------------------------------------------------------------------------

    private val viewListener = object : VolumeHudView.Listener {
        override fun onScrub(fraction: Float) = callbacks.onHudScrub(fraction)

        override fun onInteraction(active: Boolean) {
            handler.removeCallbacks(toFade)
            setDim(active)
            if (active) handler.removeCallbacks(toHairline) else armTimer()
        }

        override fun onVisualChanged() = applyBlur()

        override fun onPush(px: Float) {
            shiftPx = px
            applyShift()
        }
    }
}
