package app.hydra

import android.content.Context

class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("hydra", Context.MODE_PRIVATE)

    var lang: String
        get() = sp.getString("lang", "system") ?: "system"
        set(v) { sp.edit().putString("lang", v).apply() }

    var splitOnlySelected: Boolean
        get() = sp.getBoolean("split_only", true)
        set(v) { sp.edit().putBoolean("split_only", v).apply() }

    var splitApps: Set<String>
        get() = sp.getStringSet("split_apps", emptySet())?.filterNot { it.endsWith(".") }?.toSet() ?: emptySet()
        set(v) { sp.edit().putStringSet("split_apps", v.toSet()).apply() }

    var autoStart: Boolean
        get() = sp.getBoolean("auto_start", true)
        set(v) { sp.edit().putBoolean("auto_start", v).apply() }

    var killSwitch: Boolean
        get() = sp.getBoolean("kill_switch", false)
        set(v) { sp.edit().putBoolean("kill_switch", v).apply() }

    /** Запрещённые дата-центры Cloudflare, коды через запятую. */
    var blockedColos: String
        get() {
            val v = sp.getString("colo_block", null)
            return when {
                v == null || v.isBlank() -> if (isTv) "" else defaultBlockedColos()   // не задано: Москва закрыта; на ТВ DME хватает для YouTube — ничего не блокируем
                v == "NONE" -> ""                                    // пользователь явно разрешил все дата-центры
                else -> v
            }
        }
        set(v) { sp.edit().putString("colo_block", if (v.isBlank()) "NONE" else v).apply() }

    /** Если не пусто — разрешены только эти дата-центры. */
    var allowColos: String
        get() = sp.getString("colo_allow", null) ?: (if (isTv) "HEL,FRA,AMS,ARN" else "")   // на ТВ по умолчанию «ДЦ Европа»
        set(v) { sp.edit().putString("colo_allow", v).apply() }

    /** Канал связи с Cloudflare: "auto" или "cell" (принудительно мобильная сеть). */
    var channel: String
        get() = sp.getString("channel", "auto") ?: "auto"
        set(v) { sp.edit().putString("channel", v).apply() }

    /** Если все адреса ведут в запрещённый дата-центр — подключиться всё равно. */
    var fallbackAny: Boolean
        get() {
            // Патч 54: временное разрешение («Подключиться всё равно») само истекает
            val u = sp.getLong("fallback_until", 0L)
            if (u > 0L && System.currentTimeMillis() > u) {
                sp.edit().putBoolean("fallback_any", false).putLong("fallback_until", 0L).apply()
                return false
            }
            return sp.getBoolean("fallback_any", isTv)   // на ТВ, если нужного ДЦ нет — подключаться всё равно
        }
        set(v) { sp.edit().putBoolean("fallback_any", v).putLong("fallback_until", 0L).apply() }

    /** Разрешить любой дата-центр на ограниченное время (по умолчанию 30 минут), потом вернуть запрет. */
    /** Патч 55: срок временного разрешения (0 — нет) — служба переподключается, когда он истёк. */
    val fallbackUntilRaw: Long get() = sp.getLong("fallback_until", 0L)

    fun allowFallbackFor(ms: Long) {
        sp.edit().putBoolean("fallback_any", true).putLong("fallback_until", System.currentTimeMillis() + ms).apply()
    }

    /** Пользователь нажал «подключить» и не отключал: держим VPN, пока он сам не выключит. */
    var wantConnected: Boolean
        get() = sp.getBoolean("want_connected", false)
        set(v) { sp.edit().putBoolean("want_connected", v).apply() }

    /** Протокол: "auto" (оба, запасной подхватывает), "masque" или "wg". */
    var protocol: String
        get() = sp.getString("protocol", "auto") ?: "auto"
        set(v) { sp.edit().putString("protocol", v).apply() }

    /** Свой SNI для туннеля MASQUE ("" — по умолчанию). */
    var customSni: String
        get() = sp.getString("custom_sni", "") ?: ""
        set(v) { sp.edit().putString("custom_sni", v).apply() }

    /** Свой адрес сервера MASQUE: "IP" или "IP:порт". */
    var customEndpoint: String
        get() = sp.getString("custom_endpoint", "") ?: ""
        set(v) { sp.edit().putString("custom_endpoint", v).apply() }

    /** Свой DNS внутри туннеля: IP-адреса через запятую. */
    var customDns: String
        get() = sp.getString("custom_dns", "") ?: ""
        set(v) { sp.edit().putString("custom_dns", v).apply() }

    var customDnsOn: Boolean
        get() = sp.getBoolean("custom_dns_on", false)
        set(v) { sp.edit().putBoolean("custom_dns_on", v).apply() }

    /** Подсети, которые идут напрямую, мимо VPN (Android 13+). */
    var excludedRoutes: String
        get() = sp.getString("excl_routes", null) ?: DEFAULT_ROUTES
        set(v) { sp.edit().putString("excl_routes", v).apply() }

    /** IPv6 через туннель (по умолчанию выключен: приложения сразу идут по IPv4). */
    var ipv6: Boolean
        get() = sp.getBoolean("ipv6", false)
        set(v) { sp.edit().putBoolean("ipv6", v).apply() }

    /** После подключения проверять Telegram; негодные дата-центры обходятся. */
    private val isTv: Boolean = ctx.packageManager.hasSystemFeature("android.software.leanback")

    /** ТВ/приставка: leanback. */
    fun isLeanback(): Boolean = isTv

    /** Патч 74: мост Telegram (локальный MTProto-прокси). */
    var tgBridge: Boolean
        get() = sp.getBoolean("tg_bridge", false)
        set(v) { sp.edit().putBoolean("tg_bridge", v).apply() }

    /** Секрет моста: создаётся один раз, чтобы прокси в Telegram не приходилось добавлять заново. */
    val tgBridgeSecret: String
        get() {
            sp.getString("tg_bridge_secret", null)?.let { return it }
            val b = ByteArray(16)
            java.security.SecureRandom().nextBytes(b)
            val s = b.joinToString("") { "%02x".format(it.toInt() and 0xff) }
            sp.edit().putString("tg_bridge_secret", s).apply()
            return s
        }

    /**
     * Режим моста:
     *  through — WebSocket + запасной TCP до DC (через текущий туннель)
     *  ws_only — только WebSocket (агрессивнее, больше хостов)
     *  auto    — как through, с более частыми повторными попытками WS
     */
    var tgBridgeMode: String
        get() = sp.getString("tg_bridge_mode", "through") ?: "through"
        set(v) {
            val m = when (v.lowercase()) {
                "ws_only", "ws", "websocket" -> "ws_only"
                "auto" -> "auto"
                else -> "through"
            }
            sp.edit().putString("tg_bridge_mode", m).apply()
        }

    var tgGate: Boolean
        get() = sp.getBoolean("tg_gate", !isTv)   // на ТВ Telegram нет — проверка по умолчанию выключена
        set(v) { sp.edit().putBoolean("tg_gate", v).apply() }

    /** Патч 99: второй туннель только для Telegram (через HKG), остальное идёт через основной. По умолчанию выключен. */
    var tgTunnel: Boolean
        get() = sp.getBoolean("tg_tunnel", false)
        set(v) { sp.edit().putBoolean("tg_tunnel", v).apply() }

    /** Wi-Fi, который ведёт в запрещённый дата-центр: туннель идёт через мобильную сеть (12 часов). */
    fun cellWifiActive(print: String): Boolean {
        if (print.isEmpty()) return false
        val now = System.currentTimeMillis()
        return (sp.getString("cell_wifi", "") ?: "").split(";").any {
            val p = it.split("@")
            p.size == 2 && p[0] == print && now - (p[1].toLongOrNull() ?: 0L) < 12L * 3600_000L
        }
    }

    fun addCellWifi(print: String) {
        val cur = (sp.getString("cell_wifi", "") ?: "").split(";").filter { it.isNotEmpty() && !it.startsWith("$print@") }
        sp.edit().putString("cell_wifi", (cur + "$print@${System.currentTimeMillis()}").joinToString(";")).apply()
    }

    fun clearCellWifi(print: String) {
        val cur = (sp.getString("cell_wifi", "") ?: "").split(";").filter { it.isNotEmpty() && !it.startsWith("$print@") }
        sp.edit().putString("cell_wifi", cur.joinToString(";")).apply()
    }

    fun clearAllCellWifi() {
        sp.edit().remove("cell_wifi").apply()
    }

    /** Параллельная гонка стратегий и горячий резерв. */
    var parallel: Boolean
        get() = sp.getBoolean("parallel", true)
        set(v) { sp.edit().putBoolean("parallel", v).apply() }


    /** Уведомление при смене стратегии. */
    var notifyStrategy: Boolean
        get() = sp.getBoolean("notify_strategy", true)
        set(v) { sp.edit().putBoolean("notify_strategy", v).apply() }

    /** Уведомление при ошибках / reconnect. */
    var notifyErrors: Boolean
        get() = sp.getBoolean("notify_errors", true)
        set(v) { sp.edit().putBoolean("notify_errors", v).apply() }

    /** Показывать постоянную плитку статуса (ongoing). */
    var notifyStatus: Boolean
        get() = sp.getBoolean("notify_status", true)
        set(v) { sp.edit().putBoolean("notify_status", v).apply() }

    /** Уже показывали запрос на исключение из оптимизации батареи. */
    var batteryAsked: Boolean
        get() = sp.getBoolean("battery_asked", false)
        set(v) { sp.edit().putBoolean("battery_asked", v).apply() }

    /** Использовать root (iptables/nftables) для жёсткого kill-switch. */
    var useRoot: Boolean
        get() = sp.getBoolean("use_root", false)
        set(v) { sp.edit().putBoolean("use_root", v).apply() }

    /** Режим максимальной стабильности (меньше параллелизма, приоритет WG + EU ДЦ). */
    var stabilityMode: Boolean
        get() = sp.getBoolean("stability_mode", false)
        set(v) { sp.edit().putBoolean("stability_mode", v).apply() }

    /** Плановая ротация пути (по умолчанию включена; выключить — только для проверки фризов видео). */
    var rotate: Boolean
        get() = sp.getBoolean("rotate", true)
        set(v) { sp.edit().putBoolean("rotate", v).apply() }

    /**
     * Патч 52: целевой размер пула рабочих стратегий в основном режиме (1..60).
     * Ядро распределяет по семействам wg/h3/h2 и само добирает/чистит.
     */
    var strategyPoolSize: Int
        get() = sp.getInt("strat_pool", 10).coerceIn(1, 60)
        set(v) { sp.edit().putInt("strat_pool", v.coerceIn(1, 60)).apply() }

    /**
     * Патч 52: интервал фонового опроса стратегий (минуты). 0 = поведение ядра по умолчанию.
     * При сбое YT/TG ядро и так переключается; этот интервал — профилактическая перепроверка запаса.
     */
    var strategyPollMin: Int
        get() = sp.getInt("strat_poll_min", 3).coerceIn(0, 30)
        set(v) { sp.edit().putInt("strat_poll_min", v.coerceIn(0, 30)).apply() }

    /** Проверка YouTube (media-check: TLS-данные до googlevideo/ytimg) после подключения и в самолечении. Патч 39: включена по умолчанию везде. */
    /** Патч 136: российские приложения мимо туннеля (только в режиме «все приложения»). */
    var ruDirect: Boolean
        get() = sp.getBoolean("ru_direct", false)
        set(v) { sp.edit().putBoolean("ru_direct", v).apply() }

    var ytGate: Boolean
        get() = sp.getBoolean("yt_gate", true)
        set(v) { sp.edit().putBoolean("yt_gate", v).apply() }

    /** Протокол по типу сети (применяется, когда общий выбор «Авто»): wifi / eth (проводной, ТВ) / cell. Для ТВ по умолчанию WireGuard:
     *  MASQUE через 162.159.198.x у проводных провайдеров часто уходит в Москву (DME). */
    fun protocolFor(kind: String): String = sp.getString("proto_$kind", if (kind == "eth") "wg" else "auto") ?: "auto"
    fun setProtocolFor(kind: String, v: String) { sp.edit().putString("proto_$kind", v).apply() }

    /** Профиль ТВ: длиннее таймауты, меньше гонки, стабильность важнее скорости. */
    var tvProfile: Boolean
        get() = sp.getBoolean("tv_profile", false)
        set(v) { sp.edit().putBoolean("tv_profile", v).apply() }

    /** Периодическая проверка сервисов (минуты, 0 = только при подключении). */
    var serviceCheckEveryMin: Int
        get() = sp.getInt("svc_check_min", 3)
        set(v) { sp.edit().putInt("svc_check_min", v).apply() }

    /** Автолечение zombie-туннеля (up, но сервисы мертвы). По умолчанию включено. */
    var autoHeal: Boolean
        get() = sp.getBoolean("auto_heal", true)
        set(v) { sp.edit().putBoolean("auto_heal", v).apply() }

    /**
     * Усиленное лечение с root: после неудачи обычных уровней —
     * очистка cacheDir и при необходимости force-stop процесса.
     * Имеет смысл только при useRoot=true и наличии root.
     */
    var rootHealEnhanced: Boolean
        get() = sp.getBoolean("root_heal", false)
        set(v) { sp.edit().putBoolean("root_heal", v).apply() }

    /** Сколько плохих проверок подряд до начала лечения (1 или 2). */
    var healFailThreshold: Int
        get() = sp.getInt("heal_fail_thr", 2).coerceIn(1, 3)
        set(v) { sp.edit().putInt("heal_fail_thr", v.coerceIn(1, 3)).apply() }


    /** Явные Jc/Jmin/Jmax для WG-профиля (0 = авто из стратегии). */
    var wgJc: Int
        get() = sp.getInt("wg_jc", 0)
        set(v) { sp.edit().putInt("wg_jc", v).apply() }

    var wgJmin: Int
        get() = sp.getInt("wg_jmin", 40)
        set(v) { sp.edit().putInt("wg_jmin", v).apply() }

    var wgJmax: Int
        get() = sp.getInt("wg_jmax", 70)
        set(v) { sp.edit().putInt("wg_jmax", v).apply() }

    /** Последнее состояние VPN для плитки QS. */
    var lastVpnState: String
        get() = sp.getString("last_vpn_state", "down") ?: "down"
        set(v) { sp.edit().putString("last_vpn_state", v).apply() }

    var lastColo: String
        get() = sp.getString("last_colo", "") ?: ""
        set(v) { sp.edit().putString("last_colo", v).apply() }

    var lastPingMs: Int
        get() = sp.getInt("last_ping_ms", 0)
        set(v) { sp.edit().putInt("last_ping_ms", v).apply() }

    /** Жёсткий timeout handshake (мс). 0 = дефолт ядра (2000). */
    var handshakeTimeoutMs: Int
        get() = sp.getInt("hs_timeout_ms", 2000)
        set(v) { sp.edit().putInt("hs_timeout_ms", v).apply() }



    // -------------------------------------------------------------------------
    // Особые подключения (WARP-пул) — PATCH34
    // -------------------------------------------------------------------------

    /** Главный тумблер: особый режим вместо обычных стратегий. */
    var specialWarpMode: Boolean
        get() = sp.getBoolean("special_warp", false)
        set(v) { sp.edit().putBoolean("special_warp", v).apply() }

    /** Целевой размер пула резервных WARP-конфигов (включая активный). */
    var specialWarpPoolSize: Int
        get() = sp.getInt("special_warp_pool", 10).coerceIn(3, 16)
        set(v) { sp.edit().putInt("special_warp_pool", v.coerceIn(3, 16)).apply() }

    /**
     * Строгий gate: в особом режиме падение Telegram ИЛИ YouTube
     * сразу считается критическим и запускает failover/лечение.
     * По умолчанию включено.
     */
    var specialWarpStrictGate: Boolean
        get() = sp.getBoolean("special_warp_strict", true)
        set(v) { sp.edit().putBoolean("special_warp_strict", v).apply() }

    /**
     * Предпочтительные типы конфигов через запятую.
     * amnezia | amnezia_quic | masque_h3 | masque_h2 | wireguard
     */
    var specialWarpTypes: String
        get() = sp.getString("special_warp_types", "amnezia,amnezia_quic,masque_h3,wireguard")
            ?: "amnezia,amnezia_quic,masque_h3,wireguard"
        set(v) { sp.edit().putString("special_warp_types", v).apply() }

    /**
     * Сериализованное состояние пула (JSON).
     */
    var specialWarpPoolJson: String
        get() = sp.getString("special_warp_pool_json", "[]") ?: "[]"
        set(v) { sp.edit().putString("special_warp_pool_json", v).apply() }

    /** ID текущего активного конфига в пуле (или пусто). */
    var specialWarpActiveId: String
        get() = sp.getString("special_warp_active", "") ?: ""
        set(v) { sp.edit().putString("special_warp_active", v).apply() }

    /**
     * Интервал автоопроса пула (минуты). 0 = только при подключении/сбое.
     * По умолчанию 3 минуты.
     */
    var specialWarpCheckMin: Int
        get() = sp.getInt("special_warp_check_min", 3).coerceIn(0, 30)
        set(v) { sp.edit().putInt("special_warp_check_min", v.coerceIn(0, 30)).apply() }

    /** Патч 52: endpoint (host:port) активного слота особого режима; пусто — без принудительного endpoint. */
    var specialWarpEndpoint: String
        get() = sp.getString("special_warp_ep", "") ?: ""
        set(v) { sp.edit().putString("special_warp_ep", v).apply() }

    /** Патч 40: принудительно блокировать QUIC (UDP/443) приложений — YouTube уходит на TCP. */
    var quicForce: Boolean
        get() = sp.getBoolean("quic_force", false)
        set(v) { sp.edit().putBoolean("quic_force", v).apply() }

    /** Патч 40: сети, где Гидра сама включила блок QUIC (QUIC уходил без ответа). Хранится 24 ч: "ключ@время;…". */
    fun quicBlockActive(key: String): Boolean {
        if (key.isEmpty()) return false
        val now = System.currentTimeMillis()
        return (sp.getString("quic_block_nets", "") ?: "").split(";").any {
            val p = it.split("@")
            p.size == 2 && p[0] == key && now - (p[1].toLongOrNull() ?: 0L) < 24L * 3600_000L
        }
    }

    fun addQuicBlock(key: String) {
        val cur = (sp.getString("quic_block_nets", "") ?: "").split(";").filter { it.isNotEmpty() && !it.startsWith("$key@") }
        sp.edit().putString("quic_block_nets", (cur + "$key@${System.currentTimeMillis()}").joinToString(";")).apply()
    }

    fun clearQuicBlocks() {
        sp.edit().remove("quic_block_nets").apply()
    }

    /** Патч 39: статистика типов слотов (JSON: тип → {ok, fail}) — какие типы в этой сети живут. */
    var specialWarpTypeStats: String
        get() = sp.getString("special_warp_type_stats", "{}") ?: "{}"
        set(v) { sp.edit().putString("special_warp_type_stats", v).apply() }

    /** Последний результат опроса активного: "ok" | "fail" | "" */
    var specialWarpLastStatus: String
        get() = sp.getString("special_warp_last_status", "") ?: ""
        set(v) { sp.edit().putString("special_warp_last_status", v).apply() }

    /** Патч 63: последний статус TG/YT на главном (обычный и особый режим). "1"/"0"/"" */
    var lastSvcTg: String
        get() = sp.getString("last_svc_tg", "") ?: ""
        set(v) { sp.edit().putString("last_svc_tg", v).apply() }
    var lastSvcYt: String
        get() = sp.getString("last_svc_yt", "") ?: ""
        set(v) { sp.edit().putString("last_svc_yt", v).apply() }
    var lastSvcAt: Long
        get() = sp.getLong("last_svc_at", 0L)
        set(v) { sp.edit().putLong("last_svc_at", v).apply() }

    /** Однократная миграция: прежнее умолчание «DME,LED,SVX,…» заменяется на «DME». */
    fun migrate() {
        // патч 125: пустые настройки бывают только при чистой установке — у обновившихся тут уже есть defaults_ver
        if (sp.all.isEmpty()) applyFactoryDefaults()
        if (sp.getInt("defaults_ver", 0) < 2) {
            val cur = sp.getString("colo_block", null)
            if (cur != null && cur.replace(" ", "").startsWith("DME,LED")) sp.edit().remove("colo_block").apply()
            sp.edit().putInt("defaults_ver", 2).apply()
        }
        if (sp.getInt("defaults_ver", 0) < 3) {
            // Патч 54: автоматический режим «любой дата-центр» мог остаться включённым навсегда — сбрасываем (кроме ТВ)
            if (!isTv) sp.edit().putBoolean("fallback_any", false).putLong("fallback_until", 0L).apply()
            sp.edit().putInt("defaults_ver", 3).apply()
        }
    }

    /** GitHub "owner/repo" для проверки обновлений. Пусто = DEFAULT_REPO в UpdateChecker. */
    var updateRepo: String
        get() = sp.getString("update_repo", "") ?: ""
        set(v) { sp.edit().putString("update_repo", v.trim()).apply() }

    var lastUpdateCheckAt: Long
        get() = sp.getLong("upd_check_at", 0L)
        set(v) { sp.edit().putLong("upd_check_at", v).apply() }

    fun resetAll() { sp.edit().clear().apply(); applyFactoryDefaults() }

    /** Заводские настройки: только чистая установка и «Сбросить все настройки». Уже настроенное не трогается. */
    private fun applyFactoryDefaults() {
        sp.edit()
            .putBoolean("ai_dns_on", true)
            .putString("ai_dns_prov", "dagami")
            .putString("ai_dns_svc", "chatgpt,claude,grok,gemini,supercell,4pda")
            .putBoolean("tg_tunnel", !isTv)
            .putBoolean("tg_gate", false)
            .putBoolean("notify_strategy", false)
            .putBoolean("notify_errors", false)
            .putBoolean("root_heal", true)
            .putBoolean("special_warp", false)
            .putInt("defaults_ver", 3)
            .apply()
    }

    companion object {
        const val DEFAULT_ROUTES =
            "10.0.0.0/8,100.64.0.0/10,169.254.0.0/16,172.16.0.0/12,192.0.0.0/24,192.168.0.0/16," +
            "224.0.0.0/24,240.0.0.0/4,239.255.255.250/32,255.255.255.255/32,17.249.0.0/16"
    }

    fun defaultBlockedColos(): String =
        try { mobile.Mobile.defaultBlockedColos() } catch (t: Throwable) { "DME" }

    var aiDnsEnabled: Boolean
        get() = sp.getBoolean("ai_dns_on", false)
        set(v) { sp.edit().putBoolean("ai_dns_on", v).apply() }
    var aiDnsProvider: String
        get() = sp.getString("ai_dns_prov", "geodema") ?: "geodema"
        set(v) { sp.edit().putString("ai_dns_prov", v).apply() }
    var aiDnsServices: String
        get() = sp.getString("ai_dns_svc", "chatgpt,claude,grok,gemini") ?: "chatgpt,claude,grok,gemini"
        set(v) { sp.edit().putString("ai_dns_svc", v).apply() }
    var aiDnsCache: String
        get() = sp.getString("ai_dns_cache", "") ?: ""
        set(v) { sp.edit().putString("ai_dns_cache", v).apply() }

}
