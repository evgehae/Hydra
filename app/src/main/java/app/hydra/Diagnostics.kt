package app.hydra

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL

data class DiagResult(
    val dnsOk: Boolean,
    val dnsMs: Long,
    val httpsOk: Boolean,
    val httpsMs: Long,
    val ip: String,
    val loc: String,
    val colo: String,
    val warp: String
)

/** DNS + HTTPS до Cloudflare; trace показывает дата-центр и идёт ли трафик через WARP. */
suspend fun runDiagnostics(): DiagResult = withContext(Dispatchers.IO) {
    var dnsOk = false
    var t = System.currentTimeMillis()
    try {
        InetAddress.getByName("cloudflare.com")
        dnsOk = true
    } catch (e: Exception) {
    }
    val dnsMs = System.currentTimeMillis() - t

    var httpsOk = false
    var kv: Map<String, String> = emptyMap()
    t = System.currentTimeMillis()
    try {
        val c = URL("https://cloudflare.com/cdn-cgi/trace").openConnection() as HttpURLConnection
        c.connectTimeout = 5000
        c.readTimeout = 5000
        val body = c.inputStream.bufferedReader().use { it.readText() }
        c.disconnect()
        kv = body.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && "=" in it }
            .mapNotNull { l ->
                val parts = l.split("=", limit = 2)
                if (parts.size == 2) parts[0].trim() to parts[1].trim() else null
            }
            .toMap()
        httpsOk = true
    } catch (e: Exception) {
    }
    val httpsMs = System.currentTimeMillis() - t

    DiagResult(
        dnsOk, dnsMs, httpsOk, httpsMs,
        kv["ip"].orEmpty(), kv["loc"].orEmpty(),
        (kv["colo"] ?: "").uppercase(), kv["warp"].orEmpty()
    )
}

// ---------- Полная диагностика и отчёт ----------

data class DiagCheck(val name: String, val ok: Boolean, val detail: String)

private fun tcpCheck(host: String, port: Int): Pair<Boolean, String> {
    val t = System.currentTimeMillis()
    return try {
        java.net.Socket().use { s -> s.connect(java.net.InetSocketAddress(host, port), 4000) }
        true to ((System.currentTimeMillis() - t).toString() + " ms")
    } catch (e: Exception) {
        false to (e.message ?: e.javaClass.simpleName)
    }
}

/** Набор проверок «мимо VPN»: DNS, HTTPS, API регистрации, сервер MASQUE, IPv6, обычный сайт. */
suspend fun runFullDiagnostics(ctx: android.content.Context): List<DiagCheck> = withContext(Dispatchers.IO) {
    val out = mutableListOf<DiagCheck>()
    val base = runDiagnostics()
    out += DiagCheck(ctx.getString(R.string.chk_dns), base.dnsOk, if (base.dnsOk) "${base.dnsMs} ms" else ctx.getString(R.string.diag_fail))
    val httpsDetail = if (base.httpsOk) "${base.httpsMs} ms" + (if (base.colo.isNotEmpty()) " · ${base.colo}" else "") else ctx.getString(R.string.diag_fail)
    out += DiagCheck(ctx.getString(R.string.chk_https), base.httpsOk, httpsDetail)
    val api = tcpCheck("api.cloudflareclient.com", 443)
    out += DiagCheck(ctx.getString(R.string.chk_api), api.first, api.second)
    val ms = tcpCheck("162.159.198.2", 443)
    out += DiagCheck(ctx.getString(R.string.chk_masque), ms.first, ms.second)
    val v6 = tcpCheck("2606:4700:4700::1111", 443)
    out += DiagCheck(ctx.getString(R.string.chk_v6), v6.first, v6.second)
    val web = tcpCheck("www.google.com", 443)
    out += DiagCheck(ctx.getString(R.string.chk_web), web.first, web.second)
    // кто провайдер этой сети: имя узла публичного IP (справочная строка, всегда «ОК»)
    out += try {
        if (base.ip.isNotEmpty()) {
            val host = InetAddress.getByName(base.ip).canonicalHostName
            DiagCheck("Провайдер сети (имя узла публичного IP)", true, if (host == base.ip) base.ip + ": имя узла не опубликовано" else base.ip + " → " + host)
        } else {
            DiagCheck("Провайдер сети (имя узла публичного IP)", true, "публичный IP не получен")
        }
    } catch (e: Exception) {
        DiagCheck("Провайдер сети (имя узла публичного IP)", true, "не определён: " + (e.message ?: e.javaClass.simpleName))
    }
    // результаты попадают и в журнал, чтобы они были в отчёте
    try {
        mobile.Mobile.logLine("🔎 полная диагностика (мимо VPN):")
        out.forEach { mobile.Mobile.logLine("   " + (if (it.ok) "✔ " else "✘ ") + it.name + ": " + it.detail) }
        if (base.ip.isNotEmpty()) mobile.Mobile.logLine("   публичный IP: " + base.ip)
    } catch (t: Throwable) { }
    out
}

