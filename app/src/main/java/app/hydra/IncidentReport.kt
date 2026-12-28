package app.hydra

/**
 * Патч 61: раздел отчёта «ИНЦИДЕНТЫ И СЕССИИ» — всё, что пошло не так, в одном месте и в начале отчёта.
 * Источники: incidents.log (долгоживущий журнал происшествий ядра и службы) и полный файл журнала.
 */
private val tsRe = Regex("""^(?:(\d\d)-(\d\d) )?(\d\d):(\d\d):(\d\d)\.(\d{3})""")
private val incRe = Regex("""^(\d{4})-(\d\d)-(\d\d) (\d\d):(\d\d):(\d\d) \[([A-Z_]+)] (.*)$""")

private fun tsOf(l: String): Double? {
    val m = tsRe.find(l) ?: return null
    val g = m.groupValues
    val day = if (g[1].isNotEmpty()) g[1].toInt() * 31 + g[2].toInt() else 0
    return day * 86400.0 + g[3].toInt() * 3600 + g[4].toInt() * 60 + g[5].toInt() + g[6].toInt() / 1000.0
}

private fun hhmmss(l: String): String = tsRe.find(l)?.let { it.groupValues[3] + ":" + it.groupValues[4] + ":" + it.groupValues[5] } ?: "??:??:??"

private class Inc(val epoch: Long, val kind: String, val text: String, val raw: String)

private fun parseIncidents(raw: String): List<Inc> {
    val out = ArrayList<Inc>()
    for (l in raw.lines()) {
        val m = incRe.find(l) ?: continue
        val g = m.groupValues
        val cal = java.util.Calendar.getInstance()
        cal.set(g[1].toInt(), g[2].toInt() - 1, g[3].toInt(), g[4].toInt(), g[5].toInt(), g[6].toInt())
        out.add(Inc(cal.timeInMillis / 1000, g[7], g[8], l))
    }
    return out
}

private class Sess(val startTs: Double, val startLine: String, val cmd: String) {
    var connTs: Double? = null
    var connText = ""
    var healthTs: Double? = null
    var healthText = ""
    var endTs: Double? = null
    var endCause = ""
}

private fun buildSessions(journal: List<String>): List<Sess> {
    val res = ArrayList<Sess>()
    var cur: Sess? = null
    var userStop = false
    var planned = false
    for (l in journal) {
        val ts = tsOf(l) ?: continue
        when {
            // Патч 135: RESET — это не запуск, а конец прошлого: следом идёт START. Раньше каждый RESET
            // выглядел отдельным запуском «НЕ ПОДКЛЮЧИЛСЯ» (26.12: «не подключились — 12»).
            l.contains("служба: команда app.hydra.action.RESET") ->
                cur?.let { if (it.endTs == null) { it.endTs = ts; it.endCause = "→ RESET" } }
            l.contains("служба: команда app.hydra.action.START") ||
                l.contains("служба: команда перезапуск системой") -> {
                cur?.let { if (it.endTs == null) { it.endTs = ts; it.endCause = "→ новый START" } }
                cur = Sess(ts, l, "START").also { res.add(it) }
                userStop = false; planned = false
            }
            l.contains("👤 выключено пользователем") -> userStop = true
            l.contains("🔁 плановый перезапуск") -> planned = true
            l.contains("служба: команда app.hydra.action.STOP") -> { /* причина придёт следующей строкой */ }
            l.contains("служба: уничтожена") || l.contains("служба: остановка") -> cur?.let {
                if (it.endTs == null) {
                    it.endTs = ts
                    it.endCause = when { userStop -> "STOP (пользователь)"; planned -> "STOP (плановый перезапуск)"; else -> "служба остановлена" }
                }
            }
            l.contains("прошлая сессия оборвалась") -> cur?.let { if (it.endTs == null) { it.endTs = ts; it.endCause = "ПРОЦЕСС УБИТ/ВЫЛЕТ" } }
            l.contains("✔ подключено за") -> cur?.let {
                if (it.connTs == null && it.endTs == null) {
                    it.connTs = ts
                    it.connText = l.substringAfter("✔ подключено за").trim().take(90)
                }
            }
            l.contains("HEALTH_CHECK_OK") || l.contains("HEALTH_CHECK_FAILED") || l.contains("🔎 сервисы через туннель:") ->
                cur?.let {
                    if (it.healthTs == null && it.connTs != null && it.endTs == null) { // проверка после конца сессии не её
                        it.healthTs = ts
                        val ok = !l.contains("FAILED")
                        val n = Regex("""Доступно\s+(\d+)\s+из\s+(\d+)""").find(l)?.value ?: ""
                        it.healthText = (if (ok) "OK " else "СБОЙ ") + n
                    }
                }
        }
    }
    return res
}

