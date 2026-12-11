package com.edgepress

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import java.util.Locale

/**
 * Where media audio currently goes, as far as the HUD glyph is concerned. Earbuds and over-ear headphones are told
 * apart by the device's name (there is no API for the form factor): "Galaxy Buds2 Pro" is earbuds, "WH-1000XM5" or
 * "AirPods Max" are headphones, "BYD" or "Geely" is a car. A Bluetooth device that matches none of those gets the
 * plain Bluetooth symbol.
 */
enum class AudioRoute { SPEAKER, EARBUDS, HEADPHONES, CAR, BLUETOOTH }

object AudioRouteDetector {

    private val EARBUD_HINTS = listOf(
        "buds", "pods", "earbud", "earphone", "tws", "wf-", "freebuds", "liberty", "airdots", "ear (",
        "powerbeats", "fit pro", "elite", "neckband", "ep-", "ie "
    )
    private val HEADPHONE_HINTS = listOf(
        "max", "headphone", "wh-", "xm3", "xm4", "xm5", "over-ear", "overear", "studio", "solo", "quietcomfort",
        "qc35", "qc45", "qc ultra", "700", "px7", "px8", "momentum", "arctis", "cloud", "headset", "hd 4", "hd 5"
    )

    /** Short brand names must equal a whole word of the device name ("kia" must not match "Kiana"). */
    private val CAR_WORDS = setOf(
        "byd", "kia", "bmw", "gmc", "gac", "mg", "vw", "nio", "car", "suv", "audi", "ford", "jeep", "benz",
        "opel", "saic", "lynk", "haval", "chery", "omoda", "jaecoo", "xpeng", "zeekr", "denza", "dodge",
        "buick", "lexus", "acura", "volvo", "skoda", "tesla", "mazda", "honda", "isuzu", "toyota", "nissan",
        "subaru", "suzuki", "jetour", "exeed", "hongqi", "changan", "geely", "lincoln", "porsche", "renault",
        "peugeot", "citroen", "infiniti", "cadillac", "chrysler", "mercedes", "hyundai", "genesis",
        "mitsubishi", "chevrolet", "chevy", "volkswagen", "landrover", "lada", "carplay", "androidauto",
        "uconnect", "mbux", "bluelink", "lixiang", "jac", "faw", "baic", "dfsk", "maxus", "wuling", "voyah",
        "avatr", "aito", "cupra", "polestar", "rivian", "carkit"
    )

    @Volatile private var cached = AudioRoute.SPEAKER
    @Volatile private var cachedAt = 0L

    /** Cheap enough for every volume step; the answer is cached for half a second. */
    fun detect(context: Context): AudioRoute {
        val now = System.currentTimeMillis()
        if (now - cachedAt < 500L) return cached
        cachedAt = now
        cached = try {
            compute(context)
        } catch (e: Exception) {
            AudioRoute.SPEAKER
        }
        return cached
    }

    private fun compute(context: Context): AudioRoute {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        for (d in am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            val kind = when (d.type) {
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_HEARING_AID -> Kind.BLUETOOTH
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> Kind.WIRED_HEADPHONES
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_USB_HEADSET -> Kind.WIRED_HEADSET
                else -> if (Build.VERSION.SDK_INT >= 31 && d.type == AudioDeviceInfo.TYPE_BLE_HEADSET) Kind.BLUETOOTH else null
            } ?: continue
            return classify(d.productName?.toString().orEmpty(), kind)
        }
        return AudioRoute.SPEAKER
    }

    private enum class Kind { BLUETOOTH, WIRED_HEADPHONES, WIRED_HEADSET }

    private fun classify(rawName: String, kind: Kind): AudioRoute {
        val name = rawName.lowercase(Locale.ROOT)
        val words = name.split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
        if (words.any { it in CAR_WORDS } || name.contains("my car") || name.contains("car kit")) return AudioRoute.CAR
        val bud = EARBUD_HINTS.any { name.contains(it) }
        val over = HEADPHONE_HINTS.any { name.contains(it) }
        return when {
            name.contains("airpods max") -> AudioRoute.HEADPHONES
            bud -> AudioRoute.EARBUDS
            over -> AudioRoute.HEADPHONES
            kind == Kind.WIRED_HEADPHONES -> AudioRoute.HEADPHONES
            kind == Kind.BLUETOOTH -> AudioRoute.BLUETOOTH // connected, but nothing about the name says what it is
            else -> AudioRoute.EARBUDS // wired headset with a mic
        }
    }
}
