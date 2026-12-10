package app.hydra

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast

/**
 * Открывает в Telegram добавление SOCKS5-прокси на локальный мост.
 * Формат: tg://socks?server=127.0.0.1&port=…
 * (без secret — это SOCKS, не MTProto)
 */
fun openTgBridgeProxy(ctx: Context, prefs: Prefs) {
    val port = SocksBridge.port().takeIf { it > 0 } ?: SocksBridge.DEFAULT_PORT
    val link = "tg://socks?server=127.0.0.1&port=$port"
    try {
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (t: Throwable) {
        Toast.makeText(ctx, "Telegram не найден. Добавь SOCKS5 вручную: 127.0.0.1:$port", Toast.LENGTH_LONG).show()
    }
}
