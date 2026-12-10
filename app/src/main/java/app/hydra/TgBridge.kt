package app.hydra

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast

/** Открывает в Telegram добавление локального MTProto-прокси (мост Гидры). */
fun openTgBridgeProxy(ctx: Context, prefs: Prefs) {
    val port = try { mobile.Mobile.bridgePort().toInt() } catch (_: Throwable) { 0 }
    if (port <= 0) {
        Toast.makeText(ctx, "Сначала включи мост и переподключи VPN", Toast.LENGTH_LONG).show()
        return
    }
    val link = "tg://proxy?server=127.0.0.1&port=$port&secret=dd${prefs.tgBridgeSecret}"
    try {
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (t: Throwable) {
        Toast.makeText(ctx, "Telegram не найден", Toast.LENGTH_LONG).show()
    }
}
