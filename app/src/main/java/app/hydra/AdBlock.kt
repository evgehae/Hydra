package app.hydra

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.PowerManager
import java.io.File

/**
 * Патч 147: реклама и трекеры по DNS. Списки HaGeZi (github.com/hagezi/dns-blocklists), обновляются раз в 3 дня.
 * Патч 169: усиленный список и блокировка только пока на экране выбранное приложение.
 */
object AdBlock {
    private const val BASE = "https://raw.githubusercontent.com/hagezi/dns-blocklists/main/wildcard/"

    @Volatile private var watcher: Thread? = null
    @Volatile private var inChosen = false

    fun enabled(ctx: Context): Boolean = Ext.bool(ctx, "adblock")
    fun apps(ctx: Context): Set<String> = Ext.str(ctx, "adblock_apps").split(",").filter { it.isNotEmpty() }.toSet()
    fun setApps(ctx: Context, v: Set<String>) { Ext.setStr(ctx, "adblock_apps", v.joinToString(",")) }

    fun stopWatch() {
        watcher?.interrupt()
        watcher = null
        inChosen = false
        try { mobile.Mobile.adWatch(false) } catch (_: Throwable) { }
    }

    /** Включить, выключить или обновить. Всё в своём потоке, VPN не перезапускается. */
    fun apply(ctx: Context, done: (String) -> Unit = {}) {
        val app = ctx.applicationContext
        if (apps(app).isEmpty()) stopWatch() else watch(app)
        Thread { load(app, done) }.start()
    }

    // свои сети и чёрный список; в усиленном режиме ещё адреса DoH, чтобы приложения не обходили фильтр
    private fun own(ctx: Context, strong: Boolean): String =
        Ads.EXTRA.replace("0.0.0.0 ", "") + Ads.black(ctx).joinToString("\n") + "\n" +
            if (strong) "dns.google\ncloudflare-dns.com\ndns.quad9.net\ndns.adguard-dns.com\nuse-application-dns.net\n" else ""

    @Synchronized
    private fun load(app: Context, done: (String) -> Unit) {
        try {
            if (!enabled(app) && !inChosen) {
                mobile.Mobile.setBlockList("")
                done("Выключено")
                return
            }
            val strong = Ext.bool(app, "adblock_strong")
            val source = BASE + if (strong) "pro.plus-onlydomains.txt" else "light-onlydomains.txt"
            val file = File(app.filesDir, if (strong) "blocklist_plus.txt" else "blocklist.txt")
            // сначала то, что уже есть, чтобы защита работала сразу
            if (file.exists()) done("Заблокированных доменов: ${mobile.Mobile.setBlockList(Ads.filter(app, file.readText() + "\n" + own(app, strong)))}")
            if (!file.exists() || System.currentTimeMillis() - file.lastModified() > 3 * 24 * 3600_000L) {
                val urls = listOfNotNull(source, Mirror.jsdelivr(source))
                val body = Mirror.text("text/plain", *urls.toTypedArray())
                // пустой или обрезанный ответ не должен затирать рабочий список
                if (body != null && body.length > 200_000) {
                    file.writeText(body)
                    done("Заблокированных доменов: ${mobile.Mobile.setBlockList(Ads.filter(app, body) + "\n" + own(app, strong))}")
                } else if (!file.exists()) done("Список не скачался, попробую при следующем подключении")
            }
        } catch (t: Throwable) {
            done("Не вышло: ${t.message}")
        }
    }

    @Synchronized
    private fun watch(app: Context) {
        if (watcher?.isAlive == true) return
        watcher = Thread {
            val usage = app.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val power = app.getSystemService(Context.POWER_SERVICE) as PowerManager
            var front = ""
            var from = System.currentTimeMillis() - 3600_000L
            try {
                while (!Thread.currentThread().isInterrupted) {
                    if (power.isInteractive) {
                        val now = System.currentTimeMillis()
                        val events = usage.queryEvents(from, now)
                        val e = UsageEvents.Event()
                        while (events.hasNextEvent()) {
                            events.getNextEvent(e)
                            @Suppress("DEPRECATION")
                            if (e.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) front = e.packageName
                        }
                        from = now - 1000L
                        val hit = front in apps(app)
                        if (hit != inChosen) {
                            inChosen = hit
                            mobile.Mobile.adWatch(hit)
                            if (!enabled(app)) load(app) { }
                        }
                    }
                    Thread.sleep(if (power.isInteractive) 1500L else 15_000L)
                }
            } catch (_: Throwable) { }
        }.also { it.start() }
    }
}