/** Тип текущей сети (без самого VPN). */
fun networkType(ctx: android.content.Context): String = try {
    val cm = ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
    var wifi = false
    var cell = false
    for (n in cm.allNetworks) {
        val c = cm.getNetworkCapabilities(n) ?: continue
        if (c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) continue
        if (c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) wifi = true
        if (c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)) cell = true
    }
    when {
        wifi -> ctx.getString(R.string.net_wifi)
        cell -> ctx.getString(R.string.net_cell)
        else -> "—"
    }
} catch (t: Throwable) {
    "—"
}

fun fmtBytes(n: Long): String {
    if (n < 1024) return "$n B"
    val u = arrayOf("KB", "MB", "GB", "TB")
    var v = n.toDouble()
    var i = -1
    while (v >= 1024 && i < u.size - 1) { v /= 1024; i++ }
    return String.format(java.util.Locale.US, "%.1f %s", v, u[i])
}

/** Строки журнала с ошибками и предупреждениями. */
fun journalErrors(): List<String> = try {
    mobile.Mobile.getJournal(0).lines().filter { it.contains("✘") || it.contains("⚠") || it.contains("⛔") || it.contains("ошибк", true) }
} catch (t: Throwable) { emptyList() }

/** Полный отчёт: система, настройки, состояние движка и память, проверки, журнал. Ключи и токены не включаются. */
fun buildReport(ctx: android.content.Context, prefs: Prefs, vpn: VpnController, account: AccountController, checks: List<DiagCheck>): String {
    val sb = StringBuilder()
    sb.append("Hydra report ").append(java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())).append('\n')
    sb.append("core: ").append(try { mobile.Mobile.version() } catch (t: Throwable) { "n/a" }).append('\n')
    sb.append(try { buildDoctor(ctx, prefs, vpn, checks) } catch (t: Throwable) { "\n=== ДИАГНОЗ: сбой разбора (" + t + ") ===\n" })
    sb.append(try { quickFindings(ctx, prefs) } catch (t: Throwable) { "" })
    sb.append(try { incidentSection() } catch (t: Throwable) { "\n=== ИНЦИДЕНТЫ: сбой разбора (" + t + ") ===\n" })
    sb.append("\n--- состояние ---\n")
    sb.append("state: ").append(vpn.state).append(", strategy: ").append(vpn.strategy).append(", colo: ").append(vpn.colo)
        .append(", rtt: ").append(vpn.rttMs).append(" ms, rx/tx: ").append(fmtBytes(vpn.rxBytes)).append(" / ").append(fmtBytes(vpn.txBytes)).append('\n')
    if (vpn.message.isNotEmpty()) sb.append("message: ").append(vpn.message).append('\n')
    sb.append("account: masque=").append(account.id.take(8)).append(" wg=").append(account.wgId.take(8)).append('\n')
    sb.append("settings: protocol=").append(prefs.protocol).append(", channel=").append(prefs.channel)
        .append(", blockedColos=").append(prefs.blockedColos).append(", allowColos=").append(prefs.allowColos)
        .append(", fallbackAny=").append(prefs.fallbackAny).append(", parallel=").append(prefs.parallel)
        .append(", autostart=").append(prefs.autoStart)
        .append(", customSni=").append(prefs.customSni).append(", customEndpoint=").append(prefs.customEndpoint)
        .append(", customDns=").append(if (prefs.customDnsOn) prefs.customDns else "off")
        .append(", excludedRoutes=").append(prefs.excludedRoutes.split(',').size)
        .append(", splitOnlySelected=").append(prefs.splitOnlySelected).append(", splitApps=").append(prefs.splitApps.size)
        // Патч 91: без этих флагов по отчёту нельзя понять, почему шлюз Telegram/YouTube не сработал
        .append(", tgGate=").append(prefs.tgGate).append(", ytGate=").append(prefs.ytGate).append(", tgBridge=").append(prefs.tgBridge)
        .append(", special=").append(prefs.specialWarpMode).append(", autoHeal=").append(prefs.autoHeal).append('\n')
    sb.append("selected apps: ").append(prefs.splitApps.sorted().joinToString(", ").ifEmpty { "—" }.take(400)).append('\n')
    val direct = try { mobile.Mobile.aiNames() } catch (_: Throwable) { "" }
    if (direct.isNotEmpty()) sb.append("имена ИИ мимо прокси (обычным путём): ").append(direct).append('\n')
    val voice = VoiceDirect.list(ctx)
    if (voice.isNotEmpty()) sb.append("голосовые серверы напрямую: ").append(voice.joinToString(", ")).append('\n')
    sb.append("обход ИИ: ").append(if (prefs.aiDnsEnabled) "вкл, карта: " + AiDns.mappingText(ctx) + ", автопоиск=" + AiDns.autoOn(ctx) + ", статус: " + AiDns.lastHealth.text else "выкл").append('\n')
    AiDns.snapshotText(ctx).let { snap -> if (snap.isNotBlank()) sb.append("--- DNS-снимок (кто что отвечает) ---\n").append(snap.lines().take(16).joinToString("\n")).append('\n') }
    val jr = try { mobile.Mobile.getJournalFull(4000) } catch (t: Throwable) { try { mobile.Mobile.getJournal(1500) } catch (t2: Throwable) { "" } }
    run {
        val lines = jr.lines()
        fun cnt(p: String) = lines.count { it.contains(p) }
        sb.append("\n--- события: кто виноват (не считать сбоями то, что сделал сам) ---\n")
        sb.append("выключено пользователем: ").append(cnt("👤 выключено пользователем")).append('\n')
        sb.append("плановые перезапуски (настройки, автопоиск ИИ): ").append(cnt("🔁 плановый перезапуск")).append('\n')
        sb.append("отозван системой / включён другой VPN: ").append(cnt("🔀 система отозвала VPN")).append('\n')
        sb.append("убито системой/слёт приложения: ").append(cnt("прошлая сессия оборвалась")).append('\n')
        sb.append("настоящие обрывы туннеля («перестал отвечать»): ").append(cnt("перестал отвечать")).append('\n')
        sb.append("застревание «failed» → самолечение: ").append(cnt("♻")).append('\n')
        sb.append("автопоиск обхода ИИ (🤖): ").append(cnt("🤖")).append('\n')
        lines.filter { it.contains("🔀") || it.contains("👤") }.takeLast(8).forEach { sb.append("  ").append(it.take(160)).append('\n') }
    }
    // рабочие стратегии по сетям (то, что раньше уходило отдельной кнопкой «Поделиться опытом»)
    try { Priors.export().let { if (it.isNotBlank()) sb.append("\n--- опыт сети (priors) ---\n").append(it.take(30000)).append('\n') } } catch (_: Throwable) {}
    // Патч 113: пул «Особого подключения» (слоты WARP-n) раньше в отчёте не был вовсе: по отчёту нельзя было понять, на каком слоте
    // сидит Гидра, почему не меняет его и что с остальными.
    try {
        val pm = WarpPoolHolder.get(ctx)
        sb.append("\n--- особое подключение (пул WARP-слотов) ---\n")
        sb.append("режим: ").append(if (pm.isManual()) "ручной (пул сам ничего не меняет)" else "авто").append(", слотов: ").append(pm.pool.size).append('\n')
        pm.sorted().forEach { e ->
            sb.append(if (e.active) "▶ " else "  ").append(e.name).append(" [").append(WarpPoolManager.typeLabel(e.type)).append("] ")
                .append(e.colo.ifBlank { "?" }).append(' ').append(e.rttMs).append(" мс · успехов ").append(e.successes)
                .append(" / сбоев ").append(e.fails).append(" · TG ").append(if (e.okTg) "✔" else "✘")
                .append(" YT ").append(if (e.okYt) "✔" else "✘")
                .append(if (e.locked) " · замок" else "").append(if (e.note.isNotBlank()) " · " + e.note else "").append('\n')
        }
        sb.append("слот меняется только когда: YouTube провален два раза подряд; слот не подключается ~40 с; либо (при выключенном TG-туннеле) YouTube жив, а Telegram молчит. Telegram при включённом TG-туннеле слот не меняет: за него отвечает TG-туннель\n")
    } catch (_: Throwable) {}
    sb.append("\n--- ЛОВУШКИ (что не отвечало) ---\n").append(try { mobile.Mobile.trapSummary() } catch (_: Throwable) { "н/д\n" })
    sb.append("\n--- движок и память ---\n")
    sb.append(try { mobile.Mobile.diagnostics() } catch (t: Throwable) { "н/д\n" })
    sb.append(try { appTrafficReport() } catch (t: Throwable) { "" })
    sb.append(try { adSection(ctx, prefs) } catch (t: Throwable) { "\n--- реклама: сбой ($t) ---\n" })
    sb.append("\n--- трафик приложений по адресам (что открывают и что не отвечает) ---\n")
    sb.append(try { mobile.Mobile.appFlowReport() } catch (t: Throwable) { "н/д\n" })
    sb.append("\n--- качество сети ---\n")
    sb.append(try { networkQualityReport(ctx) } catch (t: Throwable) { "н/д\n" })
    sb.append("\n--- ресурсы устройства ---\n")
    sb.append(try { deviceResourcesReport(ctx) } catch (t: Throwable) { "н/д\n" })
    sb.append("\n--- права и видимость приложений ---\n")
    sb.append(try { permissionsReport(ctx, prefs) } catch (t: Throwable) { "н/д\n" })
    sb.append("\n--- система ---\n")
    sb.append(try { systemReport(ctx) } catch (t: Throwable) { "н/д\n" })
    if (checks.isNotEmpty()) {
        sb.append("\n--- проверки (мимо VPN) ---\n")
        checks.forEach { sb.append(if (it.ok) "OK   " else "FAIL ").append(it.name).append(": ").append(it.detail).append('\n') }
    }
    sb.append("\n--- хронология ключевых событий (без шума, за всё сохранённое время) ---\n")
    sb.append(try { keyTimeline(jr) } catch (t: Throwable) { "н/д\n" })
    try { sb.append(ReportSender.settingsDump(ctx)) } catch (_: Throwable) {}
    sb.append("\n--- журнал ---\n")
    sb.append(jr)
    return sb.toString()
}

