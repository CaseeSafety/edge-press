package com.edgepress

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import com.example.liquidglass.LiquidGlassButton
import com.example.liquidglass.LiquidGlassView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()
fun Context.dpf(v: Float): Float = v * resources.displayMetrics.density
fun View.dp(v: Int): Int = context.dp(v)
fun View.dpf(v: Float): Float = context.dpf(v)

/** System bar / cutout / keyboard insets in px. */
class Pad(val left: Int, val top: Int, val right: Int, val bottom: Int, val ime: Int)

/** Calls [block] with the current insets now (once attached) and whenever they change. Never consumes them. */
fun View.onInsets(block: (Pad) -> Unit) {
    setOnApplyWindowInsetsListener { _, wi ->
        block(Ui.readPad(wi))
        wi
    }
    if (isAttachedToWindow) {
        requestApplyInsets()
    } else {
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.removeOnAttachStateChangeListener(this)
                v.requestApplyInsets()
            }

            override fun onViewDetachedFromWindow(v: View) {}
        })
    }
}

/**
 * Everything visual that is shared by the screens. The whole look (colors, glass strength) is tuned from the
 * constants at the top of this object.
 */
object Ui {
    // ---- palette ----
    val BG = 0xFF06080F.toInt()
    val ACCENT = 0xFF4C8DFF.toInt()
    val GREEN = 0xFF30D158.toInt()
    val RED = 0xFFFF6B6B.toInt()
    val TEXT = 0xFFFFFFFF.toInt()
    val TEXT2 = 0xB8FFFFFF.toInt()
    val TEXT3 = 0x73FFFFFF
    val HAIR = 0x1AFFFFFF
    val FILL = 0x1FFFFFFF

    // ---- glass tuning (cards) ----
    /** Frosted-ness of the cards. 0.0625 is the library default; dialogs use ~0.6. */
    const val GLASS_BLUR = 0.4f
    /** Straight-alpha ARGB laid over the glass. A faint white lifts the cards off the dark backdrop. */
    const val GLASS_TINT = 0x14FFFFFF

    val MEDIUM: Typeface by lazy { Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    val LIGHT: Typeface by lazy { Typeface.create("sans-serif-light", Typeface.NORMAL) }

    @Suppress("DEPRECATION")
    fun readPad(wi: WindowInsets): Pad =
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wi.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime = wi.getInsets(WindowInsets.Type.ime())
            Pad(b.left, b.top, b.right, b.bottom, ime.bottom)
        } else {
            val stableBottom = wi.stableInsetBottom
            Pad(
                wi.systemWindowInsetLeft, wi.systemWindowInsetTop, wi.systemWindowInsetRight,
                stableBottom, max(0, wi.systemWindowInsetBottom - stableBottom)
            )
        }

    fun withAlpha(color: Int, alpha: Int): Int = (color and 0x00FFFFFF) or (alpha.coerceIn(0, 255) shl 24)

    // ---- text ----
    fun text(ctx: Context, s: CharSequence, sp: Float, color: Int = TEXT, face: Typeface? = null): TextView =
        TextView(ctx).apply {
            text = s
            textSize = sp
            setTextColor(color)
            if (face != null) typeface = face
        }

    fun sectionLabel(ctx: Context, s: String): TextView =
        text(ctx, s.uppercase(), 12f, TEXT3, MEDIUM).apply {
            letterSpacing = 0.1f
            setPadding(ctx.dp(8), ctx.dp(26), 0, ctx.dp(10))
        }

    fun note(ctx: Context, s: String): TextView =
        text(ctx, s, 13f, TEXT3).apply {
            setLineSpacing(ctx.dpf(2f), 1f)
            setPadding(ctx.dp(8), ctx.dp(10), ctx.dp(8), 0)
        }

    fun chevron(ctx: Context): TextView = text(ctx, "\u203A", 26f, TEXT3).apply { setPadding(ctx.dp(6), 0, 0, 0) }

    // ---- glass ----
    class Card(val glass: LiquidGlassView, val body: LinearLayout)

