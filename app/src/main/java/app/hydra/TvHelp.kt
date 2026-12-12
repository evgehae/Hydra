package app.hydra

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast

/** Патч 80: на Android TV нет экранов «VPN» и «Батарея» — вместо молчаливого «ничего не происходит» даём команду для ADB. */
object TvHelp {
    fun alwaysOnCmd(pkg: String) = "adb shell settings put secure always_on_vpn_app $pkg"
    fun batteryCmd(pkg: String) = "adb shell dumpsys deviceidle whitelist +$pkg"

    fun give(ctx: Context, cmd: String, what: String) {
        try {
            (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText("adb", cmd))
        } catch (_: Throwable) { }
        try { Toast.makeText(ctx, what + "\n" + cmd, Toast.LENGTH_LONG).show() } catch (_: Throwable) { }
    }
}
