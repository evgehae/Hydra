package app.hydra

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast

/** Открывает в Telegram окно «Подключить прокси» с адресом моста. */
fun openTgBridgeProxy(ctx: Context, prefs: Prefs) {
    val port = try {
        val p = mobile.Mobile.tgBridgePortActual()
        if (p > 0) p else 1449
    } catch (_: Throwable) {
        1449
    }
    val link = "tg://proxy?server=127.0.0.1&port=$port&secret=dd${prefs.tgBridgeSecret}"
    try {
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (t: Throwable) {
        Toast.makeText(ctx, "Telegram не найден", Toast.LENGTH_LONG).show()
    }
}
