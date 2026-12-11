package com.edgepress

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.example.liquidglass.LiquidGlassView

/** What EdgePress needs before it can run, and whether each piece is in place. */
object Setup {
    enum class Step { OVERLAY, ACCESSIBILITY, NOTIFICATIONS }

    fun steps(): List<Step> =
        if (Build.VERSION.SDK_INT >= 33) listOf(Step.OVERLAY, Step.ACCESSIBILITY, Step.NOTIFICATIONS)
        else listOf(Step.OVERLAY, Step.ACCESSIBILITY)

    fun overlayGranted(c: Context) = Settings.canDrawOverlays(c)

    fun accessibilityEnabled(c: Context): Boolean {
        if (EdgeAccessibilityService.instance != null) return true
        val enabled = Settings.Secure.getString(c.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            ?: return false
        val me = ComponentName(c, EdgeAccessibilityService::class.java)
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
    }

    fun notificationsGranted(c: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            c.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /** Notifications are the one soft requirement: the service runs without them, so the person may skip. */
    fun isDone(c: Context, s: Step): Boolean = when (s) {
        Step.OVERLAY -> overlayGranted(c)
        Step.ACCESSIBILITY -> accessibilityEnabled(c)
        Step.NOTIFICATIONS -> notificationsGranted(c) || Prefs.isNotifSkipped(c)
    }

    fun missing(c: Context): List<Step> = steps().filter { !isDone(c, it) }
}

/**
 * Full-screen, one-thing-at-a-time setup. It is a plain overlay in the activity: the aurora backdrop shows through
 * and the icon disc, hint card and button are real glass.
 */
class SetupView(ctx: Context, private val backdrop: View) : LinearLayout(ctx) {

    class Spec(
        val key: String,
        val icon: Int,
        val title: String,
        val body: String,
        val primary: String,
        val secondary: String? = null,
        val hint: String? = null,
        /** index of the current step, or -1 for no progress bar */
        val current: Int = -1,
        val total: Int = 0,
        val allDone: Boolean = false,
        val onPrimary: () -> Unit,
        val onSecondary: (() -> Unit)? = null
    )

    private val progress = LinearLayout(ctx).apply { orientation = HORIZONTAL }
    private val disc: LiquidGlassView = Ui.glass(ctx, backdrop, 999f)
    private val icon = ImageView(ctx)
    private val title = Ui.text(ctx, "", 30f, Ui.TEXT, Ui.MEDIUM).apply { gravity = Gravity.CENTER }
    private val body = Ui.text(ctx, "", 16f, Ui.TEXT2).apply {
        gravity = Gravity.CENTER
        setLineSpacing(ctx.dpf(3f), 1f)
    }
    private val hintCard = Ui.card(ctx, backdrop, 20f)
    private val hintText = Ui.text(ctx, "", 14f, Ui.TEXT2).apply { setLineSpacing(ctx.dpf(2f), 1f) }
    private val center = LinearLayout(ctx)
    private val primary = Ui.glassButton(ctx, backdrop, "")
    private val secondary = Ui.text(ctx, "", 16f, Ui.TEXT2, Ui.MEDIUM).apply {
        gravity = Gravity.CENTER
        background = Ui.pressBg()
    }

    private var lastKey: String? = null

    init {
        orientation = VERTICAL

        addView(progress, LayoutParams(MATCH, ctx.dp(4)).apply {
            setMargins(ctx.dp(28), ctx.dp(18), ctx.dp(28), 0)
        })

        center.orientation = VERTICAL
        center.gravity = Gravity.CENTER_HORIZONTAL
        center.setPadding(ctx.dp(32), ctx.dp(24), ctx.dp(32), ctx.dp(24))

        disc.addView(icon, FrameLayout.LayoutParams(ctx.dp(48), ctx.dp(48), Gravity.CENTER))
        center.addView(disc, LayoutParams(ctx.dp(116), ctx.dp(116)))
        center.addView(title, LayoutParams(MATCH, WRAP).apply { topMargin = ctx.dp(30) })
        center.addView(body, LayoutParams(MATCH, WRAP).apply { topMargin = ctx.dp(12) })

        hintText.setPadding(ctx.dp(16), ctx.dp(14), ctx.dp(16), ctx.dp(14))
        hintCard.body.addView(hintText)
        center.addView(hintCard.glass, LayoutParams(MATCH, WRAP).apply { topMargin = ctx.dp(24) })

        val scroll = ScrollView(ctx).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            addView(center, FrameLayout.LayoutParams(MATCH, MATCH))
        }
        center.gravity = Gravity.CENTER
        addView(scroll, LayoutParams(MATCH, 0, 1f))

        addView(primary, LayoutParams(MATCH, ctx.dp(58)).apply {
            setMargins(ctx.dp(24), ctx.dp(8), ctx.dp(24), 0)
        })
        addView(secondary, LayoutParams(MATCH, ctx.dp(52)).apply {
            setMargins(ctx.dp(24), ctx.dp(6), ctx.dp(24), ctx.dp(10))
        })
    }

    /** Keeps system bars clear. */
    fun applyPad(p: Pad) = setPadding(p.left, p.top, p.right, p.bottom)

    fun bind(s: Spec) {
        // progress segments
        progress.removeAllViews()
        if (s.current >= 0 || s.allDone) {
            for (i in 0 until s.total) {
                val color = when {
                    s.allDone || i < s.current -> Ui.GREEN
                    i == s.current -> Ui.ACCENT
                    else -> 0x2EFFFFFF
                }
                progress.addView(
                    View(context).apply {
                        background = GradientDrawable().apply {
                            setColor(color)
                            cornerRadius = dpf(2f)
                        }
                    },
                    LayoutParams(0, MATCH, 1f).apply { if (i > 0) marginStart = dp(6) }
                )
            }
            progress.visibility = View.VISIBLE
        } else {
            progress.visibility = View.INVISIBLE
        }

        icon.setImageResource(s.icon)
        icon.imageTintList = ColorStateList.valueOf(if (s.allDone) Ui.GREEN else Color.WHITE)
        disc.setGlassTint(if (s.allDone) Ui.GREEN else Ui.ACCENT, 0.30f)
        title.text = s.title
        body.text = s.body

        hintCard.glass.visibility = if (s.hint == null) View.GONE else View.VISIBLE
        hintText.text = s.hint ?: ""

        primary.text = s.primary
        primary.setOnClickListener { s.onPrimary() }

        if (s.secondary == null) {
            secondary.visibility = View.INVISIBLE
            secondary.setOnClickListener(null)
        } else {
            secondary.visibility = View.VISIBLE
            secondary.text = s.secondary
            secondary.setOnClickListener { s.onSecondary?.invoke() }
        }

        // Small entrance when the screen changes (not on every refresh of the same step).
        // Only text fades; the glass pieces just settle, so their backdrop sampling is never inside a faded layer.
        if (s.key != lastKey) {
            lastKey = s.key
            for (v in listOf<TextView>(title, body)) {
                v.alpha = 0f
                v.translationY = dpf(10f)
                v.animate().alpha(1f).translationY(0f).setDuration(260).start()
            }
            disc.scaleX = 0.88f
            disc.scaleY = 0.88f
            disc.animate().scaleX(1f).scaleY(1f).setDuration(320).start()
        }
    }
}
