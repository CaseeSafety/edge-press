# EdgePress

Inward press-in edge effect for hardware buttons, drawn on a pass-through overlay.

## App UI
Liquid Glass (dark aurora backdrop, glass cards, glass tab bar). Two tabs:
- **EdgePress**: live phone preview, effect on/off, button edge (left/right), per-button position, dent thickness and width, assistant apps, status.
- **Volume**: glass volume slider on/off, idle target (media/ringer), limit haptics, blur mode, pass-through apps.

## Setup
1. Open in Android Studio (it will generate the Gradle wrapper), build, install.
2. First launch walks you through every required permission (display over other apps, accessibility service, notifications). The tabs stay locked until they are all in place, and the flow comes back if one is later revoked.
3. EdgePress starts its overlay service automatically once setup is done.
4. In the EdgePress tab, drag the position sliders until the preview and the real dent line up with the physical buttons.

## How each button is detected
- **Volume Up/Down**: AccessibilityService key filtering (`flagRequestFilterKeyEvents`). Keys are never consumed. Dent holds from ACTION_DOWN to ACTION_UP.
- **Power / assistant**: Android does not deliver KEYCODE_POWER to third-party apps. EdgePress watches for the assistant window instead (`typeWindowStateChanged`, plus `typeWindowsChanged` to detect it closing). The dent appears when the assistant window shows up (a few hundred ms after the hold registers, not at the instant of the press) and releases when it goes away.

## Any assistant works
Power-hold opens whatever is set as the default digital assistant (Settings > Apps > Default apps > Digital assistant app). Add that app's package name in the **Assistant package names** box.

## Finding your assistant's package/class
```
adb logcat -s EdgePressA11y
```
Hold power, then read the `WINDOW_STATE pkg=... class=...` and `WINDOWS:` lines. Put the `pkg` value into the app's package list. Set `LOG_EVENTS = false` in `EdgeAccessibilityService.kt` when done.

Gotchas:
- If the assistant is the Google app, the same package also fires when you open the Google app normally, so the dent will show then too.
- Package defaults in `Prefs.kt` are guesses; verify them on your device.
- `canRetrieveWindowContent` is only used to list windows for close detection. If you drop `typeWindowsChanged` and the flag, closing is detected only when another app's window takes over.

## Overlay z-order
`TYPE_APPLICATION_OVERLAY` draws above normal apps and typically above assistant sheets, but sits below the status bar, keyguard and some system dialogs, and OEMs differ. If the dent is hidden behind your assistant, that is the cause; check with the logcat window dump.

## Liquid glass volume HUD
Volume keys are consumed by the accessibility service (so One UI's panel never opens) and adjusted silently through `AudioManager`; the pill appears on the same edge as the dent and is pushed in by the same springs. Touching the pill takes the same press path.

- **Settings**: HUD switch, idle target (media / ringer) and a pass-through app list (camera shutter etc.) are in the app. The default camera app is always passed through.
- **Passed through untouched**: HUD off, overlay service stopped, screen off, lock screen, ringing call, listed apps.
- **Rendering**: Liquid-Glass-Android lens (refraction, dispersion, specular rim) on API 33+, native window blur (`Window.setBackgroundBlurRadius`) behind it, frosted glass body. Below API 33 a hand-drawn rim is used.
- **Lifetime**: window, glass view, shader, blur listener and receiver exist only while the HUD is visible.
- Build needs JitPack (added in `settings.gradle.kts`). Kotlin is 2.0.21 to match the library.
- **Real blur**: on first appearance the accessibility service takes one screenshot (`canTakeScreenshot`, API 30+) and the lens blurs and refracts a crop of it. If that fails or times out (170 ms), native window blur is used instead. After updating, toggle the accessibility service off and on once so Android grants the new screenshot capability.
- **Hold**: from the second repeat step the pill collapses to the thin line and animations run faster; a tap or touch expands it again.
- **Pitch-black dent**: while the accessibility service is connected, the dent is hosted in a trusted `TYPE_ACCESSIBILITY_OVERLAY` window (untrusted app overlays can be composited translucent on Android 12+). Without the service it falls back to the app overlay.
- **Blur mode**: live system window blur when the device reports support, otherwise (or via the checkbox) a one-shot screen snapshot. `adb logcat -s EdgePressHud` prints which one is used.

### HUD blur on One UI
One UI does not support cross-window blur for apps, so the HUD blurs a screenshot instead: one full-display capture
when it appears, then (Android 14+) a capture of the foreground app window only, about 3 times a second while the HUD is
visible. The window-only capture never contains the HUD, so there is no feedback. Touching the pill changes the volume
but does not push the dent; only the hardware keys do.

### Settings added later
- Vibrate at minimum / maximum volume (checkbox, on by default).
- Edge dent thickness and length sliders (live on the real dent).
- Assistant and pass-through apps are chosen from a searchable list of installed apps instead of typing package names.

### Sideways (landscape)
The edge dent is drawn in the phone's natural frame and carried onto the screen by the display rotation, so in landscape
it appears on the top or bottom edge where the physical buttons are. The HUD becomes the slim horizontal slider
(the vertical mini pill turned 90 degrees, filling left to right) on that same edge, and is pushed away from the dent.
