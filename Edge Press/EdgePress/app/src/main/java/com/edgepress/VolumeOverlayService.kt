package com.edgepress

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.Toast

/**
 * Owns the fullscreen pass-through overlay. The accessibility service and MainActivity
 * live in the same process and talk to this service through [instance].
 */
class VolumeOverlayService : Service() {

    companion object {
        @Volatile
        var instance: VolumeOverlayService? = null
            private set

        private const val CHANNEL_ID = "edgepress_overlay"
        private const val NOTIF_ID = 1
    }

    private var wm: WindowManager? = null
    private var overlay: EdgeOverlayView? = null
    private var controller: VolumeController? = null
    private var hud: VolumeHudHost? = null
    private var screenReceiverRegistered = false
    private var overlayWm: WindowManager? = null
    private var overlayOnA11y = false

    // Screen off with a key down never delivers the ACTION_UP: let go of everything ourselves.
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            onVolumeKeysReleased()
            overlay?.releaseAll()
            hud?.destroy()
        }
    }

    private val hudCallbacks = object : VolumeHudHost.Callbacks {
        override fun onHudScrub(fraction: Float) {
            controller?.setFraction(fraction)
        }

        override fun onExternalVolumeChange() {
            controller?.refresh()
        }

        override fun isBusy(): Boolean = controller?.isHolding == true

        override fun holdSteps(): Int = if (controller?.isHolding == true) controller?.holdSteps ?: 0 else 0
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startAsForeground()

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Grant 'Display over other apps' first", Toast.LENGTH_LONG).show()
            stopSelf()
            return
        }

        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val view = EdgeOverlayView(this)
        view.setDentSize(Prefs.getDentThicknessDp(this), Prefs.getDentLengthDp(this))
        overlay = view
        attachOverlay(view)

        val ctl = VolumeController(this)
        val host = VolumeHudHost(this, view, hudCallbacks)
        ctl.listener = VolumeController.Listener { s, src -> hud?.onState(s, src) }
        controller = ctl
        hud = host
        // The dent springs are the single source of truth for the coupled push
        view.depthListener = EdgeOverlayView.DepthListener { i, d -> hud?.setEdgeDepth(i, d) }

        registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
        screenReceiverRegistered = true

        reloadPrefs()
        instance = this
    }

    /**
     * The dent lives in an accessibility overlay window whenever the accessibility service is connected.
     * Ordinary app overlays are untrusted: Android 12+ treats them as potentially obscuring and caps how opaque
     * they may be, which turns pure black into a translucent grey over bright content. Accessibility overlays
     * are trusted, so #000000 stays #000000. Without the service we fall back to the plain app overlay.
     */
    private fun attachOverlay(view: EdgeOverlayView) {
        val a11y = EdgeAccessibilityService.instance
        val manager = (a11y?.getSystemService(WINDOW_SERVICE) ?: getSystemService(WINDOW_SERVICE)) as WindowManager
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            if (a11y != null) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            alpha = 1f
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        manager.addView(view, lp)
        overlayWm = manager
        overlayOnA11y = a11y != null
    }

    private fun detachOverlay() {
        val v = overlay
        if (v != null) overlayWm?.let { runCatching { it.removeView(v) } }
        overlayWm = null
    }

    /** Called by the accessibility service when it connects / disconnects: move the dent to the right window type. */
    fun rehostOverlay() {
        val v = overlay ?: return
        if ((EdgeAccessibilityService.instance != null) == overlayOnA11y) return
        detachOverlay()
        runCatching { attachOverlay(v) }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Rotation / density / display changes: the full-screen overlay resizes itself (MATCH_PARENT);
        // the HUD window is rebuilt from fresh metrics on its next appearance.
        hud?.onConfigurationChanged()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        instance = null
        if (screenReceiverRegistered) {
            screenReceiverRegistered = false
            runCatching { unregisterReceiver(screenOffReceiver) }
        }
        controller?.release()
        controller = null
        hud?.destroy()
        hud = null
        overlay?.depthListener = null
        detachOverlay()
        overlay = null
        super.onDestroy()
    }

    private fun startAsForeground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "EdgePress overlay", NotificationManager.IMPORTANCE_MIN)
        )
        val n = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("EdgePress is running")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    // ---- API used by the accessibility service and MainActivity (main thread) ----

    fun reloadPrefs() {
        val v = overlay ?: return
        v.rightEdge = Prefs.isRight(this)
        for (i in 0..2) v.setRatio(i, Prefs.getRatio(this, i))
        v.setDentSize(Prefs.getDentThicknessDp(this), Prefs.getDentLengthDp(this))
        hud?.onPrefsChanged()
    }

    /** Settings sliders: resize the dent live (the HUD is left alone) and show it. */
    fun previewDentSize() {
        overlay?.setDentSize(Prefs.getDentThicknessDp(this), Prefs.getDentLengthDp(this))
        hud?.onPrefsChanged() // rebuilt with the new crest depth on its next appearance
    }

    // ---- volume HUD (called by EdgeAccessibilityService on the main thread) ----

    /** True when the accessibility service may consume volume keys: HUD enabled, overlay allowed, wired up. */
    fun isHudActive(): Boolean =
        controller != null && hud != null && Prefs.isHudEnabled(this) && Settings.canDrawOverlays(this)

    /** A volume key was consumed: dent in, HUD appears, silent stream adjustment starts (with hold repeat). */
    fun onVolumeKeyDown(direction: Int, index: Int) {
        press(index)
        controller?.startHold(direction)
    }

    fun onVolumeKeyUp(index: Int) {
        controller?.stopHold()
        release(index)
        hud?.onKeysReleased()
    }

    /** One of two held keys was released; keep repeating for the other. */
    fun resumeVolumeHold(direction: Int) {
        controller?.resumeHold(direction)
    }

    fun onVolumeKeysReleased() {
        controller?.stopHold()
    }

    fun press(i: Int) {
        // Edge effect switched off in the app: keys still work, the dent just never plays.
        if (!Prefs.isEdgeEnabled(this)) return
        overlay?.setButtonPressed(i, true)
    }

    fun release(i: Int) {
        overlay?.setButtonPressed(i, false)
    }

    fun showPreview(i: Int, ratio: Float) {
        overlay?.apply {
            setRatio(i, ratio)
            setPreview(i, ratio)
        }
    }

    fun clearPreview() {
        overlay?.clearPreview()
    }
}
