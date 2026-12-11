package com.edgepress

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.example.liquidglass.GlassAccessibilityMode
import com.example.liquidglass.GlassMaterial
import com.example.liquidglass.LiquidGlassView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The iOS-style vertical volume pill. One view owns all of the physics; three layers draw it:
 *
 *   backing    pitch-black base + the fill, drawn full-bleed. This is what the LiquidGlassView lens samples,
 *              so the fill is refracted into the glass rim.
 *   glass      Liquid-Glass-Android lens (API 33+): refraction, dispersion, specular rim. Its shape is
 *              the live pill rect, so it follows every deformation.
 *   foreground crisp white fill (inset, so a rim of refracted fill shows around it), glyph, and a hand-drawn
 *              rim on API < 33.
 *
 * Springs (androidx.dynamicanimation): `level` (fill), `morph` (hairline / compact / active) and `over`
 * (rubber-band). The inward push is NOT a spring of its own: it reads the same depth springs that move the
 * edge dent in [EdgeOverlayView], so key presses and touches on the pill move the dent and the pill together.
 */
@SuppressLint("ViewConstructor")
class VolumeHudView(
    context: Context,
    private val rightEdge: Boolean,
    private val bulgePx: Float,
    /**
     * Sideways screen: the host rotates this whole view by [LANDSCAPE_DEG] inside the window, so the slim vertical
     * pill reads as a horizontal slider that fills left to right. Only the screen-space backdrop mapping and the
     * direction of the push need to know.
     */
    private val landscape: Boolean = false
) : FrameLayout(context) {

    interface Listener {
        /** Continuous scrub position, 0..1 (already clamped; the rubber-band is internal). */
        fun onScrub(fraction: Float)

        /** true while a finger is on the pill (keeps the HUD from shrinking away). */
        fun onInteraction(active: Boolean)

        /** Geometry / push changed: the host refreshes the native blur. */
        fun onVisualChanged()

        /**
         * How far (px, toward the screen centre) the whole HUD window must sit from its resting place so the
         * pill stays clear of the dent. The window moves, not just the pill, so the native blur region follows.
         */
        fun onPush(px: Float)
    }

    companion object {
        const val PILL_W_DP = 58f
        const val PILL_H_DP = 190f
        const val EDGE_GAP_DP = 4f
        const val INNER_MARGIN_DP = 12f
        const val V_MARGIN_DP = 26f

        private const val HAIR_W_DP = 10f
        private const val HAIR_H_FRAC = 0.55f

        /** Visible air between the dent's crest and the pill once it has been shoved clear (spring target). */
        private const val PUSH_CLEAR_DP = 6f

        /** Air that is guaranteed on every frame, whatever the spring is doing. */
        private const val PUSH_FLOOR_DP = 3f
        private const val OVER_PX_DP = 15f
        private const val MIN_OVER_HOLD_MS = 140L
        private const val GLASS_ALPHA_BLUR = 0.56f
        private const val GLASS_ALPHA_NO_BLUR = 0.88f

        const val MORPH_HAIRLINE = 0f
        /** Rotation the host applies to the view in a sideways screen (clockwise, degrees). */
        const val LANDSCAPE_DEG = 90f

        const val MORPH_THIN = 0.08f // the thin line shown while a key is held
        const val MORPH_COMPACT = 0.42f
        const val MORPH_ACTIVE = 1f

        private const val GLASS_BASE = 0xFF8C879E.toInt()
        private const val WHITE_FILL = 0xF5FFFFFF.toInt()
        private const val DARK_GLYPH = 0xE6000000.toInt()
        private const val LIGHT_GLYPH = 0xF2FFFFFF.toInt()

        /** The lens only exists as a real shader on 13+; below that the view draws its own rim. */
        private val HAS_LENS = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

        fun smoothstep(a: Float, b: Float, x: Float): Float {
            val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }
    }

    var listener: Listener? = null

    /** The host flips this with the window's touchable flag; a non-interactive HUD ignores touches. */
    var interactive = false

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    val windowWidthPx: Int = dp(EDGE_GAP_DP + PILL_W_DP + INNER_MARGIN_DP).roundToInt()
    val windowHeightPx: Int = dp(PILL_H_DP + 2f * V_MARGIN_DP).roundToInt()

    // ---- model ---------------------------------------------------------------------------------------

    private var state = VolumeState(AudioManager.STREAM_MUSIC, 0, 0, 15, muted = true)
    private var levelTarget = 0f
    private var hasState = false

    // ---- physics (all written from spring callbacks / edge depth callbacks, main thread) --------------

    private var level = 0f
    private var morph = 0f
    private var over = 0f
    private val depth = FloatArray(2)
    private var pressNorm = 0f
    private var pushPx = 0f
    /** Elastic stretch from fast volume changes: + stretches the top (rising), - the bottom (falling). */
    private var squash = 0f
    /** 0..1: a finger is holding the pill, so it swells a little. */
    private var grow = 0f
    private var route = AudioRoute.SPEAKER
    private var lastShift = Float.NaN
    private var lastBevel = -1f
    private var lastRefr = -1f
    private var fast = false

    /** Current window shift in px (see [Listener.onPush]). */
    var windowShift = 0f
        private set

    // real screen content behind the pill (AccessibilityService screenshot), cropped to this window
    private var snapshot: Bitmap? = null
    private var snapX = 0
    private var snapY = 0
    private val snapSrc = Rect()
    private val snapDst = Rect()
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var live: Bitmap? = null
    private var liveX = 0
    private var liveY = 0

    private val levelSpring = spring("level", { level }) { v ->
        trackLevelVelocity(v)
        level = v
        physicsChanged()
    }
    private val morphSpring = spring("morph", { morph }) { morph = it; physicsChanged() }
    private val overSpring = spring("over", { over }) { over = it; physicsChanged() }
    private val pushSpring = spring("push", { pushPx }) { pushPx = it; physicsChanged() }
    private val squashSpring = spring("squash", { squash }) { squash = it; physicsChanged() }
    private val growSpring = spring("grow", { grow }) { grow = it; physicsChanged() }

    private var overKickAt = 0L
    private var overHeld = 0
    private val releaseOverRunnable = Runnable { releaseOverNow() }

    // ---- scrubbing -----------------------------------------------------------------------------------

    private var scrubbing = false
    private var grabY = 0f
    private var grabLevel = 0f
    private var lastStep = Int.MIN_VALUE
    private var inOverscroll = false
    val isScrubbing: Boolean get() = scrubbing

    // ---- geometry ------------------------------------------------------------------------------------

    private val rect = RectF()
    private var corner = 0f
    private val outline = Path()
    private val clipGuard = Path()
    private val tmpRect = RectF()

    // ---- layers --------------------------------------------------------------------------------------

    private val backing = BackingView(context)
    private val foreground = ForegroundView(context)
    private var glass: LiquidGlassView? = null

    // Frosted purple-grey glass body. Pitch black is reserved for the edge dent in EdgeOverlayView.
    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = GLASS_BASE }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = WHITE_FILL }
    private val glyphFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val glyphStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 1.9f // in the glyph's 24-unit space
    }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.1f)
    }
    private val rimMatrix = Matrix()
    private val rimRect = RectF()
    private val rimShader = LinearGradient(
        0f, 0f, 0f, 1f,
        intArrayOf(0xA6FFFFFF.toInt(), 0x66FFFFFF, 0x66FFFFFF, 0xA6FFFFFF.toInt()), // mirrored top/bottom
        floatArrayOf(0f, 0.3f, 0.7f, 1f), Shader.TileMode.CLAMP
    )
    private val glyphPath = Path()
    private val glyphRect = RectF()

    init {
        levelSpring.addEndListener { _, _, _, _ -> levelSettled() }
        clipChildren = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(backing, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // With the lens the backing is only the lens' source: it is drawn into the lens, never into the window
        if (HAS_LENS) backing.visibility = INVISIBLE
        if (HAS_LENS) {
            val g = buildGlass(context)
            glass = g
            addView(g, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            g.backdropSource = backing
        }
        addView(foreground, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        computeGeometry()
    }

    private fun buildGlass(ctx: Context) = LiquidGlassView(ctx).apply {
        // Frosted light glass: native window blur (host) supplies the see-through, the lens supplies
        // refraction, dispersion and the specular rim.
        overLight = false
        material = GlassMaterial.REGULAR
        setGlassTint(0xFF4A485A.toInt(), 0.30f)
        accessibilityMode = GlassAccessibilityMode.FORCE_FULL
        useShaderPipeline = true
        enableBackdropBlur = true       // blurs the captured screen (the fill is drawn above, so it stays crisp)
        blurAmount = 0.7f
        saturation = 100f
        enableChromaticAberration = false // colour fringing is directional: it made one side look different
        dispersionStrength = 0f
        bevelWidth = dp(10f)
        refractionHeight = dp(7f)
        refractionFalloff = 2f
        enableEdgeHighlight = false     // its two diagonal lobes are lopsided; the uniform rim is drawn by us
        edgeHighlightOpacity = 0f
        enableSensorHighlight = false   // no sensor registration, fixed top-left light
        enableAdaptiveTint = false
        enableDynamicBackground = false // we invalidate the glass whenever the backing changes
        enablePressEffect = false       // the coupled push below is the only press response
        collectFrameStats = false
        isClickable = false
        isFocusable = false
        // Translucency: the lens output is opaque inside its shape, so view alpha is what lets the
        // blurred system content show through. The host raises this when cross-window blur is off.
        alpha = GLASS_ALPHA_BLUR
    }

    /** Applied to the glass layer; the host lowers translucency when the system disabled window blur. */
    fun setBlurAvailable(available: Boolean) {
        blurAvailable = available
        // without a lens the base layer is the whole material
        backing.alpha = if (snapshot != null || HAS_LENS) 1f else if (available) 0.56f else 0.88f
        applyGlassAlpha()
    }

    private var blurAvailable = false

    /** Glass opacity: real screen content makes it opaque; the sliver states fade the lens out entirely. */
    private fun applyGlassAlpha() {
        val base = when {
            snapshot != null -> 1f // real screen content: the glass already holds the blur
            blurAvailable -> GLASS_ALPHA_BLUR
            else -> GLASS_ALPHA_NO_BLUR
        }
        glass?.alpha = base // frosted at every size, the mini pill included
    }

    /**
     * Real content behind the pill. The lens blurs and refracts it, so the glass is a true blur of the
     * screen. [x]/[y] = this window's origin on the screen. The host owns (and recycles) the bitmap.
     */
    fun setBackdrop(bitmap: Bitmap?, x: Int, y: Int) {
        snapshot = bitmap
        snapX = x
        snapY = y
        applyGlassAlpha()
        backing.invalidate()
    }

    /**
     * Fresh frame of the app window behind the pill (drawn over the base snapshot, so a transparent launcher
     * window still shows its wallpaper). [x]/[y] = the captured window's origin on the screen. The host owns the
     * bitmap and recycles the previous frame after this call.
     */
    fun setLiveFrame(bitmap: Bitmap?, x: Int, y: Int) {
        live = bitmap
        liveX = x
        liveY = y
        backing.invalidate()
        glass?.invalidate()
    }

    /** True while the host should also keep the native window blur (only without a screen capture). */
    fun needsNativeBlur(): Boolean = snapshot == null

    /** Key held: everything moves faster. */
    fun setFast(f: Boolean) {
        fast = f
    }

    // ---- public control ------------------------------------------------------------------------------

    /** Feed the live stream state. [first] = first state of this HUD session. */
    fun applyState(s: VolumeState, first: Boolean) {
        state = s
        route = AudioRouteDetector.detect(context)
        levelTarget = s.displayFraction
        if (first || !hasState) {
            hasState = true
            level = if (s.muted) 0f else s.fractionOf(s.previousVolume)
            physicsChanged()
        }
        if (!scrubbing) {
            levelSpring.spring.setStiffness(if (fast) 700f else 240f).setDampingRatio(if (fast) 1f else 0.98f)
            levelSpring.animateToFinalPosition(levelTarget)
            if (s.overscroll != 0) kickOver(s.overscroll) else releaseOverFromHardware()
        }
        foreground.invalidate()
    }

    /** Depth of hardware button [index] (0 = up, 1 = down), as animated by [EdgeOverlayView]. */
    fun setEdgeDepth(index: Int, d: Float) {
        if (index !in 0..1) return
        if (depth[index] == d) return
        depth[index] = d
        // The pill is shoved away by the dent through its own bouncy spring: it overshoots a touch, and springs
        // back toward the bezel when the dent withdraws. It always ends up clear of the crest, never under it.
        pushSpring.spring.setStiffness(800f).setDampingRatio(0.6f)
        val p = max(depth[0], depth[1]).coerceIn(0f, 1.3f)
        pushSpring.animateToFinalPosition(pushTarget(p, dp(PUSH_CLEAR_DP)))
        physicsChanged()
    }

    fun setMorphTarget(target: Float) {
        if (target >= MORPH_ACTIVE) {
            morphSpring.spring.setStiffness(if (fast) 600f else 300f).setDampingRatio(0.66f) // lively expansion
        } else {
            morphSpring.spring.setStiffness(if (fast) 950f else 420f).setDampingRatio(0.9f) // tidy shrink
        }
        morphSpring.animateToFinalPosition(target)
    }

    fun snapMorph(value: Float) {
        if (morphSpring.isRunning) morphSpring.cancel()
        morph = value
        physicsChanged()
    }

    /** 0..1: how much native blur this shape can honestly claim. Full whenever the pill is a pill, pressed or not. */
    fun blurStrength(): Float = smoothstep(0.12f, 0.4f, morph)

    /** Window shift that leaves [clear] px of air between the dent's crest (depth [p]) and the pill. */
    private fun pushTarget(p: Float, clear: Float): Float =
        max(0f, p * bulgePx + clear * p.coerceAtMost(1f) - dp(EDGE_GAP_DP))

    /** Stop everything and drop the lens. Called by the host after the window is gone. */
    fun release() {
        removeCallbacks(releaseOverRunnable)
        for (s in arrayOf(levelSpring, morphSpring, overSpring, pushSpring, squashSpring, growSpring)) if (s.isRunning) s.cancel()
        listener = null
        snapshot = null
        live = null
        glass?.backdropSource = null
        removeAllViews()
        glass = null
        maskCache.clear()
    }

    // ---- physics -------------------------------------------------------------------------------------

    private var levelVel = 0f
    private var levelVelAt = 0L

    /**
     * The body stretches in proportion to how fast the fill is moving, like a physical object being pulled, and
     * rings back to rest through its own spring. Driven by the fill's velocity (not by discrete events), so it is
     * continuous for hardware steps and for a finger alike.
     */
    private fun trackLevelVelocity(newLevel: Float) {
        val now = SystemClock.uptimeMillis()
        val dt = ((now - levelVelAt) / 1000f).coerceAtLeast(0.004f)
        val inst = if (levelVelAt == 0L) 0f else (newLevel - level) / dt
        levelVelAt = now
        levelVel = levelVel * 0.65f + inst * 0.35f
        squashSpring.spring.setStiffness(300f).setDampingRatio(0.55f)
        squashSpring.animateToFinalPosition((levelVel * 0.9f).coerceIn(-1.2f, 1.2f))
    }

    private fun levelSettled() {
        levelVel = 0f
        levelVelAt = 0L
        squashSpring.spring.setStiffness(300f).setDampingRatio(0.55f)
        squashSpring.animateToFinalPosition(0f)
    }

    private fun kickOver(dir: Int) {
        removeCallbacks(releaseOverRunnable)
        if (overHeld == dir && overSpring.isRunning) return
        overHeld = dir
        overKickAt = SystemClock.uptimeMillis()
        overSpring.spring.setStiffness(900f).setDampingRatio(0.82f)
        overSpring.animateToFinalPosition(dir * 0.9f)
    }

    /** The key was let go: the limit pose (stretch / squash) ends. A finger still on the pill keeps its own pose. */
    fun onKeysReleased() {
        if (!scrubbing) releaseOverFromHardware()
    }

    private fun releaseOverFromHardware() {
        if (overHeld == 0) return
        val remaining = MIN_OVER_HOLD_MS - (SystemClock.uptimeMillis() - overKickAt)
        removeCallbacks(releaseOverRunnable)
        if (remaining > 0) postDelayed(releaseOverRunnable, remaining) else releaseOverNow()
    }

    private fun releaseOverNow() {
        overHeld = 0
        // Underdamped on purpose: this is the rubber-band snap-back
        overSpring.spring.setStiffness(260f).setDampingRatio(0.36f)
        overSpring.animateToFinalPosition(0f)
    }

    private fun physicsChanged() {
        computeGeometry()
        applyGlassAlpha()
        glass?.let { g ->
            // the lens bevel / refraction must fit inside a narrow pill, or the mini version would be all rim
            val bevel = min(dp(10f), rect.width() * 0.38f)
            val refr = min(dp(7f), rect.width() * 0.26f)
            if (abs(bevel - lastBevel) > 0.4f) { lastBevel = bevel; g.bevelWidth = bevel }
            if (abs(refr - lastRefr) > 0.4f) { lastRefr = refr; g.refractionHeight = refr }
            g.setPrimaryShape(rect, corner)
        }
        backing.invalidate()
        foreground.invalidate()
        invalidate() // drawChild clip guard
        if (windowShift != lastShift) {
            lastShift = windowShift
            listener?.onPush(windowShift)
        }
        listener?.onVisualChanged()
    }

    private fun computeGeometry() {
        val restW = dp(PILL_W_DP)
        val restH = dp(PILL_H_DP)
        val m = morph.coerceIn(-0.1f, 1.25f)

        var w = lerp(dp(HAIR_W_DP), restW, m)
        // height reaches full almost immediately so the thin "held" line is a tall line, not a stub
        var h = lerp(restH * HAIR_H_FRAC, restH, smoothstep(0f, 0.12f, m)) + (m - 1f).coerceAtLeast(0f) * restH * 0.06f

        // Push comes from pushSpring (driven by the dent's crest) and is applied to the window, see below.
        val press = max(depth[0], depth[1]).coerceIn(0f, 1.3f)
        pressNorm = press
        // The pill is not moved inside the window: the HUD *window* is shoved away from the dent (onPush), so the
        // native blur region travels with the glass. The spring gives the bounce; the floor guarantees that, on
        // every single frame, there is air between the dent's crest and the pill, however the spring is doing.
        windowShift = max(pushPx, pushTarget(press, dp(PUSH_FLOOR_DP))).coerceAtLeast(-dp(1.5f))
        // No pressed deformation: the capsule is the same capsule whether it is pushed or not.
        // Only a finger holding the pill makes it swell, anchored to the screen edge so it grows inward.
        val g = grow.coerceIn(0f, 1.2f)
        w *= 1f + 0.09f * g
        h *= 1f + 0.045f * g

        // Rubber-band stretch: grows toward the side being pushed, thins slightly (volume-ish preserved)
        val ov = over.coerceIn(-1.4f, 1.4f)
        // The mini pill reacts to a limit differently from the thick one: at max it gets longer and a bit thinner,
        // at min shorter and a bit fatter, for as long as the key / finger holds it there (the thick pill keeps
        // its rubber-band stretch).
        val mini = 1f - smoothstep(0.15f, 0.6f, m)
        val stretch = abs(ov) * dp(OVER_PX_DP) * (1f - mini)
        w = max(dp(HAIR_W_DP), w * (1f - 0.07f * min(abs(ov), 1.2f)))
        // max: longer at both ends. min: longer too, but all of it downward. Both get a bit thinner.
        val miniLen = if (ov > 0f) ov * dp(10f) * mini else 0f
        val miniDown = if (ov < 0f) -ov * dp(24f) * mini else 0f
        w = max(dp(5f), w * (1f - abs(ov) * mini * 0.18f))

        val outer = dp(EDGE_GAP_DP)
        val cy = windowHeightPx / 2f // always centred: top and bottom halves mirror each other
        val sq = squash.coerceIn(-1.2f, 1.2f)
        val sqPx = abs(sq) * dp(14f)
        w = max(dp(HAIR_W_DP), w * (1f - 0.07f * min(abs(sq), 1.2f))) // thins as it stretches
        val room = dp(V_MARGIN_DP - 2f)
        val topExt = ((if (ov > 0f) stretch else 0f) + miniLen + (if (sq > 0f) sqPx else 0f)).coerceAtMost(room)
        val botExt = ((if (ov < 0f) stretch else 0f) + miniLen + miniDown + (if (sq < 0f) sqPx else 0f)).coerceAtMost(room)
        val top = cy - h / 2f - topExt
        val bottom = cy + h / 2f + botExt

        if (rightEdge) {
            val r = windowWidthPx - outer
            rect.set(r - w, top, r, bottom)
        } else {
            rect.set(outer, top, outer + w, bottom)
        }
        corner = min(rect.width(), rect.height()) / 2f

        outline.reset()
        outline.addRoundRect(rect, corner, corner, Path.Direction.CW)
        // Slightly larger than the lens shape so the guard never eats into the lens' own feathered edge
        tmpRect.set(rect)
        tmpRect.inset(-2f, -2f)
        clipGuard.reset()
        clipGuard.addRoundRect(tmpRect, corner + 2f, corner + 2f, Path.Direction.CW)
    }

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

    // The lens falls back to full-view painters if its shader ever fails to compile. Clipping the glass
    // layer to the pill keeps that case inside the pill instead of a window-sized rectangle.
    override fun drawChild(canvas: Canvas, child: View, drawingTime: Long): Boolean {
        if (child !== glass) return super.drawChild(canvas, child, drawingTime)
        val save = canvas.save()
        canvas.clipPath(clipGuard)
        val r = super.drawChild(canvas, child, drawingTime)
        canvas.restoreToCount(save)
        return r
    }

    // ---- touch ---------------------------------------------------------------------------------------

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = true // children are purely visual

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!interactive || !hitRect().contains(e.x, e.y)) return false
                scrubbing = true
                grabY = e.y
                grabLevel = levelTarget
                lastStep = stepOf(levelTarget)
                inOverscroll = false
                removeCallbacks(releaseOverRunnable)
                if (overSpring.isRunning) overSpring.cancel()
                growSpring.spring.setStiffness(520f).setDampingRatio(0.58f)
                growSpring.animateToFinalPosition(1f)
                parent?.requestDisallowInterceptTouchEvent(true)
                // Touch never pushes the dent: only the hardware keys do
                listener?.onInteraction(true)
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!scrubbing) return false
                scrubTo(grabLevel + (grabY - e.y) / dp(PILL_H_DP))
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!scrubbing) return false
                endScrub()
                return true
            }
        }
        return scrubbing
    }

    private fun hitRect(): RectF {
        // Generous slop, and never thinner than a fingertip
        val extraX = max(dp(10f), (dp(44f) - rect.width()) / 2f)
        return RectF(rect).apply { inset(-extraX, -dp(8f)) }
    }

    private fun stepOf(fraction: Float) = (fraction * (state.max - state.min)).roundToInt()

    private fun scrubTo(raw: Float) {
        val clamped = raw.coerceIn(0f, 1f)
        val beyond = raw - clamped // pill heights past the end; sign = direction
        val rubber = if (beyond == 0f) 0f else Math.signum(beyond) * (1f - 1f / (abs(beyond) * 2.5f + 1f))
        over = rubber
        val nowOver = beyond != 0f
        if (nowOver && !inOverscroll) {
            performHapticFeedback(
                if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.REJECT else HapticFeedbackConstants.LONG_PRESS
            )
        }
        inOverscroll = nowOver

        levelTarget = clamped
        levelSpring.spring.setStiffness(750f).setDampingRatio(0.95f)
        levelSpring.animateToFinalPosition(clamped)
        physicsChanged()

        val step = stepOf(clamped)
        if (step != lastStep) {
            lastStep = step
            if (!nowOver) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        listener?.onScrub(clamped)
    }

    private fun endScrub() {
        scrubbing = false
        growSpring.spring.setStiffness(380f).setDampingRatio(0.7f)
        growSpring.animateToFinalPosition(0f)
        listener?.onInteraction(false)
        // settle on the step the system actually landed on, and rubber-band back
        levelTarget = state.displayFraction
        levelSpring.spring.setStiffness(300f).setDampingRatio(0.98f)
        levelSpring.animateToFinalPosition(levelTarget)
        overHeld = 0
        releaseOverNow()
    }

    // ---- layers --------------------------------------------------------------------------------------

    private fun fillTop(r: RectF): Float = r.bottom - level.coerceIn(0f, 1f) * r.height()

    /** Lens source (real screen crop, or a flat glass colour) / the whole look on API < 33. */
    private inner class BackingView(ctx: Context) : View(ctx) {
        override fun onDraw(canvas: Canvas) {
            if (rect.isEmpty) return
            val snap = snapshot
            if (snap != null && !snap.isRecycled) {
                // whole window, so the lens blur has real pixels around the rim too
                // the window itself is shoved off the dent, so its origin on the screen moves with it
                val ox = snapX + shiftDx()
                val oy = snapY + shiftDy()
                val frame = live?.takeIf { !it.isRecycled }
                if (landscape) {
                    // screen = windowCentre + R(90deg) * (local - localCentre), so draw the screen through the inverse
                    val save = canvas.save()
                    canvas.translate(width / 2f, height / 2f)
                    canvas.rotate(-LANDSCAPE_DEG)
                    canvas.translate(-(ox + windowHeightPx / 2f), -(oy + windowWidthPx / 2f))
                    canvas.drawBitmap(snap, 0f, 0f, bitmapPaint)
                    if (frame != null) canvas.drawBitmap(frame, liveX.toFloat(), liveY.toFloat(), bitmapPaint)
                    canvas.restoreToCount(save)
                } else {
                    snapSrc.set(ox, oy, ox + width, oy + height)
                    snapDst.set(0, 0, width, height)
                    canvas.drawBitmap(snap, snapSrc, snapDst, bitmapPaint)
                    if (frame != null) canvas.drawBitmap(frame, liveSrc(ox, oy), snapDst, bitmapPaint)
                }
            } else if (HAS_LENS) {
                canvas.drawColor(GLASS_BASE)
            } else {
                canvas.drawPath(outline, basePaint)
            }
        }
    }

    // The window is shoved away from the dent along the screen axis the dent pushes on (x in portrait, y sideways)
    private fun shiftDx(): Int = if (landscape) 0 else (if (rightEdge) -windowShift else windowShift).roundToInt()
    private fun shiftDy(): Int = if (!landscape) 0 else (if (rightEdge) -windowShift else windowShift).roundToInt()

    private val liveSrcRect = Rect()
    private fun liveSrc(originX: Int, originY: Int): Rect {
        // this window's top-left on the screen is (originX, originY); the frame's is (liveX, liveY)
        val l = originX - liveX
        val t = originY - liveY
        liveSrcRect.set(l, t, l + width, t + height)
        return liveSrcRect
    }

    /** Crisp fill (pressed in as the pill is pressed), glyph, and the rim when no lens is available. */
    private inner class ForegroundView(ctx: Context) : View(ctx) {
        private val innerRect = RectF()

        override fun onDraw(canvas: Canvas) {
            if (rect.isEmpty) return
            val press = pressNorm.coerceIn(0f, 1f)

            // the fill sinks away from the rim as the control is depressed
            val inset = min(dp(1f), rect.width() * 0.3f)
            innerRect.set(rect)
            innerRect.inset(inset, inset)
            val innerCorner = max(0f, corner - inset)

            val top = fillTop(rect)

            if (level > 0.002f && !state.muted) {
                // Axis-aligned rect clip (exact on every GPU path) over a full rounded capsule: the bottom keeps its
                // round ends, the top edge is the flat level line. Path.Op is avoided: it can fail on thin shapes.
                val t = top.coerceIn(innerRect.top, innerRect.bottom)
                if (t < innerRect.bottom - 0.5f) {
                    val save = canvas.save()
                    canvas.clipRect(innerRect.left, t, innerRect.right, innerRect.bottom)
                    canvas.drawRoundRect(innerRect, innerCorner, innerCorner, fillPaint)
                    canvas.restoreToCount(save)
                }
            }

            drawGlyphLayer(canvas, top, press)

            drawRim(canvas)
        }

        /** Even hairline all the way round (the lens' own highlight only lights two corners). */
        private fun drawRim(canvas: Canvas) {
            // no outline on the mini pill: the rim fades out as the pill shrinks
            val rimVis = smoothstep(0.15f, 0.6f, morph)
            if (rimVis <= 0.01f) return
            rimPaint.alpha = (rimVis * 255f).roundToInt()
            rimMatrix.setScale(1f, max(1f, rect.height()))
            rimMatrix.postTranslate(0f, rect.top)
            rimShader.setLocalMatrix(rimMatrix)
            rimPaint.shader = rimShader
            rimRect.set(rect)
            rimRect.inset(rimPaint.strokeWidth / 2f, rimPaint.strokeWidth / 2f)
            val r = max(0f, corner - rimPaint.strokeWidth / 2f)
            canvas.drawRoundRect(rimRect, r, r, rimPaint)
        }

        private fun drawGlyphLayer(canvas: Canvas, fillTop: Float, press: Float) {
            val vis = smoothstep(0.55f, 0.9f, morph)
            if (vis <= 0.01f) return
            val size = dp(25f) * (0.82f + 0.18f * vis) * (1f - 0.14f * press)
            val cx = rect.centerX()
            val cy = rect.bottom - dp(34f)
            val alpha = vis

            // Two-tone: white on the dark glass, dark where the white fill is underneath
            var save = canvas.save()
            canvas.clipRect(rect.left, rect.top, rect.right, min(fillTop, rect.bottom))
            drawGlyph(canvas, cx, cy, size, scaleAlpha(LIGHT_GLYPH, alpha))
            canvas.restoreToCount(save)

            save = canvas.save()
            canvas.clipRect(rect.left, max(fillTop, rect.top), rect.right, rect.bottom)
            drawGlyph(canvas, cx, cy, size, scaleAlpha(DARK_GLYPH, alpha))
            canvas.restoreToCount(save)
        }
    }

    // ---- bitmap glyphs (the supplied earbuds / headphones / car artwork, used as tinted masks) ----------

    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val maskCache = HashMap<Int, Bitmap?>()
    private var maskTintColor = 0
    private val maskDst = RectF()

    private fun mask(res: Int): Bitmap? = maskCache.getOrPut(res) {
        runCatching { BitmapFactory.decodeResource(resources, res) }.getOrNull()
    }

    /** Draws the artwork centred in the 24-unit glyph box, as wide or tall as the box allows. */
    private fun drawMask(canvas: Canvas, res: Int, color: Int, muted: Boolean) {
        val bmp = mask(res) ?: return
        if (maskPaint.colorFilter == null || maskTintColor != color) {
            maskPaint.colorFilter = PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN)
            maskTintColor = color
        }
        val box = 24f
        val aspect = bmp.width.toFloat() / bmp.height
        val dw = if (aspect >= 1f) box else box * aspect
        val dh = if (aspect >= 1f) box / aspect else box
        maskDst.set(12f - dw / 2f, 12f - dh / 2f, 12f + dw / 2f, 12f + dh / 2f)
        canvas.drawBitmap(bmp, null, maskDst, maskPaint)
        if (muted) {
            glyphStroke.strokeWidth = 2f
            canvas.drawLine(4.5f, 4.5f, 20.5f, 20.5f, glyphStroke)
        }
    }

    private fun scaleAlpha(color: Int, a: Float): Int =
        Color.argb((Color.alpha(color) * a.coerceIn(0f, 1f)).roundToInt(), Color.red(color), Color.green(color), Color.blue(color))

    // ---- glyphs (24-unit design space) ---------------------------------------------------------------

    private enum class Glyph { SPEAKER, BELL, PHONE, EARBUDS, HEADPHONES, CAR, BLUETOOTH }

    private fun glyphFor(stream: Int) = when (stream) {
        AudioManager.STREAM_RING, AudioManager.STREAM_NOTIFICATION, AudioManager.STREAM_SYSTEM -> Glyph.BELL
        AudioManager.STREAM_VOICE_CALL -> Glyph.PHONE
        else -> when (route) {
            AudioRoute.EARBUDS -> Glyph.EARBUDS
            AudioRoute.HEADPHONES -> Glyph.HEADPHONES
            AudioRoute.CAR -> Glyph.CAR
            AudioRoute.BLUETOOTH -> Glyph.BLUETOOTH
            AudioRoute.SPEAKER -> Glyph.SPEAKER
        }
    }

    private fun drawGlyph(canvas: Canvas, cx: Float, cy: Float, size: Float, color: Int) {
        val s = state
        glyphFill.color = color
        glyphStroke.color = color
        val save = canvas.save()
        canvas.translate(cx - size / 2f, cy - size / 2f)
        canvas.scale(size / 24f, size / 24f)
        val p = glyphPath
        when (glyphFor(s.stream)) {
            Glyph.SPEAKER -> {
                val f = s.fraction
                val res = when {
                    s.muted || f < 0.01f -> R.drawable.ic_vol_mute
                    f < 0.34f -> R.drawable.ic_vol_low
                    f < 0.67f -> R.drawable.ic_vol_medium
                    else -> R.drawable.ic_vol_high
                }
                drawMask(canvas, res, color, false) // the mute icon carries its own slash
            }
            Glyph.BELL -> {
                p.reset()
                p.moveTo(5.5f, 17f)
                p.cubicTo(7f, 15.8f, 7.5f, 14f, 7.5f, 11f)
                p.cubicTo(7.5f, 8f, 9.4f, 6.2f, 12f, 6.2f)
                p.cubicTo(14.6f, 6.2f, 16.5f, 8f, 16.5f, 11f)
                p.cubicTo(16.5f, 14f, 17f, 15.8f, 18.5f, 17f)
                p.close()
                canvas.drawPath(p, glyphFill)
                canvas.drawCircle(12f, 19.4f, 1.8f, glyphFill)
                canvas.drawCircle(12f, 5.1f, 1.1f, glyphFill)
                if (s.muted) {
                    glyphStroke.strokeWidth = 2f
                    canvas.drawLine(4.5f, 4.5f, 20.5f, 20.5f, glyphStroke)
                }
            }
            Glyph.EARBUDS -> drawMask(canvas, R.drawable.ic_route_earbuds, color, s.muted)
            Glyph.HEADPHONES -> drawMask(canvas, R.drawable.ic_route_headphones, color, s.muted)
            Glyph.CAR -> drawMask(canvas, R.drawable.ic_route_car, color, s.muted)
            Glyph.BLUETOOTH -> {
                // the Bluetooth rune as a single stroked polyline
                p.reset()
                p.moveTo(6.8f, 7.6f)
                p.lineTo(16.6f, 16.2f)
                p.lineTo(12f, 20.6f)
                p.lineTo(12f, 3.4f)
                p.lineTo(16.6f, 7.8f)
                p.lineTo(6.8f, 16.4f)
                glyphStroke.strokeWidth = 2.1f
                canvas.drawPath(p, glyphStroke)
                if (s.muted) {
                    glyphStroke.strokeWidth = 2f
                    canvas.drawLine(4.5f, 4.5f, 20.5f, 20.5f, glyphStroke)
                }
            }
            Glyph.PHONE -> {
                p.reset()
                p.moveTo(6.4f, 6.6f)
                p.cubicTo(5.4f, 13.6f, 10.6f, 18.8f, 17.6f, 17.6f)
                glyphStroke.strokeWidth = 3.2f
                canvas.drawPath(p, glyphStroke)
                glyphStroke.strokeWidth = 3.2f
                canvas.drawLine(4.6f, 5.4f, 8.6f, 7.9f, glyphStroke)
                canvas.drawLine(15.9f, 19.3f, 18.9f, 15.6f, glyphStroke)
                if (s.muted) {
                    glyphStroke.strokeWidth = 2f
                    canvas.drawLine(4.5f, 4.5f, 20.5f, 20.5f, glyphStroke)
                }
            }
        }
        canvas.restoreToCount(save)
    }

    private fun spring(name: String, get: () -> Float, set: (Float) -> Unit): SpringAnimation {
        val prop = object : FloatPropertyCompat<VolumeHudView>(name) {
            override fun getValue(o: VolumeHudView): Float = get()
            override fun setValue(o: VolumeHudView, value: Float) = set(value)
        }
        return SpringAnimation(this, prop).apply {
            spring = SpringForce()
            setMinimumVisibleChange(DynamicAnimation.MIN_VISIBLE_CHANGE_SCALE)
        }
    }
}