/** Патч 67: поделиться файлом опыта (JSON) или произвольным текстом как файлом. */
fun shareTextFile(ctx: android.content.Context, text: String, prefix: String, mime: String = "text/plain") {
    try {
        val dir = java.io.File(ctx.cacheDir, "reports")
        dir.mkdirs()
        val name = prefix + "-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date()) +
            if (mime.contains("json")) ".json" else ".txt"
        val f = java.io.File(dir, name)
        f.writeText(text)
        val uri = androidx.core.content.FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", f)
        val i = android.content.Intent(android.content.Intent.ACTION_SEND)
            .setType(mime)
            .putExtra(android.content.Intent.EXTRA_STREAM, uri)
            .putExtra(android.content.Intent.EXTRA_SUBJECT, name)
            .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        i.clipData = android.content.ClipData.newRawUri(name, uri)
        ctx.startActivity(android.content.Intent.createChooser(i, null).addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION))
    } catch (_: Throwable) {
        try {
            val i = android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain")
                .putExtra(android.content.Intent.EXTRA_TEXT, text.takeLast(200_000))
            ctx.startActivity(android.content.Intent.createChooser(i, null))
        } catch (_: Throwable) { }
    }
}

/** Отправляет отчёт файлом .txt (так его принимают мессенджеры и почта); если не вышло — текстом. */
fun shareReport(ctx: android.content.Context, textFull: String) {
    val text = compactReport(textFull)
    try {
        val dir = java.io.File(ctx.cacheDir, "reports")
        dir.mkdirs()
        dir.listFiles()?.forEach { if (it.name.startsWith("hydra-report")) it.delete() }
        val name = "hydra-report-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date()) + ".txt"
        val f = java.io.File(dir, name)
        f.writeText(text)
        val uri = androidx.core.content.FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", f)
        val i = android.content.Intent(android.content.Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(android.content.Intent.EXTRA_STREAM, uri)
            .putExtra(android.content.Intent.EXTRA_SUBJECT, name)
            .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        i.clipData = android.content.ClipData.newRawUri(name, uri)
        ctx.startActivity(android.content.Intent.createChooser(i, null).addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION))
    } catch (t: Throwable) {
        try {
            val i = android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain")
                .putExtra(android.content.Intent.EXTRA_TEXT, text.takeLast(200_000))
            ctx.startActivity(android.content.Intent.createChooser(i, null))
        } catch (t2: Throwable) { }
    }
}


