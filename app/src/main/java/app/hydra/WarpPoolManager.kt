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
 * Пул WARP-конфигов для режима «Особые подключения» (PATCH35).
 *
 * Авторежим:
 * - после проверки сервисов обновляются метрики активного;
 * - мёртвые (много fails, нет недавнего ok) удаляются;
 * - пул дозаполняется до N;
 * - при падении активного — failover на лучший резерв.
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
    ) {
        fun score(): Double {
            val svc = (if (okTg) 2.0 else 0.0) + (if (okYt) 2.0 else 0.0)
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

        /** green = ok, red = known bad, amber = not probed yet */
        fun statusColor(): String = when {
            okTg && okYt -> "green"
            fails > 0 && !okTg && !okYt -> "red"
            successes == 0 && fails == 0 -> "amber"
            else -> "red"
        }

        fun statusLabel(): String = when (statusColor()) {
            "green" -> "рабочий"
            "red" -> "не отвечает"
            else -> "ожидает проверки"
        }
    }

    @Volatile private var entries: List<Entry> = emptyList()
    @Volatile private var maintainJob: Job? = null

    val pool: List<Entry> get() = entries
    val active: Entry? get() = entries.firstOrNull { it.active }

    fun activeSummary(): String {
        val a = active ?: return ""
        val st = a.statusLabel()
        return "${a.name} · ${typeLabel(a.type)} · $st"
    }

    fun activeIsHealthy(): Boolean {
        val a = active ?: return false
        return a.okTg && a.okYt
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
                )
            }
            entries = list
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
            if (entries.isEmpty()) {
                createOne(preferredType(), onProgress)
            }
            if (entries.none { it.active } && entries.isNotEmpty()) {
                setActive(entries.first().id)
            }
            onProgress("Держу пул в фоне…")
            while (isActive && prefs.specialWarpMode) {
                try {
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
        maintainJob?.cancel()
        maintainJob = null
    }

    /** Вызывается из VpnService после проверки сервисов. */
    fun onServiceCheckResult(
        okTg: Boolean,
        okYt: Boolean,
        rttMs: Int,
        colo: String,
    ): Boolean {
        load()
        val act = active
        if (act == null) {
            // нет активного — создать слот и привязать
            if (entries.isEmpty()) return false
            setActive(entries.maxByOrNull { it.score() }!!.id)
        }
        val id = active?.id ?: return false
        val now = System.currentTimeMillis()
        entries = entries.map { e ->
            if (e.id != id) e
            else {
                val ok = okTg && okYt
                e.copy(
                    okTg = okTg,
                    okYt = okYt,
                    rttMs = if (rttMs > 0) rttMs else e.rttMs,
                    colo = colo.ifBlank { e.colo },
                    successes = if (ok) e.successes + 1 else e.successes,
                    fails = if (!ok) e.fails + 1 else e.fails,
                    lastOk = if (ok) now else e.lastOk,
                    lastCheck = now,
                    note = if (ok) "ok" else "tg=${okTg} yt=${okYt}",
                )
            }
        }
        save()
        prefs.specialWarpLastStatus = if (okTg && okYt) "ok" else "fail"

        // failover если строгий gate и сервисы мертвы
        if ((!okTg || !okYt) && prefs.specialWarpStrictGate) {
            return failoverFrom(id)
        }
        return false
    }

    /** Переключить на лучший резерв. true = сменили active. */
    fun failoverFrom(failedId: String): Boolean {
        entries = entries.map {
            if (it.id == failedId)
                it.copy(okTg = false, okYt = false, fails = it.fails + 0) // already counted
            else it
        }
        val next = entries
            .filter { it.id != failedId }
            .sortedByDescending { it.score() }
            .firstOrNull()
        if (next == null) {
            save()
            return false
        }
        setActive(next.id)
        return true
    }

    suspend fun maintainOnce(onProgress: (String) -> Unit = {}) {
        load()
        val now = System.currentTimeMillis()
        val target = prefs.specialWarpPoolSize

        // 1. Удалить мёртвые: много fails, давно не ok
        val before = entries.size
        val alive = entries.filter { e ->
            if (e.active) return@filter true // активный не трогаем здесь
            if (e.fails >= 3 && e.successes == 0) return@filter false
            if (e.fails >= 5 && now - e.lastOk > 20 * 60_000L) return@filter false
            if (e.fails >= 8) return@filter false
            true
        }
        if (alive.size != before) {
            val removed = before - alive.size
            entries = alive
            if (entries.none { it.active } && entries.isNotEmpty()) {
                setActive(entries.maxByOrNull { it.score() }!!.id)
            }
            save()
            onProgress("Удалено мёртвых: $removed")
        }

        // 2. Добить до target
        var need = target - entries.size
        if (need > 0) {
            onProgress("Создаю резервы: +$need")
            repeat(need) {
                createOne(preferredType(), onProgress)
                delay(800)
            }
        }

        // 3. Сортировка
        val actId = active?.id
        entries = entries.sortedByDescending { it.score() }
        if (actId != null) {
            entries = entries.map { it.copy(active = it.id == actId) }
        }
        save()
        onProgress("Пул: ${entries.size}/$target, активный: ${active?.name ?: "—"}")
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
                val id = UUID.randomUUID().toString().take(8)
                val name = "WARP-${entries.size + 1}"
                val e = Entry(
                    id = id,
                    type = type,
                    name = name,
                    active = entries.isEmpty(),
                    note = "создан, ждёт проверки",
                )
                entries = entries + e
                if (e.active) {
                    entries = entries.map { it.copy(active = it.id == e.id) }
                }
                save()
                onProgress("Готово: $name ($type)")
                e
            } catch (t: Throwable) {
                onProgress("Ошибка $type: ${t.message}")
                null
            }
        }

    fun setActive(id: String) {
        entries = entries.map { it.copy(active = it.id == id) }
        save()
    }

    fun updateMetrics(id: String, okTg: Boolean, okYt: Boolean, rttMs: Int, colo: String) {
        onServiceCheckResult(okTg, okYt, rttMs, colo)
    }

    fun markFailed(id: String) {
        val now = System.currentTimeMillis()
        entries = entries.map {
            if (it.id == id)
                it.copy(
                    fails = it.fails + 1,
                    okTg = false,
                    okYt = false,
                    lastCheck = now,
                    note = "marked failed",
                )
            else it
        }
        failoverFrom(id)
    }

    fun remove(id: String) {
        entries = entries.filter { it.id != id }
        if (entries.none { it.active } && entries.isNotEmpty()) {
            setActive(entries.maxByOrNull { it.score() }!!.id)
        }
        save()
    }

    fun clear() {
        entries = emptyList()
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
