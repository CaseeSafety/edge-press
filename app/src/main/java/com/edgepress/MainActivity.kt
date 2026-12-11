package com.edgepress

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.CheckBox
import android.widget.Switch
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt

class MainActivity : Activity() {

    private val names = arrayOf("Volume Up", "Volume Down", "Power / Assistant")
    private lateinit var seeks: Array<SeekBar>
    private lateinit var labels: Array<TextView>
    private lateinit var status: TextView
    private lateinit var btnService: Button

    private fun progressToRatio(p: Int) = Prefs.MIN_RATIO + p / 1000f
    private fun ratioToProgress(r: Float) = ((r - Prefs.MIN_RATIO) * 1000f).roundToInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        status = findViewById(R.id.textStatus)
        btnService = findViewById(R.id.btnService)
        seeks = arrayOf(
            findViewById<SeekBar>(R.id.seekUp),
            findViewById<SeekBar>(R.id.seekDown),
            findViewById<SeekBar>(R.id.seekPower)
        )
        labels = arrayOf(
            findViewById<TextView>(R.id.labelUp),
            findViewById<TextView>(R.id.labelDown),
            findViewById<TextView>(R.id.labelPower)
        )

        findViewById<Button>(R.id.btnOverlayPerm).setOnClickListener {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        }
        findViewById<Button>(R.id.btnAccessibility).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        btnService.setOnClickListener { toggleService() }

        // Edge toggle
        val group = findViewById<RadioGroup>(R.id.radioEdge)
        group.check(if (Prefs.isRight(this)) R.id.radioRight else R.id.radioLeft)
        group.setOnCheckedChangeListener { _, id ->
            Prefs.setRight(this, id == R.id.radioRight)
            VolumeOverlayService.instance?.reloadPrefs()
        }

        // Sliders with live preview
        seeks.forEachIndexed { i, sb ->
            sb.max = 900
            sb.progress = ratioToProgress(Prefs.getRatio(this, i))
            updateLabel(i)
            sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                    val r = progressToRatio(p)
                    Prefs.setRatio(this@MainActivity, i, r)
                    updateLabel(i)
                    if (fromUser) VolumeOverlayService.instance?.showPreview(i, r)
                }