/**
 * Сжатый отчёт для отправки (в чат, разработчику): диагноз и состояние остаются целиком, а из журнала убираются
 * повторяющиеся списки проверок сервисов (их десятки по 25 строк) — остаются итог «Доступно N из M» и какие именно ✘.
 * Одинаковые подряд идущие строки склеиваются «×N». Полный журнал по-прежнему можно скопировать кнопкой «Копировать».
 */
fun compactReport(full: String, maxJournal: Int = 260): String {
    val marker = "--- журнал ---"
    val at = full.indexOf(marker)
    if (at < 0) return full
    val head = full.substring(0, at)
    val ts = Regex("^\\d\\d:\\d\\d:\\d\\d\\.\\d{3}")
    val out = ArrayList<String>()
    var inBlock = false
    var failed = ArrayList<String>()
    var summary = ""
    fun flush() {
        if (inBlock) {
            val extra = (if (summary.isNotBlank()) summary.trim() else "") +
                (if (failed.isNotEmpty()) "  ✘ " + failed.joinToString(", ") else "")
            if (extra.isNotBlank()) out.add("      → " + extra)
        }
        inBlock = false; failed = ArrayList(); summary = ""
    }
    for (l in full.substring(at + marker.length).lines()) {
        if (ts.containsMatchIn(l)) {
            flush()
            out.add(l)
            if (l.contains("проверка сервисов через туннель:") || l.contains("HEALTH_CHECK_FAILED:") || l.contains("HEALTH_CHECK_OK:")) inBlock = true
        } else if (inBlock) {
            val t = l.trim()
            if (t.startsWith("✘")) failed.add(t.removePrefix("✘").trim().substringBefore(" (").substringBefore(":").trim())
            else if (t.startsWith("Доступно")) summary = t
        } else if (l.isNotBlank()) out.add(l)
    }
    flush()
    val merged = ArrayList<String>()
    var prevKey = ""
    var cnt = 0
    for (l in out) {
        val k = l.replace(ts, "").trim()
        if (k == prevKey && ts.containsMatchIn(l)) {
            cnt++
            merged[merged.size - 1] = merged.last().substringBefore("  ×") + "  ×" + (cnt + 1)
        } else { merged.add(l); prevKey = k; cnt = 0 }
    }
    val tail = if (merged.size > maxJournal) merged.takeLast(maxJournal) else merged
    return head + "--- журнал (сжатый: детали проверок свёрнуты, последние " + tail.size + " строк) ---\n" + tail.joinToString("\n") + "\n"
}