fun incidentSection(): String {
    val sb = StringBuilder()
    sb.append("\n=== ИНЦИДЕНТЫ И СЕССИИ (читать вторым: всё, что пошло не так) ===\n")
    val incRaw = try { mobile.Mobile.incidentLog(600) } catch (t: Throwable) { "" }
    val incs = parseIncidents(incRaw)
    val nowS = System.currentTimeMillis() / 1000
    fun since(sec: Long, kind: String) = incs.count { it.kind == kind && nowS - it.epoch <= sec }
    val journal = (try { mobile.Mobile.getJournalFull(20000) } catch (t: Throwable) { "" }).lines()

    // --- покрытие данных: чтобы не гадать «а что было раньше»
    val first = journal.firstNotNullOfOrNull { tsOf(it) }
    val last = journal.asReversed().firstNotNullOfOrNull { tsOf(it) }
    if (first != null && last != null && last >= first) {
        val mins = ((last - first) / 60).toInt()
        sb.append("журнал покрывает: ").append(if (mins >= 120) "${mins / 60} ч" else "$mins мин")
            .append(" (с ").append(hhmmss(journal.first { tsOf(it) != null })).append(")")
        sb.append(if (incs.isNotEmpty()) "; инцидентов в файле: ${incs.size} (с ${incs.first().raw.take(16)})" else "; инцидентов в файле нет")
        sb.append('\n')
        if (mins < 15) sb.append("  ⚠ журнал короткий: сбой мог быть раньше. Снимай отчёт сразу после неудачного запуска, а не после экспериментов.\n")
    }

    // --- счётчики по видам
    if (incs.isNotEmpty()) {
        sb.append("по видам (всего / за час):")
        incs.groupBy { it.kind }.entries.sortedByDescending { it.value.size }.forEach { (k, v) ->
            sb.append("  ").append(k).append(' ').append(v.size).append('/').append(since(3600, k))
        }
        sb.append('\n')
    }

    // --- сессии туннеля
    val sess = buildSessions(journal)
    if (sess.isNotEmpty()) {
        val lastN = sess.takeLast(14)
        sb.append("\nпоследние запуски туннеля (запуск → подключение → первая проверка сервисов → чем кончился):\n")
        for (s in lastN) {
            val t0 = s.startTs
            val conn = s.connTs?.let { "подкл. +%.1f с (%s)".format(it - t0, s.connText.substringAfter(": ", s.connText).take(60)) } ?: "НЕ ПОДКЛЮЧИЛСЯ"
            val hl = if (s.healthTs != null) "проверка +%.1f с: %s".format(s.healthTs!! - t0, s.healthText) else "проверки не было"
            val life = s.endTs?.let { "жил %.0f с".format(it - t0) } ?: "идёт сейчас"
            sb.append("  ").append(hhmmss(s.startLine)).append(' ').append(s.cmd.padEnd(5)).append(" | ").append(conn)
                .append(" | ").append(hl).append(" | ").append(life)
            if (s.endCause.isNotEmpty()) sb.append(" → ").append(s.endCause)
            if (s.endTs != null && s.endTs!! - t0 < 30 && !s.endCause.contains("пользователь")) sb.append("  ⚠ короткий")
            sb.append('\n')
        }
        val starts10 = sess.count { it.startTs >= (last ?: 0.0) - 600 }
        val failedFirst = sess.takeLast(30).count { it.healthText.startsWith("СБОЙ") }
        val noConn = sess.takeLast(30).count { it.connTs == null && it.endTs != null }
        sb.append("запусков за последние 10 мин: ").append(starts10).append("; из последних 30: с первой проверкой «СБОЙ» — ")
            .append(failedFirst).append(", не подключились — ").append(noConn).append('\n')
    }

    // --- автовыводы
    val finds = ArrayList<String>()
    val cmdStarts10 = incs.count { it.kind == "CMD" && (it.text.startsWith("START") || it.text.startsWith("STOP")) && nowS - it.epoch <= 600 }
    if (cmdStarts10 >= 5) finds.add("за 10 минут $cmdStarts10 команд START/STOP: частые перезапуски сбрасывают соединения приложений и стратегии могут не успеть проверить себя — отчёт снимай без ручных переключений")
    val pen = incs.filter { it.kind == "PENALTY" && nowS - it.epoch <= 1800 }
    if (pen.size >= 2) finds.add("стратегии штрафовались ${pen.size} раз за 30 мин: " + pen.takeLast(3).joinToString("; ") { it.text.substringBefore(" | ").take(110) })
    incs.firstOrNull { it.kind == "PANIC" }?.let { finds.add("была ПАНИКА в ядре (перехвачена): " + it.text.take(160)) }
    incs.lastOrNull { it.kind == "CRASH" }?.let { finds.add("был ВЫЛЕТ приложения: " + it.raw.take(40) + " " + it.text.take(140)) }
    if (incs.any { it.kind == "CHECK_ABORTED" }) finds.add("проверки сервисов прерывались перезапусками (штраф при этом НЕ ставился — это уже исправлено патчем 60)")
    val killed = journal.count { it.contains("прошлая сессия оборвалась") }
    if (killed > 0) finds.add("сессия обрывалась $killed раз — сюда входят и обновления приложения; настоящие убийства системой смотри в «причинах завершения» (память, вылет, ANR)")
    val tdead = since(3600, "TUNNEL_DEAD")
    if (tdead >= 2) finds.add("туннель «переставал отвечать» $tdead раз за час — смотри снимки TUNNEL_DEAD ниже")
    val hf = since(3600, "HEALTH_FAIL")
    if (hf >= 3) finds.add("проверка сервисов падала $hf раз за час — смотри снимки HEALTH_FAIL ниже (очередь проб, счётчики клиента, штрафы)")
    sb.append(if (finds.isEmpty()) "\nавтовыводы: явных аномалий по журналу инцидентов нет\n" else "\nавтовыводы:\n" + finds.joinToString("") { "  • $it\n" })

    // --- последние инциденты целиком (со снимками)
    val tail = incs.takeLast(30)
    if (tail.isNotEmpty()) {
        sb.append("\nпоследние инциденты (полностью, со снимками ядра):\n")
        tail.forEach { sb.append("  ").append(it.raw.take(2600)).append('\n') }
    }
    sb.append("=== конец раздела инцидентов ===\n")
    return sb.toString()
}