    fun glass(ctx: Context, backdrop: View, radiusDp: Float = 26f): LiquidGlassView =
        LiquidGlassView(ctx).apply {
            cornerRadius = ctx.dpf(radiusDp)
            backdropSource = backdrop
            enableDynamicBackground = true // the cards scroll, so the backdrop must be re-sampled
            enablePressEffect = false
            elasticity = 0f
            blurAmount = GLASS_BLUR
            bevelWidth = ctx.dpf(14f)
            refractionHeight = ctx.dpf(8f)
            dispersionStrength = 0.05f
            glassTint = GLASS_TINT
        }

    fun card(ctx: Context, backdrop: View, radiusDp: Float = 26f): Card {
        val g = glass(ctx, backdrop, radiusDp)
        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        g.addView(body, android.widget.FrameLayout.LayoutParams(MATCH, WRAP))
        return Card(g, body)
    }

    fun glassButton(ctx: Context, backdrop: View, label: String, tint: Int = ACCENT): LiquidGlassButton =
        LiquidGlassButton(ctx).apply {
            text = label
            setTextColor(TEXT)
            setTextSize(17f)
            textView.typeface = MEDIUM
            backdropSource = backdrop
            enableDynamicBackground = true
            setGlassTint(tint, 0.55f)
        }

    // ---- rows ----
    fun pressBg(): StateListDrawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), ColorDrawable(0x22FFFFFF))
        addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
    }

    private fun titleBlock(ctx: Context, title: String, sub: String?): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(ctx, title, 16f, TEXT, MEDIUM))
            if (sub != null) {
                addView(
                    text(ctx, sub, 13f, TEXT2).apply { setLineSpacing(ctx.dpf(1.5f), 1f) },
                    LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = ctx.dp(3) }
                )
            }
        }

    /** Title (+ optional sub line) on the left, [trailing] on the right. */
    fun row(ctx: Context, title: String, sub: String?, trailing: View?, onClick: (() -> Unit)? = null): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ctx.dp(60)
            setPadding(ctx.dp(18), ctx.dp(13), ctx.dp(18), ctx.dp(13))
            addView(titleBlock(ctx, title, sub), LinearLayout.LayoutParams(0, WRAP, 1f))
            if (trailing != null) {
                addView(trailing, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = ctx.dp(14) })
            }
            if (onClick != null) {
                isClickable = true
                background = pressBg()
                setOnClickListener { onClick() }
            }
        }

    /** Title + sub on top, a full-width [control] beneath. */
    fun stackedRow(ctx: Context, title: String, sub: String?, control: View): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(18), ctx.dp(14), ctx.dp(18), ctx.dp(16))
            addView(titleBlock(ctx, title, sub))
            addView(control, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = ctx.dp(12) })
        }

    fun divider(ctx: Context): View =
        View(ctx).apply {
            setBackgroundColor(HAIR)
            layoutParams = LinearLayout.LayoutParams(MATCH, 1).apply { marginStart = ctx.dp(18) }
        }

    class SliderRow(val root: LinearLayout, val slider: SliderView, val value: TextView)

    fun sliderRow(ctx: Context, title: String): SliderRow {
        val value = text(ctx, "", 15f, ACCENT, MEDIUM)
        val slider = SliderView(ctx)
        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(text(ctx, title, 16f, TEXT, MEDIUM), LinearLayout.LayoutParams(0, WRAP, 1f))
            addView(value)
        }
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(18), ctx.dp(14), ctx.dp(18), ctx.dp(8))
            addView(head)
            addView(slider, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = ctx.dp(2) })
        }
        return SliderRow(root, slider, value)
    }

    /** Enables / disables a whole subtree and dims it (used to grey out settings of a switched-off feature). */
    fun setEnabledTree(v: View, enabled: Boolean) {
        v.isEnabled = enabled
        if (v is ViewGroup) for (i in 0 until v.childCount) setEnabledTree(v.getChildAt(i), enabled)
    }

    fun dim(v: View, enabled: Boolean) {
        v.animate().cancel()
        v.animate().alpha(if (enabled) 1f else 0.4f).setDuration(180).start()
        setEnabledTree(v, enabled)
    }
}