                override fun onStartTrackingTouch(s: SeekBar) {
                    val svc = VolumeOverlayService.instance
                    if (svc == null) {
                        Toast.makeText(
                            this@MainActivity, "Start the overlay to see the live preview", Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        svc.showPreview(i, progressToRatio(s.progress))
                    }
                }

                override fun onStopTrackingTouch(s: SeekBar) {
                    VolumeOverlayService.instance?.clearPreview()
                }
            })
        }

        // Assistant apps: pick from the installed apps instead of typing package names
        val textAssistants = findViewById<TextView>(R.id.textAssistants)
        textAssistants.text = AppPicker.describe(this, Prefs.getAssistantPackages(this))
        findViewById<Button>(R.id.btnPickAssistants).setOnClickListener {
            AppPicker.show(this, "Assistant apps", Prefs.getAssistantPackages(this)) { chosen ->
                Prefs.setAssistantPackagesRaw(this, chosen.sorted().joinToString(","))
                textAssistants.text = AppPicker.describe(this, chosen)
            }
        }

        // Liquid glass volume HUD
        val switchHud = findViewById<Switch>(R.id.switchHud)
        switchHud.isChecked = Prefs.isHudEnabled(this)
        switchHud.setOnCheckedChangeListener { _, on ->
            Prefs.setHudEnabled(this, on)
            VolumeOverlayService.instance?.reloadPrefs()
        }
        val checkRinger = findViewById<CheckBox>(R.id.checkIdleRinger)
        checkRinger.isChecked = Prefs.isIdleRinger(this)
        checkRinger.setOnCheckedChangeListener { _, on -> Prefs.setIdleRinger(this, on) }

        val checkSnap = findViewById<CheckBox>(R.id.checkSnapshotBlur)
        checkSnap.isChecked = Prefs.isSnapshotBlur(this)
        checkSnap.setOnCheckedChangeListener { _, on -> Prefs.setSnapshotBlur(this, on) }

        val checkHaptic = findViewById<CheckBox>(R.id.checkLimitHaptic)
        checkHaptic.isChecked = Prefs.isLimitHaptic(this)
        checkHaptic.setOnCheckedChangeListener { _, on -> Prefs.setLimitHaptic(this, on) }

        setupDentSliders()

        val textPass = findViewById<TextView>(R.id.textPassthrough)
        textPass.text = AppPicker.describe(this, Prefs.getPassthroughPackages(this))
        findViewById<Button>(R.id.btnPickPassthrough).setOnClickListener {
            AppPicker.show(this, "Keep real volume keys in", Prefs.getPassthroughPackages(this)) { chosen ->
                Prefs.setPassthroughPackagesRaw(this, chosen.sorted().joinToString(","))
                textPass.text = AppPicker.describe(this, chosen)
            }
        }

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    /** Dent thickness (how far it pushes in) and length (how long it is along the edge), live on the real dent. */
    private fun setupDentSliders() {
        val seekT = findViewById<SeekBar>(R.id.seekDentThickness)
        val seekL = findViewById<SeekBar>(R.id.seekDentLength)
        val labelT = findViewById<TextView>(R.id.labelDentThickness)
        val labelL = findViewById<TextView>(R.id.labelDentLength)
        val stepsT = ((Prefs.DENT_THICKNESS_MAX - Prefs.DENT_THICKNESS_MIN) * 2f).roundToInt() // half-dp steps
        val stepsL = ((Prefs.DENT_LENGTH_MAX - Prefs.DENT_LENGTH_MIN) / 5f).roundToInt()       // 5 dp steps
        seekT.max = stepsT
        seekL.max = stepsL
        seekT.progress = ((Prefs.getDentThicknessDp(this) - Prefs.DENT_THICKNESS_MIN) * 2f).roundToInt()
        seekL.progress = ((Prefs.getDentLengthDp(this) - Prefs.DENT_LENGTH_MIN) / 5f).roundToInt()

        fun refreshLabels() {
            labelT.text = "Dent thickness: ${"%.1f".format(Prefs.getDentThicknessDp(this))} dp"
            labelL.text = "Dent length: ${Prefs.getDentLengthDp(this).roundToInt()} dp"
        }
        refreshLabels()

        val listener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                if (s === seekT) Prefs.setDentThicknessDp(this@MainActivity, Prefs.DENT_THICKNESS_MIN + p / 2f)
                else Prefs.setDentLengthDp(this@MainActivity, Prefs.DENT_LENGTH_MIN + p * 5f)
                refreshLabels()
                if (fromUser) {
                    val svc = VolumeOverlayService.instance
                    svc?.previewDentSize()
                    svc?.showPreview(EdgeOverlayView.UP, Prefs.getRatio(this@MainActivity, EdgeOverlayView.UP))
                }
            }

            override fun onStartTrackingTouch(s: SeekBar) {
                if (VolumeOverlayService.instance == null) {
                    Toast.makeText(this@MainActivity, "Start the overlay to see the live preview", Toast.LENGTH_SHORT).show()
                }
            }

            override fun onStopTrackingTouch(s: SeekBar) {
                VolumeOverlayService.instance?.clearPreview()
            }
        }
        seekT.setOnSeekBarChangeListener(listener)
        seekL.setOnSeekBarChangeListener(listener)
    }

    private fun updateLabel(i: Int) {
        val pct = (Prefs.getRatio(this, i) * 100f).roundToInt()
        labels[i].text = "${names[i]}: $pct%"
    }

    private fun toggleService() {
        val intent = Intent(this, VolumeOverlayService::class.java)
        if (VolumeOverlayService.instance != null) {
            stopService(intent)
        } else {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Grant 'Display over other apps' first", Toast.LENGTH_LONG).show()
                return
            }
            startForegroundService(intent)
        }
        Handler(Looper.getMainLooper()).postDelayed({ refreshStatus() }, 400)
    }

    private fun accessibilityEnabled(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val me = ComponentName(this, EdgeAccessibilityService::class.java).flattenToString()
        return enabled.split(':').any { it.equals(me, ignoreCase = true) }
    }

    private fun refreshStatus() {
        val overlayPerm = Settings.canDrawOverlays(this)
        val running = VolumeOverlayService.instance != null
        status.text = "Overlay permission: ${if (overlayPerm) "granted" else "missing"}\n" +
            "Accessibility service: ${if (accessibilityEnabled()) "enabled" else "off"}\n" +
            "Overlay service: ${if (running) "running" else "stopped"}"
        btnService.text = if (running) "Stop overlay service" else "Start overlay service"
    }
}
