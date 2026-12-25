package app.hydra

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.SystemClock
import androidx.core.content.ContextCompat

/**
 * Патч 131: сторож. Если VPN должен быть включён, а процесс убит, раз в 5 минут поднимаем заново.
 * Будильник не будит спящее устройство: просроченный срабатывает сразу после пробуждения (ТВ из ждущего режима).
 */
object Watchdog {
    private const val PERIOD = 5 * 60_000L

    private fun intent(ctx: Context): PendingIntent = PendingIntent.getBroadcast(
        ctx, 131, Intent(ctx, WatchdogReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    fun schedule(ctx: Context, delayMs: Long = PERIOD) {
        try {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + delayMs, intent(ctx))
        } catch (_: Throwable) { }
    }

    /** Поднять VPN, если он нужен и не работает. */
    fun check(ctx: Context, why: String) {
        try {
            if (!Prefs(ctx).wantConnected) return
            schedule(ctx)
            val running = try { !mobile.Mobile.engineStatus().startsWith("off") } catch (_: Throwable) { false }
            if (running || VpnService.prepare(ctx) != null) return
            try { mobile.Mobile.logLine("🐕 сторож ($why): VPN должен работать, но выключен — поднимаю") } catch (_: Throwable) { }
            ContextCompat.startForegroundService(
                ctx, Intent(ctx, HydraVpnService::class.java).setAction(HydraVpnService.ACTION_START)
            )
        } catch (t: Throwable) {
            // Android 12+ без «Без ограничений» может не дать запустить службу из фона
            try { mobile.Mobile.logLine("🐕 сторож: система не дала запустить службу: ${t.javaClass.simpleName}") } catch (_: Throwable) { }
        }
    }
}

class WatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Watchdog.check(context, "таймер")
}
