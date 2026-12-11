package com.edgepress

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.example.liquidglass.LiquidGlassTabBar
import kotlin.math.roundToInt

/**
 * Two tabs on a glass tab bar:  EdgePress (the dent) and Volume (the glass volume slider).
 * Nothing is reachable until [Setup] says every required permission is in place; whenever one is revoked the
 * setup flow comes back at the missing step.
 */
class MainActivity : Activity() {

    private lateinit var bg: AuroraBackground
    private lateinit var content: FrameLayout
    private lateinit var tabBar: LiquidGlassTabBar
    private lateinit var setupView: SetupView
    private lateinit var edgePage: ScrollView
    private lateinit var volumePage: ScrollView

    // edge page
    private lateinit var preview: PhonePreviewView
    private lateinit var edgeToggle: ToggleView
    private lateinit var assistantHolder: LinearLayout
    private val edgeDim = ArrayList<View>()
    private var activeButton = EdgeOverlayView.UP

    // volume page
    private lateinit var hudToggle: ToggleView
    private lateinit var passHolder: LinearLayout
    private val hudDim = ArrayList<View>()

    // status rows
    private val statusValues = ArrayList<TextView>()

    private var page = 0
    private var inMain = false
    private var welcomeDismissed = false
    private val handler = Handler(Looper.getMainLooper())

    // ------------------------------------------------------------------------------------------------
    // lifecycle
    // ------------------------------------------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        goEdgeToEdge()
        buildUi()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun onBackPressed() {
        if (AppPicker.dismiss()) return
        super.onBackPressed()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refresh()
    }

