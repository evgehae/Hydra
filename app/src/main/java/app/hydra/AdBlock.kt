package app.hydra

import android.content.Context
import java.io.File

/** Патч 147: реклама и трекеры по DNS. Список HaGeZi Light (github.com/hagezi/dns-blocklists), обновляется раз в 3 дня. */
object AdBlock {
    private const val SOURCE = "https://raw.githubusercontent.com/hagezi/dns-blocklists/main/wildcard/light-onlydomains.txt"

    fun enabled(ctx: Context): Boolean = Ext.bool(ctx, "adblock")

    /** Включить, выключить или обновить. Всё в своём потоке, VPN не перезапускается. */
    fun apply(ctx: Context, done: (String) -> Unit = {}) {
        val app = ctx.applicationContext
        Thread {
            try {
                if (!enabled(app)) {
                    mobile.Mobile.setBlockList("")
                    done("Выключено")
                    return@Thread
                }
                val file = File(app.filesDir, "blocklist.txt")
                // сначала то, что уже есть, чтобы защита работала сразу
                if (file.exists()) done("Заблокированных доменов: ${mobile.Mobile.setBlockList(file.readText())}")
                if (!file.exists() || System.currentTimeMillis() - file.lastModified() > 3 * 24 * 3600_000L) {
                    val urls = listOfNotNull(SOURCE, Mirror.jsdelivr(SOURCE))
                    val body = Mirror.text("text/plain", *urls.toTypedArray())
                    // пустой или обрезанный ответ не должен затирать рабочий список
                    if (body != null && body.length > 200_000) {
                        file.writeText(body)
                        done("Заблокированных доменов: ${mobile.Mobile.setBlockList(body)}")
                    } else if (!file.exists()) done("Список не скачался, попробую при следующем подключении")
                }
            } catch (t: Throwable) {
                done("Не вышло: ${t.message}")
            }
        }.start()
    }
}
