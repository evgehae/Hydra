package app.hydra

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Патч 80: пробуждение по сети. ТВ выходит из ждущего режима без BOOT_COMPLETED, поэтому автозапуск по загрузке не срабатывает.
 * Система сама шлёт этот широковещательный запрос, когда появляется или меняется сеть без VPN, даже если процесс Гидры уже убит.
 * Регистрация не переживает перезагрузку — её повторяют BootReceiver и запуск приложения.
 */
object NetworkWake {
    const val ACTION = "app.hydra.action.NET_WAKE"

    fun register(ctx: Context) {
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            val pi = PendingIntent.getBroadcast(
                ctx, 80,
                Intent(ctx, NetworkWakeReceiver::class.java).setAction(ACTION),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            cm.registerNetworkCallback(req, pi)
        } catch (t: Throwable) {
            Log.w("Hydra", "NetworkWake: " + t.message)
        }
    }
}

class NetworkWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        try {
            val prefs = Prefs(context)
            if (!prefs.wantConnected || !prefs.autoStart) return
            val now = System.currentTimeMillis()
            if (now - Ext.long(context, "wake_last") < 20_000L) return
            Ext.setLong(context, "wake_last", now)
            val running = try { !mobile.Mobile.engineStatus().startsWith("off") } catch (t: Throwable) { false }
            if (running) return
            if (VpnService.prepare(context) != null) return
            ContextCompat.startForegroundService(
                context,
                Intent(context, HydraVpnService::class.java).setAction(HydraVpnService.ACTION_START)
            )
        } catch (t: Throwable) {
            Log.e("Hydra", "NetworkWake: " + t.message)
        }
    }
}