    @Suppress("DEPRECATION")
    private fun goEdgeToEdge() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
        } else {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
    }

    // ------------------------------------------------------------------------------------------------
    // state machine: setup <-> main
    // ------------------------------------------------------------------------------------------------

    private fun refresh() {
        val missing = Setup.missing(this)
        when {
            missing.isNotEmpty() -> {
                if (!Prefs.isSetupDone(this) && !welcomeDismissed) showWelcome() else showStep(missing.first())
            }
            !Prefs.isSetupDone(this) -> showAllSet()
            else -> enterMain()
        }
        if (inMain) refreshStatus()
    }

    private fun enterSetup() {
        inMain = false
        edgePage.visibility = View.GONE
        volumePage.visibility = View.GONE
        tabBar.visibility = View.GONE
        setupView.visibility = View.VISIBLE
    }

    private fun enterMain() {
        if (!inMain) {
            inMain = true
            setupView.visibility = View.GONE
            tabBar.visibility = View.VISIBLE
            showPage(page, animate = false)
        }
        ensureService()
    }

    private fun ensureService() {
        if (VolumeOverlayService.instance == null && Settings.canDrawOverlays(this)) {
            runCatching { startForegroundService(Intent(this, VolumeOverlayService::class.java)) }
        }
    }

    private fun restartService() {
        stopService(Intent(this, VolumeOverlayService::class.java))
        handler.postDelayed({ ensureService() }, 400)
        handler.postDelayed({ refreshStatus() }, 1000)
    }

    // ------------------------------------------------------------------------------------------------
    // setup screens
    // ------------------------------------------------------------------------------------------------

    private fun showWelcome() {
        enterSetup()
        setupView.bind(
            SetupView.Spec(
                key = "welcome",
                icon = R.drawable.ic_tab_edge,
                title = "Welcome to EdgePress",
                body = "Your phone's buttons, made visible: an edge dent when you press them and a glass volume slider.\n\n" +
                    "First, a minute of setup so Android lets EdgePress do its job.",
                primary = "Get started",
                onPrimary = {
                    welcomeDismissed = true
                    refresh()
                }
            )
        )
    }

    private fun showStep(step: Setup.Step) {
        enterSetup()
        val all = Setup.steps()
        val spec = when (step) {
            Setup.Step.OVERLAY -> SetupView.Spec(
                key = "overlay",
                icon = R.drawable.ic_step_overlay,
                title = "Draw over other apps",
                body = "EdgePress paints the dent and the volume slider on top of whatever you're doing. " +
                    "Android needs your OK for that.",
                primary = "Open settings",
                hint = "Find EdgePress in the list and switch on \u201CAllow display over other apps\u201D, then come back.",
                current = all.indexOf(step), total = all.size,
                onPrimary = {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                }
            )
            Setup.Step.ACCESSIBILITY -> SetupView.Spec(
                key = "access",
                icon = R.drawable.ic_step_access,
                title = "Turn on the accessibility service",
                body = "EdgePress uses it to catch volume-key presses, notice when your assistant opens and blur " +
                    "the screen behind the volume slider. Nothing leaves your phone.",
                primary = "Open accessibility settings",
                secondary = "Switch greyed out? Open app info",
                hint = "Under Installed apps, tap EdgePress and switch it on. If the switch is greyed out: app info, " +
                    "\u22EE menu, \u201CAllow restricted settings\u201D, then try again.",
                current = all.indexOf(step), total = all.size,
                onPrimary = { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                onSecondary = {
                    startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                    )
                }
            )
            Setup.Step.NOTIFICATIONS -> SetupView.Spec(
                key = "notif",
                icon = R.drawable.ic_step_notif,
                title = "Allow notifications",
                body = "EdgePress runs as a foreground service, which shows one quiet notification. " +
                    "Allow it so Android doesn't hide the service from you.",
                primary = "Allow notifications",
                secondary = "Skip for now",
                current = all.indexOf(step), total = all.size,
                onPrimary = { askNotifications() },
                onSecondary = {
                    Prefs.setNotifSkipped(this, true)
                    refresh()
                }
            )
        }
        setupView.bind(spec)
    }

    private fun showAllSet() {
        enterSetup()
        val all = Setup.steps()
        setupView.bind(
            SetupView.Spec(
                key = "done",
                icon = R.drawable.ic_step_check,
                title = "You're all set",
                body = "EdgePress is ready. Press a volume key to see it, then tune everything in the app.",
                primary = "Start EdgePress",
                current = -1, total = all.size, allDone = true,
                onPrimary = {
                    Prefs.setSetupDone(this, true)
                    refresh()
                }
            )
        )
    }

    private fun askNotifications() {
        if (Build.VERSION.SDK_INT < 33) return
        if (!Prefs.wasNotifAsked(this) || shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
            Prefs.setNotifAsked(this, true)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        } else {
            // Android no longer shows the prompt: send them to the app's notification settings instead.
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            )
        }
    }

    // ------------------------------------------------------------------------------------------------
    // shell
    // ------------------------------------------------------------------------------------------------

    private fun buildUi() {
        val root = FrameLayout(this)
        root.setBackgroundColor(Ui.BG)

        bg = AuroraBackground(this)
        content = FrameLayout(this)
        content.addView(bg, FrameLayout.LayoutParams(MATCH, MATCH))

        edgePage = buildEdgePage()
        volumePage = buildVolumePage()
        content.addView(edgePage, FrameLayout.LayoutParams(MATCH, MATCH))
        content.addView(volumePage, FrameLayout.LayoutParams(MATCH, MATCH))
        edgePage.visibility = View.GONE
        volumePage.visibility = View.GONE
        root.addView(content, FrameLayout.LayoutParams(MATCH, MATCH))

        tabBar = LiquidGlassTabBar(this).apply {
            backdropSource = content // the pages scroll underneath it
            enableDynamicBackground = true
            selectedTintColor = Ui.ACCENT
            setTabs(
                listOf(
                    LiquidGlassTabBar.TabItem("EdgePress", getDrawable(R.drawable.ic_tab_edge)),
                    LiquidGlassTabBar.TabItem("Volume", getDrawable(R.drawable.ic_tab_volume))
                )
            )
            onTabSelected = { showPage(it, animate = true) }
        }
        val tabLp = FrameLayout.LayoutParams(dp(264), WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        tabLp.bottomMargin = dp(16)
        root.addView(tabBar, tabLp)
        tabBar.onInsets { p ->
            tabLp.bottomMargin = p.bottom + dp(12)
            tabBar.layoutParams = tabLp
        }
        tabBar.visibility = View.GONE

        setupView = SetupView(this, bg)
        setupView.onInsets { setupView.applyPad(it) }
        setupView.visibility = View.GONE
        root.addView(setupView, FrameLayout.LayoutParams(MATCH, MATCH))

        setContentView(root)
    }

    private fun showPage(i: Int, animate: Boolean) {
        val prev = page
        page = i
        val show = if (i == 0) edgePage else volumePage
        val hide = if (i == 0) volumePage else edgePage
        hide.animate().cancel()
        hide.visibility = View.GONE
        hide.translationX = 0f
        show.visibility = View.VISIBLE
        show.animate().cancel()
        if (animate && prev != i) {
            // translation only: fading a parent of glass would push its backdrop sampling into an offscreen layer
            show.translationX = dpf(if (i > prev) 36f else -36f)
            show.animate().translationX(0f).setDuration(260).setInterpolator(DecelerateInterpolator()).start()
        } else {
            show.translationX = 0f
        }
        if (tabBar.selectedIndex != i) tabBar.selectedIndex = i
    }

    private fun newPage(title: String, subtitle: String): Pair<ScrollView, LinearLayout> {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(130))
            addView(Ui.text(this@MainActivity, title, 34f, Ui.TEXT, Ui.MEDIUM))
            addView(
                Ui.text(this@MainActivity, subtitle, 15f, Ui.TEXT2),
                LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = dp(4) }
            )
        }
        val sv = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            addView(col, FrameLayout.LayoutParams(MATCH, WRAP))
        }
        sv.onInsets { p ->
            sv.setPadding(p.left, p.top, p.right, 0)
            col.setPadding(dp(20), dp(18), dp(20), p.bottom + dp(110))
        }
        return sv to col
    }

    private fun addCard(col: LinearLayout, build: (LinearLayout) -> Unit): Ui.Card {
        val c = Ui.card(this, bg)
        col.addView(c.glass, LinearLayout.LayoutParams(MATCH, WRAP))
        build(c.body)
        return c
    }

    // ------------------------------------------------------------------------------------------------
    // tab 1: EdgePress
    // ------------------------------------------------------------------------------------------------

    private fun buildEdgePage(): ScrollView {
        val (sv, col) = newPage("EdgePress", "Your hardware buttons, pressed into the screen edge.")

        // ---- hero: live preview + master switch ----
        edgeToggle = ToggleView(this)
        preview = PhonePreviewView(this)
        val hero = addCard(col) { b ->
            b.addView(preview, LinearLayout.LayoutParams(MATCH, dp(236)))
            b.addView(Ui.divider(this))
            b.addView(Ui.row(this, "Edge effect", "Dent the edge when a button is pressed", edgeToggle) {
                edgeToggle.toggle()
            })
        }
        (hero.glass.layoutParams as LinearLayout.LayoutParams).topMargin = dp(20)

        edgeToggle.check(Prefs.isEdgeEnabled(this))
        edgeToggle.onChange = { on ->
            Prefs.setEdgeEnabled(this, on)
            applyEdgeEnabled(on)
        }

        // ---- position ----
        col.addView(Ui.sectionLabel(this, "Button position"))
        val names = arrayOf("Volume up", "Volume down", "Power / assistant")
        val seg = SegmentedView(this, listOf("Left", "Right"))
        seg.select(if (Prefs.isRight(this)) 1 else 0)
        seg.onSelect = { idx ->
            Prefs.setRight(this, idx == 1)
            VolumeOverlayService.instance?.reloadPrefs()
            refreshPreview()
        }
        val position = addCard(col) { b ->
            b.addView(Ui.stackedRow(this, "Button edge", "The side of the phone your buttons are on", seg))
            for (i in 0..2) {
                b.addView(Ui.divider(this))
                val sr = Ui.sliderRow(this, names[i])
                bindRatioSlider(i, sr)
                b.addView(sr.root)
            }
        }
        edgeDim += position.body

        // ---- shape ----
        col.addView(Ui.sectionLabel(this, "Shape"))
        val shape = addCard(col) { b ->
            val thick = Ui.sliderRow(this, "Thickness")
            bindThicknessSlider(thick)
            b.addView(thick.root)
            b.addView(Ui.divider(this))
            val width = Ui.sliderRow(this, "Width")
            bindWidthSlider(width)
            b.addView(width.root)
        }
        edgeDim += shape.body
        col.addView(Ui.note(this, "Thickness is how far the edge pushes in. Width is how much of the edge it covers."))

        // ---- power ----
        col.addView(Ui.sectionLabel(this, "Power button"))
        assistantHolder = LinearLayout(this)
        val power = addCard(col) { b ->
            b.addView(
                Ui.row(this, "Assistant apps", "Opening one of these plays the power-button dent", assistantHolder) {
                    AppPicker.show(this, "Assistant apps", Prefs.getAssistantPackages(this)) { chosen ->
                        Prefs.setAssistantPackagesRaw(this, chosen.sorted().joinToString(","))
                        AppPicker.fillTrailing(assistantHolder, chosen)
                    }
                }
            )
        }
        AppPicker.fillTrailing(assistantHolder, Prefs.getAssistantPackages(this))
        edgeDim += power.body
        col.addView(
            Ui.note(
                this,
                "Android doesn't report the power button to apps, so EdgePress plays the dent when one of " +
                    "these assistants appears."
            )
        )

        // ---- status ----
        col.addView(Ui.sectionLabel(this, "Status"))
        addCard(col) { b ->
            statusValues.clear()
            val rows = listOf("Display over other apps", "Accessibility service", "Overlay service")
            rows.forEachIndexed { i, title ->
                if (i > 0) b.addView(Ui.divider(this))
                val v = Ui.text(this, "", 15f, Ui.TEXT2, Ui.MEDIUM)
                statusValues += v
                b.addView(Ui.row(this, title, null, v))
            }
            b.addView(Ui.divider(this))
            b.addView(
                Ui.row(this, "Accessibility settings", "Toggle it off and on if volume keys stop responding", Ui.chevron(this)) {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            )
            b.addView(Ui.divider(this))
            b.addView(
                Ui.row(this, "Restart service", "Reloads the overlay", Ui.chevron(this)) { restartService() }
            )
        }

        applyEdgeEnabled(Prefs.isEdgeEnabled(this))
        refreshPreview()
        return sv
    }

    private fun applyEdgeEnabled(on: Boolean) {
        for (v in edgeDim) Ui.dim(v, on)
        refreshPreview()
    }

    private fun refreshPreview() {
        preview.update(
            Prefs.isRight(this),
            FloatArray(3) { Prefs.getRatio(this, it) },
            Prefs.getDentThicknessDp(this),
            Prefs.getDentLengthDp(this),
            activeButton,
            Prefs.isEdgeEnabled(this)
        )
    }

    private fun bindRatioSlider(i: Int, sr: Ui.SliderRow) {
        val min = Prefs.MIN_RATIO
        val max = Prefs.MAX_RATIO
        fun show(r: Float) {
            sr.value.text = "${(r * 100f).roundToInt()}% from top"
        }
        val r0 = Prefs.getRatio(this, i)
        sr.slider.setValue((r0 - min) / (max - min))
        show(r0)
        sr.slider.onChange = { v, fromUser ->
            val r = min + v * (max - min)
            Prefs.setRatio(this, i, r)
            show(r)
            if (fromUser) {
                activeButton = i
                refreshPreview()
                VolumeOverlayService.instance?.showPreview(i, r)
            }
        }
        sr.slider.onTrack = { down ->
            if (down) {
                activeButton = i
                refreshPreview()
            } else {
                VolumeOverlayService.instance?.clearPreview()
            }
        }
    }

    private fun bindThicknessSlider(sr: Ui.SliderRow) {
        val min = Prefs.DENT_THICKNESS_MIN
        val max = Prefs.DENT_THICKNESS_MAX
        sr.slider.steps = ((max - min) * 2f).roundToInt() // half-dp steps
        fun show(t: Float) {
            sr.value.text = "${"%.1f".format(t)} dp"
        }
        val t0 = Prefs.getDentThicknessDp(this)
        sr.slider.setValue((t0 - min) / (max - min))
        show(t0)
        bindDentSlider(sr, min, max, ::show) { Prefs.setDentThicknessDp(this, it) }
    }

    private fun bindWidthSlider(sr: Ui.SliderRow) {
        val min = Prefs.DENT_LENGTH_MIN
        val max = Prefs.DENT_LENGTH_MAX
        sr.slider.steps = ((max - min) / 5f).roundToInt() // 5 dp steps
        fun show(l: Float) {
            sr.value.text = "${l.roundToInt()} dp"
        }
        val l0 = Prefs.getDentLengthDp(this)
        sr.slider.setValue((l0 - min) / (max - min))
        show(l0)
        bindDentSlider(sr, min, max, ::show) { Prefs.setDentLengthDp(this, it) }
    }

    /** Thickness / width sliders: persist, label, and show the real dent on the first button while dragging. */
    private fun bindDentSlider(
        sr: Ui.SliderRow, min: Float, max: Float, label: (Float) -> Unit, save: (Float) -> Unit
    ) {
        sr.slider.onChange = { v, fromUser ->
            val x = min + v * (max - min)
            save(x)
            label(x)
            refreshPreview()
            if (fromUser) {
                val svc = VolumeOverlayService.instance
                svc?.previewDentSize()
                svc?.showPreview(EdgeOverlayView.UP, Prefs.getRatio(this, EdgeOverlayView.UP))
            }
        }
        sr.slider.onTrack = { down ->
            if (down) {
                activeButton = EdgeOverlayView.UP
                refreshPreview()
            } else {
                VolumeOverlayService.instance?.clearPreview()
            }
        }
    }

    // ------------------------------------------------------------------------------------------------
    // tab 2: Volume
    // ------------------------------------------------------------------------------------------------

    private fun buildVolumePage(): ScrollView {
        val (sv, col) = newPage("Volume", "A glass slider that replaces the system volume panel.")

        // ---- master ----
        hudToggle = ToggleView(this)
        val master = addCard(col) { b ->
            b.addView(Ui.row(this, "Glass volume slider", "Replaces the stock panel when you press a volume key", hudToggle) {
                hudToggle.toggle()
            })
        }
        (master.glass.layoutParams as LinearLayout.LayoutParams).topMargin = dp(20)
        hudToggle.check(Prefs.isHudEnabled(this))
        hudToggle.onChange = { on ->
            Prefs.setHudEnabled(this, on)
            VolumeOverlayService.instance?.reloadPrefs()
            applyHudEnabled(on)
        }

        // ---- behaviour ----
        col.addView(Ui.sectionLabel(this, "Behavior"))
        val idle = SegmentedView(this, listOf("Media", "Ringer"))
        idle.select(if (Prefs.isIdleRinger(this)) 1 else 0)
        idle.onSelect = { Prefs.setIdleRinger(this, it == 1) }
        val haptic = ToggleView(this)
        haptic.check(Prefs.isLimitHaptic(this))
        haptic.onChange = { Prefs.setLimitHaptic(this, it) }
        val behavior = addCard(col) { b ->
            b.addView(
                Ui.stackedRow(this, "When nothing is playing", "Which volume the keys control", idle)
            )
            b.addView(Ui.divider(this))
            b.addView(Ui.row(this, "Haptic at the limits", "Vibrate at minimum and maximum volume", haptic) {
                haptic.toggle()
            })
        }
        hudDim += behavior.body

        // ---- appearance ----
        col.addView(Ui.sectionLabel(this, "Appearance"))
        val blur = SegmentedView(this, listOf("Live", "Snapshot"))
        blur.select(if (Prefs.isSnapshotBlur(this)) 1 else 0)
        blur.onSelect = { Prefs.setSnapshotBlur(this, it == 1) }
        val look = addCard(col) { b ->
            b.addView(
                Ui.stackedRow(this, "Background blur", "Live uses window blur where the phone supports it. Snapshot blurs a screenshot instead.", blur)
            )
        }
        hudDim += look.body
        col.addView(Ui.note(this, "One UI doesn't allow live blur for apps, so it always falls back to a screenshot there."))

        // ---- pass-through ----
        col.addView(Ui.sectionLabel(this, "Keep real volume keys in"))
        passHolder = LinearLayout(this)
        val pass = addCard(col) { b ->
            b.addView(
                Ui.row(this, "Pass-through apps", "Camera shutter, voice recorder and the like", passHolder) {
                    AppPicker.show(this, "Keep real volume keys in", Prefs.getPassthroughPackages(this)) { chosen ->
                        Prefs.setPassthroughPackagesRaw(this, chosen.sorted().joinToString(","))
                        AppPicker.fillTrailing(passHolder, chosen)
                    }
                }
            )
        }
        AppPicker.fillTrailing(passHolder, Prefs.getPassthroughPackages(this))
        hudDim += pass.body
        col.addView(Ui.note(this, "Your default camera app always keeps the real volume keys."))

        applyHudEnabled(Prefs.isHudEnabled(this))
        return sv
    }

    private fun applyHudEnabled(on: Boolean) {
        for (v in hudDim) Ui.dim(v, on)
    }

    // ------------------------------------------------------------------------------------------------
    // status
    // ------------------------------------------------------------------------------------------------

    private fun refreshStatus() {
        if (statusValues.size < 3) return
        fun set(t: TextView, ok: Boolean, good: String, bad: String) {
            t.text = if (ok) good else bad
            t.setTextColor(if (ok) Ui.GREEN else Ui.RED)
        }
        set(statusValues[0], Setup.overlayGranted(this), "Granted", "Missing")
        set(statusValues[1], Setup.accessibilityEnabled(this), "On", "Off")
        set(statusValues[2], VolumeOverlayService.instance != null, "Running", "Stopped")
    }
}
