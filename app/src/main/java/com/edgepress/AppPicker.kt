package com.edgepress

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.util.Locale

/**
 * Pick installed apps from a searchable list instead of typing package names. The list is every app that has a
 * launcher icon (the manifest <queries> entry makes them visible). Packages that are in the saved set but not
 * installed here are kept untouched, so a saved default for an app you have not installed is not lost.
 */
object AppPicker {

    private class Row(val pkg: String, val label: String, val icon: Drawable?)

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

    fun show(activity: Activity, title: String, current: Set<String>, onDone: (Set<String>) -> Unit) {
        // loading ~150 icons is slow enough to hitch the UI thread, so do it off-thread
        Thread {
            val rows = installedLaunchables(activity)
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed) showDialog(activity, title, rows, current, onDone)
            }
        }.start()
    }

    private fun showDialog(
        activity: Activity, title: String, rows: List<Row>, current: Set<String>, onDone: (Set<String>) -> Unit
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val installed = rows.map { it.pkg }.toSet()
        val kept = current - installed          // saved but not installed here: preserved as-is
        val selected = (current intersect installed).toMutableSet()
        var shown: List<Row> = rows

        val adapter = object : BaseAdapter() {
            override fun getCount() = shown.size
            override fun getItem(position: Int) = shown[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = shown[position]
                val v = convertView ?: LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(16), dp(8), dp(16), dp(8))
                    addView(ImageView(activity).apply { id = 1 }, LinearLayout.LayoutParams(dp(40), dp(40)))
                    addView(
                        TextView(activity).apply { id = 2; textSize = 16f },
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginStart = dp(14)
                            marginEnd = dp(8)
                        }
                    )
                    addView(CheckBox(activity).apply { id = 3; isClickable = false; isFocusable = false })
                }
                v.findViewById<ImageView>(1).setImageDrawable(row.icon)
                v.findViewById<TextView>(2).text = row.label
                v.findViewById<CheckBox>(3).isChecked = row.pkg in selected
                return v
            }
        }

        val list = ListView(activity).apply {
            this.adapter = adapter
            setOnItemClickListener { _, _, position, _ ->
                val pkg = shown[position].pkg
                if (!selected.add(pkg)) selected.remove(pkg)
                adapter.notifyDataSetChanged()
            }
        }
        val search = EditText(activity).apply {
            hint = "Search apps"
            setSingleLine()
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
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(search, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }

        AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(root)
            .setPositiveButton("Save") { _, _ -> onDone(selected + kept) }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
