package app.hydra

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.TrafficStats
import android.net.VpnService
import android.os.Build
import android.widget.RemoteViews
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/** Патч 149: расход трафика по дням. Считаем трафик самой Гидры — это всё, что прошло через туннель. */
object TrafficLog {
    private fun sp(ctx: Context) = ctx.getSharedPreferences("traffic", Context.MODE_PRIVATE)
    private fun day(c: Calendar) = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(c.time)

    @Volatile private var started = false

    fun start(ctx: Context) {
        if (started) return
        started = true
        val app = ctx.applicationContext
        val t = Thread {
            while (true) {
                try { sample(app) } catch (_: Throwable) { }
                try { Thread.sleep(60_000) } catch (_: InterruptedException) { return@Thread }
            }
        }
        t.isDaemon = true
        t.start()
    }

    @Synchronized
    fun sample(ctx: Context) {
        val uid = android.os.Process.myUid()
        val rx = TrafficStats.getUidRxBytes(uid)
        val tx = TrafficStats.getUidTxBytes(uid)
        if (rx < 0 || tx < 0) return
        val p = sp(ctx)
        val lastRx = p.getLong("last_rx", -1L)
        val lastTx = p.getLong("last_tx", -1L)
        val days = JSONObject(p.getString("days", "{}") ?: "{}")
        if (lastRx >= 0) {
            // после перезагрузки счётчики начинаются с нуля
            val dr = if (rx >= lastRx) rx - lastRx else rx
            val dt = if (tx >= lastTx) tx - lastTx else tx
            val key = day(Calendar.getInstance())
            val o = days.optJSONObject(key) ?: JSONObject()
            o.put("rx", o.optLong("rx") + dr)
            o.put("tx", o.optLong("tx") + dt)
            days.put(key, o)
        }
        val old = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -40) }
        val limit = day(old)
        days.keys().asSequence().toList().filter { it < limit }.forEach { days.remove(it) }
        p.edit().putLong("last_rx", rx).putLong("last_tx", tx).putString("days", days.toString()).apply()
    }

    private fun size(b: Long): String = when {
        b >= 1L shl 30 -> "%.2f ГБ".format(b / 1073741824.0)
        b >= 1L shl 20 -> "%.1f МБ".format(b / 1048576.0)
        else -> "${b / 1024} КБ"
    }

    fun report(ctx: Context): String {
        sample(ctx)
        val days = JSONObject(sp(ctx).getString("days", "{}") ?: "{}")
        fun sum(n: Int): Pair<Long, Long> {
            var r = 0L
            var t = 0L
            val c = Calendar.getInstance()
            for (i in 0 until n) {
                days.optJSONObject(day(c))?.let { r += it.optLong("rx"); t += it.optLong("tx") }
                c.add(Calendar.DAY_OF_YEAR, -1)
            }
            return r to t
        }
        val sb = StringBuilder()
        for ((name, n) in listOf("Сегодня" to 1, "7 дней" to 7, "30 дней" to 30)) {
            val (r, t) = sum(n)
            sb.append("$name: ${size(r + t)}\n   ↓ ${size(r)}   ↑ ${size(t)}\n\n")
        }
        sb.append("По дням:\n")
        val c = Calendar.getInstance()
        for (i in 0 until 7) {
            val o = days.optJSONObject(day(c))
            val total = if (o == null) 0L else o.optLong("rx") + o.optLong("tx")
            sb.append(SimpleDateFormat("dd.MM", Locale.US).format(c.time)).append("  ").append(size(total)).append('\n')
            c.add(Calendar.DAY_OF_YEAR, -1)
        }
        sb.append("\nСчитается с установки этой версии.")
        return sb.toString()
    }
}

/** Патч 149: виджет на рабочий стол — включить и выключить одним касанием. */
class WarpWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        update(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action != TOGGLE) return
        try {
            if (VpnService.prepare(context) != null) {
                // разрешения на VPN ещё нет: его даёт только окно приложения
                context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            }
            val prefs = Prefs(context)
            val want = !prefs.wantConnected
            prefs.wantConnected = want
            val s = Intent(context, HydraVpnService::class.java).apply {
                action = if (want) HydraVpnService.ACTION_START else HydraVpnService.ACTION_STOP
                putExtra("src", "виджет")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(s) else context.startService(s)
            update(context)
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val TOGGLE = "app.hydra.widget.TOGGLE"

        fun update(ctx: Context) {
            val manager = AppWidgetManager.getInstance(ctx) ?: return
            val ids = manager.getAppWidgetIds(ComponentName(ctx, WarpWidget::class.java))
            if (ids.isEmpty()) return
            val prefs = Prefs(ctx)
            val up = prefs.lastVpnState == "up" || prefs.lastVpnState == "connected"
            val views = RemoteViews(ctx.packageName, R.layout.widget)
            val text = when {
                !prefs.wantConnected -> "ВЫКЛ"
                up -> "ВКЛ" + if (prefs.lastColo.isNotEmpty()) " · ${prefs.lastColo}" else ""
                else -> "…"
            }
            views.setTextViewText(R.id.widget_state, text)
            views.setInt(
                R.id.widget_root, "setBackgroundColor",
                if (!prefs.wantConnected) 0xE0303030.toInt() else if (up) 0xE01F8A4C.toInt() else 0xE0C98A12.toInt(),
            )
            val click = PendingIntent.getBroadcast(
                ctx, 0, Intent(ctx, WarpWidget::class.java).setAction(TOGGLE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_root, click)
            manager.updateAppWidget(ids, views)
        }
    }
}

private fun whatsNew(ctx: Context): String = try {
    ctx.assets.open("whatsnew.txt").bufferedReader().use { it.readText() }
} catch (t: Throwable) {
    "Список изменений недоступен."
}

@Composable
fun InfoDialog(kind: String, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val text = remember(kind) { if (kind == "traffic") TrafficLog.report(ctx) else whatsNew(ctx) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (kind == "traffic") "Трафик через Гидру" else "Что нового") },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) { Text(text) } },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Закрыть") } },
    )
}
