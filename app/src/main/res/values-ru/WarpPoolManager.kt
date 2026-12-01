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
 * Менеджер пула WARP-конфигов для режима «Особые подключения».
 *
 * Не требует root. Использует уже существующие Mobile.register* / export*.
 * Хранит метрики в Prefs.specialWarpPoolJson.
 *
 * Типы:
 *   amnezia       — AmneziaWG с junk (Jc/Jmin/Jmax)
 *   amnezia_quic  — AmneziaWG + QUIC-пролог
 *   masque_h3     — MASQUE HTTP/3
 *   masque_h2     — MASQUE HTTP/2
 *   wireguard     — чистый WireGuard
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
        val active: Boolean = false,
        val createdAt: Long = System.currentTimeMillis(),
    ) {
        fun score(): Double {
            // чем выше — тем лучше
            val svc = (if (okTg) 2.0 else 0.0) + (if (okYt) 2.0 else 0.0)
            val ratio = if (successes + fails == 0) 0.5 else successes.toDouble() / (successes + fails)
            val rttScore = when {
                rttMs <= 0 -> 0.3
                rttMs < 80 -> 1.0
                rttMs < 150 -> 0.8
                rttMs < 300 -> 0.5
                else -> 0.2
            }
            return svc * 3 + ratio * 2 + rttScore
        }
    }

    @Volatile private var entries: List<Entry> = emptyList()
    @Volatile private var maintainJob: Job? = null

    val pool: List<Entry> get() = entries
    val active: Entry? get() = entries.firstOrNull { it.active }

    init {
        load()
    }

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
                    active = o.optBoolean("active"),
                    createdAt = o.optLong("createdAt", System.currentTimeMillis()),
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
                put("active", e.active)
                put("createdAt", e.createdAt)
            })
        }
        prefs.specialWarpPoolJson = arr.toString()
        prefs.specialWarpActiveId = entries.firstOrNull { it.active }?.id ?: ""
    }

    /** Включить режим: создать первый рабочий + начать фоновое наполнение. */
    fun enableAndBootstrap(onProgress: (String) -> Unit = {}) {
        prefs.specialWarpMode = true
        maintainJob?.cancel()
        maintainJob = scope.launch(Dispatchers.IO) {
            onProgress("Создаю первый WARP-конфиг…")
            ensureMinWorking(1, onProgress)
            onProgress("Держу пул в фоне…")
            while (isActive && prefs.specialWarpMode) {
                try {
                    maintainOnce(onProgress)
                } catch (t: Throwable) {
                    // не роняем цикл
                }
                delay(90_000) // раз в 1.5 мин
            }
        }
    }

    fun disable() {
        prefs.specialWarpMode = false
        maintainJob?.cancel()
        maintainJob = null
    }

    /** Одноразовое поддержание пула. */
    suspend fun maintainOnce(onProgress: (String) -> Unit = {}) {
        val target = prefs.specialWarpPoolSize
        // 1. Убрать совсем мёртвые (много fails, давно не ok)
        val now = System.currentTimeMillis()
        val alive = entries.filter { e ->
            if (e.fails >= 4 && e.successes == 0) return@filter false
            if (e.fails >= 6 && now - e.lastOk > 30 * 60_000L) return@filter false
            true
        }
        if (alive.size != entries.size) {
            entries = alive
            save()
        }

        // 2. Добить до target
        val need = target - entries.size
        if (need > 0) {
            onProgress("Создаю резервы: +$need")
            repeat(need) {
                createOne(preferredType(), onProgress)
                delay(1500)
            }
        }

        // 3. Пересортировать: лучший становится кандидатом в active
        entries = entries.sortedByDescending { it.score() }
        save()
    }

    private fun preferredType(): String {
        val types = prefs.specialWarpTypes.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        if (types.isEmpty()) return "amnezia"
        // меньше всего таких в пуле
        val counts = types.associateWith { t -> entries.count { it.type == t } }
        return counts.minByOrNull { it.value }?.key ?: types.first()
    }

    private suspend fun ensureMinWorking(min: Int, onProgress: (String) -> Unit) {
        var working = entries.count { it.okTg && it.okYt }
        var attempts = 0
        while (working < min && attempts < 6) {
            attempts++
            val e = createOne(preferredType(), onProgress) ?: continue
            // проверка сервисов будет после реального подключения в VpnService;
            // здесь помечаем как кандидата
            if (e.okTg || e.okYt) working++
        }
        // если есть хоть один — делаем его active
        if (entries.none { it.active } && entries.isNotEmpty()) {
            setActive(entries.maxByOrNull { it.score() }!!.id)
        }
    }

    /**
     * Создать один конфиг указанного типа.
     * Регистрация идёт через уже существующий AccountController / Mobile.
     */
    suspend fun createOne(type: String, onProgress: (String) -> Unit = {}): Entry? = withContext(Dispatchers.IO) {
        onProgress("Регистрирую $type…")
        try {
            when (type) {
                "masque_h3", "masque_h2" -> {
                    // MASQUE-аккаунт уже есть / ensureAll
                    account.ensureAll()
                }
                else -> {
                    // WireGuard / Amnezia
                    account.registerWg()
                    // второй ключ для резерва
                    // ensureWg2 внутри AccountController уже есть
                }
            }
            val id = UUID.randomUUID().toString().take(8)
            val name = "WARP-${entries.size + 1}"
            val e = Entry(
                id = id,
                type = type,
                name = name,
                active = entries.isEmpty(),
            )
            entries = entries + e
            save()
            onProgress("Готово: $name ($type)")
            e
        } catch (t: Throwable) {
            onProgress("Ошибка создания $type: ${t.message}")
            null
        }
    }

    fun setActive(id: String) {
        entries = entries.map { it.copy(active = it.id == id) }
        save()
    }

    /** Обновить метрики после реальной проверки сервисов. */
    fun updateMetrics(id: String, okTg: Boolean, okYt: Boolean, rttMs: Int, colo: String) {
        entries = entries.map { e ->
            if (e.id != id) e
            else e.copy(
                okTg = okTg,
                okYt = okYt,
                rttMs = if (rttMs > 0) rttMs else e.rttMs,
                colo = colo.ifBlank { e.colo },
                successes = if (okTg && okYt) e.successes + 1 else e.successes,
                fails = if (!okTg || !okYt) e.fails + 1 else e.fails,
                lastOk = if (okTg && okYt) System.currentTimeMillis() else e.lastOk,
            )
        }
        save()
    }

    fun markFailed(id: String) {
        entries = entries.map {
            if (it.id == id) it.copy(fails = it.fails + 1, okTg = false, okYt = false) else it
        }
        // если упал active — переключить на лучший живой
        val act = entries.firstOrNull { it.active }
        if (act != null && (!act.okTg || !act.okYt)) {
            val next = entries.filter { it.id != act.id && (it.okTg || it.okYt) }
                .maxByOrNull { it.score() }
            if (next != null) setActive(next.id)
        }
        save()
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
}
