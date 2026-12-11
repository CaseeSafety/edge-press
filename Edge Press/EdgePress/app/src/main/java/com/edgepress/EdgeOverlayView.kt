package com.edgepress

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import android.view.View
import android.view.WindowManager
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce

/**
 * iOS 18 style: the black display bezel swells inward along the screen edge where a hardware
 * button is being pressed. One solid black bulge per button, depth (0..1) driven by its own spring.
 */
class EdgeOverlayView(context: Context) : View(context) {

    /** Called on every frame a button's press depth (0..~1.2, springy) changes. Main thread. */
    fun interface DepthListener {
        fun onDepth(index: Int, depth: Float)
    }

    companion object {
        const val UP = 0
        const val DOWN = 1
        const val POWER = 2
        private val LABELS = arrayOf("Volume Up", "Volume Down", "Power / Assistant")

        // A quick tap still keeps the bulge fully in for at least this long before it slides out.
        private const val MIN_HOLD_MS = 220L
    }

    private val handler = Handler(Looper.getMainLooper())
    private val pressedAt = LongArray(3)
    private val pendingRelease = arrayOfNulls<Runnable>(3)

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    var rightEdge: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    // ---- Rotation -----------------------------------------------------------------------------------
    // Everything below is drawn in the phone's NATURAL (portrait) frame: the buttons sit on the left or right edge
    // at a ratio of the natural height. When the screen is rotated, one matrix carries that frame onto the real
    // screen, so in landscape the dent appears on the top or bottom edge, right where the physical buttons are.
    private val toScreen = Matrix()
    private val pts = FloatArray(2)
    private var screenRot = Surface.ROTATION_0
    private var naturalW = 0f
    private var naturalH = 0f

    /** Current display rotation (Surface.ROTATION_*). */
    val displayRotation: Int get() = screenRot

    /** True when the screen is turned sideways, i.e. the buttons are on the top or bottom edge. */
    val isLandscape: Boolean get() = screenRot == Surface.ROTATION_90 || screenRot == Surface.ROTATION_270

    @Suppress("DEPRECATION")
    private fun updateTransform() {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        screenRot = wm.defaultDisplay.rotation
        val sw = width.toFloat()
        val sh = height.toFloat()
        toScreen.reset()
        when (screenRot) {
            Surface.ROTATION_90 -> { // natural top -> screen left, natural right edge -> screen top
                naturalW = sh; naturalH = sw
                toScreen.setValues(floatArrayOf(0f, 1f, 0f, -1f, 0f, naturalW, 0f, 0f, 1f))
            }
            Surface.ROTATION_270 -> { // natural top -> screen right, natural right edge -> screen bottom
                naturalW = sh; naturalH = sw
                toScreen.setValues(floatArrayOf(0f, -1f, sw, 1f, 0f, 0f, 0f, 0f, 1f))
            }
            Surface.ROTATION_180 -> {
                naturalW = sw; naturalH = sh
                toScreen.setValues(floatArrayOf(-1f, 0f, sw, 0f, -1f, sh, 0f, 0f, 1f))
            }
            else -> {
                naturalW = sw; naturalH = sh
            }
        }
    }

    /**
     * Screen position of the point on the button edge at [ratio] of the natural height, as (x, y) px.
     * Used by the HUD to sit next to the buttons whatever the rotation.
     */
    fun buttonPointOnScreen(ratio: Float): FloatArray {
        if (naturalW == 0f) updateTransform()
        pts[0] = if (rightEdge) naturalW else 0f
        pts[1] = ratio * naturalH
        toScreen.mapPoints(pts)
        return floatArrayOf(pts[0], pts[1])
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateTransform()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateTransform()
    }

    private val ratios = floatArrayOf(0.30f, 0.42f, 0.50f)
    private val depth = FloatArray(3)

    private var previewIdx = -1
    private var previewRatio = 0f

    // Bulge size at full depth. Tweak these two to taste.
    private var bulgeWidth = dp(Prefs.DENT_THICKNESS_DEFAULT) // how far the dent pushes in
    private var bulgeHeight = dp(Prefs.DENT_LENGTH_DEFAULT)   // how long it is along the edge

    /** Dent size in dp (settings). Takes effect immediately; the HUD picks the new depth up on its next show. */
    fun setDentSize(thicknessDp: Float, lengthDp: Float) {
        bulgeWidth = dp(thicknessDp.coerceIn(Prefs.DENT_THICKNESS_MIN, Prefs.DENT_THICKNESS_MAX))
        bulgeHeight = dp(lengthDp.coerceIn(Prefs.DENT_LENGTH_MIN, Prefs.DENT_LENGTH_MAX))
        invalidate()
    }

    /**
     * Source of truth for the coupled push: the liquid glass HUD reads the same springs, so a hardware key
     * and a touch on the HUD both end up moving the dent and the pill together, frame for frame.
     */
    var depthListener: DepthListener? = null

    /** Width of the dent's crest at depth 1.0, in px. */
    val bulgeWidthPx: Float get() = bulgeWidth

