package app.hydra

import android.content.Context
import android.content.pm.PackageManager

/** Патч 175: раздел отчёта, по которому видно, где проскочила реклама. */
fun adSection(ctx: Context, prefs: Prefs): String {
    val sb = StringBuilder("\n--- реклама ---\n")
    val apps = AdBlock.apps(ctx)
    sb.append("везде=${AdBlock.enabled(ctx)} усиленный=${Ext.bool(ctx, "adblock_strong")} hosts=${Ads.hostsOn(ctx)} чужой_hosts=${Ads.foreignHosts()}\n")
    sb.append("доступ к истории использования=${usageAllowed(ctx)}; окна вырезаны: ${AdCut.done(ctx).joinToString().ifEmpty { "нет" }}\n")
    sb.append("чёрный: ${Ads.black(ctx).joinToString()} | белый: ${Ext.str(ctx, "ads_white")}\n")
    val words = Regex("(?i)(\\.ads?\\.|adactivity|advert|interstitial|rewarded|mraid|banner|fullscreen)")
    for (pkg in apps) {
        val inVpn = if (prefs.splitOnlySelected) pkg in prefs.splitApps else pkg !in prefs.splitApps
        sb.append("$pkg: в VPN=$inVpn\n")
        try {
            @Suppress("DEPRECATION")
            val info = ctx.packageManager.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES or PackageManager.MATCH_DISABLED_COMPONENTS)
            info.activities.orEmpty().map { it.name }.filter { words.containsMatchIn(it) }.take(30)
                .forEach { sb.append("    окно: $it\n") }
        } catch (t: Throwable) { sb.append("    окна не прочитаны: ${t.javaClass.simpleName}\n") }
    }
    sb.append("4PDA: ${FourPda.note}\n")
    sb.append(mobile.Mobile.adReport())
    return sb.toString()
}
