package com.edgepress

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.Outline
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import com.example.liquidglass.LiquidGlassView
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Pick installed apps from a searchable glass sheet. The list is every app that has a launcher icon (the manifest
 * <queries> entry makes them visible). Packages that are in the saved set but not installed here are kept untouched,
 * so a saved default for an app you have not installed is not lost.
 *
 * The sheet is a view added on top of the activity (not a Dialog), so the glass can sample the app behind it.
 */
object AppPicker {

    private class Row(val pkg: String, val label: String, val icon: Drawable?)

    private var sheet: View? = null

    fun isShowing(): Boolean = sheet != null

    /** Closes the sheet if it is open. Returns true if it was. */
    fun dismiss(): Boolean {
        val s = sheet ?: return false
        (s.tag as? () -> Unit)?.invoke()
        return true
    }

    private fun installedLaunchables(context: Context): List<Row> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        val infos = pm.queryIntentActivities(intent, 0)
        val seen = HashSet<String>()
        val rows = ArrayList<Row>()
        for (ri in infos) {
            val pkg = ri.activityInfo.packageName
            if (pkg == context.packageName || !seen.add(pkg)) continue
            rows += Row(pkg, ri.loadLabel(pm).toString(), runCatching { ri.loadIcon(pm) }.getOrNull())
        }
        rows.sortBy { it.label.lowercase(Locale.ROOT) }
        return rows
    }

    /** "Gemini, ChatGPT" for a saved set; falls back to the package name for apps that are not installed. */
    fun describe(context: Context, packages: Set<String>): String {
        if (packages.isEmpty()) return "None selected"
        val pm = context.packageManager
        return packages.sorted().joinToString(", ") { pkg ->
            try {
                @Suppress("DEPRECATION")
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            } catch (e: PackageManager.NameNotFoundException) {
                pkg
            }
        }
    }

    /**
     * Overlapping round icons of the selected apps that are installed (max 4, then "+N"), followed by a chevron.
     * "None" when nothing is installed/selected.
     */
    fun fillTrailing(holder: LinearLayout, packages: Set<String>) {
        val ctx = holder.context
        holder.removeAllViews()
        holder.orientation = LinearLayout.HORIZONTAL
        holder.gravity = Gravity.CENTER_VERTICAL
        val pm = ctx.packageManager
        val icons = packages.sorted().mapNotNull { pkg ->
            runCatching { pm.getApplicationIcon(pkg) }.getOrNull()
        }
        if (icons.isEmpty()) {
            holder.addView(Ui.text(ctx, "None", 15f, Ui.TEXT3, Ui.MEDIUM))
        } else {
            val size = ctx.dp(30)
            icons.take(4).forEachIndexed { i, d ->
                holder.addView(
                    ImageView(ctx).apply {
                        setImageDrawable(d.constantState?.newDrawable()?.mutate() ?: d)
                        outlineProvider = object : ViewOutlineProvider() {
                            override fun getOutline(view: View, outline: Outline) {
                                outline.setOval(0, 0, view.width, view.height)
                            }
                        }
                        clipToOutline = true
                        background = GradientDrawable().apply { setColor(0x33000000) }
                    },
                    LinearLayout.LayoutParams(size, size).apply { if (i > 0) marginStart = -ctx.dp(9) }
                )
            }
            if (icons.size > 4) {
                holder.addView(
                    Ui.text(ctx, "+${icons.size - 4}", 13f, Ui.TEXT2, Ui.MEDIUM),
                    LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = ctx.dp(6) }
                )
            }
        }
        holder.addView(Ui.chevron(ctx))
    }

    fun show(activity: Activity, title: String, current: Set<String>, onDone: (Set<String>) -> Unit) {
        if (sheet != null) return
        // loading ~150 icons is slow enough to hitch the UI thread, so do it off-thread
        Thread {
            val rows = installedLaunchables(activity)
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed && sheet == null) {
                    showSheet(activity, title, rows, current, onDone)
                }
            }
        }.start()
    }

    private class CheckDot(ctx: Context) : View(ctx) {
        var checked = false
            set(v) {
                field = v
                invalidate()
            }
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val path = Path()

        override fun onDraw(c: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val r = min(w, h) / 2f - dpf(1.5f)
            if (checked) {
                p.style = Paint.Style.FILL
                p.color = Ui.ACCENT
                c.drawCircle(w / 2f, h / 2f, r, p)
                p.style = Paint.Style.STROKE
                p.strokeWidth = dpf(2f)
                p.strokeCap = Paint.Cap.ROUND
                p.strokeJoin = Paint.Join.ROUND
                p.color = Color.WHITE
                path.reset()
                path.moveTo(w * 0.29f, h * 0.52f)
                path.lineTo(w * 0.44f, h * 0.67f)
                path.lineTo(w * 0.72f, h * 0.36f)
                c.drawPath(path, p)
            } else {
                p.style = Paint.Style.STROKE
                p.strokeWidth = dpf(1.6f)
                p.color = 0x66FFFFFF
                c.drawCircle(w / 2f, h / 2f, r, p)
            }
        }
    }

    private class Holder(val icon: ImageView, val label: TextView, val dot: CheckDot)

    private fun showSheet(
        activity: Activity, title: String, rows: List<Row>, current: Set<String>, onDone: (Set<String>) -> Unit
    ) {
        val host = activity.findViewById<ViewGroup>(android.R.id.content)
        val appRoot = host.getChildAt(0) // what the glass samples
        val screenH = activity.resources.displayMetrics.heightPixels

        val installed = rows.map { it.pkg }.toSet()
        val kept = current - installed // saved but not installed here: preserved as-is
        val selected = (current intersect installed).toMutableSet()
        var shown: List<Row> = rows

        val sheetRoot = FrameLayout(activity)
        val scrim = View(activity).apply { setBackgroundColor(0x99000000.toInt()) }
        sheetRoot.addView(scrim, FrameLayout.LayoutParams(MATCH, MATCH))

        val panel: LiquidGlassView = Ui.glass(activity, appRoot, 30f).apply {
            blurAmount = 0.6f
            setGlassTint(0xFF0B1020.toInt(), 0.62f)
        }
        val panelLp = FrameLayout.LayoutParams(MATCH, screenH / 2, Gravity.BOTTOM).apply {
            marginStart = activity.dp(10)
            marginEnd = activity.dp(10)
        }
        sheetRoot.addView(panel, panelLp)

        // ---- header ----
        val subtitle = Ui.text(activity, "", 13f, Ui.TEXT2)
        fun updateCount() {
            subtitle.text = if (selected.isEmpty()) "Nothing selected" else "${selected.size} selected"
        }
        updateCount()

        fun close(save: Boolean) {
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(sheetRoot.windowToken, 0)
            sheet = null
            panel.animate().translationY(screenH.toFloat()).setDuration(220)
                .setInterpolator(DecelerateInterpolator()).start()
            scrim.animate().alpha(0f).setDuration(220).withEndAction { host.removeView(sheetRoot) }.start()
            if (save) onDone(selected + kept)
        }

        val cancel = Ui.text(activity, "Cancel", 16f, Ui.TEXT2, Ui.MEDIUM).apply {
            setPadding(activity.dp(18), activity.dp(14), activity.dp(10), activity.dp(14))
            setOnClickListener { close(false) }
        }
        val save = Ui.text(activity, "Save", 16f, Ui.ACCENT, Ui.MEDIUM).apply {
            gravity = Gravity.END
            setPadding(activity.dp(10), activity.dp(14), activity.dp(18), activity.dp(14))
            setOnClickListener { close(true) }
        }
        val titles = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(Ui.text(activity, title, 17f, Ui.TEXT, Ui.MEDIUM))
            addView(subtitle)
        }
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(cancel, LinearLayout.LayoutParams(activity.dp(84), WRAP))
            addView(titles, LinearLayout.LayoutParams(0, WRAP, 1f))
            addView(save, LinearLayout.LayoutParams(activity.dp(84), WRAP))
        }
        val grabber = View(activity).apply {
            background = GradientDrawable().apply {
                setColor(0x55FFFFFF)
                cornerRadius = activity.dpf(2f)
            }
        }

        // ---- list ----
        val adapter = object : BaseAdapter() {
            override fun getCount() = shown.size
            override fun getItem(position: Int) = shown[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = shown[position]
                val v = convertView ?: LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(activity.dp(20), activity.dp(9), activity.dp(20), activity.dp(9))
                    val ic = ImageView(activity)
                    val lb = Ui.text(activity, "", 16f, Ui.TEXT).apply { maxLines = 1 }
                    val dot = CheckDot(activity)
                    addView(ic, LinearLayout.LayoutParams(activity.dp(40), activity.dp(40)))
                    addView(lb, LinearLayout.LayoutParams(0, WRAP, 1f).apply {
                        marginStart = activity.dp(14)
                        marginEnd = activity.dp(10)
                    })
                    addView(dot, LinearLayout.LayoutParams(activity.dp(24), activity.dp(24)))
                    tag = Holder(ic, lb, dot)
                }
                val h = v.tag as Holder
                h.icon.setImageDrawable(row.icon)
                h.label.text = row.label
                h.dot.checked = row.pkg in selected
                return v
            }
        }
        val list = ListView(activity).apply {
            this.adapter = adapter
            divider = null
            dividerHeight = 0
            selector = ColorDrawable(0x14FFFFFF)
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setOnItemClickListener { _, _, position, _ ->
                val pkg = shown[position].pkg
                if (!selected.add(pkg)) selected.remove(pkg)
                updateCount()
                adapter.notifyDataSetChanged()
            }
        }

        val search = EditText(activity).apply {
            hint = "Search apps"
            setHintTextColor(Ui.TEXT3)
            setTextColor(Ui.TEXT)
            textSize = 16f
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_DONE
            background = GradientDrawable().apply {
                setColor(Ui.FILL)
                cornerRadius = activity.dpf(16f)
            }
            setPadding(activity.dp(16), activity.dp(11), activity.dp(16), activity.dp(11))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val q = s?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
                    shown = if (q.isEmpty()) rows else rows.filter {
                        it.label.lowercase(Locale.ROOT).contains(q) || it.pkg.lowercase(Locale.ROOT).contains(q)
                    }
                    adapter.notifyDataSetChanged()
                }
            })
        }

        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(grabber, LinearLayout.LayoutParams(activity.dp(38), activity.dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = activity.dp(8)
            })
            addView(header, LinearLayout.LayoutParams(MATCH, WRAP))
            addView(search, LinearLayout.LayoutParams(MATCH, WRAP).apply {
                setMargins(activity.dp(16), activity.dp(2), activity.dp(16), activity.dp(8))
            })
            addView(list, LinearLayout.LayoutParams(MATCH, 0, 1f).apply { bottomMargin = activity.dp(8) })
        }
        panel.addView(col, FrameLayout.LayoutParams(MATCH, MATCH))

        scrim.setOnClickListener { close(false) }
        sheetRoot.tag = { close(false) }

        // keep above the nav bar / keyboard and below the status bar
        sheetRoot.onInsets { p ->
            val bottom = max(p.bottom, p.ime)
            panelLp.bottomMargin = bottom + activity.dp(10)
            val avail = screenH - p.top - activity.dp(24) - panelLp.bottomMargin
            panelLp.height = min((screenH * 0.82f).toInt(), avail)
            panel.layoutParams = panelLp
        }

        host.addView(sheetRoot, FrameLayout.LayoutParams(MATCH, MATCH))
        sheet = sheetRoot

        panel.translationY = screenH.toFloat()
        panel.animate().translationY(0f).setDuration(280).setInterpolator(DecelerateInterpolator()).start()
        scrim.alpha = 0f
        scrim.animate().alpha(1f).setDuration(220).start()
    }
}