/** Патч 45: что видят приложения (счётчики ядра с запуска): отвечает ли туннель им, а не только проверкам ядра. */
private fun appTrafficReport(): String {
    val v = mobile.Mobile.appTrafficStats().split(",").map { it.trim().toLong() }
    if (v.size < 4) return ""
    val sb = StringBuilder()
    sb.append("трафик приложений (с запуска ядра): TCP/443 SYN ${v[2]} → SYN-ACK ${v[3]}; QUIC UDP/443 вверх ${v[0]} / вниз ${v[1]}\n")
    when {
        v[2] >= 10 && v[3] == 0L -> sb.append("  ⚠ приложения открывают соединения, а ответов нет совсем: для приложений туннель мёртв, хотя проверки ядра могут быть зелёными\n")
        v[2] >= 30 && v[3] * 5 < v[2] -> sb.append("  ⚠ на большинство соединений приложений нет ответа (меньше 20%)\n")
        v[0] >= 25 && v[1] * 10 <= v[0] -> sb.append("  ⚠ QUIC уходит, ответов почти нет: включи «Блокировать QUIC (UDP 443)» в Дополнительно\n")
        v[2] + v[0] == 0L -> sb.append("  приложения пока не слали трафик через туннель (или туннель только запущен)\n")
        else -> sb.append("  приложения получают ответы\n")
    }
    return sb.toString()
}
