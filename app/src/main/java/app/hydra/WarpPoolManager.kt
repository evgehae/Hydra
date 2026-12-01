package app.hydra

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Пул WARP-конфигов (PATCH36).
 * - В «Подробно» хранится текст .conf (Interface/Peer).
 * - Автоопрос round-robin по ВСЕМ слотам: временно активирует → ждёт проверку → возвращает primary.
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
        /** Полный текст WireGuard/Amnezia конфига для «Подробно». */
        val confText: String = "",
    ) {
        fun score(): Double {
            // PATCH37: главный вес — YouTube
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
            return svc * 3 + ratio * 2 + rttScore + fresh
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
    /** Пользовательский/основной активный — после probe всегда возвращаемся сюда (если жив). */
    @Volatile private var primaryId: String = ""
    /** Слот, который сейчас специально опрашиваем. */
    @Volatile private var probeTargetId: String? = null
    private var rrIndex: Int = 0

    val pool: List<Entry> get() = entries
    val active: Entry? get() = entries.firstOrNull { it.active }
    val isProbing: Boolean get() = probing

    fun activeSummary(): String {
        val a = active ?: return ""
        return "${a.name} · ${typeLabel(a.type)} · ${a.statusLabel()}"
    }

    init { load() }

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
                )
            }
            entries = list
            if (primaryId.isEmpty()) {
                primaryId = entries.firstOrNull { it.active }?.id
                    ?: prefs.specialWarpActiveId
            }
        } catch (_: Throwable) {
            entries = emptyList()
        }
    }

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
            })
        }
        prefs.specialWarpPoolJson = arr.toString()
        prefs.specialWarpActiveId = entries.firstOrNull { it.active }?.id ?: ""
    }

    fun enableAndBootstrap(onProgress: (String) -> Unit = {}) {
        prefs.specialWarpMode = true
        maintainJob?.cancel()
        maintainJob = scope.launch(Dispatchers.IO) {
            onProgress("Создаю первый конфиг…")
            if (entries.isEmpty()) createOne(preferredType(), onProgress)
            if (entries.none { it.active } && entries.isNotEmpty()) {
                setActive(entries.first().id, asPrimary = true)
            }
            onProgress("Автоопрос пула…")
            while (isActive && prefs.specialWarpMode) {
                try {
                    // PATCH38: без авто-опроса резервов (не мигаем интернет).
                    // Только чистка мёртвых / дозаполнение. YT-check — у активного туннеля.
                    maintainOnce(onProgress)
                } catch (_: Throwable) { }
                val min = prefs.specialWarpCheckMin.coerceIn(0, 30)
                val waitMs = if (min <= 0) 180_000L else min * 60_000L
                delay(waitMs)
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

    /**
     * Результат проверки сервисов текущего туннеля.
     * Если идёт probe — пишем в probeTarget; иначе в active/primary.
     * @return true если сменили active (failover).
     */
    fun onServiceCheckResult(
        okTg: Boolean,
        okYt: Boolean,
        rttMs: Int,
        colo: String,
    ): Boolean {
        load()
        val targetId = probeTargetId ?: active?.id ?: primaryId
        if (targetId.isBlank()) return false
        val now = System.currentTimeMillis()
        entries = entries.map { e ->
            if (e.id != targetId) e
            else {
                // PATCH37: успех/провал конфига = YouTube
                val ok = okYt
                e.copy(
                    okTg = okTg,
                    okYt = okYt,
                    rttMs = if (rttMs > 0) rttMs else e.rttMs,
                    colo = colo.ifBlank { e.colo },
                    successes = if (ok) e.successes + 1 else e.successes,
                    fails = if (!ok) e.fails + 1 else e.fails,
                    lastOk = if (ok) now else e.lastOk,
                    lastCheck = now,
                    note = if (ok) "yt ok" else "yt fail (tg=$okTg)",
                )
            }
        }
        save()
        prefs.specialWarpLastStatus = if (okYt) "ok" else "fail"

        // PATCH38: 1 fail YouTube → убрать слот и перейти на следующий
        if (probeTargetId == null && !okYt) {
            return failoverFrom(targetId, removeFailed = true)
        }
        return false
    }

    fun failoverFrom(failedId: String, removeFailed: Boolean = true): Boolean {
        if (removeFailed) {
            entries = entries.filter { it.id != failedId }
        }
        val next = entries
            .filter { it.okYt }
            .maxByOrNull { it.score() }
            ?: entries.maxByOrNull { it.score() }
        if (next == null) {
            primaryId = ""
            save()
            return false
        }
        setActive(next.id, asPrimary = true)
        return true
    }

    /**
     * Опросить следующий слот (round-robin).
     * Временно делает его active, просит restart VPN, ждёт проверку, возвращает primary.
     */
    suspend fun probeNextReserve(onProgress: (String) -> Unit = {}) {
        if (probing) return
        load()
        if (entries.isEmpty()) return
        val list = entries
        if (list.isEmpty()) return
        rrIndex %= list.size
        val target = list[rrIndex]
        rrIndex = (rrIndex + 1) % list.size

        val restoreId = when {
            primaryId.isNotBlank() && entries.any { it.id == primaryId } -> primaryId
            else -> active?.id ?: target.id
        }
        // если primary сам в очереди — просто ждём обычную проверку туннеля
        if (target.id == restoreId) {
            onProgress("Опрос primary ${target.name} (текущий туннель)")
            return
        }

        probing = true
        probeTargetId = target.id
        onProgress("Проверяю резерв ${target.name}…")
        setActive(target.id, asPrimary = false)
        withContext(Dispatchers.Main) {
            WarpPoolHolder.restartVpn?.invoke("probe ${target.name}")
        }
        // ждём connect + service check
        delay(22_000)
        load()
        probeTargetId = null
        probing = false
        // вернуть primary
        if (restoreId.isNotBlank()) {
            setActive(restoreId, asPrimary = true)
            withContext(Dispatchers.Main) {
                WarpPoolHolder.restartVpn?.invoke("restore $restoreId")
            }
            delay(3_000)
        }
        val t = entries.find { it.id == target.id }
        onProgress(
            "Резерв ${target.name}: " + (t?.statusLabel() ?: "?") +
                " (TG ${if (t?.okTg == true) "✔" else "✘"} YT ${if (t?.okYt == true) "✔" else "✘"})"
        )
    }

    /** Проверить все слоты по очереди (кнопка). Долго, но даёт полную картину. */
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
            withContext(Dispatchers.Main) {
                WarpPoolHolder.restartVpn?.invoke("probe-all $name")
            }
            delay(22_000)
            load()
        }
        probeTargetId = null
        probing = false
        if (restoreId.isNotBlank()) {
            setActive(restoreId, asPrimary = true)
            withContext(Dispatchers.Main) {
                WarpPoolHolder.restartVpn?.invoke("restore primary")
            }
        }
        onProgress("Полный опрос завершён")
    }

    suspend fun maintainOnce(onProgress: (String) -> Unit = {}) {
        load()
        val now = System.currentTimeMillis()
        val target = prefs.specialWarpPoolSize
        val before = entries.size
        val alive = entries.filter { e ->
            if (e.id == primaryId || e.active) return@filter true
            if (e.fails >= 3 && e.successes == 0 && e.lastCheck > 0) return@filter false
            if (e.fails >= 5 && now - e.lastOk > 20 * 60_000L) return@filter false
            if (e.fails >= 8) return@filter false
            true
        }
        if (alive.size != before) {
            entries = alive
            if (entries.none { it.active } && entries.isNotEmpty()) {
                setActive(entries.maxByOrNull { it.score() }!!.id, asPrimary = true)
            }
            save()
            onProgress("Удалено мёртвых: ${before - alive.size}")
        }
        // дописать confText, если пусто (слоты со старого патча)
        var filled = false
        entries = entries.map { e ->
            if (e.confText.isNotBlank()) e
            else {
                val conf = try { account.exportWg() } catch (_: Throwable) { "" }
                if (conf.isBlank()) e
                else {
                    filled = true
                    val ep = Regex("""Endpoint\s*=\s*(\S+)""", RegexOption.IGNORE_CASE)
                        .find(conf)?.groupValues?.getOrNull(1).orEmpty()
                    e.copy(confText = conf, endpoint = e.endpoint.ifBlank { ep })
                }
            }
        }
        if (filled) save()

        val need = target - entries.size
        if (need > 0) {
            onProgress("Создаю резервы: +$need")
            repeat(need) {
                createOne(preferredType(), onProgress)
                delay(800)
            }
        }
        save()
    }

    private fun preferredType(): String {
        val types = prefs.specialWarpTypes.split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .ifEmpty { listOf("amnezia", "amnezia_quic", "masque_h3", "wireguard") }
        val counts = types.associateWith { t -> entries.count { it.type == t } }
        return counts.minByOrNull { it.value }?.key ?: types.first()
    }

    suspend fun createOne(type: String, onProgress: (String) -> Unit = {}): Entry? =
        withContext(Dispatchers.IO) {
            onProgress("Регистрирую $type…")
            try {
                when (type) {
                    "masque_h3", "masque_h2" -> account.ensureAll()
                    else -> account.registerWg()
                }
                // текст конфига для «Подробно»
                var conf = try { account.exportWg() } catch (_: Throwable) { "" }
                if (conf.isBlank()) {
                    conf = try { account.export() } catch (_: Throwable) { "" }
                }
                val endpoint = Regex("""Endpoint\s*=\s*(\S+)""", RegexOption.IGNORE_CASE)
                    .find(conf)?.groupValues?.getOrNull(1).orEmpty()
                val id = UUID.randomUUID().toString().take(8)
                val name = "WARP-${entries.size + 1}"
                val e = Entry(
                    id = id,
                    type = type,
                    name = name,
                    endpoint = endpoint,
                    active = entries.isEmpty(),
                    note = "создан, ждёт проверки",
                    confText = conf,
                )
                entries = entries + e
                if (e.active) setActive(e.id, asPrimary = true)
                else save()
                onProgress("Готово: $name ($type)")
                e
            } catch (t: Throwable) {
                onProgress("Ошибка $type: ${t.message}")
                null
            }
        }

    fun setActive(id: String, asPrimary: Boolean = true) {
        entries = entries.map { it.copy(active = it.id == id) }
        if (asPrimary) primaryId = id
        save()
    }

    fun remove(id: String) {
        entries = entries.filter { it.id != id }
        if (primaryId == id) primaryId = ""
        if (entries.none { it.active } && entries.isNotEmpty()) {
            setActive(entries.maxByOrNull { it.score() }!!.id, asPrimary = true)
        }
        save()
    }

    fun clear() {
        entries = emptyList()
        primaryId = ""
        save()
    }

    fun entry(id: String): Entry? = entries.firstOrNull { it.id == id }

    companion object {
        fun typeLabel(t: String): String = when (t) {
            "amnezia" -> "AmneziaWG"
            "amnezia_quic" -> "AmneziaWG + QUIC"
            "masque_h3" -> "MASQUE HTTP/3"
            "masque_h2" -> "MASQUE HTTP/2"
            "wireguard" -> "WireGuard"
            else -> t
        }
    }
}
