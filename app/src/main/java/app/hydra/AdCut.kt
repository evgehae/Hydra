package app.hydra

import android.content.Context
import android.content.pm.PackageManager

/**
 * Патч 174: вырезаем рекламные окна приложения (root). Отключаются только экраны рекламных SDK,
 * поэтому полноэкранные ролики не открываются, откуда бы их ни грузили. Всё обратимо.
 */
object AdCut {
    private val SDK = listOf(
        "com.google.android.gms.ads.", "com.yandex.mobile.ads.", "com.my.target.", "com.vk.ads.",
        "com.applovin.", "com.unity3d.ads.", "com.unity3d.services.ads.", "com.ironsource.", "com.vungle.",
        "com.mbridge.msdk.", "com.mintegral.", "com.bytedance.sdk.openadsdk.", "com.facebook.ads.",
        "com.chartboost.", "com.inmobi.", "com.adcolony.", "com.fyber.", "com.startapp.", "io.bidmachine.",
        "sg.bigo.ads.", "com.smaato.", "com.tapjoy.",
    )

    fun done(ctx: Context): Set<String> = Ext.str(ctx, "adcut_apps").split(",").filter { it.isNotEmpty() }.toSet()

    private fun windows(ctx: Context, pkg: String): List<String> = try {
        @Suppress("DEPRECATION")
        val info = ctx.packageManager.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES or PackageManager.MATCH_DISABLED_COMPONENTS)
        info.activities.orEmpty().map { it.name }.filter { name -> SDK.any { name.startsWith(it) } }
    } catch (_: Throwable) { emptyList() }

    /** cut = true: вырезать, false: вернуть. Вызывать не из главного потока. */
    fun apply(ctx: Context, pkgs: Set<String>, cut: Boolean): String {
        val cmds = ArrayList<String>()
        var found = 0
        for (pkg in pkgs) {
            val list = windows(ctx, pkg)
            found += list.size
            list.forEach { cmds.add("pm ${if (cut) "disable" else "enable"} '$pkg/$it'") }
            if (list.isNotEmpty()) cmds.add("am force-stop '$pkg'")
        }
        if (cmds.isEmpty()) return "Знакомых рекламных окон в выбранных приложениях нет"
        val (code, out) = RootHelper.su(cmds, 40_000)
        if (code != 0) return "Не вышло (нужен root): ${out.take(120)}"
        val now = if (cut) done(ctx) + pkgs else done(ctx) - pkgs
        Ext.setStr(ctx, "adcut_apps", now.joinToString(","))
        return if (cut) "Вырезано окон: $found. Запусти приложение заново" else "Вернул окон: $found"
    }
}
