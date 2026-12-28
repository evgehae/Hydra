package app.hydra

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock

/** Патч 46: расширенная диагностика — качество сети, ресурсы устройства, права и видимость приложений, хронология событий. */

private fun wifiLine(ctx: Context): Pair<String, Int?> {
    return try {
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
        @Suppress("DEPRECATION")
        val wi = wm?.connectionInfo
        if (wi != null && wi.networkId != -1 && wi.rssi > -127) {
            val band = when {
                wi.frequency in 2400..2500 -> "2,4 ГГц"
                wi.frequency >= 4900 -> "5/6 ГГц"
                else -> "?"
            }
            val q = when {
                wi.rssi >= -60 -> "хороший"
                wi.rssi >= -70 -> "средний"
                wi.rssi >= -80 -> "слабый: видео в высоком качестве будет тормозить"
                else -> "плохой"
            }
            Pair("Wi-Fi: сигнал ${wi.rssi} дБм ($q), скорость линка ${wi.linkSpeed} Мбит/с, $band (${wi.frequency} МГц)\n", wi.rssi)
        } else {
            Pair("Wi-Fi: не подключён или данные недоступны (проводная сеть)\n", null)
        }
    } catch (t: Throwable) {
        Pair("Wi-Fi: н/д (${t.javaClass.simpleName})\n", null)
    }
}

fun networkQualityReport(ctx: Context): String {
    val sb = StringBuilder()
    sb.append(wifiLine(ctx).first)
    try {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        for (n in cm.allNetworks) {
            val lp = cm.getLinkProperties(n) ?: continue
            val nc = cm.getNetworkCapabilities(n)
            val tr = when {
                nc == null -> "?"
                nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
                nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "сотовая"
                nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
                else -> "другая"
            }
            val pdns = if (Build.VERSION.SDK_INT >= 28) {
                ", частный DNS: " + (if (lp.isPrivateDnsActive) "активен" else "выкл") + (lp.privateDnsServerName?.let { " ($it)" } ?: "")
            } else ""
            val proxy = lp.httpProxy?.let { ", HTTP-прокси: ${it.host}:${it.port}" } ?: ""
            val bw = nc?.let { ", оценка ОС вниз/вверх: ${it.linkDownstreamBandwidthKbps / 1000}/${it.linkUpstreamBandwidthKbps / 1000} Мбит/с" } ?: ""
            sb.append("сеть $tr (${lp.interfaceName})$pdns$proxy$bw\n")
        }
        sb.append("активная сеть тарифицируемая (metered): ").append(cm.isActiveNetworkMetered).append('\n')
    } catch (t: Throwable) {
        sb.append("сети: н/д (${t.javaClass.simpleName})\n")
    }
    return sb.toString()
}

fun deviceResourcesReport(ctx: Context): String {
    val sb = StringBuilder()
    try {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        sb.append("память устройства: всего ${mi.totalMem shr 20} МБ, свободно ${mi.availMem shr 20} МБ (порог убийства фоновых ${mi.threshold shr 20} МБ), мало памяти: ${mi.lowMemory}, lowRamDevice: ${am.isLowRamDevice}\n")
        val rt = Runtime.getRuntime()
        sb.append("процесс Гидры: heap ${(rt.totalMemory() - rt.freeMemory()) shr 20}/${rt.maxMemory() shr 20} МБ, ядер CPU: ${rt.availableProcessors()}\n")
        if (Build.VERSION.SDK_INT >= 24) {
            val up = SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime()
            val cpu = android.os.Process.getElapsedCpuTime()
            if (up > 0) sb.append("CPU процесса: ${cpu / 1000} с за ${up / 1000} с работы (${cpu * 100 / up}% одного ядра)\n")
        }
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val thermal = if (Build.VERSION.SDK_INT >= 29) {
            when (pm.currentThermalStatus) {
                0 -> "норма"; 1 -> "лёгкий нагрев"; 2 -> "умеренный нагрев"; 3 -> "сильный нагрев"
                4 -> "критический"; 5 -> "аварийный"; 6 -> "отключение"; else -> "?"
            }
        } else "н/д (Android <10)"
        sb.append("нагрев: $thermal; режим экономии: ${pm.isPowerSaveMode}; Doze: ${pm.isDeviceIdleMode}\n")
    } catch (t: Throwable) {
        sb.append("ресурсы: н/д (${t.javaClass.simpleName})\n")
    }
    return sb.toString()
}

private fun hasPerm(ctx: Context, p: String): Boolean =
    ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

private fun launcherCounts(ctx: Context): Pair<Int, Int> = try {
    val pm = ctx.packageManager
    val l = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0).size
    val lb = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory("android.intent.category.LEANBACK_LAUNCHER"), 0).size
    Pair(l, lb)
} catch (t: Throwable) { Pair(-1, -1) }

