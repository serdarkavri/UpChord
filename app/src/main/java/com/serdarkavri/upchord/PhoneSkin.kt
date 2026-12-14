package com.serdarkavri.upchord

import android.annotation.SuppressLint
import android.os.Build

/**
 * Which maker's Android this is — One UI, OriginOS, HyperOS — read from the
 * system properties each skin sets. For the log's header, where a fault that
 * only one skin shows is otherwise invisible, and for the few places that
 * have to treat a skin differently (OriginOS's island, see
 * [com.serdarkavri.upchord.ui.island.IslandLiveUpdate]).
 */
object PhoneSkin {
    /** vivo and iQOO phones, whose Android is OriginOS (Funtouch OS before it). */
    val isVivo: Boolean
        get() = Build.MANUFACTURER.equals("vivo", ignoreCase = true) ||
            Build.BRAND.equals("vivo", ignoreCase = true) ||
            Build.BRAND.equals("iqoo", ignoreCase = true)

    /** The skin and its version, or the build's display id where no skin is recognised. */
    fun describe(): String {
        prop("ro.vivo.os.version")?.let { version ->
            val name = prop("ro.vivo.os.name") ?: "OriginOS"
            return "$name $version"
        }
        prop("ro.build.version.oneui")?.toIntOrNull()?.let { code ->
            // 80000 is One UI 8.0, 70100 One UI 7.1.
            return "One UI ${code / 10000}.${code / 100 % 100}"
        }
        prop("ro.mi.os.version.name")?.let { return "HyperOS $it" }
        prop("ro.miui.ui.version.name")?.let { return "MIUI $it" }
        prop("ro.build.version.oplusrom")?.let { return "ColorOS $it" }
        return Build.DISPLAY
    }

    @SuppressLint("PrivateApi")
    private fun prop(key: String): String? = runCatching {
        val get = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
        (get.invoke(null, key) as? String)?.takeIf { it.isNotBlank() }
    }.getOrNull()
}