// =====================================================================================================
// Backdrop
// =====================================================================================================

/**
 * Dark base with soft colored light pools and a faint dot grid. The glass needs something detailed behind it to
 * refract (smooth gradients make refraction invisible), which is what the dot grid is for. Rendered once per size.
 */
class AuroraBackground(ctx: Context) : View(ctx) {
    private var bmp: Bitmap? = null

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        bmp?.recycle()
        bmp = null
        if (w <= 0 || h <= 0) return
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(Ui.BG)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        fun pool(cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
            p.shader = RadialGradient(
                cx, cy, r, intArrayOf(Ui.withAlpha(color, alpha), Ui.withAlpha(color, 0)), null, Shader.TileMode.CLAMP
            )
            c.drawCircle(cx, cy, r, p)
        }
        pool(w * 0.12f, h * 0.08f, w * 1.0f, 0xFF2D6BFF.toInt(), 125)
        pool(w * 0.98f, h * 0.36f, w * 0.85f, 0xFF8B5CF6.toInt(), 95)
        pool(w * 0.05f, h * 0.74f, w * 0.9f, 0xFF0EA5A4.toInt(), 80)
        pool(w * 0.90f, h * 1.00f, w * 0.75f, 0xFF2D6BFF.toInt(), 80)
        p.shader = null
        p.color = 0x16FFFFFF
        val step = dpf(22f)
        val r = dpf(0.9f)
        var y = step / 2f
        while (y < h) {
            var x = step / 2f
            while (x < w) {
                c.drawCircle(x, y, r, p)
                x += step
            }
            y += step
        }
        bmp = b
    }

    override fun onDraw(canvas: Canvas) {
        bmp?.let { canvas.drawBitmap(it, 0f, 0f, null) }
    }
}

// =====================================================================================================
// Controls
// =====================================================================================================

class ToggleView(ctx: Context) : View(ctx) {
    var isOn = false
        private set
    var onChange: ((Boolean) -> Unit)? = null

    private var t = 0f
    private var anim: ValueAnimator? = null
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val argb = ArgbEvaluator()

    init {
        isClickable = true
        setOnClickListener { toggle() }
    }

    fun toggle() = check(!isOn, animate = true, notify = true)

    fun check(on: Boolean, animate: Boolean = false, notify: Boolean = false) {
        val changed = on != isOn
        isOn = on
        anim?.cancel()
        val target = if (on) 1f else 0f
        if (animate && changed) {
            anim = ValueAnimator.ofFloat(t, target).apply {
                duration = 220
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    t = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            t = target
            invalidate()
        }
        if (notify && changed) onChange?.invoke(on)
    }

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(dp(51), dp(31))

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        p.color = argb.evaluate(t, 0x40FFFFFF, Ui.ACCENT) as Int
        c.drawRoundRect(0f, 0f, w, h, h / 2f, h / 2f, p)
        val r = h / 2f - dpf(2.5f)
        val cx = h / 2f + (w - h) * t
        p.color = 0x33000000
        c.drawCircle(cx, h / 2f + dpf(1.2f), r + dpf(0.6f), p)
        p.color = Color.WHITE
        c.drawCircle(cx, h / 2f, r, p)
    }
}

/** Continuous (or stepped) 0..1 slider with a pill track and a round thumb. */
class SliderView(ctx: Context) : View(ctx) {
    var value = 0f
        private set

    /** 0 = continuous; n = snap to n+1 positions. */
    var steps = 0

    /** (value, fromUser) */
    var onChange: ((Float, Boolean) -> Unit)? = null

    /** true on touch down, false on release */
    var onTrack: ((Boolean) -> Unit)? = null

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbR = dpf(13f)
    private val trackH = dpf(6f)
    private var press = 0f
    private var pressAnim: ValueAnimator? = null

    fun setValue(v: Float) {
        value = snap(v.coerceIn(0f, 1f))
        invalidate()
    }

    private fun snap(v: Float) = if (steps > 0) (v * steps).roundToInt() / steps.toFloat() else v

