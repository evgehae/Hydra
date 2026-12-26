package app.hydra

import android.content.Context

/**
 * Патч 136: российские сервисы — мимо туннеля (режим «все приложения»).
 * Это НЕ прячет VPN: приложение, которое само ищет VPN-интерфейс, всё равно может его заметить (без root это не скрыть).
 */
object RuDirect {
    private val prefixes = listOf(
        "ru.", "com.yandex.", "com.wildberries.", "com.avito.", "com.vkontakte.", "com.idamob.tinkoff", "com.octopod.russianpost",
    )
    // 4PDA открывается только через туннель (патч 83)
    private val keepInTunnel = setOf("ru.fourpda.client")

    fun packages(ctx: Context): List<String> = try {
        ctx.packageManager.getInstalledApplications(0).map { it.packageName }
            .filter { p -> p !in keepInTunnel && prefixes.any { p.startsWith(it) } }
            .sorted()
    } catch (t: Throwable) {
        emptyList()
    }
}
