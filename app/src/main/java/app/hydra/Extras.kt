package app.hydra

import android.content.Context
import android.net.TrafficStats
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

    /** Сегодня и за 7 дней, байты. */
    fun totals(ctx: Context): Pair<Long, Long> {
        val days = JSONObject(sp(ctx).getString("days", "{}") ?: "{}")
        val c = Calendar.getInstance()
        var today = 0L
        var week = 0L
        for (i in 0 until 7) {
            val o = days.optJSONObject(day(c))
            val v = if (o == null) 0L else o.optLong("rx") + o.optLong("tx")
            if (i == 0) today = v
            week += v
            c.add(Calendar.DAY_OF_YEAR, -1)
        }
        return today to week
    }

    fun size(b: Long): String = when {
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
