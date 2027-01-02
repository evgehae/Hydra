package app.hydra

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.net.ConnectivityManager
import android.net.Network
import android.os.ParcelFileDescriptor
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import android.telephony.TelephonyManager
import android.util.Log
import java.io.FileDescriptor

/**
 * Системный VPN-сервис: создаёт TUN-интерфейс и отдаёт его Go-ядру, которое
 * гонит пакеты через туннель WARP. Раздельное туннелирование — средствами Android:
 * в списке приложений либо «только эти», либо «все, кроме этих».
 * Само приложение всегда исключено из VPN, иначе его собственное QUIC-соединение
 * с Cloudflare пошло бы внутрь туннеля.
 * Сеть (Wi-Fi/мобильная) отслеживается через системные уведомления: при смене
 * ядро узнаёт об этом сразу и переподключается.
 */
class HydraVpnService : VpnService() {

    companion object {
        private val PORTAL_APPS = listOf(
            "com.android.captiveportallogin", "com.google.android.captiveportallogin",
        )
        const val ACTION_START = "app.hydra.action.START"
        const val ACTION_STOP = "app.hydra.action.STOP"
        /** Ручной/авто сброс туннеля: extra "level" = soft | full | hard */
        const val ACTION_RESET = "app.hydra.action.RESET"
        private const val TAG = "Hydra"
        private const val CHANNEL = "hydra_status"
        private const val NOTIF_ID = 1
    }

    private val handler = Handler(Looper.getMainLooper())
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var cellCallback: ConnectivityManager.NetworkCallback? = null
    private var forceCell = false
    private var boundNet: Network? = null // патч 50: сеть, к которой сейчас привязан процесс
    private var forceType = NetworkCapabilities.TRANSPORT_CELLULAR   // какой канал принудительно: мобильный / Wi-Fi / проводной

    /** TUN живёт в службе: при перезапуске ядра интерфейс не пропадает, и трафик не уходит мимо VPN. */
    private var tunPfd: ParcelFileDescriptor? = null
    private var tunSig: String = ""
    private var restartFails = 0
    private var failedSince = 0L
    private var forcedFallback = false
    private var fallbackWatch = 0L
    private var nextRestartAt = 0L
    private var lastNotifiedStrategy = ""

    // --- Self-heal state ---
    private var lastServiceCheckAt = 0L
    private var serviceFailStreak = 0
    private var blockedStreak = 0
    private var cellWaiting = false
    private var lastForceRestartAt = 0L
    /** Патч 39: когда туннель на текущей стратегии стал «up» (для прогрева перед media-check). */
    @Volatile private var tunnelUpSince = 0L
    private var lastUpStrategy = ""
    /** Патч 39: сколько проверок подряд не прошёл медиа-путь YouTube. */
    @Volatile private var ytFailStreak = 0
    @Volatile private var baseDeadStreak = 0 // патч 102: сколько проверок подряд Google и Cloudflare молчат
    /** Патч 64: подряд «видео нет» по реальному трафику (не TCP-проба). */
    @Volatile private var mediaWeakStreak = 0
    /** 0=норм, 1=уже делали soft, 2=full TUN, 3=hard+cache, 4=root */
    private var healLevelReached = 0
    private var healAttemptsWindowStart = 0L
    private var healAttemptsInWindow = 0
    private var lastSuccessfulServiceAt = 0L
    private var screenReceiver: android.content.BroadcastReceiver? = null
    private var pendingImmediateCheck = false

    private fun closeTun() {
        try { tunPfd?.close() } catch (t: Throwable) { }
        tunPfd = null
    }

    private fun jlog(s: String) { try { mobile.Mobile.logLine(s) } catch (t: Throwable) { } }