private fun missingSplitApps(ctx: Context, prefs: Prefs): List<String> {
    val pm = ctx.packageManager
    return prefs.splitApps.filter { pkg ->
        try { pm.getPackageInfo(pkg, 0); false } catch (_: Throwable) { true }
    }.sorted()
}

/** Патч 80: почему умирал процесс (Android 11+, ApplicationExitInfo). Без этого «убила система» и «упало само» не отличить. */
private fun exitName(r: Int): String = when (r) {
    1 -> "сам завершился"; 2 -> "убит сигналом (система/диспетчер памяти)"; 3 -> "нехватка памяти"
    4 -> "краш Java/Kotlin"; 5 -> "краш нативного кода (Go/ядро)"; 6 -> "ANR (завис)"
    9 -> "чрезмерное потребление ресурсов"; 10 -> "пользователь (смахнул/остановил)"; 11 -> "пользователь остановил приложение"
    12 -> "умер зависимый процесс"; 13 -> "другая причина (часто агрессивный менеджер питания)"
    14 -> "заморожен/убит фризером"; 15 -> "изменено состояние пакета"; 16 -> "обновление пакета"
    else -> "код $r"
}

private fun exitList(ctx: Context): List<android.app.ApplicationExitInfo> = try {
    if (Build.VERSION.SDK_INT < 30) emptyList()
    else (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getHistoricalProcessExitReasons(ctx.packageName, 0, 8)
} catch (t: Throwable) { emptyList() }

/** (убито системой, упало само) среди последних завершений процесса. */
fun exitCounts(ctx: Context): Pair<Int, Int> {
    val l = exitList(ctx)
    val kills = l.count { it.reason in intArrayOf(2, 3, 9, 13, 14) }
    val crashes = l.count { it.reason in intArrayOf(4, 5, 6) }
    return Pair(kills, crashes)
}

/** Патч 140: сколько раз Гидру остановили принудительно (не обновлением и не смахиванием). */
fun forceStopCount(ctx: Context): Int =
    if (Build.VERSION.SDK_INT < 30) 0
    else exitList(ctx).count { it.reason == 10 && (it.description?.contains("from pid") == true) }

fun exitReasonsReport(ctx: Context): String {
    if (Build.VERSION.SDK_INT < 30) return "причины завершения процесса: Android <11, система их не хранит\n"
    val l = exitList(ctx)
    if (l.isEmpty()) return "причины завершения процесса: записей нет\n"
    val fmt = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US)
    val sb = StringBuilder("причины завершения процесса (последние, новые сверху):\n")
    for (e in l) {
        sb.append("  ").append(fmt.format(java.util.Date(e.timestamp))).append(' ').append(exitName(e.reason))
            .append(", статус ").append(e.status).append(", память ").append(e.rss / 1024).append(" КБ")
        val d = e.description
        if (!d.isNullOrBlank()) sb.append(", ").append(d.take(120))
        sb.append('\n')
    }
    return sb.toString()
}

fun permissionsReport(ctx: Context, prefs: Prefs): String {
    val sb = StringBuilder()
    try {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        sb.append("уведомления: ").append(if (Build.VERSION.SDK_INT >= 33) (if (hasPerm(ctx, android.Manifest.permission.POST_NOTIFICATIONS)) "разрешены" else "ЗАПРЕЩЕНЫ") else "не требуется (Android <13)").append('\n')
        sb.append("исключение из экономии батареи: ").append(pm.isIgnoringBatteryOptimizations(ctx.packageName))
            .append(if (BatteryHelper.manual(ctx)) " (настроено вручную в окне прошивки)" else "").append('\n')
        sb.append(exitReasonsReport(ctx))
        sb.append("согласие на VPN выдано: ").append(VpnService.prepare(ctx) == null).append('\n')
        if (Build.VERSION.SDK_INT >= 26) sb.append("установка обновлений из приложения разрешена: ").append(ctx.packageManager.canRequestPackageInstalls()).append('\n')
        sb.append("ACCESS_WIFI_STATE (сигнал Wi-Fi): ").append(hasPerm(ctx, android.Manifest.permission.ACCESS_WIFI_STATE)).append('\n')
        if (Build.VERSION.SDK_INT >= 30) sb.append("QUERY_ALL_PACKAGES (видеть все приложения): ").append(hasPerm(ctx, "android.permission.QUERY_ALL_PACKAGES")).append('\n')
        val (l, lb) = launcherCounts(ctx)
        sb.append("видимых приложений: обычных $l, ТВ-лаунчеров (leanback) $lb\n")
        val miss = missingSplitApps(ctx, prefs)
        sb.append("выбранные для туннеля, но не найденные (не установлены или скрыты от Гидры): ")
            .append(if (miss.isEmpty()) "нет" else miss.joinToString(", ")).append('\n')
    } catch (t: Throwable) {
        sb.append("права: н/д (${t.javaClass.simpleName})\n")
    }
    return sb.toString()
}