    // Pure #000000, fully opaque, nothing that could lift it: no shader, filter, xfermode, shadow or dither.
    // FILL_AND_STROKE adds a hairline of black around the shape so the long thin taper of the dent is not
    // reduced to a faint partial-coverage sliver (which is what reads as grey on an OLED).
    private val bezelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        alpha = 255
        style = Paint.Style.FILL_AND_STROKE
        strokeWidth = dp(1f)
        strokeJoin = Paint.Join.ROUND
        isDither = false
        shader = null
        colorFilter = null
        xfermode = null
        clearShadowLayer()
    }
    private val path = Path()

    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00E5FF")
        strokeWidth = dp(2f)
        style = Paint.Style.FILL_AND_STROKE
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00E5FF")
        textSize = dp(13f)
        setShadowLayer(dp(2f), 0f, 0f, Color.BLACK)
    }

    private val springs: Array<SpringAnimation> = Array(3) { i ->
        val prop = object : FloatPropertyCompat<EdgeOverlayView>("depth$i") {
            override fun getValue(o: EdgeOverlayView): Float = o.depth[i]
            override fun setValue(o: EdgeOverlayView, value: Float) {
                o.depth[i] = value
                o.depthListener?.onDepth(i, value)
                o.invalidate()
            }
        }
        SpringAnimation(this, prop, 0f).apply {
            spring = SpringForce(0f)
            setMinimumVisibleChange(DynamicAnimation.MIN_VISIBLE_CHANGE_SCALE)
        }
    }

    // No offscreen layer: the dent is a single flat path, and an extra translucent layer is one more place
    // where black can end up composited as grey.

    fun setRatio(i: Int, ratio: Float) {
        ratios[i] = ratio
        invalidate()
    }

    /** Press in (down = true) or release out (down = false). Must be called on the main thread. */
    fun setButtonPressed(i: Int, down: Boolean) {
        pendingRelease[i]?.let { handler.removeCallbacks(it) }
        pendingRelease[i] = null

        if (down) {
            pressedAt[i] = SystemClock.uptimeMillis()
            // crisp press-in with a tiny overshoot
            val s = springs[i]
            s.spring.setStiffness(2200f).setDampingRatio(0.7f)
            s.animateToFinalPosition(1f)
        } else {
            val wait = MIN_HOLD_MS - (SystemClock.uptimeMillis() - pressedAt[i])
            if (wait > 0) {
                // quick tap: stay in a moment so the press is actually visible
                val r = Runnable {
                    pendingRelease[i] = null
                    slideOut(i)
                }
                pendingRelease[i] = r
                handler.postDelayed(r, wait)
            } else {
                slideOut(i)
            }
        }
    }

    // Softer, critically damped return so you can see it slide back out (~250ms).
    private fun slideOut(i: Int) {
        val s = springs[i]
        s.spring.setStiffness(700f).setDampingRatio(0.95f)
        s.animateToFinalPosition(0f)
    }

    /** Let go of every button (screen off, service interrupted). */
    fun releaseAll() {
        for (i in 0..2) setButtonPressed(i, false)
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacksAndMessages(null)
        for (i in 0..2) {
            pendingRelease[i] = null
            if (springs[i].isRunning) springs[i].cancel()
            depth[i] = 0f
            depthListener?.onDepth(i, 0f)
        }
        super.onDetachedFromWindow()
    }

    fun setPreview(i: Int, ratio: Float) {
        previewIdx = i
        previewRatio = ratio
        invalidate()
    }

    fun clearPreview() {
        previewIdx = -1
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (naturalW == 0f) updateTransform()
        val save = canvas.save()
        canvas.concat(toScreen) // from here on: the natural portrait frame
        val h = naturalH
        for (i in 0..2) {
            if (depth[i] > 0.002f) drawBulge(canvas, ratios[i] * h, depth[i])
        }
        if (previewIdx >= 0) {
            val cy = previewRatio * h
            drawBulge(canvas, cy, 1f)
            drawMarker(canvas, cy, LABELS[previewIdx])
        }
        canvas.restoreToCount(save)
    }

    /**
     * Solid black bump: leaves the edge tangentially, swells smoothly to a flat crest at the
     * button's height, and returns to the edge. No gradients, no bevel, like the real bezel.
     */
    private fun drawBulge(c: Canvas, cy: Float, d: Float) {
        val dd = d.coerceIn(0f, 1.2f)
        val w = bulgeWidth * dd
        val top = cy - bulgeHeight / 2f
        val bottom = cy + bulgeHeight / 2f
        val edgeX = if (rightEdge) naturalW else 0f
        val innerX = if (rightEdge) naturalW - w else w
        val flat = bulgeHeight * 0.08f      // half-length of the flat crest
        val k = bulgeHeight * 0.22f         // curve softness

        // draw a little past the physical edge so the fill never leaves a hairline gap
        val outX = edgeX + if (rightEdge) dp(2f) else -dp(2f)

        path.reset()
        path.moveTo(outX, top)
        path.lineTo(edgeX, top)
        path.cubicTo(edgeX, top + k, innerX, cy - flat - k, innerX, cy - flat)
        path.lineTo(innerX, cy + flat)
        path.cubicTo(innerX, cy + flat + k, edgeX, bottom - k, edgeX, bottom)
        path.lineTo(outX, bottom)
        path.close()
        c.drawPath(path, bezelPaint)
    }

    private fun drawMarker(c: Canvas, cy: Float, label: String) {
        val edgeX = if (rightEdge) naturalW else 0f
        val dir = if (rightEdge) -1f else 1f
        c.drawLine(edgeX, cy, edgeX + dir * dp(44f), cy, markerPaint)
        c.drawCircle(edgeX + dir * dp(6f), cy, dp(5f), markerPaint)
        val tw = textPaint.measureText(label)
        val tx = if (rightEdge) edgeX - dp(52f) - tw else edgeX + dp(52f)
        c.drawText(label, tx, cy + dp(4.5f), textPaint)
    }
}
