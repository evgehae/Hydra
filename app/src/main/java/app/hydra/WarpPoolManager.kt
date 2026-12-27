package app.hydra

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Пул WARP-слотов «Особых подключений» (патч 39).
 *
 * Слот теперь НАСТОЯЩИЙ: у него свой аккаунт WARP (файл slot_<id>.json в ядре, свой ключ) и свой «вкус»
 * стратегий (тип → spec: wg:j4, wg:q3,q3r,h3, wg:s3, h3:*, h2:*). Ядро поднимается именно на аккаунте
 * активного слота (mobile.setPoolSlot перед стартом). Раньше слоты были подписями в приложении,
 * а ядро всегда запускало аккаунт №1 и одну и ту же стратегию.
 *
 * Жизненный цикл: слот провалил YouTube-проверку ДВА раза подряд (подтверждённый сбой) → слот и его аккаунт
 * удаляются, активным становится лучший из оставшихся, а на место удалённого фоном создаётся новый слот
 * (тип выбирается по накопленной статистике «какие типы в этой сети живут»). И так без конца.
 *
 * Менеджер живёт на уровне процесса (WarpPoolHolder.get), а не в Activity: пул работает и при закрытом приложении.
 */
class WarpPoolManager(
    private val ctx: Context,
    private val dir: String,
    private val scope: CoroutineScope,
    private val prefs: Prefs,
    private val account: AccountController,
) {
    data class Entry(
        val id: String,
        val type: String,
        val name: String,
        val endpoint: String = "",
        val colo: String = "",
        val rttMs: Int = 0,
        val okTg: Boolean = false,
        val okYt: Boolean = false,
        val successes: Int = 0,
        val fails: Int = 0,
        val lastOk: Long = 0L,
        val lastCheck: Long = 0L,
        val active: Boolean = false,
        val createdAt: Long = System.currentTimeMillis(),
        val note: String = "",
        /** Полный текст WireGuard/Amnezia конфига слота для «Подробно». */
        val confText: String = "",
        /** Патч 50: замок — слот не удаляется ни опросом, ни чисткой, ни заменой при сбое. */
        val locked: Boolean = false,
        /** Патч 50: своя маска стратегий (например wg:j4,h3); пусто — по типу слота. */
        val customSpec: String = "",
        /** Патч 50: сколько проверок подряд слот показал красным. */
        val redStreak: Int = 0,
    ) {
        fun score(): Double {
            val svc = (if (okYt) 4.0 else 0.0) + (if (okTg) 0.5 else 0.0)
            val ratio = if (successes + fails == 0) 0.4
            else successes.toDouble() / (successes + fails)
            val rttScore = when {
                rttMs <= 0 -> 0.3
                rttMs < 80 -> 1.0
                rttMs < 150 -> 0.8
                rttMs < 300 -> 0.5
                else -> 0.2
            }
            val fresh = if (lastOk > 0 && System.currentTimeMillis() - lastOk < 15 * 60_000L) 0.5 else 0.0
            // Патч 89: слот, чей вход оказался в далёком дата-центре (HKG и т. п.), при прочих равных хуже ближнего:
            // 07:24 14.12 активным был HKG с 240 мс, хотя рядом были рабочие HEL/FRA.
            val far = if (colo.uppercase() in FAR_COLOS) 3.0 else 0.0
            return svc * 3 + ratio * 2 + rttScore + fresh - far
        }

        fun statusColor(): String = when {
            okYt -> "green"
            fails > 0 && !okYt -> "red"
            successes == 0 && fails == 0 -> "amber"
            else -> "red"
        }

        fun statusLabel(): String = when (statusColor()) {
            "green" -> "рабочий (YouTube)"
            "red" -> "YouTube не отвечает"
            else -> "ожидает проверки"
        }
    }

    @Volatile private var entries: List<Entry> = emptyList()
    @Volatile private var maintainJob: Job? = null
    @Volatile private var probing: Boolean = false
    /** Основной активный слот: после опроса резерва возвращаемся на него. */
    @Volatile private var primaryId: String = ""
    @Volatile private var probeTargetId: String? = null
    @Volatile private var replenishing: Boolean = false
    @Volatile private var lastRestartAt: Long = 0L
    private val maintainLock = Mutex()
    private var rrIndex: Int = 0

    val pool: List<Entry> get() = entries
    val active: Entry? get() = entries.firstOrNull { it.active }

    /** Патч 51: ручной режим — пул сам ничего не создаёт, не удаляет, не опрашивает и не переключает. */
    fun isManual(): Boolean = Ext.bool(ctx, "pool_manual")

    /** Активный сверху, дальше по качеству: рабочие YouTube, отклик, доля успехов. */
    fun sorted(list: List<Entry> = entries): List<Entry> =
        list.sortedWith(compareByDescending<Entry> { it.active }.thenByDescending { it.score() })

    /** Стабильный порядок для ручной смены конфига: по дате создания. Без прыжков 2↔6. */
    fun stableOrder(list: List<Entry> = entries): List<Entry> =
        list.sortedWith(compareBy<Entry> { it.createdAt }.thenBy { it.name })

    val isProbing: Boolean get() = probing

    fun activeSummary(): String {
        val a = active ?: return ""
        return "${a.name} · ${typeLabel(a.type)} · ${a.statusLabel()}"
    }

    init { load() }

    // ---------------------------------------------------------------- хранение

    @Synchronized
    fun load() {
        try {
            val arr = JSONArray(prefs.specialWarpPoolJson)
            val list = mutableListOf<Entry>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list += Entry(
                    id = o.optString("id"),
                    type = o.optString("type", "amnezia"),
                    name = o.optString("name", "WARP"),
                    endpoint = o.optString("endpoint"),
                    colo = o.optString("colo"),
                    rttMs = o.optInt("rtt"),
                    okTg = o.optBoolean("okTg"),
                    okYt = o.optBoolean("okYt"),
                    successes = o.optInt("successes"),
                    fails = o.optInt("fails"),
                    lastOk = o.optLong("lastOk"),
                    lastCheck = o.optLong("lastCheck"),
                    active = o.optBoolean("active"),
                    createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                    note = o.optString("note"),
                    confText = o.optString("confText"),
                    locked = o.optBoolean("locked"),
                    customSpec = o.optString("customSpec"),
                    redStreak = o.optInt("redStreak"),
                )
            }
            entries = list
            if (primaryId.isEmpty()) {
                primaryId = entries.firstOrNull { it.active }?.id ?: prefs.specialWarpActiveId
            }
        } catch (_: Throwable) {
            entries = emptyList()
        }
    }

    @Synchronized
    private fun save() {
        val arr = JSONArray()
        for (e in entries) {
            arr.put(JSONObject().apply {
                put("id", e.id)
                put("type", e.type)
                put("name", e.name)
                put("endpoint", e.endpoint)
                put("colo", e.colo)
                put("rtt", e.rttMs)
                put("okTg", e.okTg)
                put("okYt", e.okYt)
                put("successes", e.successes)
                put("fails", e.fails)
                put("lastOk", e.lastOk)
                put("lastCheck", e.lastCheck)
                put("active", e.active)
                put("createdAt", e.createdAt)
                put("note", e.note)
                put("confText", e.confText)
                put("locked", e.locked)
                put("customSpec", e.customSpec)
                put("redStreak", e.redStreak)
            })
        }
        prefs.specialWarpPoolJson = arr.toString()
        prefs.specialWarpActiveId = entries.firstOrNull { it.active }?.id ?: ""
    }

    private fun slotAccountId(id: String): String =
        try { mobile.Mobile.slotAccountID(dir, id) } catch (_: Throwable) { "" }

    private fun dropAccounts(list: List<Entry>) {
        for (e in list) {
            try { mobile.Mobile.deleteSlot(dir, e.id) } catch (_: Throwable) { }
        }
    }

    // ---------------------------------------------------------------- запуск / остановка

    /** Включает режим и запускает фоновое поддержание пула (создание, замена мёртвых). */
    fun enableAndBootstrap(onProgress: (String) -> Unit = {}) {
        prefs.specialWarpMode = true
        startLoop(onProgress, firstDelayMs = 0L)
    }

    /** Вызывается службой при старте VPN: режим включён, а цикл не крутится (процесс перезапущен) — запустить. */
    fun ensureRunning() {
        if (!prefs.specialWarpMode) return
        if (maintainJob?.isActive == true) return
        startLoop({}, firstDelayMs = 4_000L)
    }

    private fun startLoop(onProgress: (String) -> Unit, firstDelayMs: Long) {
        maintainJob?.cancel()
        maintainJob = scope.launch(Dispatchers.IO) {
            if (firstDelayMs > 0) delay(firstDelayMs)
            var calmPasses = 0
            while (isActive && prefs.specialWarpMode) {
                try {
                    maintainOnce(onProgress)
                } catch (_: Throwable) { }
                val min = prefs.specialWarpCheckMin.coerceIn(0, 30)
                val baseMs = if (min <= 0) 180_000L else min * 60_000L
                // Патч 79: пока все запасные слоты зелёные, опрашиваем реже (×2, ×4), при первом красном — снова в обычном темпе.
                // Раньше 4 пробных движка каждые 3 мин держали радио и трафик без остановки (отчёт 11.12, МТС).
                val calm = try { entries.isNotEmpty() && entries.none { it.redStreak > 0 } } catch (_: Throwable) { false }
                calmPasses = if (calm) minOf(calmPasses + 1, 2) else 0
                delay(minOf(baseMs * (1L shl calmPasses), 30 * 60_000L))
            }
        }
    }

    fun disable() {
        prefs.specialWarpMode = false
        probing = false
        probeTargetId = null
        maintainJob?.cancel()
        maintainJob = null
    }

    private fun restart(reason: String) {
        if (!prefs.wantConnected) return
        val now = System.currentTimeMillis()
        if (now - lastRestartAt < 15_000L) return
        lastRestartAt = now
        try {
            ContextCompat.startForegroundService(
                ctx,
                Intent(ctx, HydraVpnService::class.java)
                    .setAction(HydraVpnService.ACTION_RESET)
                    .putExtra("level", "full") // TUN пересоздаём: ручной выбор конфига (full) лечил «нет трафика», soft оставлял старый TUN
                    .putExtra("src", reason),
            )
        } catch (_: Throwable) { }
    }

    // ---------------------------------------------------------------- результаты проверок

    /**
     * Результат проверки сервисов текущего туннеля.
     * @param confirmedFail провал YouTube подтверждён (два media-check подряд, не в прогреве): только тогда слот
     *   считается негодным — удаляется вместе с аккаунтом, активным становится следующий, на замену создаётся новый.
     * @return true, если сменили активный слот (службе нужно перезапустить туннель).
     */
    @Synchronized
    fun onServiceCheckResult(
        okTg: Boolean,
        okYt: Boolean,
        rttMs: Int,
        colo: String,
        confirmedFail: Boolean = false,
    ): Boolean {
        load()
        val targetId = probeTargetId ?: active?.id ?: primaryId
        if (targetId.isBlank()) return false
        // ядро ещё не поднято на этом слоте (работает по-старому): результат не его
        if (probeTargetId == null && appliedSlot != targetId) return false
        val now = System.currentTimeMillis()
        val countFail = confirmedFail || probeTargetId != null
        var firstOk = false
        entries = entries.map { e ->
            if (e.id != targetId) e
            else {
                if (okYt && e.successes == 0) firstOk = true
                e.copy(
                    okTg = okTg,
                    okYt = okYt,
                    rttMs = if (rttMs > 0) rttMs else e.rttMs,
                    colo = colo.ifBlank { e.colo },
                    successes = if (okYt) e.successes + 1 else e.successes,
                    fails = if (!okYt && countFail) e.fails + 1 else e.fails,
                    lastOk = if (okYt) now else e.lastOk,
                    lastCheck = now,
                    redStreak = if (okYt) 0 else e.redStreak + 1,
                    note = if (okYt) "yt ok" else if (countFail) "yt fail (tg=$okTg)" else "yt сомнителен, перепроверка",
                )
            }
        }
        if (firstOk) entries.firstOrNull { it.id == targetId }?.let { noteType(it.type, true) }
        // Патч 65: импорт + TG+YT ✔ → ещё раз закрепить параметры в памяти (рабочий принцип)
        if (okYt && okTg) {
            entries.firstOrNull { it.id == targetId }?.let { e ->
                if (e.confText.isNotBlank() && (e.note.contains("импорт") || e.locked)) {
                    try {
                        val keys = linkedSetOf("wifi:*", "cell:*")
                        try {
                            val cur = mobile.Mobile.getNetKey()?.trim().orEmpty()
                            if (cur.isNotEmpty() && cur != "default") keys.add(cur)
                        } catch (_: Throwable) { }
                        for (nk in keys) {
                            mobile.Mobile.learnFromImportedConf(dir, nk, e.confText)
                        }
                    } catch (_: Throwable) { }
                }
            }
        }
        save()
        prefs.specialWarpLastStatus = if (okYt) "ok" else "fail"
        if (probeTargetId == null && confirmedFail && !okYt && !isManual()) {
            return failoverFrom(targetId, removeFailed = true)
        }
        // Патч 91: YouTube жив, а Telegram (DC2/DC4) молчит на этом выходе — раньше слот при этом никогда не менялся
        // (замена требовала !okYt), и за 3 часа 15.12 Гидра сидела на HEL с мёртвым Telegram. Слот не удаляем, просто
        // уходим на другой, у которого Telegram не помечен мёртвым; не чаще раза в 4 мин.
        // Патч 114: «TG-туннель включён» не значит «TG-туннель работает». Отчёт МТС 21.12: туннель час искал вход (FRA/AMS/HKG не
        // подключались), Telegram не работал, а в пуле был слот с «TG ✔» (WARP-20) — но смена слота требовала выключенного
        // TG-туннеля и не происходила. Теперь туннель, который дольше 3 минут не поднят, считается выключенным.
        val tgUp = try { mobile.Mobile.tgTunnelState().startsWith("up") } catch (_: Throwable) { true }
        if (tgUp) tgDownSince = 0L else if (tgDownSince == 0L) tgDownSince = now
        val tgTunnelDeadLong = prefs.tgTunnel && !tgUp && tgDownSince != 0L && now - tgDownSince > 3 * 60_000L
        if (probeTargetId == null && confirmedFail && okYt && !okTg && (!prefs.tgTunnel || tgTunnelDeadLong) && !isManual() && now - lastTgSwitchAt > 4 * 60_000L) {
            val alt = entries.filter { it.id != targetId && it.okTg }.maxByOrNull { it.score() }
            if (alt != null) {
                lastTgSwitchAt = now
                setActive(alt.id, asPrimary = true)
                return true
            }
        }
        return false
    }

    @Volatile private var lastTgSwitchAt = 0L
    @Volatile private var tgDownSince = 0L // патч 114: с какого момента включённый TG-туннель не поднят (0 — поднят)

    /**
     * Слот провалился: убрать его (и аккаунт в ядре), выбрать следующий, дозаполнить пул фоном.
     * @return true, если есть на что переключиться.
     */
    @Synchronized
    fun failoverFrom(failedId: String, removeFailed: Boolean = true): Boolean {
        val gone = entries.firstOrNull { it.id == failedId }
        if (gone != null) noteType(gone.type, false)
        if (removeFailed && gone != null) {
            if (gone.locked) {
                // Патч 50: слот под замком не удаляем — только помечаем и уходим на другой
                entries = entries.map { if (it.id == failedId) it.copy(okYt = false, note = "под замком: не удаляю") else it }
            } else {
                dropAccounts(listOf(gone))
                entries = entries.filter { it.id != failedId }
            }
        }
        val others = entries.filter { it.id != failedId }
        val next = others.filter { it.okYt }.maxByOrNull { it.score() } ?: others.maxByOrNull { it.score() }
        scheduleReplenish()
        if (next == null) {
            if (entries.none { it.id == failedId }) primaryId = ""
            save()
            return false
        }
        setActive(next.id, asPrimary = true)
        return true
    }

    /**
     * Активный слот не подключается (ядро в состоянии connecting/reconnecting/failed дольше ~40 с): переходим на следующий.
     * Слот, который не подключился ни разу и подвёл второй раз, удаляется вместе с аккаунтом, а взамен создаётся новый.
     * @return true, если выбран другой слот (службе нужно перезапустить туннель).
     */
    @Synchronized
    fun onConnectFailure(): Boolean {
        load()
        if (isManual()) return false
        val a = active ?: return false
        entries = entries.map { if (it.id == a.id) it.copy(fails = it.fails + 1, okYt = false, note = "не подключается") else it }
        noteType(a.type, false)
        val a2 = entries.firstOrNull { it.id == a.id } ?: return false
        if (a2.fails >= 4 && a2.successes == 0 && !a2.locked) {
            dropAccounts(listOf(a2))
            entries = entries.filter { it.id != a.id }
        }
        val next = entries.filter { it.id != a.id }.maxByOrNull { it.score() }
        scheduleReplenish()
        if (next == null) {
            save()
            return false
        }
        setActive(next.id, asPrimary = true)
        return true
    }

    // ---------------------------------------------------------------- опрос резервов (вручную)

    /** Опросить следующий слот по кругу: временно активировать, перезапустить, дождаться проверки, вернуть основной. */
    suspend fun probeNextReserve(onProgress: (String) -> Unit = {}) {
        if (probing) return
        load()
        val list = entries
        if (list.isEmpty()) return
        rrIndex %= list.size
        val target = list[rrIndex]
        rrIndex = (rrIndex + 1) % list.size
        val restoreId = when {
            primaryId.isNotBlank() && entries.any { it.id == primaryId } -> primaryId
            else -> active?.id ?: target.id
        }
        if (target.id == restoreId) {
            onProgress("Основной слот ${target.name} проверяется обычной проверкой туннеля")
            return
        }
        probing = true
        probeTargetId = target.id
        onProgress("Проверяю слот ${target.name}…")
        setActive(target.id, asPrimary = false)
        lastRestartAt = 0L
        restart("probe ${target.name}")
        delay(24_000)
        load()
        probeTargetId = null
        probing = false
        if (restoreId.isNotBlank() && entries.any { it.id == restoreId }) {
            setActive(restoreId, asPrimary = true)
            lastRestartAt = 0L
            restart("restore")
            delay(3_000)
        }
        val t = entries.find { it.id == target.id }
        onProgress(
            "Слот ${target.name}: " + (t?.statusLabel() ?: "?") +
                " (TG ${if (t?.okTg == true) "✔" else "✘"} YT ${if (t?.okYt == true) "✔" else "✘"})"
        )
    }

    /** Проверить все слоты по очереди (кнопка). Долго: на каждый ~25 с, интернет может мигать. */
    suspend fun probeAll(onProgress: (String) -> Unit = {}) {
        load()
        val ids = entries.map { it.id }
        val restoreId = primaryId.ifBlank { active?.id ?: "" }
        for ((i, id) in ids.withIndex()) {
            if (!prefs.specialWarpMode) break
            val name = entries.find { it.id == id }?.name ?: id
            onProgress("Проверка ${i + 1}/${ids.size}: $name")
            probing = true
            probeTargetId = id
            setActive(id, asPrimary = false)
            lastRestartAt = 0L
            restart("probe-all $name")
            delay(24_000)
            load()
        }
        probeTargetId = null
        probing = false
        if (restoreId.isNotBlank() && entries.any { it.id == restoreId }) {
            setActive(restoreId, asPrimary = true)
            lastRestartAt = 0L
            restart("restore primary")
        }
        onProgress("Полный опрос завершён")
    }

    // ---------------------------------------------------------------- фоновый опрос запасных (патч 51)

    /**
     * Опросить запасные слоты В ФОНЕ, не останавливая основной туннель: ядро поднимает отдельный пробный движок на
     * виртуальном TUN, проходит стратегии слота и проверяет Telegram и YouTube. Самый давно проверенный слот — первым.
     * Результат пишется в слот; красные слоты потом чистятся обычным правилом (2 красных подряд → удалить и заменить новым).
     * @param maxN сколько слотов опросить за проход (по умолчанию 2: бережём батарею и трафик).
     */
    suspend fun probeReserves(maxN: Int = 4, force: Boolean = false, onProgress: (String) -> Unit = {}) {
        if (!prefs.specialWarpMode || !prefs.wantConnected || probing) return
        // Патч 88: на ТВ и слабых устройствах (912 МБ ОЗУ у Changhong) серии пробных движков каждые ~3 мин убивали процесс
        if (!force && lowResources()) return
        // Патч 71: пока основной туннель не поднят, запасные не опрашиваем (не мешаем поиску и не красим их зря)
        val mainUp = try { mobile.Mobile.engineStatus().startsWith("up") } catch (_: Throwable) { false }
        if (!mainUp) return
        load()
        val minAge = ((prefs.specialWarpCheckMin.coerceIn(0, 30).let { if (it <= 0) 3 else it }) * 60_000L * 8) / 10
        val now0 = System.currentTimeMillis()
        // Сначала никогда не проверенные и красные, потом остальные по давности
        val cands = entries
            .filter { !it.active && it.id != primaryId && (it.lastCheck == 0L || now0 - it.lastCheck >= minAge) }
            .sortedWith(
                compareBy<Entry> { if (it.lastCheck == 0L) 0 else 1 }          // не проверенные первыми
                    .thenBy { if (!it.okYt && it.fails > 0) 0 else 1 }         // красные следом
                    .thenBy { it.lastCheck }
            )
        var n = 0
        for (c in cands) {
            if (n >= maxN || !prefs.specialWarpMode || !prefs.wantConnected) break
            n++
            onProgress("Фоновый опрос ${c.name}…")
            val spec = c.customSpec.ifBlank { specFor(c.type) }
            val raw = withContext(Dispatchers.IO) {
                try { mobile.Mobile.probeSlot(dir, c.id, spec, 40L) } catch (t: Throwable) { "?|0|0|0|||${t.message}" }
            }
            applyProbeResult(c.id, raw)
            delay(1_500)
        }
        if (n > 0) onProgress("Опрошено запасных: $n")
    }

    /** ТВ-приставка или мало памяти: фоновые пробные движки здесь только мешают основному туннелю. */
    private fun lowResources(): Boolean = try {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val mi = android.app.ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        prefs.isLeanback() || am.isLowRamDevice || mi.totalMem < 2_500L * 1024 * 1024
    } catch (_: Throwable) { false }

    /** Патч 114: итог проверки Telegram по дата-центрам из ответа пробного движка (в отчёте видно, какой DC молчит). */
    private fun dcNote(msg: String, colo: String): String {
        val dc = msg.takeIf { it.isNotBlank() && it != "ok" } ?: return ""
        return " · " + dc + (if (colo.isNotBlank()) " ($colo)" else "")
    }

    /** Разбор ответа ядра: "R|yt|tg|rtt|colo|strategy|msg" (R: 1 — подключился, 0 — нет, ? — не считать). */
    @Synchronized
    private fun applyProbeResult(id: String, raw: String) {
        val p = raw.split("|", limit = 7)
        if (p.size < 7 || p[0] == "?") return
        val up = p[0] == "1"
        val yt = up && p[1] == "1"
        val tg = up && p[2] == "1"
        val rtt = p.getOrNull(3)?.toIntOrNull() ?: 0
        val colo = p.getOrNull(4).orEmpty()
        val msg = p.getOrNull(6).orEmpty()
        val now = System.currentTimeMillis()
        load()
        entries = entries.map { e ->
            if (e.id != id) e
            else e.copy(
                okTg = tg,
                okYt = yt,
                rttMs = if (up && rtt > 0) rtt else e.rttMs,
                colo = if (colo.isNotBlank()) colo else e.colo,
                successes = if (yt) e.successes + 1 else e.successes,
                fails = if (!yt) e.fails + 1 else e.fails,
                lastOk = if (yt) now else e.lastOk,
                lastCheck = now,
                redStreak = if (yt) 0 else e.redStreak + 1,
                note = when {
                    yt -> "опрос: YouTube ✔" + dcNote(msg, colo)
                    up -> "опрос: YouTube ✘ (TG ${if (tg) "✔" else "✘"})" + dcNote(msg, colo)
                    else -> "опрос: не поднялся — $msg"
                },
            )
        }
        entries.firstOrNull { it.id == id }?.let { if (yt && it.successes == 1) noteType(it.type, true) else if (!yt) noteType(it.type, false) }
        save()
    }

    // ---------------------------------------------------------------- поддержание пула

    private fun scheduleReplenish() {
        if (replenishing || !prefs.specialWarpMode) return
        replenishing = true
        scope.launch(Dispatchers.IO) {
            try {
                delay(2_000)
                maintainOnce { }
            } catch (_: Throwable) {
            } finally {
                replenishing = false
            }
        }
    }

    /**
     * Один проход: убрать слоты прошлых патчей без аккаунта, вычистить безнадёжные, дозаполнить до целевого размера
     * НОВЫМИ аккаунтами (по одному, с паузой: у Cloudflare есть лимит регистраций), убедиться, что ядро на активном слоте.
     */
    suspend fun maintainOnce(onProgress: (String) -> Unit = {}) {
        maintainLock.withLock {
            load()
            val now = System.currentTimeMillis()

            // 1) слоты патчей 33–38 были только подписями: аккаунта в ядре у них нет
            val legacy = entries.filter { !it.locked && slotAccountId(it.id).isEmpty() }
            if (legacy.isNotEmpty()) {
                entries = entries.filter { e -> legacy.none { it.id == e.id } }
                if (legacy.any { it.id == primaryId }) primaryId = ""
                onProgress("Убрано старых слотов без аккаунта: ${legacy.size}")
            }

            val manual = isManual()

            // 2) безнадёжные резервы — агрессивнее: красные не должны висеть вечно
            val before = entries
            // Чистим, когда есть хотя бы один живой слот (сеть не мертва целиком)
            val netOk = entries.any { it.okYt && it.successes > 0 }
            entries = entries.filter { e ->
                if (manual) return@filter true // ручной режим: ничего не удаляем
                if (e.locked) return@filter true
                // Активный/primary тоже можно снять, если он красный давно и есть замена
                val isProtected = (e.id == primaryId || e.active) && !netOk
                if (isProtected) return@filter true
                // Никогда не работал и уже 2+ провала
                if (e.fails >= 2 && e.successes == 0 && e.lastCheck > 0) return@filter false
                // Много провалов и давно не было успеха
                if (e.fails >= 3 && (e.lastOk == 0L || now - e.lastOk > 10 * 60_000L)) return@filter false
                // Два красных опроса подряд
                if (e.redStreak >= 2 && !e.okYt) return@filter false
                // Красный статус дольше 12 минут при живой сети
                if (netOk && !e.okYt && e.lastCheck > 0 && now - e.lastCheck > 12 * 60_000L &&
                    (e.fails >= 1 || e.redStreak >= 1)) return@filter false
                true
            }
            val removed = before.filter { b -> entries.none { it.id == b.id } }
            if (removed.isNotEmpty()) {
                dropAccounts(removed)
                removed.forEach { noteType(it.type, false) }
                onProgress("Удалено мёртвых слотов: ${removed.size}")
            }
            if (entries.none { it.active } && entries.isNotEmpty()) {
                setActive(entries.maxByOrNull { it.score() }!!.id, asPrimary = true)
            } else {
                save()
            }

            // 3) дозаполнение настоящими аккаунтами
            val target = prefs.specialWarpPoolSize
            var created = 0
            var failures = 0
            while (!manual && entries.size < target && created < 3 && failures < 2 && prefs.specialWarpMode) {
                val e = createOne(preferredType(), onProgress)
                if (e == null) {
                    failures++
                    delay(8_000)
                } else {
                    created++
                    delay(6_000)
                }
            }
            if (entries.none { it.active } && entries.isNotEmpty()) {
                setActive(entries.maxByOrNull { it.score() }!!.id, asPrimary = true)
            }

            // 3б) патч 51: фоновый опрос запасных слотов отдельным движком (основной туннель не трогаем)
            if (!manual) probeReserves(4, onProgress = onProgress)

            // 4) ядро должно работать на активном слоте
            val act = active
            if (act != null && appliedSlot != act.id && !probing) {
                restart("слот ${act.name} готов")
            }
        }
    }

    // ---------------------------------------------------------------- статистика типов

    private fun typeStats(): JSONObject =
        try { JSONObject(prefs.specialWarpTypeStats) } catch (_: Throwable) { JSONObject() }

    private fun noteType(type: String, ok: Boolean) {
        try {
            val st = typeStats()
            val o = st.optJSONObject(type) ?: JSONObject()
            val key = if (ok) "ok" else "fail"
            o.put(key, o.optInt(key) + 1)
            if (o.optInt("ok") + o.optInt("fail") > 40) { // забывание: условия сети меняются
                o.put("ok", o.optInt("ok") / 2)
                o.put("fail", o.optInt("fail") / 2)
            }
            st.put(type, o)
            prefs.specialWarpTypeStats = st.toString()
        } catch (_: Throwable) { }
    }

    /** Тип нового слота: чаще берём то, что в этой сети живёт, но разнообразие сохраняем. */
    private fun preferredType(): String {
        val types = prefs.specialWarpTypes.split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .ifEmpty { listOf("amnezia", "amnezia_quic", "amnezia_stun", "masque_h3", "wireguard") }
        val st = typeStats()
        return types.maxByOrNull { t ->
            val o = st.optJSONObject(t)
            val ok = o?.optInt("ok") ?: 0
            val f = o?.optInt("fail") ?: 0
            val rate = (ok + 1.0) / (ok + f + 2.0)
            rate / (1.0 + entries.count { it.type == t })
        } ?: types.first()
    }

    private fun nextName(): String {
        val max = entries.mapNotNull { it.name.removePrefix("WARP-").toIntOrNull() }.maxOrNull() ?: 0
        return "WARP-${max + 1}"
    }

    // ---------------------------------------------------------------- создание / управление

    /**
     * Патч 58: суточного лимита нет (в патче 55 стоял жёсткий потолок 20 в сутки, он съедался автозаменой слотов
     * и оставлял пул пустым до завтра). Пауза включается только если Cloudflare сам отвечает «rate_limited»
     * несколько раз подряд — на 10 минут, а не на сутки. Возвращает, сколько миллисекунд ещё ждать (0 — можно).
     */
    @Volatile private var rejectStreak = 0

    private fun regPauseLeftMs(): Long = synchronized(this) {
        val f = java.io.File(dir, "reg_pause.txt")
        val until = try { f.readText().trim().toLong() } catch (_: Throwable) { 0L }
        val left = until - System.currentTimeMillis()
        if (left > 0L) left else 0L
    }

    private fun regPauseSet(ms: Long) = synchronized(this) {
        try { java.io.File(dir, "reg_pause.txt").writeText((System.currentTimeMillis() + ms).toString()) } catch (_: Throwable) { }
    }

    /** Создаёт слот с НОВЫМ аккаунтом WARP (регистрация синхронная; при лимите Cloudflare ждёт и повторяет). */
    suspend fun createOne(type: String, onProgress: (String) -> Unit = {}): Entry? =
        withContext(Dispatchers.IO) {
            onProgress("Регистрирую ${typeLabel(type)}…")
            val id = UUID.randomUUID().toString().replace("-", "").take(8)
            val wg = !type.startsWith("masque")
            val pauseMs = regPauseLeftMs()
            if (pauseMs > 0L) {
                onProgress("Cloudflare временно ограничил регистрацию — пауза ещё ${pauseMs / 60_000L + 1} мин")
                return@withContext null
            }
            var rep = account.registerSlotBlocking(id, wg)
            var tries = 0
            while (!rep.startsWith("OK") && rep.contains("rate_limited") && tries < 2) {
                tries++
                onProgress("Лимит регистраций, жду 25 с…")
                delay(25_000)
                rep = account.registerSlotBlocking(id, wg)
            }
            if (!rep.startsWith("OK") && rep.contains("rate_limited")) regPauseSet(10 * 60_000L)
            if (!rep.startsWith("OK")) {
                onProgress("Ошибка ${typeLabel(type)}: " + rep.lineSequence().firstOrNull().orEmpty())
                return@withContext null
            }
            // Патч 67: как warp-ru — j4 + I1 на клиенте
            var conf = ""
            if (wg) {
                conf = try { mobile.Mobile.finalizeSlotAmnezia(dir, id).orEmpty() } catch (_: Throwable) { "" }
            }
            if (conf.isBlank()) {
                conf = try { mobile.Mobile.exportSlotConfig(dir, id).orEmpty() } catch (_: Throwable) { "" }
            }
            // Патч 73: проверка «при рождении» — аккаунт, не пропускающий данные, в пул не попадает.
            // Только при поднятом основном туннеле: иначе нельзя отличить плохой аккаунт от мёртвой сети.
            var verified = false
            val mainUp = try { mobile.Mobile.engineStatus().startsWith("up") } catch (_: Throwable) { false }
            if (wg && mainUp) {
                onProgress("Проверяю новый аккаунт…")
                val raw = try { mobile.Mobile.probeSlot(dir, id, specFor(type), 40L) } catch (_: Throwable) { "?|0|0|0|||" }
                val p = raw.split("|")
                val dead = p.getOrNull(0) == "0" ||
                    (p.getOrNull(0) == "1" && p.getOrNull(1) == "0" && p.getOrNull(2) == "0")
                if (dead) {
                    try { mobile.Mobile.deleteSlot(dir, id) } catch (_: Throwable) { }
                    rejectStreak++
                    if (rejectStreak >= 3) {
                        regPauseSet(30 * 60_000L)
                        rejectStreak = 0
                        onProgress("3 аккаунта подряд не прошли проверку — пауза регистрации 30 мин")
                    } else {
                        onProgress("Аккаунт не пропускает данные — не добавляю")
                    }
                    return@withContext null
                }
                if (p.getOrNull(0) == "1") {
                    verified = true
                    rejectStreak = 0
                    conf = try { mobile.Mobile.exportSlotConfig(dir, id).orEmpty() } catch (_: Throwable) { conf }
                }
            }
            val endpoint = Regex("""Endpoint\s*=\s*(\S+)""", RegexOption.IGNORE_CASE)
                .find(conf)?.groupValues?.getOrNull(1).orEmpty()
            val created = synchronized(this@WarpPoolManager) {
                val ne = Entry(
                    id = id,
                    type = type,
                    name = nextName(),
                    endpoint = endpoint,
                    active = entries.isEmpty(),
                    note = if (verified) "создан и проверен" else if (wg) "создан AWG (j4+I1), ждёт проверки" else "создан, ждёт проверки",
                    confText = conf,
                )
                entries = entries + ne
                if (ne.active) setActive(ne.id, asPrimary = true) else save()
                ne
            }
            onProgress("Готово: ${created.name} (${typeLabel(type)})")
            created
        }

    @Synchronized
    fun setActive(id: String, asPrimary: Boolean = true) {
        entries = entries.map { it.copy(active = it.id == id) }
        if (asPrimary) primaryId = id
        // Патч 52: endpoint активного слота уходит в ядро как preferred edge
        prefs.specialWarpEndpoint = entries.firstOrNull { it.id == id }?.endpoint.orEmpty()
        save()
    }

    /** Патч 52: задать endpoint слота (host:port), например 162.159.192.6:2408 */
    @Synchronized
    fun setEndpoint(id: String, hostPort: String): String {
        val v = hostPort.trim()
        if (v.isNotEmpty() &&
            !Regex("""^[0-9a-fA-F.:\[\]]+:\d{2,5}$""").matches(v) &&
            !Regex("""^[a-zA-Z0-9.-]+:\d{2,5}$""").matches(v)
        ) {
            return "Формат: host:port, например 162.159.192.6:2408"
        }
        entries = entries.map { if (it.id == id) it.copy(endpoint = v) else it }
        if (entries.any { it.id == id && it.active }) prefs.specialWarpEndpoint = v
        save()
        return ""
    }

    @Synchronized
    fun remove(id: String) {
        val gone = entries.firstOrNull { it.id == id } ?: return
        if (gone.locked) return // патч 50: под замком не удаляется (сначала снять замок)
        entries = entries.filter { it.id != id }
        dropAccounts(listOf(gone))
        if (primaryId == id) primaryId = ""
        if (entries.none { it.active } && entries.isNotEmpty()) {
            setActive(entries.maxByOrNull { it.score() }!!.id, asPrimary = true)
        } else {
            save()
        }
        if (gone.active) restart("слот ${gone.name} удалён")
        scheduleReplenish()
    }

    @Synchronized
    fun clear() {
        dropAccounts(entries.filter { !it.locked })
        entries = entries.filter { it.locked } // патч 50: слоты под замком остаются
        if (entries.none { it.id == primaryId }) primaryId = ""
        save()
    }

    /** Патч 50: замок на слоте. */
    @Synchronized
    fun setLocked(id: String, locked: Boolean) {
        entries = entries.map { if (it.id == id) it.copy(locked = locked) else it }
        save()
    }

    /**
     * Патч 63: импорт стороннего WireGuard/WARP .conf в пул (буфер, файл, QR→текст).
     * Слот сразу под замком («Не удалять»), чтобы автоочистка не снесла чужой ключ.
     * @return "OK:WARP-N" или "ERR:…"
     */
    @Synchronized
    /**
     * Патч 140: запасной путь — конфиг с открытого генератора awgconfig.com (github.com/HereIamGosu/amnezia-config-gen).
     * Ключ создаётся на их сервере, поэтому только по нажатию. Блокирующий вызов: не из главного потока.
     */
    fun fetchFallbackConf(): String = try {
        val c = java.net.URL("https://awgconfig.com/api/warp?mode=legacy&endpointMode=lab").openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 40000
        c.setRequestProperty("User-Agent", "Hydra")
        try {
            if (c.responseCode != 200) "ERR:сайт ответил ${c.responseCode}"
            else {
                val body = c.inputStream.bufferedReader().use { it.readText() }
                val b64 = org.json.JSONObject(body).optString("content")
                if (b64.isEmpty()) "ERR:сайт не прислал конфиг"
                else String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT), Charsets.UTF_8)
            }
        } finally {
            c.disconnect()
        }
    } catch (t: Throwable) {
        "ERR:" + (t.message ?: "нет связи")
    }

    fun importFromConfig(text: String): String {
        val raw = text.trim()
        if (raw.isEmpty()) return "ERR:пустой текст"
        if (!raw.contains("[Interface]", ignoreCase = true) && !raw.contains("PrivateKey", ignoreCase = true)) {
            return "ERR:нужен WireGuard/WARP .conf ([Interface] + PrivateKey)"
        }
        val id = java.util.UUID.randomUUID().toString().replace("-", "").take(8)
        val err = try {
            mobile.Mobile.importSlotConfig(dir, id, raw)
        } catch (t: Throwable) {
            t.message ?: "error"
        }
        if (!err.isNullOrEmpty()) return "ERR:$err"
        val endpoint = Regex("""Endpoint\s*=\s*(\S+)""", RegexOption.IGNORE_CASE)
            .find(raw)?.groupValues?.getOrNull(1).orEmpty()
        val name = nextName()
        val ne = Entry(
            id = id,
            type = "wg",
            name = name,
            endpoint = endpoint,
            active = entries.isEmpty(),
            note = "импорт (сторонний)",
            confText = raw,
            locked = true,
            customSpec = "",
        )
        entries = entries + ne
        if (ne.active) setActive(ne.id, asPrimary = true) else save()
        // Патч 65: импорт учит wifi:*, cell:* и текущую сеть (не только Wi‑Fi)
        try {
            val keys = linkedSetOf("wifi:*", "cell:*")
            try {
                val cur = mobile.Mobile.getNetKey()?.trim().orEmpty()
                if (cur.isNotEmpty() && cur != "default") keys.add(cur)
            } catch (_: Throwable) { }
            var total = 0
            for (nk in keys) {
                total += try { mobile.Mobile.learnFromImportedConf(dir, nk, raw).toInt() } catch (_: Throwable) { 0 }
            }
            if (total > 0) {
                android.util.Log.i("Hydra", "import learn: $total → ${keys.joinToString()} from $endpoint")
            }
        } catch (_: Throwable) { }
        return "OK:$name"
    }

    /**
     * Патч 50: правка слота. Менять можно имя, тип (только в пределах того же вида: WireGuard-типы между собой,
     * MASQUE между собой; вид задаётся аккаунтом при создании) и свою маску стратегий (wg:j4,h3 / h3:* / h2:*).
     * @return текст ошибки или пустая строка.
     */
    @Synchronized
    fun updateEntry(id: String, name: String, type: String, customSpec: String): String {
        val e = entries.firstOrNull { it.id == id } ?: return "слот не найден"
        val spec = customSpec.trim().lowercase()
        if (spec.isNotEmpty() && !Regex("^(wg|h3|h2):[a-z0-9*,]*$").matches(spec)) {
            return "Маска должна быть вида wg:j4,h3 или wg:* или h3:* или h2:*"
        }
        val sameKind = type.startsWith("masque") == e.type.startsWith("masque")
        entries = entries.map {
            if (it.id == id) it.copy(name = name.trim().ifBlank { it.name }, type = if (sameKind) type else it.type, customSpec = spec, note = "изменён вручную") else it
        }
        save()
        return ""
    }

    /**
     * Быстрая смена на главном экране — следующий слот по кругу в стабильном порядке
     * (по дате создания), а не по score. Иначе прыгает только между 2–3 «зелёными».
     */
    @Synchronized
    fun switchNext(): String {
        load()
        val list = stableOrder()
        if (list.size < 2) return "В пуле нет другого конфига"
        val cur = list.indexOfFirst { it.active }.let { if (it < 0) 0 else it }
        val next = list[(cur + 1) % list.size]
        setActive(next.id, asPrimary = true)
        return "Переключаю на ${next.name} (${typeLabel(next.type)}) · ${cur + 1}/${list.size} → ${(cur + 1) % list.size + 1}/${list.size}"
    }

    fun typesOfSameKind(type: String): List<String> =
        if (type.startsWith("masque")) listOf("masque_h3", "masque_h2")
        else listOf("amnezia", "amnezia_quic", "amnezia_stun", "wireguard")

    fun entry(id: String): Entry? = entries.firstOrNull { it.id == id }

    companion object {
        val FAR_COLOS = setOf("HKG", "SIN", "NRT", "KIX", "ICN", "SYD", "MEL", "BOM", "DEL", "GRU", "LAX", "SJC", "SEA", "DFW", "ORD", "IAD", "EWR", "MIA", "ATL", "YYZ", "JNB")
        /** Слот, на котором ядро реально поднято сейчас (ставится в applyActiveToCore при старте туннеля). */
        @Volatile var appliedSlot: String = ""

        /**
         * «Вкус» стратегий для типа слота.
         * На МТС (и многих операторах) живёт почти только h3-пролог на :2408.
         * j4/q3/s3 часто дают рукопожатие без данных — поэтому h3 ставим первым.
         */
        fun specFor(type: String): String = when (type) {
            "amnezia" -> "wg:h3,j4"          // h3 первым — на МТС это основной рабочий путь
            "amnezia_quic" -> "wg:h3,q3,q3r"  // h3 первым, quic как запас
            "amnezia_stun" -> "wg:h3,s3"      // stun один почти всегда мёртв на МТС
            "wireguard" -> "wg:h3,*"
            "masque_h3" -> "h3:*"
            "masque_h2" -> "h2:*"
            else -> ""
        }

        /**
         * Сообщает ядру, на каком слоте подниматься. Служба вызывает это перед каждым стартом туннеля.
         * Режим выключен или слота нет — обычная работа (глобальные аккаунты, все стратегии).
         */
        fun applyActiveToCore(prefs: Prefs) {
            var id = ""
            var spec = ""
            if (prefs.specialWarpMode) {
                try {
                    val want = prefs.specialWarpActiveId
                    val arr = JSONArray(prefs.specialWarpPoolJson)
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        if (want.isNotEmpty() && o.optString("id") == want) {
                            id = want
                            spec = o.optString("customSpec").ifBlank { specFor(o.optString("type")) }
                            break
                        }
                    }
                } catch (_: Throwable) { }
            }
            appliedSlot = id
            try { mobile.Mobile.setPoolSlot(id, spec) } catch (_: Throwable) { }
        }

        fun typeLabel(t: String): String = when (t) {
            "amnezia" -> "AmneziaWG"
            "amnezia_quic" -> "AmneziaWG + QUIC"
            "amnezia_stun" -> "AmneziaWG + STUN"
            "masque_h3" -> "MASQUE HTTP/3"
            "masque_h2" -> "MASQUE HTTP/2"
            "wireguard" -> "WireGuard"
            else -> t
        }
    }
}