    override fun onMeasure(w: Int, h: Int) =
        setMeasuredDimension(resolveSize(dp(160), w), dp(40))

    override fun onDraw(c: Canvas) {
        val cy = height / 2f
        val l = paddingLeft.toFloat()
        val r = (width - paddingRight).toFloat()
        val x = l + thumbR + (r - l - 2 * thumbR) * value
        p.color = 0x2EFFFFFF
        c.drawRoundRect(l, cy - trackH / 2, r, cy + trackH / 2, trackH / 2, trackH / 2, p)
        p.color = if (isEnabled) Ui.ACCENT else 0x66FFFFFF
        c.drawRoundRect(l, cy - trackH / 2, x, cy + trackH / 2, trackH / 2, trackH / 2, p)
        val s = 1f + 0.14f * press
        p.color = 0x40000000
        c.drawCircle(x, cy + dpf(1.5f), thumbR * s + dpf(1f), p)
        p.color = Color.WHITE
        c.drawCircle(x, cy, thumbR * s, p)
    }

    private fun animPress(to: Float) {
        pressAnim?.cancel()
        pressAnim = ValueAnimator.ofFloat(press, to).apply {
            duration = 140
            addUpdateListener {
                press = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun update(x: Float) {
        val l = paddingLeft + thumbR
        val r = width - paddingRight - thumbR
        val nv = snap(((x - l) / (r - l)).coerceIn(0f, 1f))
        if (nv != value) {
            value = nv
            invalidate()
            onChange?.invoke(value, true)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                animPress(1f)
                onTrack?.invoke(true)
                update(e.x)
            }
            MotionEvent.ACTION_MOVE -> update(e.x)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                animPress(0f)
                onTrack?.invoke(false)
            }
        }
        return true
    }
}

/** Pill segmented control with a sliding highlight. */
class SegmentedView(ctx: Context, private val options: List<String>) : View(ctx) {
    var selected = 0
        private set
    var onSelect: ((Int) -> Unit)? = null