    private fun describeNet(n: Network): String = try {
        val c = cm().getNetworkCapabilities(n)
        val t = when {
            c == null -> "?"
            c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "сотовая"
            c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "другая"
        }
        t + (if (c?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true) ", проверена" else ", не проверена")
    } catch (t: Throwable) { "?" }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        jlog("служба: команда " + (intent?.action ?: "перезапуск системой / запуск"))
        try { mobile.Mobile.incidentAdd("CMD", (intent?.action ?: "перезапуск системой / запуск").removePrefix("app.hydra.action.")) } catch (_: Throwable) { }
        if (intent?.action == ACTION_STOP) {
            val src = intent.getStringExtra("src") ?: "неизвестно (система/другое приложение)"
            // «👤» — это действие человека или самой Гидры, а не сбой: в отчёте такие остановки не считаются поломкой
            val planned = src.startsWith("авто") || src.startsWith("перезапуск") || src.startsWith("self-heal")
            jlog((if (planned) "🔁 плановый перезапуск: " else "👤 выключено пользователем: ") + src)
            // Патч 88: человек выключает VPN вскоре после перезапуска туннеля = почти наверняка «завис»; в отчёте не было
            // ни снимка, ни журнала именно этих минут. Сохраняем их до остановки.
            if (!planned) {
                val nowMs = System.currentTimeMillis()
                val since = nowMs - lastHealAt
                // Патч 93: 15.12 в 14:38 зависание случилось на туннеле, жившем почти 2 часа без перезапусков, и снимка не осталось.
                // Теперь любое ручное выключение живого (>60 с) туннеля = возможное зависание: сохраняем снимок и журнал.
                val upMs = if (tunnelUpSince > 0L) nowMs - tunnelUpSince else 0L
                if ((lastHealAt > 0L && since < 15 * 60_000L) || upMs >= 60_000L) {
                    try {
                        val snap = try { mobile.Mobile.incidentSnapshot() } catch (_: Throwable) { "" }
                        val tail = try { mobile.Mobile.getJournal(40) } catch (_: Throwable) { "" }
                        val why = if (lastHealAt > 0L && since < 15 * 60_000L) "через ${since / 1000} с после «$lastHealReason»" else "туннель жил ${upMs / 1000} с без перезапусков"
                        mobile.Mobile.incidentAdd("HANG_SUSPECT",
                            "ручное выключение $why | ${netStateDump()} | $snap | журнал: " +
                                tail.lines().takeLast(40).joinToString(" ⏎ ") { it.take(160) })
                    } catch (_: Throwable) { }
                }
            }
        }
        goForeground(getString(R.string.notif_connecting))
        val prefs = Prefs(this)
        if (intent?.action == ACTION_STOP) {
            stopVpn()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_RESET) {
            val level = intent.getStringExtra("level") ?: "full"
            val src = intent.getStringExtra("src") ?: "ручной"
            jlog("RECOVERY_STARTED level=$level src=$src")
            // Патч 94: после выбора конфига в особом режиме приложения не работали, пока человек не дёрнет ползунок (15.12 пять раз:
            // 20:15, 20:16, 23:43, 23:43, 23:44 — выбор → 12–28 с → ручной STOP). Внутрислужебное пересоздание TUN не равно
            // STOP→START: тот уничтожает службу целиком (снимает сетевые колбэки, привязку процесса, отложенные задачи) и
            // приложения видят настоящий разрыв VPN. Поэтому полный перезапуск делаем тем же путём, что и человек руками.
            if (level == "full" && !src.startsWith("self-heal")) {
                jlog("🔁 перезапуск службы целиком, как выключение и включение ($src)")
                lastHealAt = System.currentTimeMillis()
                lastHealReason = src
                val app = applicationContext
                stopVpn()
                Prefs(app).wantConnected = true
                Handler(Looper.getMainLooper()).postDelayed({
                    try {
                        androidx.core.content.ContextCompat.startForegroundService(app, Intent(app, HydraVpnService::class.java).setAction(ACTION_START))
                    } catch (t: Throwable) {
                        try { mobile.Mobile.logLine("RESTART_FAILED: не удалось включить службу после перезапуска: ${t.message}") } catch (_: Throwable) { }
                    }
                }, 1300)
                return START_NOT_STICKY
            }
            handler.post { performHeal(level, manual = true, reason = src) }
            return START_STICKY
        }
        // перезапуск системой (intent == null) — только если пользователь хотел VPN
        if (intent == null && !(prefs.wantConnected || prefs.autoStart)) {
            stopVpn()
            return START_NOT_STICKY
        }
        registerScreenReceiver()
        startVpn()
        Watchdog.schedule(this) // патч 131
        return START_STICKY
    }

    private fun buildNotification(text: String): Notification {
        val openPi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopPi = PendingIntent.getService(
            this, 1,
            Intent(this, HydraVpnService::class.java).setAction(ACTION_STOP).putExtra("src", "кнопка в уведомлении"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val big = Notification.BigTextStyle()
            .setBigContentTitle(getString(R.string.app_name))
            .bigText(text)
        val b = Notification.Builder(this, CHANNEL)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setStyle(big)
            .setSmallIcon(R.drawable.ic_stat_hydra)
            .setContentIntent(openPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.notif_disconnect), stopPi)
            .addAction(android.R.drawable.ic_menu_view, getString(R.string.notif_open), openPi)
        if (Build.VERSION.SDK_INT >= 31) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return b.build()
    }

    /** Постоянное уведомление держит сервис на переднем плане: система его не убивает. */
    private fun goForeground(text: String) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL,
                getString(R.string.app_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Статус VPN · WARP CLAUDE"
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(ch)
            val n = buildNotification(text)
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, n)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "передний план: " + t.message)
        }
    }

    /** Раз в 3 секунды: обновляет уведомление и, если ядро остановилось, а VPN нужен, поднимает заново. */
    private val statusUpdater = object : Runnable {
        override fun run() {
            try {
                val raw = mobile.Mobile.engineStatus()
                val p = raw.split("|")
                val prefsNow = Prefs(this@HydraVpnService)
                val state = p.getOrElse(0) { "off" }
                val strategy = p.getOrElse(1) { "" }
                val colo = p.getOrElse(2) { "" }
                val rtt = p.getOrElse(3) { "0" }.toIntOrNull() ?: 0
                val text = when (state) {
                    "up" -> {
                        val base = getString(R.string.notif_up, colo.ifEmpty { strategy }, rtt)
                        if (strategy.isNotEmpty() && colo.isNotEmpty())
                            "$base\n$strategy"
                        else base
                    }
                    "reconnecting" -> getString(R.string.notif_reconnecting)
                    "failed" -> getString(R.string.notif_failed)
                    else -> getString(R.string.notif_connecting)
                }
                getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
                // Обновляем состояние для плитки в шторке
                prefsNow.lastVpnState = when {
                    raw.startsWith("up") -> "up"
                    state == "reconnecting" || state == "failed" -> state
                    prefsNow.wantConnected -> "connecting"
                    else -> "down"
                }
                prefsNow.lastColo = colo
                prefsNow.lastPingMs = rtt
                try { HydraTileService.requestUpdate(this@HydraVpnService) } catch (_: Throwable) { }
                try { WarpWidget.update(this@HydraVpnService) } catch (_: Throwable) { }
                try { watchSlotConnect(prefsNow, raw) } catch (_: Throwable) { }
                try { watchTgTunnel(prefsNow) } catch (_: Throwable) { }
                if (!crashChecked) {
                    crashChecked = true
                    ReportSender.sendIfCrashed(applicationContext)
                }
                ReportSender.flushPending(applicationContext)
                try { Telemetry.maybeSend(applicationContext) } catch (_: Throwable) { } // патч 112: опыт на сборщик раз в сутки
                if (!raw.startsWith("up")) {
                    tunnelUpSince = 0L
                    ytFailStreak = 0 // патч 44: после перезапуска «первый провал» не складывается со старым
                } else if (tunnelUpSince == 0L || strategy != lastUpStrategy) {
                    tunnelUpSince = System.currentTimeMillis()
                    lastUpStrategy = strategy
                    ytFailStreak = 0
                    if (prefsNow.specialWarpMode) {
                        // Патч 48: подключились — проверка слота сразу (через ~11 с), а не «ожидает проверки» до следующего планового круга
                        handler.postDelayed({
                            pendingImmediateCheck = true
                    AiDns.tickNow(applicationContext) // патч 133
                            maybeServiceCheck(Prefs(this@HydraVpnService), force = true)
                        }, 11_000)
                    }
                }
                if (raw.startsWith("up")) {
                    restartFails = 0
                    maybeServiceCheck(prefsNow)
                    try { watchAppTraffic(prefsNow) } catch (_: Throwable) { }
                    if (prefsNow.notifyStrategy && strategy.isNotEmpty() && strategy != lastNotifiedStrategy) {
                        if (lastNotifiedStrategy.isNotEmpty()) {
                            notifyEvent(
                                getString(R.string.app_name),
                                getString(R.string.notif_strategy_changed, strategy, colo)
                            )
                        }
                        lastNotifiedStrategy = strategy
                    }
                } else if (state == "reconnecting" || state == "failed") {
                    if (prefsNow.notifyErrors) {
                        notifyEvent(getString(R.string.app_name), text)
                    }
                }
                // Wi-Fi ведёт в запрещённый дата-центр: туннель автоматически идёт через мобильную сеть
                if (isBlockedColo(p.getOrElse(7) { "" }, p.getOrElse(4) { "" }) && prefsNow.channel == "auto" && !forceCell) {
                    // на мобильную переходим, только если «запрещённый дата-центр» держится ~20 секунд подряд, а не при первом же сообщении
                    blockedStreak++
                    val wp = curWifiPrint()
                    if (blockedStreak >= 7 && wp.isNotEmpty() && hasCellNet()) {
                        blockedStreak = 0
                        enableAutoCell(wp)
                        return
                    }
                } else {
                    blockedStreak = 0
                }
                val now = System.currentTimeMillis()
                // Патч 55: временное «Подключиться всё равно» истекло — переподключаемся, иначе ядро так и сидит на запрещённом ДЦ
                prefsNow.fallbackUntilRaw.let { if (it > 0L) fallbackWatch = it }
                if (fallbackWatch > 0L && now > fallbackWatch) {
                    fallbackWatch = 0L
                    val stillAny = prefsNow.fallbackAny // геттер сам снимает просроченное разрешение
                    jlog("♻ срок «Подключиться всё равно» истёк — переподключаюсь" + if (stillAny) " (любой ДЦ разрешён настройками)" else " с запретом дата-центров")
                    if (prefsNow.wantConnected) startVpnSafe("истёк режим «всё равно»")
                }
                // «Бессмертие»: ядро застряло в «failed» (все стратегии подвели) — не ждём вечно
                if (state == "failed" && Prefs(this@HydraVpnService).wantConnected && !cellWaiting) {
                    if (failedSince == 0L) failedSince = now
                    val failedFor = now - failedSince
                    // Патч 54: автоматическое «любой дата-центр» через 10 минут убрано (нарушало правило «запрещённый ДЦ никогда»)
                    if (failedFor > 4 * 60_000L && now >= nextRestartAt) {
                        nextRestartAt = now + 90_000L
                        jlog("♻ 4 минуты без подключения: перезапускаю ядро с чистого листа")
                        failedSince = now
                        startVpnSafe("failed 4 мин")
                    }
                } else if (state != "failed") {
                    failedSince = 0L
                    if (forcedFallback && raw.startsWith("up")) {
                        forcedFallback = false
                        prefsNow.fallbackAny = false
                        jlog("♻ подключение восстановлено: режим «любой дата-центр» выключен обратно")
                    }
                }
                if (raw.startsWith("off") && Prefs(this@HydraVpnService).wantConnected && now >= nextRestartAt && !cellWaiting) {
                    restartFails++
                    nextRestartAt = now + minOf(60_000L, 3_000L shl minOf(restartFails, 5))
                    jlog("служба: ядро остановлено — поднимаю заново (попытка $restartFails)")
                    startVpn()
                }
            } catch (t: Throwable) {
            }
            handler.postDelayed(this, 3000)
        }
    }

    private fun cm() = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager

    /**
     * Патч 95: самопроверка «мост через туннель». Ничего не меняет в работе: один раз после запуска моста пробует
     * привязать сокет к VPN-сети и сравнивает с обычным сокетом (он идёт мимо туннеля). Результат — в журнал и в инциденты
     * TG_BIND_TEST: по нему видно, есть ли EPERM и доходят ли данные до Telegram по привязанному пути.
     */
    /** Патч 97: состояние сетей Android в момент зависания (проверена ли VPN-сеть, DNS, частный DNS, адреса и маршруты). */
    private fun netStateDump(): String = try {
        val c = cm()
        val sb = StringBuilder("сети Android: активная=").append(c.activeNetwork?.toString() ?: "нет")
        for (n in c.allNetworks) {
            val caps = c.getNetworkCapabilities(n)
            val lp = c.getLinkProperties(n)
            val tr = StringBuilder()
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) tr.append("wifi+")
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) tr.append("cell+")
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) tr.append("vpn+")
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) tr.append("eth+")
            val fl = StringBuilder()
            if (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true) fl.append("internet,")
            if (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true) fl.append("проверена,")
            if (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) == true) fl.append("портал,")
            if (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED) == true) fl.append("не-приостановлена,")
            sb.append(" | ").append(n.toString()).append(' ').append(tr).append(" [").append(fl).append("]")
            if (lp != null) {
                sb.append(" if=").append(lp.interfaceName).append(" dns=").append(lp.dnsServers.joinToString(",") { it.hostAddress ?: "?" })
                sb.append(" частныйDNS=").append(lp.isPrivateDnsActive)
                sb.append(" адресов=").append(lp.linkAddresses.size).append(" маршрутов=").append(lp.routes.size)
            }
        }
        sb.toString()
    } catch (t: Throwable) { "сети Android: ошибка ${t.message}" }

    private fun tgBindSelfTest() {
        Thread {
            val out = StringBuilder()
            try {
                val vpn = cm().allNetworks.firstOrNull { cm().getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
                if (vpn == null) { jlog("TG_BIND_TEST: VPN-сеть не найдена"); return@Thread }
                fun probe(bound: Boolean, ip: String): String {
                    val s = java.net.Socket()
                    return try {
                        if (bound) {
                            try { vpn.bindSocket(s) } catch (e: Throwable) { return "bindSocket ${e.javaClass.simpleName}: ${e.message}" }
                        }
                        val t0 = System.currentTimeMillis()
                        s.connect(java.net.InetSocketAddress(ip, 443), 4000)
                        val tc = System.currentTimeMillis() - t0
                        // настоящий запрос MTProto (req_pq_multi, intermediate): живой DC отвечает resPQ
                        val body = ByteArray(40)
                        java.nio.ByteBuffer.wrap(body).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
                            position(8); putLong(System.currentTimeMillis() / 1000 shl 32); putInt(20); putInt(0xbe7e8ef1.toInt())
                        }
                        val nonce = ByteArray(16)
                        java.util.Random().nextBytes(nonce)
                        System.arraycopy(nonce, 0, body, 24, 16)
                        val pkt = ByteArray(48)
                        for (i in 0..3) pkt[i] = 0xee.toByte()
                        pkt[4] = 40
                        System.arraycopy(body, 0, pkt, 8, 40)
                        s.getOutputStream().write(pkt)
                        s.soTimeout = 3500
                        val buf = ByteArray(256)
                        val n = try { s.getInputStream().read(buf) } catch (e: java.net.SocketTimeoutException) { -2 }
                        "TCP ${tc} мс, " + when {
                            n > 28 -> "ответ $n Б (живой)"
                            n == -2 -> "данных нет (молчит)"
                            else -> "соединение закрыто"
                        }
                    } catch (e: Throwable) {
                        "${e.javaClass.simpleName}: ${e.message}"
                    } finally { try { s.close() } catch (_: Throwable) { } }
                }
                for (ip in listOf("149.154.175.50", "149.154.167.51", "149.154.167.220")) {
                    out.append("$ip: напрямую → ").append(probe(false, ip)).append("; через VPN-сеть → ").append(probe(true, ip)).append(" | ")
                }
            } catch (t: Throwable) { out.append("ошибка самопроверки: ${t.message}") }
            jlog("TG_BIND_TEST: $out")
            try { mobile.Mobile.incidentAdd("TG_BIND_TEST", out.toString()) } catch (_: Throwable) { }
        }.start()
    }

    /** Привязать fd исходящего сокета моста Telegram к VPN Network (трафик через туннель). */
    private fun bindBridgeFdToVpn(fd: Int): Boolean {
        if (fd < 0) return false
        return try {
            var vpn: Network? = null
            for (n in cm().allNetworks) {
                val c = cm().getNetworkCapabilities(n) ?: continue
                if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    vpn = n
                    break
                }
            }
            if (vpn == null) {
                // туннель ещё не up — пусть идёт как обычно (снаружи); после up следующие соединения привяжутся
                return true
            }
            // FileDescriptor из int fd (скрытый конструктор через reflection — надёжнее ParcelFileDescriptor)
            val pfd = ParcelFileDescriptor.adoptFd(fd)
            try {
                vpn.bindSocket(pfd.fileDescriptor)
                true
            } finally {
                // detach: не закрываем fd — им владеет Go
                pfd.detachFd()
            }
        } catch (t: Throwable) {
            jlog("мост bind fd=$fd: ${t.message}")
            false
        }
    }

    /** Перезапуск ядра без остановки службы и без сброса «хочу VPN». */
    private fun startVpnSafe(why: String) {
        try { mobile.Mobile.stopTunnel() } catch (t: Throwable) { }
        try { startVpn() } catch (t: Throwable) { jlog("служба: перезапуск ($why) не удался: ${t.message}") }
    }

    /** Отпечаток текущего Wi-Fi или "" (если Wi-Fi нет). */
    private fun curWifiPrint(): String = try {
        var r = ""
        for (n in cm().allNetworks) {
            val c = cm().getNetworkCapabilities(n) ?: continue
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) r = wifiPrint(n)
        }
        r
    } catch (t: Throwable) { "" }

    private fun hasForcedNet(): Boolean = try {
        cm().allNetworks.any {
            val c = cm().getNetworkCapabilities(it)
            c != null && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && c.hasTransport(forceType)
        }
    } catch (t: Throwable) { false }

    private fun hasCellNet(): Boolean = try {
        cm().allNetworks.any {
            val c = cm().getNetworkCapabilities(it)
            c != null && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        }
    } catch (t: Throwable) { false }

    private fun enableAutoCell(wp: String) {
        Prefs(this).addCellWifi(wp)
        jlog("📡 Этот Wi-Fi ведёт в запрещённый дата-центр: туннель переключается на мобильную сеть (на 12 часов для этого Wi-Fi)")
        handler.removeCallbacks(statusUpdater)
        try { mobile.Mobile.stopTunnel() } catch (t: Throwable) { }
        closeTun()
        handler.postDelayed({ startVpn() }, 1200)
    }

    private var bootWaitTries = 0

    /** Есть ли не-VPN сеть, которую Android уже проверил (VALIDATED). */
    private fun hasValidatedNet(): Boolean = try {
        cm().allNetworks.any {
            val c = cm().getNetworkCapabilities(it)
            c != null && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
    } catch (t: Throwable) { true }

    private fun startVpn() {
        val running = try { !mobile.Mobile.engineStatus().startsWith("off") } catch (t: Throwable) { false }
        if (running) return
        if (cellWaiting) return // уже ждём мобильную сеть: повторный START не плодим
        // Патч 43: сразу после загрузки сеть ещё не проверена Android (Wi-Fi «не проверена»): туннель, поднятый
        // в этот момент, мог оказаться «up» без трафика. Ждём проверенную сеть до минуты (только в первые 3 минуты после загрузки).
        if (android.os.SystemClock.elapsedRealtime() < 180_000L && !hasValidatedNet() && bootWaitTries < 20) {
            bootWaitTries++
            jlog("служба: после загрузки сеть ещё не проверена Android — подожду ($bootWaitTries/20)")
            handler.postDelayed({ startVpn() }, 3000)
            return
        }
        bootWaitTries = 0

        handler.removeCallbacks(statusUpdater)
        handler.postDelayed(statusUpdater, 3000)
        val prefs = Prefs(this)
        prefs.migrate()
        // Патч 75: MTProto-мост на Go идёт напрямую (мимо туннеля) по WebSocket — это другой путь, не тот же HEL.
        try {
            SocksBridge.stop()
            // Патч 102: «Мост Telegram» убран из интерфейса (ни разу не дал подключения), теперь Telegram решает TG-туннель.
            // Код моста остаётся в ядре спящим; здесь он всегда выключен.
            mobile.Mobile.stopTGBridge()
        } catch (t: Throwable) { jlog("мост Telegram: ${t.message}") }
        forceCell = prefs.channel == "cell" || prefs.channel == "wifi" || prefs.channel == "eth" ||
            (prefs.channel == "auto" && prefs.cellWifiActive(curWifiPrint()))
        forceType = when (prefs.channel) {
            "wifi" -> NetworkCapabilities.TRANSPORT_WIFI
            "eth" -> NetworkCapabilities.TRANSPORT_ETHERNET
            else -> NetworkCapabilities.TRANSPORT_CELLULAR
        }
        if (forceCell && !hasForcedNet()) {
            // мобильной сети сейчас нет: не ждём 10 секунд впустую, идём по Wi-Fi
            jlog("служба: мобильной сети сейчас нет — подключаюсь по Wi-Fi")
            if (prefs.channel == "auto") prefs.clearCellWifi(curWifiPrint())
            forceCell = false
        }
        try {
            mobile.Mobile.setColoPolicy(prefs.blockedColos, prefs.allowColos)
            mobile.Mobile.setFallback(prefs.fallbackAny)
            // Патч 39: «Особое подключение» — ядро поднимается на аккаунте и «вкусе» активного слота пула
            // Патч 40/64: блок QUIC. На ТВ и при ytGate — сразу (YouTube часто висит на мёртвом QUIC при «TCP ок»)
            val forceQuicOff = prefs.quicForce || prefs.quicBlockActive(currentNetKey()) ||
                prefs.ytGate || prefs.tvProfile || prefs.isLeanback()
            try {
                mobile.Mobile.setBlockQuic(forceQuicOff)
                if (forceQuicOff && !prefs.quicForce && !prefs.quicBlockActive(currentNetKey())) {
                    jlog("QUIC_BLOCK: ТВ/ytGate — сразу UDP/443 off, YouTube на TCP")
                }
            } catch (_: Throwable) { }
            try {
                WarpPoolManager.applyActiveToCore(prefs)
                if (prefs.specialWarpMode) WarpPoolHolder.get(applicationContext).ensureRunning()
            } catch (_: Throwable) { }
            mobile.Mobile.setProtocol(prefs.protocol)
            mobile.Mobile.setCustomSNI(prefs.customSni)
            // Патч 25: на ТВ всегда горячий резерв (parallel>=2), иначе обрыв = пауза без запасного.
            val par = when {
                prefs.isLeanback() || prefs.tvProfile -> maxOf(2L, if (prefs.parallel) 3L else 2L)
                prefs.stabilityMode -> 2L
                prefs.parallel -> 3L
                else -> 1L
            }
            mobile.Mobile.setParallel(par)
            mobile.Mobile.setIPv6(prefs.ipv6 || Ext.wantV6(this))
            mobile.Mobile.setIpMode(Ext.ipMode(this))
            Priors.load(this)
            AdBlock.apply(this) { jlog("🧹 реклама: $it") }
            // Патч 96: в особом режиме Go-шлюз перебирал стратегии одного аккаунта и уходил на HKG (547 мс), хотя Telegram зависит от
        // выходного IP аккаунта (на WARP-229 и 248 ✔, на 190, 219, 223, 230 ✘ при одном и том же HEL). Слоты меняет пул (Kotlin).
        mobile.Mobile.setServiceGate(prefs.tgGate && !prefs.specialWarpMode && !prefs.tgTunnel)
            // Патч 100: не только HKG (794 мс, 15:26 18.12 Telegram и оттуда молчал)
            try { mobile.Mobile.setTGTunnel(prefs.tgTunnel, "FRA,AMS,ARN,RIX,HKG") } catch (_: Throwable) { }
            try { mobile.Mobile.setTGSpecial(prefs.specialWarpMode) } catch (_: Throwable) { } // патч 119: арбитр пути Telegram
            mobile.Mobile.setYouTubeGate(prefs.ytGate)
            mobile.Mobile.setRotate(prefs.rotate)
            try { mobile.Mobile.setPoolTargets(prefs.strategyPoolSize.toLong()) } catch (_: Throwable) { }
            try { mobile.Mobile.setPoolPollMin(prefs.strategyPollMin.toLong()) } catch (_: Throwable) { }
            try { mobile.Mobile.setWGJunk(prefs.wgJc.toLong(), prefs.wgJmin.toLong(), prefs.wgJmax.toLong()) } catch (t: Throwable) { }
            try { mobile.Mobile.setUpTimeoutMs(prefs.handshakeTimeoutMs.toLong()) } catch (t: Throwable) { }
            try { mobile.Mobile.setStabilityMode(prefs.stabilityMode || prefs.tvProfile) } catch (t: Throwable) { }
            try { mobile.Mobile.setTVProfile(prefs.tvProfile) } catch (t: Throwable) { }
            jlog("настройки: протокол=${prefs.protocol}, канал=${prefs.channel}, параллельно=$par, root=${prefs.useRoot}, stability=${prefs.stabilityMode}, tv=${prefs.tvProfile}")
            val ep = if (prefs.specialWarpMode && prefs.specialWarpEndpoint.isNotBlank())
                prefs.specialWarpEndpoint else prefs.customEndpoint
            mobile.Mobile.setCustomEndpoint(ep)
            mobile.Mobile.setDNS(systemDns(this))
            mobile.Mobile.setNetKey(currentNetKey())
        } catch (t: Throwable) {
            Log.e(TAG, "настройки ядра: " + t.message)
        }

        if (forceCell) {
            // «Мобильная сеть»: привязываем процесс к мобильной сети — сокеты Гидры
            // (она сама исключена из VPN) пойдут через неё, даже если подключён Wi-Fi.
            val req = NetworkRequest.Builder()
                .addTransportType(forceType)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            var started = false
            cellWaiting = true
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    handler.post {
                        if (started) {
                            // Патч 50: принудительная сеть вернулась — привязываемся к ней заново (раньше привязка оставалась на пропавшей сети)
                            if (boundNet == null) {
                                try { cm().bindProcessToNetwork(network); boundNet = network } catch (t: Throwable) { }
                                jlog("служба: принудительная сеть появилась снова — привязываюсь к ней")
                            }
                            return@post
                        }
                        started = true
                        cellWaiting = false
                        try { cm().bindProcessToNetwork(network); boundNet = network } catch (t: Throwable) { }
                        establishAndRun()
                    }
                }

                override fun onLost(network: Network) {
                    handler.post {
                        if (network == boundNet) {
                            // Патч 50: принудительная сеть пропала — процесс оставался привязан к ней, сокеты Гидры уходили в никуда,
                            // а VPN выглядел «подключённым». Снимаем привязку: пока идём по доступной сети.
                            boundNet = null
                            try { cm().bindProcessToNetwork(null); boundNet = null } catch (t: Throwable) { }
                            jlog("служба: принудительная сеть пропала — снимаю привязку, иду по доступной сети")
                        }
                    }
                }
            }
            cellCallback = cb
            try {
                cm().requestNetwork(req, cb)
            } catch (t: Throwable) {
                Log.e(TAG, "мобильная сеть: " + t.message)
                cellWaiting = false
                stopSelf()
                return
            }
            handler.postDelayed({
                if (!started) {
                    started = true
                    cellWaiting = false
                    // мобильной сети нет: не зависаем, а подключаемся по Wi-Fi и снимаем режим «через мобильную» для этого Wi-Fi
                    jlog("служба: мобильная сеть недоступна — снимаю режим «через мобильную» для этого Wi-Fi и подключаюсь по Wi-Fi")
                    Prefs(this).clearCellWifi(curWifiPrint())
                    forceCell = false
                    try { cellCallback?.let { cm().unregisterNetworkCallback(it) } } catch (t: Throwable) { }
                    cellCallback = null
                    establishAndRun()
                }
            }, 10000)
        } else {
            establishAndRun()
        }
    }

    private fun establishAndRun() {
        val dir = filesDir.absolutePath
        val prefs = Prefs(this)
        // время в журнале Go — по часовому поясу устройства (иначе UTC и разница с отчётом в 3 часа)
        try { mobile.Mobile.setTZOffset((java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000).toLong()) } catch (t: Throwable) { }

        val v4 = try { mobile.Mobile.accountAddr4(dir) } catch (t: Throwable) { "" }
        val v6 = try { mobile.Mobile.accountAddr6(dir) } catch (t: Throwable) { "" }
        if (v4.isEmpty()) {
            // аккаунта ещё нет (приложение само пробует зарегистрироваться): ждём и повторяем, VPN не бросаем
            jlog("служба: нет аккаунта WARP — повторю позже")
            return
        }

        val b = Builder()
            .setSession("WARP CLAUDE")
            .setMtu(1280)
            .addAddress(v4, 32)
            .addRoute("0.0.0.0", 0)

        // свой DNS (внутри туннеля) или по умолчанию Cloudflare
        var dnsAdded = 0
        // AI-DNS важнее «польз. DNS» с https://… — тот путь резолвит DoH-хост в IP прокси и ломает DNS
        if (!prefs.aiDnsEnabled) AiDns.clearCoreOverrides()
        RootDpi.applyPolicy(this)
        RootDpi.ensureAsync(this)
        if (prefs.aiDnsEnabled) {
            dnsAdded += AiDns.applyToBuilder(this, b) { jlog(it) }
        } else if (prefs.customDnsOn) {
            for (raw in prefs.customDns.split(',', ';', ' ', '\n').map { it.trim() }.filter { it.isNotEmpty() }) {
                // Только IP или hostname без https:// — DoH URL здесь бесполезен (нужен UDP/53)
                if (raw.startsWith("https://") || raw.startsWith("http://") || raw.startsWith("tls://")) {
                    jlog("польз. DNS: пропуск DoH/DoT URL (не UDP/53): " + raw.take(40))
                    continue
                }
                val host = raw.substringAfter("://").substringBefore("/").substringBefore(":")
                val target = if (host.isNotEmpty() && host != raw) host else raw
                val ips = if (target.matches(Regex("[0-9a-fA-F:.]+"))) listOf(target) else resolveHost(target)
                for (d in ips.take(2)) {
                    try { b.addDnsServer(d); dnsAdded++ } catch (e: Exception) { }
                }
            }
        }
        if (dnsAdded == 0) {
            b.addDnsServer("1.1.1.1")
            b.addDnsServer("1.0.0.1")
        }

        // подсети, которые идут напрямую, мимо VPN (Android 13+)
        if (Build.VERSION.SDK_INT >= 33) {
            for (r in (prefs.excludedRoutes.split(',', ';', ' ', '\n') + VoiceDirect.list(this)).map { it.trim() }.filter { it.isNotEmpty() }) {
                try {
                    val parts = r.split("/")
                    if (!parts[0].matches(Regex("[0-9a-fA-F:.]+"))) continue
                    val len = parts.getOrNull(1)?.toIntOrNull() ?: if (parts[0].contains(":")) 128 else 32
                    b.excludeRoute(android.net.IpPrefix(java.net.InetAddress.getByName(parts[0]), len))
                } catch (e: Exception) { }
            }
        }
        if (v6.isNotEmpty() && (prefs.ipv6 || Ext.wantV6(this))) {
            b.addAddress(v6, 128)
            b.addRoute("::", 0)
            b.addDnsServer("2606:4700:4700::1111")
        } else {
            // IPv6 в аккаунте нет: всё равно забираем ::/0 в TUN, ядро его отбросит —
            // иначе IPv6-трафик пошёл бы мимо VPN
            b.addAddress("fd00:7a7a::2", 128)
            b.addRoute("::", 0)
        }

        val apps = prefs.splitApps
        val ru = if (!prefs.splitOnlySelected && prefs.ruDirect) RuDirect.packages(this) else emptyList()
        if (prefs.splitOnlySelected) {
            var any = false
            for (p in apps) {
                if (p == packageName) continue // патч 47: собственные соединения ядра не должны попадать в собственный TUN
                try {
                    b.addAllowedApplication(p)
                    any = true
                } catch (e: Exception) {
                }
            }
            if (!any) {
                stopVpn()
                return
            }
        } else {
            // патч 147: системное окно входа в Wi-Fi (отель, метро, кафе) — всегда мимо туннеля, иначе не войти
            for (p in (apps + ru + PORTAL_APPS).distinct()) {
                try {
                    b.addDisallowedApplication(p)
                } catch (e: Exception) {
                }
            }
            try {
                b.addDisallowedApplication(packageName)
            } catch (e: Exception) {
            }
        }

        // Патч 54: если DNS / split / маршруты / IPv6 изменились — пересоздаём TUN (раньше старый интерфейс переиспользовался)
        val sig = listOf(prefs.splitOnlySelected, prefs.splitApps.sorted().joinToString(","), prefs.excludedRoutes,
            prefs.customDnsOn, prefs.customDns, prefs.ipv6, Ext.wantV6(this), v6.isNotEmpty(),
            (try { AiDns.proxyRoutes(this).sorted().joinToString(",") } catch (_: Throwable) { "" }), ru.joinToString(","), VoiceDirect.list(this).joinToString(",")).joinToString("|") // Патч 55: + маршруты ИИ, без «плавающего» числа DNS
        if (tunPfd != null && sig != tunSig) {
            jlog("служба: настройки TUN изменились — пересоздаю интерфейс")
            closeTun()
        }
        tunSig = sig
        val pfd = tunPfd ?: (try { b.establish() } catch (e: Exception) { null })
        if (pfd == null) {
            Log.e(TAG, "не удалось создать TUN")
            jlog("служба: не удалось создать TUN (нет разрешения VPN?) — остановка")
            stopVpn()
            return
        }
        tunPfd = pfd
        // ядру отдаём копию дескриптора: когда оно закроет её, сам интерфейс остаётся у службы
        val coreFd = try { ParcelFileDescriptor.dup(pfd.fileDescriptor) } catch (e: Exception) { null }
        if (coreFd == null) {
            jlog("служба: не удалось продублировать TUN — пересоздаю")
            closeTun()
            return
        }
        val err = try {
            mobile.Mobile.startTunnel(dir, coreFd.detachFd().toLong())
        } catch (t: Throwable) {
            t.message ?: "ошибка ядра"
        }
        if (err.isNotEmpty()) {
            Log.e(TAG, err)
            jlog("служба: ядро не запустилось: $err — повторю")
            return
        }
        // Root: kill-switch + защита от убийства процесса + boost tun.
        if (prefs.useRoot) {
            // Патч 54: root-команды — в фоне (раньше блокировали главный поток); kill-switch без жёсткого tun0 и с исключением самой Гидры
            val splitOnly = prefs.splitOnlySelected
            val exApps = (prefs.splitApps.toList() + ru + PORTAL_APPS).distinct()
            val exDsts = (prefs.excludedRoutes.split(',', ';', ' ', '\n').map { it.trim() } +
                (try { AiDns.proxyRoutes(this) } catch (_: Throwable) { emptyList() }) + VoiceDirect.list(this))
                .filter { it.matches(Regex("[0-9a-fA-F:./]+")) }.distinct()
            Thread {
                try {
                    if (RootHelper.hasRoot()) {
                        if (splitOnly) {
                            RootHelper.disableKillSwitch() // Патч 55: снять, если остался от прошлого режима
                            jlog("root kill-switch: пропущен — режим «только выбранные приложения» (остальным приложениям отрезало бы сеть)")
                        } else {
                            // Патч 55: приложения-исключения и обходные маршруты (ИИ, свои подсети) идут мимо VPN — им тоже открываем выход
                            val exUids = exApps.mapNotNull { pkg -> try { packageManager.getApplicationInfo(pkg, 0).uid } catch (_: Throwable) { null } }.distinct()
                            val ok = RootHelper.enableKillSwitch("tun+", android.os.Process.myUid(), exUids, exDsts)
                            jlog("root kill-switch: " + if (ok) "включён (" + RootHelper.firewallBackend() + ")" else "не удалось")
                        }
                        jlog("root protect: " + RootHelper.protectProcess(packageName))
                        RootHelper.boostTun(vpnIfName())
                    }
                } catch (t: Throwable) { jlog("root: ошибка ${t.message}") }
            }.also { it.isDaemon = true }.start()
        }
        watchNetwork()
        lastServiceCheckAt = 0L // сразу проверить сервисы, не ждать 30 с
        serviceFailStreak = 0
        handler.removeCallbacks(statusUpdater)
        handler.postDelayed(statusUpdater, 2000)
    }

    /** Имя интерфейса VPN (Патч 54: tunN бывает не tun0). */
    private fun vpnIfName(): String = try {
        var r = ""
        for (n in cm().allNetworks) {
            val c = cm().getNetworkCapabilities(n) ?: continue
            if (!c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            r = cm().getLinkProperties(n)?.interfaceName.orEmpty()
            if (r.isNotEmpty()) break
        }
        if (r.isEmpty()) "tun0" else r
    } catch (t: Throwable) { "tun0" }

    private val dnsCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<String>>>() // Патч 55: со сроком 10 мин

    /** Имя хоста в IP-адреса (в отдельном потоке с таймаутом; Патч 54: кэш и короткое ожидание — главный поток не стоит по 4 с). */
    private fun resolveHost(host: String): List<String> {
        dnsCache[host]?.let { if (it.second.isNotEmpty() && System.currentTimeMillis() - it.first < 600_000L) return it.second }
        var res: List<String> = emptyList()
        val t = Thread {
            res = try {
                java.net.InetAddress.getAllByName(host).mapNotNull { it.hostAddress }.filter { !it.contains("%") }
            } catch (e: Exception) { emptyList() }
        }
        t.isDaemon = true
        t.start()
        t.join(2500)
        val r = res
        if (r.isNotEmpty()) dnsCache[host] = System.currentTimeMillis() to r
        return r
    }

    /** Оператор сотовой сети (MCC+MNC, без разрешений): у разных операторов разный DPI. */
    private fun cellOperator(): String = try {
        (getSystemService(TELEPHONY_SERVICE) as TelephonyManager).networkOperator.orEmpty()
    } catch (t: Throwable) { "" }

    /** Отпечаток Wi-Fi: шлюз + DNS (SSID без разрешения на геолокацию недоступен). */
    private fun wifiPrint(n: Network): String = try {
        val lp = cm().getLinkProperties(n)
        val gw = lp?.routes?.firstOrNull { it.isDefaultRoute }?.gateway?.hostAddress.orEmpty()
        val dns = lp?.dnsServers?.joinToString(",") { it.hostAddress.orEmpty() }.orEmpty()
        Integer.toHexString((gw + "|" + dns).hashCode())
    } catch (t: Throwable) { "" }

    /**
     * Ключ сети для памяти стратегий: "wifi:<отпечаток>", "cell:<MCC+MNC>" или "default".
     * Сам VPN не считается. При принудительном канале — всегда сотовая.
     */
    /** Общий выбор (не «Авто») главнее; иначе протокол по типу сети: Wi-Fi / проводная (ТВ) / мобильная. */
private fun effectiveProtocol(): String {
    val prefs = Prefs(this)

    if (prefs.protocol != "auto") return prefs.protocol

    val key = try {
        currentNetKey()
    } catch (_: Throwable) {
        ""
    }

    val kind = when {
        key.startsWith("wifi:") -> "wifi"
        key.startsWith("cell:") -> "cell"
        else -> "eth"
    }

    return prefs.protocolFor(kind)
}

    private fun currentNetKey(): String {
        val op = cellOperator()
        if (forceCell && forceType == NetworkCapabilities.TRANSPORT_CELLULAR) return "cell:$op"
        return try {
            // Патч 88: Wi-Fi «не проверена» (ещё без интернета) не должен становиться ключом сети: система в это время
            // идёт по мобильной, а ядро начинало гонку и писало опыт не в ту сеть. Проверенная сеть важнее; если проверенных нет — как раньше.
            var wifiAny: String? = null
            var wifiOk: String? = null
            var cellAny = false
            var cellOk = false
            for (n in cm().allNetworks) {
                val c = cm().getNetworkCapabilities(n) ?: continue
                if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                val ok = c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    val fp = wifiPrint(n)
                    wifiAny = fp
                    if (ok) wifiOk = fp
                }
                if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                    cellAny = true
                    if (ok) cellOk = true
                }
            }
            when {
                wifiOk != null -> "wifi:$wifiOk"
                cellOk -> "cell:$op"
                wifiAny != null -> "wifi:$wifiAny"
                cellAny -> "cell:$op"
                else -> "default"
            }
        } catch (t: Throwable) {
            "default"
        }
    }

    /** Есть ли хоть одна проверенная сеть (не VPN). */
    private fun anyUnderlyingValidated(): Boolean = try {
        cm().allNetworks.any { n ->
            val c = cm().getNetworkCapabilities(n)
            c != null && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
    } catch (_: Throwable) { true }

    /** Системные уведомления о сетях: смена Wi-Fi ↔ мобильная доходит до ядра сразу.
     *  Патч: при смене типа сети (wifi↔cell) после debounce пересоздаём TUN — иначе YouTube/Telegram
     *  часто «зависают», пока не нажмёшь «Сменить конфиг» вручную. */
    private var lastNetKeySeen: String = ""
    private var netSwitchHealAt: Long = 0L
    @Volatile private var lastHealAt: Long = 0L
    @Volatile private var lastNetEventAt: Long = 0L
    @Volatile private var lastTgHealAt: Long = 0L
    @Volatile private var noNetSince: Long = 0L
    private var noNetTries = 0
    @Volatile private var lastHealReason: String = ""
    private var healedNetType: String = ""
    private var netHealRunnable: Runnable? = null

    private fun scheduleNetSwitchHeal(tries: Int) {
        lastNetEventAt = System.currentTimeMillis()
        netHealRunnable?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            netHealRunnable = null
            val nowKey = try { currentNetKey() } catch (_: Throwable) { "" }
            val nowType = nowKey.substringBefore(":")
            if (nowKey.isEmpty() || nowType == healedNetType) {
                jlog("📶 сеть вернулась к прежнему типу ($nowKey) — TUN не трогаю")
                return@Runnable
            }
            if (!anyUnderlyingValidated() && tries < 5) {
                scheduleNetSwitchHeal(tries + 1) // сеть ещё не проверена — ждём до ~8 с
                return@Runnable
            }
            val now = System.currentTimeMillis()
            if (now - netSwitchHealAt < 8_000L) return@Runnable
            netSwitchHealAt = now
            val from = healedNetType
            healedNetType = nowType
            try {
                // патч 145: VPN-интерфейс не пересоздаём — приложения не теряют соединения; не поможет, лестница пойдёт выше
                performHeal("soft", manual = false, reason = "network type switch $from → $nowKey")
            } catch (t: Throwable) {
                jlog("сеть: heal после смены не удался: ${t.message}")
            }
        }
        netHealRunnable = r
        handler.postDelayed(r, if (tries == 0) 2500L else 1500L)
    }
    private fun watchNetwork() {
        if (netCallback != null) return
        lastNetKeySeen = try { currentNetKey() } catch (_: Throwable) { "" }
        healedNetType = lastNetKeySeen.substringBefore(":")
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            private fun push() {
                handler.postDelayed({
                    val key = try { currentNetKey() } catch (_: Throwable) { "" }
                    try { mobile.Mobile.setNetKey(key) } catch (t: Throwable) { }
                    try {
                        val pq = Prefs(this@HydraVpnService)
                        mobile.Mobile.setBlockQuic(pq.quicForce || pq.quicBlockActive(key))
                    } catch (t: Throwable) { }
                    // Тип сети сменился (wifi:* ↔ cell:*) — мягкий heal TUN через 2.5 с
                    val prev = lastNetKeySeen
                    val typeChanged = prev.isNotEmpty() && key.isNotEmpty() &&
                        prev.substringBefore(":") != key.substringBefore(":")
                    lastNetKeySeen = key
                    if (typeChanged) {
                        // Патч 88: смена сети часто «дребезжит» (пропала/появилась за секунды). Раньше TUN пересоздавался на каждый
                        // скачок и дважды за 3 с. Теперь каждое событие сбрасывает ожидание, а пересоздание идёт, когда сеть
                        // 2,5 с стабильна и проверена; если сеть вернулась к прежнему типу — не трогаем ничего.
                        jlog("📶 смена типа сети $prev → $key — жду стабильности 2,5 с")
                        scheduleNetSwitchHeal(0)
                    }
                }, 300)
            }
            override fun onAvailable(network: Network) { jlog("📶 сеть появилась: " + describeNet(network)); push() }
            override fun onLost(network: Network) { jlog("📶 сеть пропала"); push() }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                // Быстрая реакция на появление/пропажу транспорта
                push()
            }
        }
        netCallback = cb
        try {
            cm().registerNetworkCallback(req, cb)
        } catch (t: Throwable) {
            Log.e(TAG, "слежение за сетью: " + t.message)
        }
    }



    /**
     * Self-heal: проверка реального пути через туннель + лестница восстановления.
     * Журнал: HEALTH_CHECK_*, TUNNEL_DEGRADED, RECOVERY_*, TUN_RECREATED, CACHE_CLEARED.
     */
    private var connFailSince = 0L
    private var lastSlotSwitchAt = 0L

    /** Патч 48: особое подключение не должно «ждать»: слот, который не подключается ~40 с, меняется на следующий. */
    private fun watchSlotConnect(prefs: Prefs, raw: String) {
        if (!prefs.specialWarpMode || WarpPoolManager.appliedSlot.isEmpty()) { connFailSince = 0L; return }
        val bad = raw.startsWith("failed") || raw.startsWith("reconnecting") || raw.startsWith("connecting")
        if (!bad) { connFailSince = 0L; noNetSince = 0L; noNetTries = 0; return }
        // Патч 49: «все адреса ведут в запрещённый дата-центр» — вина не слота, его не наказываем (иначе слоты удалялись бы пачками)
        val msg = raw.split("|").getOrElse(4) { "" }
        if (msg.contains("дата-центр") || msg.startsWith("🔄") || msg.startsWith("⛔")) { connFailSince = 0L; return }
        val now = System.currentTimeMillis()
        // Патч 89: ночью 01:04–06:03 шесть раз «слот не подключается» → полный перезапуск туннеля. Вина слота доказана,
        // только если сеть при этом была: нет проверенной сети или она менялась меньше минуты назад — слот не наказываем.
        // Патч 91: ночью 15.12 было 86 таких срабатываний подряд при статусе ядра «нет интернета — жду сеть»: ядро само
        // сообщает, что сети нет, и вина слота не доказана (проверка Android «validated» при этом бывает устаревшей)
        if (raw.contains("нет интернета")) {
            if (noNetSince == 0L) noNetSince = now
            // но не вечно: если «нет интернета» держится больше 15 мин, а Android считает сеть проверенной — разбираемся со слотом
            // патч 143: ядро само проверяет сеть запросами — слот тут ни при чём, не наказываем (28.12: 25 ложных за ночь).
            // Если «нет интернета» держится 15 мин при проверенной Android сети — один перезапуск без штрафа слоту.
            connFailSince = 0L
            // патч 153: во сне телефона сеть фону закрыта и перезапуск не помогает (29.12: каждые 15 минут всю ночь).
            // Только при включённом экране, и с каждой неудачей пауза вдвое длиннее, до двух часов.
            val wait = (15 * 60_000L) shl noNetTries.coerceAtMost(3)
            if (!screenOff && now - noNetSince >= wait && anyUnderlyingValidated()) {
                noNetSince = now
                noNetTries++
                jlog("ядро ${wait / 60_000} мин не видит интернет при рабочей сети — перезапускаю туннель")
                handler.post { performHeal("full", manual = false, reason = "ядро не видит интернет") }
            }
            return
        } else {
            noNetSince = 0L
            noNetTries = 0
        }
        if (!anyUnderlyingValidated() || now - lastNetEventAt < 60_000L) { connFailSince = 0L; return }
        if (connFailSince == 0L) { connFailSince = now; return }
        if (now - connFailSince > 150_000L && now - lastSlotSwitchAt > 180_000L) {
            lastSlotSwitchAt = now
            connFailSince = 0L
            jlog("SPECIAL_POOL: слот не подключается 150 с — переключаюсь на следующий (статус ядра: ${raw.take(160)})")
            try { mobile.Mobile.incidentAdd("SLOT_CONNECT_FAIL", "статус ядра: ${raw.take(300)} | " + mobile.Mobile.incidentSnapshot()) } catch (_: Throwable) { }
            val sw = WarpPoolHolder.get(applicationContext).onConnectFailure()
            if (sw) handler.post { performHeal("full", manual = false, reason = "special pool: слот не подключается") }
        }
    }

    private var lastAppStats = LongArray(4)
    private var quicDeadStreak = 0

    // Патч 41: сторож «мёртвого туннеля» по реальному трафику приложений
    private var lastWatchAt = 0L
    private var watchPrev = LongArray(4)
    private var deadWindows = 0
    private var autoHeals = 0
    private var appStatSyn = 0L
    private var appStatAck = 0L
    private var appStatUdpOut = 0L
    private var appStatUdpIn = 0L
    private var lastAppStatLog = 0L
    private var lastAutoHealAt = 0L

    /**
     * Проверки ядра идут МИМО TUN (сами пакеты, сам DNS), поэтому при «живом» статусе приложения могут не получать
     * ничего: после загрузки, смены сети, зависшего TUN. Здесь смотрим на то, что видят приложения: уходят TCP SYN
     * на 443, а SYN-ACK не возвращается ни одного три окна подряд (по ~10 с) — пересоздаём TUN (как ручной выбор
     * конфига, который тебя и лечил). Не чаще раза в 90 с и не больше трёх подряд без единого ответа.
     */
    private var bhSeen = -1L
    private var trapSeen = -1L
    private var proxyCheckAt = 0L
    @Volatile private var proxyChecking = false
    private var proxyHealRuns = 0
    @Volatile private var proxyHealAt = 0L
    private val proxyFails = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** Прокси обхода ИИ ходят мимо туннеля, ядро их не видит: раз в минуту проверяем, открывается ли 443. */
    private fun checkDirectProxies() {
        proxyChecking = true
        Thread {
            try {
                // патч 141: если мимо туннеля не открывается даже 1.1.1.1, связи нет — прокси не виноваты
                val control = java.net.Socket()
                val online = try {
                    control.bind(java.net.InetSocketAddress(0))
                    protect(control)
                    control.connect(java.net.InetSocketAddress("1.1.1.1", 443), 5000)
                    true
                } catch (_: Exception) { false } finally { try { control.close() } catch (_: Exception) {} }
                if (!online) return@Thread
                val notes = getSharedPreferences("proxy_notes", MODE_PRIVATE)
                fun noteOnce(key: String, text: String) {
                    if (System.currentTimeMillis() - notes.getLong(key, 0L) <= 86_400_000L) return
                    notes.edit().putLong(key, System.currentTimeMillis()).apply()
                    mobile.Mobile.trapNote(text)
                }
                var alive = 0
                var dead = 0
                var healed = false
                // патч 159: первая замена — сразу; если проблема повторяется, паузы 1, 2, 4, 8 минут
                fun heal() {
                    if (healed || !Prefs(applicationContext).autoHeal) return
                    val wait = 60_000L shl proxyHealRuns.coerceAtMost(3)
                    if (System.currentTimeMillis() - proxyHealAt <= wait) return
                    healed = true
                    proxyHealRuns++
                    proxyHealAt = System.currentTimeMillis()
                    AiDns.rebuildNow(applicationContext, force = false) {
                        jlog("🩺 прокси ИИ заменяю: $it")
                        if (it.contains("не отвечают") || it.contains("Ни один") || it.startsWith("Ошибка")) {
                            AiDns.rescue(applicationContext) { m -> jlog("🛟 $m") }
                        }
                    }
                }
                for (ip in AiDns.proxyRoutes(applicationContext).take(8)) {
                    fun opens(): Boolean {
                        val s = java.net.Socket()
                        return try {
                            s.bind(java.net.InetSocketAddress(0))
                            protect(s)
                            s.connect(java.net.InetSocketAddress(ip, 443), 5000)
                            true
                        } catch (_: Exception) { false } finally { try { s.close() } catch (_: Exception) {} }
                    }
                    var ok = opens()
                    // патч 142: не ждём следующего круга — перепроверяем сразу и лечим
                    if (!ok) { Thread.sleep(2000); ok = opens() }
                    if (ok) {
                        alive++
                        proxyFails[ip] = 0
                        if (dead > 0) heal()
                    } else {
                        dead++
                        proxyFails[ip] = 2
                        // часть прокси жива — значит, умер именно этот: меняем, не дожидаясь конца круга
                        if (alive > 0) {
                            noteOnce(ip, "прямой прокси обхода ИИ не отвечает: $ip:443")
                            heal()
                        }
                    }
                }
                if (dead > 0 && alive == 0) {
                    // патч 159: не открывается ни один — это сеть режет прокси, менять их по одному бесполезно
                    // (отчёт 30.12: 39 таких записей за сутки с одного телефона и замены каждую минуту)
                    noteOnce("all", "в этой сети не открывается ни один прокси обхода ИИ ($dead)")
                    if (Prefs(applicationContext).autoHeal) AiDns.rescue(applicationContext) { m -> jlog("🛟 $m") }
                } else if (dead == 0) {
                    proxyHealRuns = 0
                }
            } catch (_: Throwable) {
            } finally {
                proxyChecking = false
            }
        }.start()
    }
    private var crashChecked = false
    private var bhLastAt = 0L

    private fun watchAppTraffic(prefs: Prefs) {
        val now = System.currentTimeMillis()
        // Патч 117: ядро уже переподключалось из-за «чёрной дыры». Если она вернулась за 4 минуты,
        // делаем то же, что человек ползунком: полный перезапуск службы.
        val bh = try { mobile.Mobile.blackholeCount() } catch (_: Throwable) { 0L }
        if (bhSeen < 0L) bhSeen = bh
        try { mobile.Mobile.setTrapHeal(prefs.autoHeal) } catch (_: Throwable) { }
        // патч 127: ловушка сработала — отчёт уходит сам (с согласия, не чаще раза в 8 часов)
        val traps = try { mobile.Mobile.trapCount() } catch (_: Throwable) { 0L }
        // патч 129: ждём 2 минуты, чтобы в отчёт попало, помогло ли лечение
        if (trapSeen >= 0L && traps > trapSeen) android.os.Handler(mainLooper).postDelayed(
            { ReportSender.send(applicationContext, "ловушка") }, 120_000L)
        trapSeen = traps
        // патч 157: голосовой сервер молчит через туннель — пускаем его напрямую
        if (VoiceDirect.learn(this)) {
            jlog("🎙 голосовой сервер не отвечает через туннель — пускаю напрямую. Повтори звонок")
            performHeal("full", manual = false, reason = "голос напрямую")
        }
        if (now - proxyCheckAt > (if (screenOff) 300_000L else 60_000L) && !proxyChecking) { proxyCheckAt = now; checkDirectProxies() }
        if (bh > bhSeen) {
            bhSeen = bh
            ReportSender.send(this, "чёрная дыра") // патч 120
            val sp = getSharedPreferences("blackhole", 0)
            // не чаще раза в 10 минут, чтобы одно упрямое приложение не устроило бесконечные перезапуски
            if (now - bhLastAt < 240_000L && now - sp.getLong("restart", 0L) > 600_000L && prefs.autoHeal) {
                bhLastAt = 0L
                sp.edit().putLong("restart", now).apply()
                jlog("BLACKHOLE повторно — перезапускаю службу целиком")
                startService(Intent(this, HydraVpnService::class.java).setAction(ACTION_RESET)
                    .putExtra("level", "full").putExtra("src", "blackhole"))
            } else {
                bhLastAt = now
            }
        }
        if (now - lastWatchAt < 10_000L) return
        lastWatchAt = now
        val v = try { mobile.Mobile.appTrafficStats().split(",").map { it.trim().toLong() } } catch (_: Throwable) { return }
        if (v.size < 4) return
        val p = watchPrev
        watchPrev = longArrayOf(v[0], v[1], v[2], v[3])
        val dSyn = v[2] - p[2]
        val dSynAck = v[3] - p[3]
        if (dSyn < 0 || dSynAck < 0) return
        if (tunnelUpSince > 0L && now - tunnelUpSince < 8_000L) { deadWindows = 0; return }
        // Патч 45: раз в минуту — сводка трафика приложений в журнал (чтобы в отчёте было видно, что видят приложения)
        appStatSyn += dSyn; appStatAck += dSynAck
        appStatUdpOut += v[0] - p[0]; appStatUdpIn += v[1] - p[1]
        if (now - lastAppStatLog >= 60_000L) {
            if (appStatSyn + appStatUdpOut > 0) {
                jlog("APP_STATS: за минуту TCP/443 SYN $appStatSyn → SYN-ACK $appStatAck; QUIC UDP/443 вверх $appStatUdpOut / вниз $appStatUdpIn")
            }
            lastAppStatLog = now
            appStatSyn = 0; appStatAck = 0; appStatUdpOut = 0; appStatUdpIn = 0
        }
        if (dSynAck > 0) {
            deadWindows = 0
            autoHeals = 0
            return
        }
        if (dSyn >= 6) {
            deadWindows++
            jlog("APP_TRAFFIC: приложения открыли $dSyn TCP-соединений на 443, ответов 0 (окно $deadWindows/3)")
            if (deadWindows >= 3 && now - lastAutoHealAt > 90_000L && autoHeals < 3) {
                deadWindows = 0
                autoHeals++
                lastAutoHealAt = now
                if (autoHeals >= 2) {
                    // вторая попытка подряд: дело не в TUN, а в самом пути — стратегию отодвигаем, пусть выберется другая
                    try { mobile.Mobile.markActiveBad("TUN_DEAD") } catch (_: Throwable) { }
                }
                jlog("TUN_DEAD: туннель «up», но трафик приложений не идёт — пересоздаю TUN (попытка $autoHeals/3)")
                handler.post { performHeal("full", manual = false, reason = "app traffic dead") }
            }
        } else if (dSyn == 0L) {
            // приложения молчат — ничего не говорит ни за, ни против; счётчик не сбрасываем
        }
    }

    /**
     * Патч 40: пассивный контроль трафика приложений. Проба ходит по TCP маленькими пакетами, а YouTube — по QUIC
     * (UDP/443) крупными; на Wi-Fi это расходилось («ок», а видео нет). Если приложения шлют QUIC, а ответов почти
     * нет два окна подряд — включаем блок QUIC для этой сети (на 24 ч): приложение получает «порт недоступен»
     * и сразу переходит на TCP.
     */
    private fun watchQuic(prefs: Prefs) {
        val v = try { mobile.Mobile.appTrafficStats().split(",").map { it.trim().toLong() } } catch (_: Throwable) { return }
        if (v.size < 4) return
        val prev = lastAppStats
        lastAppStats = longArrayOf(v[0], v[1], v[2], v[3])
        val dOut = v[0] - prev[0]
        val dIn = v[1] - prev[1]
        val dSyn = v[2] - prev[2]
        val dSynAck = v[3] - prev[3]
        if (dOut < 0 || dIn < 0 || prefs.quicForce) return
        val key = currentNetKey()
        if (prefs.quicBlockActive(key)) return
        if (dOut >= 25 && dIn * 10 <= dOut) {
            quicDeadStreak++
            jlog("QUIC_WATCH: приложения отправили $dOut пакетов UDP/443, ответов $dIn (TCP SYN $dSyn → SYN-ACK $dSynAck), подряд: $quicDeadStreak")
            if (quicDeadStreak >= 2) {
                prefs.addQuicBlock(key)
                try { mobile.Mobile.setBlockQuic(true) } catch (_: Throwable) { }
                quicDeadStreak = 0
                jlog("QUIC_BLOCK: QUIC в сети $key не возвращается — включаю блок UDP/443 на 24 ч, YouTube перейдёт на TCP")
                // Патч 64: после принудительного TCP — soft heal, чтобы плеер переоткрыл потоки
                if (prefs.autoHeal && prefs.ytGate) {
                    handler.post {
                        performHeal("soft", manual = false, reason = "quic dead → TCP + soft")
                    }
                }
            }
        } else if (dOut >= 5) {
            quicDeadStreak = 0
        }
        // Патч 64: даже без исходящего QUIC — если медиа-путь слабый, копим zombie (следующая service check добьёт)
        if (prefs.ytGate || prefs.tvProfile || prefs.isLeanback()) {
            val weak = try { mobile.Mobile.mediaPathWeak() } catch (_: Throwable) { false }
            if (weak) {
                mediaWeakStreak++
                jlog("MEDIA_WEAK(watch): streak=$mediaWeakStreak")
                if (mediaWeakStreak >= 2 && prefs.autoHeal) {
                    val nowW = System.currentTimeMillis()
                    if (nowW - lastForceRestartAt >= 45_000L) {
                        jlog("MEDIA_ZOMBIE: видео нет при живой TCP-пробе — автолечение")
                        try { prefs.lastSvcYt = "0"; prefs.lastSvcAt = nowW } catch (_: Throwable) { }
                        lastForceRestartAt = nowW
                        mediaWeakStreak = 0
                        handler.post {
                            performHeal("soft", manual = false, reason = "media zombie (no video data)")
                        }
                    }
                }
            }
        }
    }

    @Volatile private var serviceCheckRunning = false
    @Volatile private var lastHealthSig = ""
    @Volatile private var lastHealthLogAt = 0L

    // Патч 104: TG-туннель принят, Telegram через него уже идёт, а «TG ✘» от проверки основного туннеля мог остаться с момента
    // до принятия: следующая плановая проверка через минуты (20.12: ✘ в 09:51, зелёное только в 09:58). Первый переход
    // в «up» запускает проверку сервисов почти сразу.
    @Volatile private var tgTunWasUp = false
    private fun watchTgTunnel(prefs: Prefs) {
        if (!prefs.tgTunnel) { tgTunWasUp = false; return }
        val up = mobile.Mobile.tgTunnelState().startsWith("up")
        if (up && !tgTunWasUp) {
            jlog("TG-туннель принят — запускаю проверку сервисов сразу, чтобы статус Telegram обновился")
            handler.postDelayed({
                pendingImmediateCheck = true
                maybeServiceCheck(Prefs(this@HydraVpnService), force = true)
            }, 2_000)
        }
        tgTunWasUp = up
    }

    private fun maybeServiceCheck(prefs: Prefs, force: Boolean = false) {
        if (!prefs.autoHeal && !force && !pendingImmediateCheck) return
        if (serviceCheckRunning) return   // не запускать проверки параллельно (раньше при пробуждении выходило до 8 за 3 с)
        val now = System.currentTimeMillis()
        // внеочередные проверки (пробуждение экрана) — не чаще раза в 15 с
        if (!force && pendingImmediateCheck && now - lastServiceCheckAt < 15_000L) return
        val intervalMs = if (force || pendingImmediateCheck) 0L
            else maxOf(30_000L, prefs.serviceCheckEveryMin.coerceAtLeast(0) * 60_000L / 2)
        if (!force && !pendingImmediateCheck && now - lastServiceCheckAt < intervalMs) return
        pendingImmediateCheck = false
        lastServiceCheckAt = now
        serviceCheckRunning = true
        Thread {
            try {
                val raw = mobile.Mobile.serviceCheck()
                // Патч 60: прерванная/параллельная проверка — не вердикт о сервисах
                if (raw.contains("уже выполняется") || raw.contains("проверка прервана") || raw.contains("очередь проб переполнена")) {
                    jlog("HEALTH_CHECK: проверка прервана (туннель сменился или идёт другая) — результат не учитываю")
                    return@Thread
                }
                // Патч 90: Telegram доступен, только если по-настоящему (MTProto) отвечают DC2 и DC4, где живёт большинство
                // аккаунтов. Раньше хватало любого DC, и на HEL при молчащих DC2/DC4 карта показывала «TG ✔».
                val tgLines = raw.lineSequence().map { it.trim() }.filter { it.contains("Telegram DC") }.toList()
                val tgOk = tgLines.any { it.startsWith("✔ Telegram DC2") } && tgLines.any { it.startsWith("✔ Telegram DC4") }
                var tgDropped = 0
                val res = if (tgOk) raw.lineSequence().filter { l ->
                    // Патч 88: api./web.telegram.org (TLS) приложению не нужны — оно ходит в дата-центры; при живом DC это справочно
                    val t0 = l.trim()
                    val bad = t0.startsWith("✘ Telegram DC") || t0.startsWith("✘ Telegram API") || t0.startsWith("✘ Telegram Web")
                    if (bad) tgDropped++
                    !bad
                }.joinToString("\n") else raw
                val hasFail = res.contains("✘") || res.contains("✗")
                // подробный список уже есть в журнале (блок «проверка сервисов»): здесь только короткая строка, и только при изменении
                val sum = res.lineSequence().firstOrNull { it.contains("Доступно") || it.contains("Available") }?.trim().orEmpty()
                val failedNames = res.lineSequence().map { it.trim() }.filter { it.startsWith("✘") }
                    .filterNot { it.contains("context canceled") || it.contains("очередь проб") }
                    .map { it.removePrefix("✘").trim().substringBefore(" (").substringBefore(":").trim() }.toList()
                val sig = (if (failedNames.isNotEmpty()) "F:" else "OK:") + failedNames.joinToString("|")
                val tnow = System.currentTimeMillis()
                if (sig != lastHealthSig || tnow - lastHealthLogAt > 10 * 60_000L) {
                    lastHealthSig = sig; lastHealthLogAt = tnow
                    if (failedNames.isNotEmpty()) {
                        jlog("HEALTH_CHECK_FAILED: " + sum + "  ✘ " + failedNames.joinToString(", "))
                        // Патч 61: снимок ядра в момент сбоя — чтобы в отчёте была картина, а не только «✘»
                        try { mobile.Mobile.incidentAdd("HEALTH_FAIL", sum + " ✘ " + failedNames.joinToString(", ") + " | " + mobile.Mobile.incidentSnapshot()) } catch (_: Throwable) { }
                    }
                    else jlog("HEALTH_CHECK_OK: " + sum)
                }

                // Патч 39: «DNS мёртв» — не меньше двух разных имён без ответа; «база мертва» — молчат и Google, и Cloudflare
                // (раньше хватало любого «нет SYN-ACK» в любой строке, и единичный сбой одного хоста давал ложную тревогу)
                val deadDns = res.lineSequence().count { it.trim().startsWith("✘") && (it.contains("DNS через туннель") || it.contains("DNS through the tunnel")) } >= 2
                val deadBase = res.contains("✘ Google") && res.contains("✘ Cloudflare")
                val available = Regex("""Доступно\s+(\d+)\s+из\s+(\d+)""").find(res)
                    ?: Regex("""Available\s+(\d+)\s+of\s+(\d+)""").find(res)
                val okCount = available?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { it + tgDropped }
                val total = available?.groupValues?.getOrNull(2)?.toIntOrNull()
                val mostlyDead = okCount != null && total != null && total >= 6 && okCount <= 4

                // PATCH38: YouTube = www + медиа (googlevideo/ytimg). Критичен по всей системе при ytGate.
                val resLines = res.lineSequence().map { it.trim() }.toList()
                // Патч 44: «очередь проб переполнена» — это сбой самой проверки, а не сервисов: вердикт не выносим
                // (раньше такая проверка давала «0 из 13», подтверждала сбой YouTube и удаляла рабочий слот)
                if (res.contains("очередь проб переполнена")) {
                    jlog("YT_CHECK: проверка прервана (очередь проб) — результат не учитываю")
                    return@Thread
                }
                try { watchQuic(prefs) } catch (_: Throwable) { }
                // Патч 62: context canceled при ротации/heal — не сервисный сбой
                if (res.contains("context canceled")) {
                    jlog("YT_CHECK: проверка прервана (context canceled) — результат не учитываю")
                    return@Thread
                }
                // Патч 71: Telegram мёртв только если не отвечает ни один дата-центр (приложение ходит в DC, а не в api/web)
                val tgDead = resLines.any { it.startsWith("✘ Telegram DC2") || it.startsWith("✘ Telegram DC4") }
                val wwwBad = resLines.any { it.startsWith("✘ YouTube") && !it.contains("Медиа") }
                val gvBad = resLines.any { it.startsWith("✘ Медиа YouTube (googlevideo)") }
                val imgBad = resLines.any { it.startsWith("✘ Медиа YouTube (ytimg)") }
                val waDead = resLines.any { it.startsWith("✘ WhatsApp") }
                // Патч 39: YouTube «мёртв», только если не отвечают ОБА медиа-хоста (проверка данными, TLS)
                // либо www вместе с любым медиа-хостом. Один сбой DNS или потеря пакета на одном хосте — не приговор.
                val ytBadNow = (gvBad && imgBad) || (wwwBad && (gvBad || imgBad))
                val warm = tunnelUpSince > 0L && tnow - tunnelUpSince < 10_000L
                if (ytBadNow && !warm) ytFailStreak++ else if (!ytBadNow) ytFailStreak = 0
                if (ytBadNow && warm) {
                    jlog("YT_CHECK: туннель только поднялся (${(tnow - tunnelUpSince) / 1000} с) — результат media-check не учитываю")
                }
                if (ytBadNow && !warm && ytFailStreak == 1) {
                    jlog("YT_CHECK: media-check не прошёл (1/2) — перепроверю через 8 с, путь пока не трогаю")
                    handler.postDelayed({
                        pendingImmediateCheck = true
                        maybeServiceCheck(Prefs(this@HydraVpnService), force = true)
                    }, 8_000)
                }
                // подтверждённый сбой: два подряд проверки, не в прогреве
                val ytDead = ytBadNow && !warm && ytFailStreak >= 2
                // Патч 63: статус TG/YT на главный экран (обычный и особый режим)
                if (!warm) {
                    try {
                        prefs.lastSvcTg = if (tgDead) "0" else "1"
                        prefs.lastSvcYt = if (ytBadNow) "0" else "1"
                        prefs.lastSvcAt = tnow
                    } catch (_: Throwable) { }
                }
                val inSpecial = try { prefs.specialWarpMode } catch (_: Throwable) { false }
                val ytGateOn = try { prefs.ytGate } catch (_: Throwable) { true }
                // Патч 64: реальный медиа-путь (трафик googlevideo), а не только SYN-проба
                var mediaZombie = false
                if (!warm && (ytGateOn || inSpecial || prefs.tvProfile || prefs.isLeanback())) {
                    val weak = try { mobile.Mobile.mediaPathWeak() } catch (_: Throwable) { false }
                    if (weak) {
                        mediaWeakStreak++
                        jlog("MEDIA_WEAK: googlevideo/ytimg почти без данных (streak=$mediaWeakStreak) — проба TCP могла быть ✔")
                    } else {
                        mediaWeakStreak = 0
                    }
                    // два окна подряд с «видео нет» при включённом ytGate → как ytDead
                    mediaZombie = mediaWeakStreak >= 2
                    if (mediaZombie) {
                        try {
                            prefs.lastSvcYt = "0"
                            prefs.lastSvcAt = tnow
                        } catch (_: Throwable) { }
                    }
                }
                // Патч 69: YT✔ + TG✘ тоже критично (раньше в особом режиме смотрели только YouTube → залипание на HEL).
                // Патч 99 (правка): при включённом TG-туннеле Telegram решает он, а не лечение основного (иначе перезапуск основного каждые 5 мин
        // обнулял бы поиск входа TG-туннеля)
        val tgGateOn = try { prefs.tgGate && !prefs.tgTunnel } catch (_: Throwable) { true }
                val serviceCritical = when {
                    inSpecial -> ytDead || mediaZombie || (tgGateOn && tgDead)
                    ytGateOn && tgGateOn -> ytDead || mediaZombie || tgDead
                    ytGateOn -> ytDead || mediaZombie
                    tgGateOn -> tgDead || mediaZombie
                    else -> (tgDead && ytBadNow) || (tgDead && waDead) || mediaZombie
                }
                // Патч 102: «база мертва» (Google и Cloudflare молчат) раньше сама по себе критичной не считалась (нужно было ещё
                // deadDns или ≤4 из 15), и 19.12 с 21:28 до ручного STOP в 21:34 путь не менялся. Теперь два раза подряд = критично;
                // после первого раза перепроверка через 8 с, а не через несколько минут.
                val deadBaseNow = deadBase && !warm
                if (deadBaseNow) baseDeadStreak++ else baseDeadStreak = 0
                if (deadBaseNow && baseDeadStreak == 1) {
                    jlog("BASE_CHECK: Google и Cloudflare не отвечают (1/2) — перепроверю через 8 с, путь пока не трогаю")
                    handler.postDelayed({
                        pendingImmediateCheck = true
                        maybeServiceCheck(Prefs(this@HydraVpnService), force = true)
                    }, 8_000)
                }
                val baseDead = deadBaseNow && baseDeadStreak >= 2
                if (baseDead) jlog("BASE_DEAD: Google и Cloudflare молчат два раза подряд → критично, меняю путь")
                val critical = baseDead || mostlyDead || (deadDns && deadBase) ||
                    (okCount != null && total != null && total >= 3 && okCount == 0) ||
                    serviceCritical
                if (serviceCritical) {
                    jlog("STRICT_GATE: special=$inSpecial ytGate=$ytGateOn tgGate=$tgGateOn www=$wwwBad gv=$gvBad img=$imgBad tg=$tgDead streak=$ytFailStreak mediaZombie=$mediaZombie → critical")
                }

                // Метрики и замена слота: провал = YT мёртв ИЛИ (tgGate и TG мёртв)
                try {
                    if (inSpecial && !warm) {
                        val slotFail = ytDead || (tgGateOn && tgDead)
                        val switched = WarpPoolHolder.get(applicationContext).onServiceCheckResult(
                            okTg = !tgDead,
                            okYt = !ytBadNow,
                            rttMs = try { prefs.lastPingMs } catch (_: Throwable) { 0 },
                            colo = try { prefs.lastColo } catch (_: Throwable) { "" },
                            confirmedFail = slotFail,
                        ) == true
                        if (switched) {
                            jlog("SPECIAL_POOL: сбой сервисов (yt=$ytDead tg=$tgDead) → слот заменён, перезапуск")
                            lastForceRestartAt = System.currentTimeMillis()
                            serviceFailStreak = 0
                            ytFailStreak = 0
                            handler.post { performHeal("full", manual = false, reason = "special pool failover") }
                            return@Thread
                        }
                        // слот не сменили, но TG мёртв при живом YT — всё равно soft heal + другой путь/colo
                        if (tgGateOn && tgDead && !ytDead && prefs.autoHeal && System.currentTimeMillis() - lastTgHealAt > 5 * 60_000L) {
                            lastTgHealAt = System.currentTimeMillis() // Патч 90: не чаще раза в 5 мин, если Telegram не работает ни на одном выходе
                            jlog("TG_ONLY_FAIL colo=${try { prefs.lastColo } catch (_: Throwable) { "?" }} — soft heal (YouTube ок, Telegram нет)")
                            lastForceRestartAt = System.currentTimeMillis()
                            handler.post {
                                performHeal("soft", manual = false, reason = "telegram dead yt ok")
                            }
                            return@Thread
                        }
                    }
                } catch (t: Throwable) {
                    jlog("SPECIAL_POOL metrics error: ${t.message}")
                }

                if (!critical) {
                    if (serviceFailStreak > 0) {
                        jlog("HEALTH_CHECK_RECOVERED streak_was=$serviceFailStreak")
                    }
                    serviceFailStreak = 0
                    // mediaWeak сбрасывается только при не-weak выше; heal ladder сбрасываем при полном OK
                    if (mediaWeakStreak == 0) healLevelReached = 0
                    lastSuccessfulServiceAt = System.currentTimeMillis()
                    return@Thread
                }

                serviceFailStreak++
                jlog("TUNNEL_DEGRADED streak=$serviceFailStreak ok=$okCount/$total deadDns=$deadDns deadBase=$deadBase")
                try { mobile.Mobile.incidentAdd("DEGRADED", "streak=$serviceFailStreak ok=$okCount/$total deadDns=$deadDns deadBase=$deadBase | " + mobile.Mobile.incidentSnapshot()) } catch (_: Throwable) { }

                if (!prefs.autoHeal) {
                    jlog("TUNNEL_DEGRADED auto_heal=off — только журнал, лечение не запускаю")
                    return@Thread
                }

                // PATCH34/64: особый режим и media-zombie (видео нет) — лечим с первой подтверждённой
                val inSpecialThr = try { prefs.specialWarpMode } catch (_: Throwable) { false }
                val threshold = if (inSpecialThr) 1 else prefs.healFailThreshold
                val need = if (force || inSpecialThr || mediaZombie) 1 else threshold
                if (serviceFailStreak < need) return@Thread

                // Защита от циклов: не больше 4 лечений за 15 минут
                val now2 = System.currentTimeMillis()
                if (now2 - healAttemptsWindowStart > 15 * 60_000L) {
                    healAttemptsWindowStart = now2
                    healAttemptsInWindow = 0
                }
                if (healAttemptsInWindow >= 4) {
                    jlog("RECOVERY_BACKOFF attempts=$healAttemptsInWindow window=15m — жду")
                    return@Thread
                }
                val cooldownMs = if (try { prefs.specialWarpMode } catch (_: Throwable) { false }) 22_000L else 45_000L
                if (now2 - lastForceRestartAt < cooldownMs) {
                    jlog("RECOVERY_COOLDOWN ${((cooldownMs - (now2 - lastForceRestartAt)) / 1000)}s")
                    return@Thread
                }

                // Лестница: soft → full → hard → (root)
                val nextLevel = when {
                    healLevelReached <= 0 -> "soft"
                    healLevelReached == 1 -> "full"
                    healLevelReached == 2 -> "hard"
                    else -> if (prefs.rootHealEnhanced && prefs.useRoot && RootHelper.hasRoot()) "root" else "full"
                }
                healAttemptsInWindow++
                lastForceRestartAt = now2
                serviceFailStreak = 0
                handler.post {
                    performHeal(nextLevel, manual = false, reason = "zombie streak degraded")
                    selfRepair(applicationContext) { m -> jlog("🛟 $m") }
                }
            } catch (t: Throwable) {
                jlog("HEALTH_CHECK_ERROR: " + (t.message ?: "?"))
            } finally {
                serviceCheckRunning = false
            }
        }.start()
    }

    /**
     * Лестница лечения.
     * soft  — stopTunnel + startVpn (новый выбор стратегии, TUN тот же)
     * full  — закрыть TUN + новый TUN + гонка
     * hard  — full + очистка своего временного состояния (AI-DNS cache, cacheDir files)
     * root  — hard + root clearAppCache + при повторе force-stop
     */
    @Volatile private var healBusyUntil = 0L

    private fun performHeal(level: String, manual: Boolean, reason: String) {
        val prefs = Prefs(this)
        lastHealAt = System.currentTimeMillis()
        lastHealReason = reason
        // Патч 47: автолечение не имеет права включить VPN, который пользователь выключил (фоновая проверка могла успеть
        // отправить performHeal уже после stopVpn), и два механизма не должны запускать лечение одновременно.
        if (!manual) {
            if (!prefs.wantConnected) {
                jlog("RECOVERY_SKIPPED: VPN выключен пользователем — автолечение отменено (level=$level reason=$reason)")
                return
            }
            val nowH = System.currentTimeMillis()
            if (nowH < healBusyUntil) {
                jlog("RECOVERY_SKIPPED: восстановление уже запущено другим механизмом (level=$level reason=$reason)")
                return
            }
            // Патч 62: окно занятости 15 с — special-pool + zombie не запускают два soft подряд
            healBusyUntil = nowH + 15_000L
        }
        jlog("RECOVERY_STARTED level=$level manual=$manual reason=$reason healLevelReached=$healLevelReached")
        try { mobile.Mobile.incidentAdd("HEAL", "level=$level manual=$manual reason=$reason") } catch (_: Throwable) { }
        tunnelUpSince = 0L
        ytFailStreak = 0
        mediaWeakStreak = 0
        try {
            when (level) {
                "soft" -> {
                    healLevelReached = maxOf(healLevelReached, 1)
                    // Патч 62: при zombie/critical не поднимать ту же стратегию — сначала SkipCurrent
                    // (МТС: soft-heal крутил h3/HEL с YT✘; Xiaomi: dual recovery того же s3)
                    val needSkip = reason.contains("zombie") || reason.contains("critical") ||
                        reason.contains("special pool") || reason.contains("degraded")
                    if (needSkip) {
                        try {
                            val skipped = mobile.Mobile.skipCurrent()
                            if (!skipped.isNullOrBlank()) jlog("RECOVERY_SOFT: SkipCurrent → $skipped")
                        } catch (_: Throwable) { }
                    }
                    jlog("RECOVERY_SOFT: stopTunnel → startVpn (TUN сохраняем)")
                    try { mobile.Mobile.stopTunnel() } catch (_: Throwable) { }
                    handler.postDelayed({
                        startVpn()
                        jlog("RECOVERY_SOFT_DONE")
                        // через 12 с внеочередная проверка
                        handler.postDelayed({
                            pendingImmediateCheck = true
                            maybeServiceCheck(Prefs(this@HydraVpnService), force = true)
                        }, 12_000)
                    }, 600)
                }
                "full" -> {
                    healLevelReached = maxOf(healLevelReached, 2)
                    jlog("TUN_RECREATED: закрываю TUN и поднимаю заново")
                    try { mobile.Mobile.stopTunnel() } catch (_: Throwable) { }
                    closeTun()
                    handler.postDelayed({
                        startVpn()
                        jlog("RECOVERY_FULL_DONE")
                        handler.postDelayed({
                            pendingImmediateCheck = true
                            maybeServiceCheck(Prefs(this@HydraVpnService), force = true)
                        }, 12_000)
                    }, 900)
                }
                "hard" -> {
                    healLevelReached = maxOf(healLevelReached, 3)
                    jlog("CACHE_CLEARED: сброс AI-DNS cache и временных файлов Гидра")
                    try { prefs.aiDnsCache = "" } catch (_: Throwable) { }
                    try {
                        val cache = cacheDir
                        cache?.listFiles()?.forEach { f ->
                            try {
                                if (f.isFile) f.delete()
                                else if (f.isDirectory && f.name != "reports" && f.name.startsWith("hydra")) { // патч 47: сохранённые отчёты диагностики не трогаем
                                    f.deleteRecursively()
                                }
                            } catch (_: Throwable) { }
                        }
                    } catch (_: Throwable) { }
                    try { mobile.Mobile.stopTunnel() } catch (_: Throwable) { }
                    closeTun()
                    handler.postDelayed({
                        startVpn()
                        jlog("RECOVERY_HARD_DONE")
                        handler.postDelayed({
                            pendingImmediateCheck = true
                            maybeServiceCheck(Prefs(this@HydraVpnService), force = true)
                        }, 14_000)
                    }, 1000)
                }
                "root" -> {
                    healLevelReached = maxOf(healLevelReached, 4)
                    jlog("RECOVERY_ROOT: clearAppCache + полный сброс туннеля")
                    try { prefs.aiDnsCache = "" } catch (_: Throwable) { }
                    try {
                        val ok = RootHelper.clearAppCache(packageName)
                        jlog(if (ok) "CACHE_CLEARED root=ok" else "CACHE_CLEARED root=fail")
                    } catch (t: Throwable) {
                        jlog("CACHE_CLEARED root error: ${t.message}")
                    }
                    try { mobile.Mobile.stopTunnel() } catch (_: Throwable) { }
                    closeTun()
                    // Если уже был root-уровень недавно — force-stop (последнее средство)
                    val doForceStop = false // патч 47: force-stop собственного приложения гасил и START_STICKY, и автозапуск: Гидра оставалась выключенной до ручного запуска
                    if (doForceStop) {
                        jlog("RECOVERY_ROOT force-stop package (sticky/autostart поднимут снова)")
                        handler.postDelayed({
                            try { RootHelper.forceStopPackage(packageName) } catch (_: Throwable) { }
                        }, 400)
                    } else {
                        handler.postDelayed({
                            startVpn()
                            jlog("RECOVERY_ROOT_DONE")
                            handler.postDelayed({
                                pendingImmediateCheck = true
                                maybeServiceCheck(Prefs(this@HydraVpnService), force = true)
                            }, 14_000)
                        }, 1000)
                    }
                }
                else -> {
                    jlog("RECOVERY_UNKNOWN level=$level → full")
                    healBusyUntil = 0L
                    performHeal("full", manual, reason)
                }
            }
        } catch (t: Throwable) {
            jlog("RECOVERY_FAILED level=$level: ${t.message}")
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (Prefs(this).wantConnected) Watchdog.schedule(this, 5_000L)
        super.onTaskRemoved(rootIntent)
    }

    private fun registerScreenReceiver() {
        if (screenReceiver != null) return
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: android.content.Context?, intent: Intent?) {
                val a = intent?.action ?: return
                if (a == Intent.ACTION_SCREEN_OFF) setScreenOff(true)
                if (a == Intent.ACTION_SCREEN_ON || a == Intent.ACTION_USER_PRESENT) {
                    setScreenOff(false)
                    jlog("WAKE_EVENT action=$a — внеочередная проверка пути")
                    pendingImmediateCheck = true
                    // небольшая пауза: радио/сеть успевают подняться
                    handler.postDelayed({
                        val p = Prefs(this@HydraVpnService)
                        // Патч 25: после пробуждения подтянуть root-защиту и TUN (если root).
                        if (p.useRoot && RootHelper.hasRoot()) {
                            try {
                                jlog("WAKE_ROOT: protect=" + RootHelper.protectProcess(packageName))
                                RootHelper.boostTun(vpnIfName())
                                jlog("WAKE_ROOT: boostTun done")
                            } catch (t: Throwable) {
                                jlog("WAKE_ROOT error: ${t.message}")
                            }
                        }
                        if (p.wantConnected) maybeServiceCheck(p, force = true)
                    }, 2500)
                }
            }
        }
        screenReceiver = r
        val f = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(r, f, RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(r, f)
            }
        } catch (t: Throwable) {
            jlog("WAKE_EVENT register error: ${t.message}")
            screenReceiver = null
        }
    }

    private var offCpuAt = 0L
    private var offAt = 0L

    /** Патч 141: экономный режим и замер, сколько процессора ушло при погашенном экране. */
    private fun setScreenOff(off: Boolean) {
        screenOff = off
        try { mobile.Mobile.setIdle(off) } catch (_: Throwable) { }
        val cpu = android.os.Process.getElapsedCpuTime()
        val now = android.os.SystemClock.elapsedRealtime()
        if (off) {
            offCpuAt = cpu
            offAt = now
        } else if (offAt > 0L) {
            val ms = now - offAt
            if (ms > 300_000L) {
                val used = cpu - offCpuAt
                jlog("CPU с погашенным экраном: ${used / 1000} с за ${ms / 60000} мин (${"%.1f".format(used * 100.0 / ms)}% ядра)")
            }
            offAt = 0L
        }
    }

    private fun unregisterScreenReceiver() {
        setScreenOff(false)
        try { screenReceiver?.let { unregisterReceiver(it) } } catch (_: Throwable) { }
        screenReceiver = null
    }

    private fun notifyEvent(title: String, body: String) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            val chId = "hydra_events"
            nm.createNotificationChannel(
                NotificationChannel(chId, "WARP CLAUDE · события", NotificationManager.IMPORTANCE_DEFAULT)
            )
            val openPi = PendingIntent.getActivity(
                this, 2,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val n = Notification.Builder(this, chId)
                .setContentTitle(title)
                .setContentText(body)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentIntent(openPi)
                .setAutoCancel(true)
                .build()
            nm.notify((System.currentTimeMillis() % 100000).toInt() + 2000, n)
        } catch (t: Throwable) { }
    }

    private fun stopVpn() {
        jlog("служба: остановка")
        cellWaiting = false
        unregisterScreenReceiver()
        Prefs(this).wantConnected = false
        try {
            if (Prefs(this).useRoot) RootHelper.disableKillSwitch()
        } catch (t: Throwable) { }
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (t: Throwable) { }
        try { netCallback?.let { cm().unregisterNetworkCallback(it) } } catch (t: Throwable) { }
        netCallback = null
        try { cellCallback?.let { cm().unregisterNetworkCallback(it) } } catch (t: Throwable) { }
        cellCallback = null
        try { cm().bindProcessToNetwork(null); boundNet = null } catch (t: Throwable) { }
        handler.removeCallbacksAndMessages(null)
        try { mobile.Mobile.stopTunnel() } catch (t: Throwable) { }
        try { SocksBridge.stop() } catch (_: Throwable) {}
        try { mobile.Mobile.stopTGBridge() } catch (t: Throwable) { }
        closeTun()
        stopSelf()
    }

    override fun onRevoke() {
        val other = try {
            cm().allNetworks.any { n -> cm().getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
        } catch (t: Throwable) { false }
        jlog("🔀 система отозвала VPN: " + (if (other) "включён ДРУГОЙ VPN" else "VPN выключен в настройках Android или другим приложением") + " — это не сбой Гидры")
        stopVpn()
        super.onRevoke()
    }

    override fun onDestroy() {
        AdBlock.stopWatch()
        try { SocksBridge.stop() } catch (_: Throwable) {}
        try { mobile.Mobile.setTGBridgeBinder(null) } catch (_: Throwable) {}
        try { LocalDnsServer.stop() } catch (_: Exception) {}
        jlog("служба: уничтожена")
        unregisterScreenReceiver()
        handler.removeCallbacksAndMessages(null)
        try { netCallback?.let { cm().unregisterNetworkCallback(it) } } catch (t: Throwable) { }
        try { cellCallback?.let { cm().unregisterNetworkCallback(it) } } catch (t: Throwable) { }
        try { cm().bindProcessToNetwork(null); boundNet = null } catch (t: Throwable) { }
        try { mobile.Mobile.stopTunnel() } catch (t: Throwable) { }
        // Патч 54: если VPN не нужен, а службу убили — снять правила kill-switch, иначе сеть пропадёт до перезагрузки
        try {
            val pp = Prefs(this)
            if (pp.useRoot && !pp.wantConnected) Thread { try { RootHelper.disableKillSwitch() } catch (_: Throwable) { } }.start()
        } catch (_: Throwable) { }
        try { SocksBridge.stop() } catch (_: Throwable) {}
        try { mobile.Mobile.stopTGBridge() } catch (t: Throwable) { }
        closeTun()
        super.onDestroy()
    }
}