/** Короткая сводка «что не так» по новым данным: попадает в начало отчёта. */
fun quickFindings(ctx: Context, prefs: Prefs): String {
    val f = ArrayList<String>()
    try {
        val (_, rssi) = wifiLine(ctx)
        if (rssi != null && rssi < -75) f += "⚠ слабый сигнал Wi-Fi ($rssi дБм): видео будет буферизоваться, а проверки туннеля это не покажут. Ближе к роутеру / 5 ГГц / кабель."
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo(); am.getMemoryInfo(mi)
        if (mi.lowMemory || (mi.availMem shr 20) < 150) f += "⚠ мало свободной памяти (${mi.availMem shr 20} МБ): система может убивать службу Гидры и приложения."
        if (Build.VERSION.SDK_INT >= 29) {
            val th = (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus
            if (th >= 2) f += "⚠ устройство греется (статус $th): скорость и стабильность могут падать."
        }
        if (Build.VERSION.SDK_INT >= 33 && !hasPerm(ctx, android.Manifest.permission.POST_NOTIFICATIONS)) f += "⚠ уведомления запрещены: на новых Android это может мешать службе работать в фоне."
        // Патч 80: предупреждаем только если систему реально замечали за убийством процесса (на HyperOS «Без ограничений» ≠ исключение из Doze)
        if (!BatteryHelper.ok(ctx) && exitCounts(ctx).first > 0) f += "⚠ Систему замечали за остановкой процесса Гидры, а исключения из экономии батареи нет."
        if (VpnService.prepare(ctx) != null) f += "⛔ нет согласия на VPN: туннель не поднимется, пока не нажать «Разрешить» в окне системы."
        val miss = missingSplitApps(ctx, prefs)
        if (miss.isNotEmpty()) f += "⚠ выбранные для туннеля приложения не найдены: ${miss.joinToString(", ")} (не установлены или скрыты от Гидры)."
        val (l, lb) = launcherCounts(ctx)
        if (Build.VERSION.SDK_INT >= 30 && lb >= 0 && lb > l && !hasPerm(ctx, "android.permission.QUERY_ALL_PACKAGES")) f += "⚠ часть ТВ-приложений может быть скрыта от Гидры (нет QUERY_ALL_PACKAGES)."
        val v = mobile.Mobile.appTrafficStats().split(",").map { it.trim().toLong() }
        if (v.size >= 4) {
            if (v[2] >= 10 && v[3] == 0L) f += "⛔ приложения открывают соединения, а ответов нет совсем (SYN ${v[2]}, SYN-ACK 0): для приложений туннель мёртв."
            else if (v[2] >= 30 && v[3] * 5 < v[2]) f += "⚠ на большинство соединений приложений нет ответа (SYN ${v[2]}, SYN-ACK ${v[3]})."
            if (v[0] >= 25 && v[1] * 10 <= v[0]) f += "⚠ QUIC уходит (${v[0]} пакетов), ответов почти нет (${v[1]}): включи «Блокировать QUIC»."
        }
    } catch (t: Throwable) {
        f += "сводка не собрана: ${t.javaClass.simpleName}"
    }
    return "\n=== СВОДКА ПО НОВЫМ ДАННЫМ (патч 46) ===\n" + (if (f.isEmpty()) "замечаний нет\n" else f.joinToString("\n") + "\n")
}

/** Хронология ключевых событий из полного журнала: без шума wg/потоков, за всё сохранённое время. */
fun keyTimeline(journal: String): String {
    val markers = listOf(
        "✔ подключено", "✘ ", "RECOVERY_", "TUN_", "TUNNEL_DEGRADED", "HEALTH_CHECK_", "STRICT_GATE", "YT_CHECK",
        "APP_TRAFFIC", "APP_STATS", "QUIC_", "SPECIAL_POOL", "служба:", "📶", "🔀", "👤", "🔁", "☠", "▶ стратегия",
        "мгновенн", "сеть:", "⚠", "⛔", "wg: сессия", "обновляю сессию"
    )
    val lines = journal.lines().filter { l ->
        markers.any { l.contains(it) } && !l.contains("wg: peer") && !l.contains("writing to stream") && !l.startsWith("  ✔")
    }
    return lines.takeLast(220).joinToString("\n") { it.take(220) } + "\n"
}