    private var pos = 0f
    private var anim: ValueAnimator? = null
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val argb = ArgbEvaluator()
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Ui.MEDIUM
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, resources.displayMetrics)
    }

    fun select(i: Int, animate: Boolean = false, notify: Boolean = false) {
        val idx = i.coerceIn(0, options.size - 1)
        val changed = idx != selected
        selected = idx
        anim?.cancel()
        if (animate && changed) {
            anim = ValueAnimator.ofFloat(pos, idx.toFloat()).apply {
                duration = 240
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    pos = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            pos = idx.toFloat()
            invalidate()
        }
        if (notify && changed) onSelect?.invoke(idx)
    }

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(resolveSize(dp(200), w), dp(40))

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val pad = dpf(3f)
        p.color = Ui.FILL
        c.drawRoundRect(0f, 0f, w, h, h / 2f, h / 2f, p)
        val segW = (w - 2 * pad) / options.size
        p.color = Ui.ACCENT
        val l = pad + pos * segW
        c.drawRoundRect(l, pad, l + segW, h - pad, (h - 2 * pad) / 2f, (h - 2 * pad) / 2f, p)
        val fm = textPaint.fontMetrics
        val ty = h / 2f - (fm.ascent + fm.descent) / 2f
        options.forEachIndexed { i, label ->
            val near = 1f - min(1f, abs(pos - i))
            textPaint.color = argb.evaluate(near, Ui.TEXT2, Ui.TEXT) as Int
            c.drawText(label, pad + segW * (i + 0.5f), ty, textPaint)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> return true
            MotionEvent.ACTION_UP -> {
                val pad = dpf(3f)
                val segW = (width - 2 * pad) / options.size
                select(((e.x - pad) / segW).toInt(), animate = true, notify = true)
                performClick()
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()
}

// =====================================================================================================
// Live phone preview
// =====================================================================================================

/**
 * A little phone drawn to the real screen's aspect ratio. Shows which edge the buttons are on, where each button
 * sits, and the dent for the button being edited. The dent is drawn with its real length (scaled) and a
 * deliberately exaggerated depth, because 11 dp would be an invisible sliver at this size.
 */
class PhonePreviewView(ctx: Context) : View(ctx) {
    private var rightEdge = true
    private var ratios = floatArrayOf(0.30f, 0.42f, 0.50f)
    private var thickDp = Prefs.DENT_THICKNESS_DEFAULT
    private var lenDp = Prefs.DENT_LENGTH_DEFAULT
    private var active = 0
    private var on = true

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val rect = RectF()

    fun update(rightEdge: Boolean, ratios: FloatArray, thicknessDp: Float, lengthDp: Float, active: Int, enabled: Boolean) {
        this.rightEdge = rightEdge
        this.ratios = ratios
        this.thickDp = thicknessDp
        this.lenDp = lengthDp
        this.active = active
        this.on = enabled
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val dm = resources.displayMetrics
        val d = dm.density
        val sw = min(dm.widthPixels, dm.heightPixels).toFloat()
        val sh = max(dm.widthPixels, dm.heightPixels).toFloat()
        val padV = 18f * d
        val bodyH = height - 2 * padV
        val bodyW = bodyH * sw / sh
        val left = (width - bodyW) / 2f
        val top = padV
        val right = left + bodyW
        val bottom = top + bodyH
        val corner = bodyW * 0.17f
        val k = bodyH / (sh / d) // preview px per dp
        val dimAlpha = if (on) 255 else 90

        // glow
        p.style = Paint.Style.FILL
        p.shader = RadialGradient(
            width / 2f, height / 2f, bodyH * 0.8f, intArrayOf(0x384C8DFF, 0x004C8DFF), null, Shader.TileMode.CLAMP
        )
        c.drawCircle(width / 2f, height / 2f, bodyH * 0.8f, p)

        // screen
        rect.set(left, top, right, bottom)
        p.shader = LinearGradient(0f, top, 0f, bottom, 0xFF2A4A86.toInt(), 0xFF0A1022.toInt(), Shader.TileMode.CLAMP)
        c.drawRoundRect(rect, corner, corner, p)
        p.shader = null

        // dent for the active button, clipped to the screen
        c.save()
        path.reset()
        path.addRoundRect(rect, corner, corner, Path.Direction.CW)
        c.clipPath(path)
        val edgeX = if (rightEdge) right else left
        val dir = if (rightEdge) -1f else 1f
        val cy = top + ratios[active] * bodyH
        val depth = max(thickDp * k * 2.2f, 4f * d)
        val len = lenDp * k
        path.reset()
        path.moveTo(edgeX, cy - len / 2f)
        path.cubicTo(edgeX, cy - len * 0.30f, edgeX + dir * depth, cy - len * 0.22f, edgeX + dir * depth, cy)
        path.cubicTo(edgeX + dir * depth, cy + len * 0.22f, edgeX, cy + len * 0.30f, edgeX, cy + len / 2f)
        path.close()
        p.style = Paint.Style.FILL
        p.color = Color.BLACK
        p.alpha = dimAlpha
        c.drawPath(path, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = 1.6f * d
        p.color = Ui.ACCENT
        p.alpha = dimAlpha
        c.drawPath(path, p)
        c.restore()

        // bezel
        p.style = Paint.Style.STROKE
        p.strokeWidth = 2f * d
        p.color = 0x70FFFFFF
        c.drawRoundRect(rect, corner, corner, p)

        // punch-hole camera
        p.style = Paint.Style.FILL
        p.color = Color.BLACK
        c.drawCircle(width / 2f, top + 11f * d, 3.2f * d, p)

        // hardware buttons on the chosen edge
        val bt = 3.5f * d
        for (i in 0..2) {
            val y = top + ratios[i] * bodyH
            val half = if (i == 2) bodyH * 0.065f else bodyH * 0.045f
            if (rightEdge) rect.set(right, y - half, right + bt, y + half) else rect.set(left - bt, y - half, left, y + half)
            p.color = if (i == active) Ui.ACCENT else 0xC8FFFFFF.toInt()
            p.alpha = dimAlpha
            c.drawRoundRect(rect, bt / 2f, bt / 2f, p)
        }
        p.alpha = 255
    }
}
