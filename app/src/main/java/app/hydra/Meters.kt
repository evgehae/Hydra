package app.hydra

import android.content.Intent
import android.net.TrafficStats
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin

/** Живая скорость (трафик самой Гидры, то есть всё, что идёт через туннель) и качество по пингу. */
@Composable
fun MetersPanel(rttMs: Int) {
    val ctx = LocalContext.current
    var down by remember { mutableStateOf(0f) }
    var upl by remember { mutableStateOf(0f) }
    LaunchedEffect(Unit) {
        val uid = android.os.Process.myUid()
        var rx = TrafficStats.getUidRxBytes(uid)
        var tx = TrafficStats.getUidTxBytes(uid)
        var at = android.os.SystemClock.elapsedRealtime()
        while (true) {
            delay(1000)
            androidx.compose.runtime.withFrameNanos { } // пока экран не виден, не считаем
            val r = TrafficStats.getUidRxBytes(uid)
            val t = TrafficStats.getUidTxBytes(uid)
            val now = android.os.SystemClock.elapsedRealtime()
            val ms = (now - at).coerceAtLeast(1)
            down = (r - rx).coerceAtLeast(0) * 8f / ms / 1000f
            upl = (t - tx).coerceAtLeast(0) * 8f / ms / 1000f
            rx = r; tx = t; at = now
        }
    }
    val score = if (rttMs <= 0) 0 else (100 - (rttMs - 20) / 6).coerceIn(5, 100)
    val word = when {
        rttMs <= 0 -> "нет данных"
        score >= 80 -> "отлично"
        score >= 60 -> "хорошо"
        score >= 40 -> "средне"
        else -> "слабо"
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            // шкала логарифмическая: и 1, и 100 Мбит/с видны
            Gauge((ln(1f + down) / ln(101f)).coerceIn(0f, 1f), "%.1f".format(down), "Мбит/с · ↑ %.1f".format(upl))
            Gauge(score / 100f, if (rttMs > 0) score.toString() else "—", "$word · пинг $rttMs мс")
        }
        TextButton(onClick = {
            try {
                ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://speed.cloudflare.com")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (t: Throwable) { }
        }) { Text("Замерить максимум (в браузере)") }
    }
}

@Composable
private fun Gauge(part: Float, value: String, caption: String) {
    val color = Look.accentColor
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(104.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.size(104.dp)) {
                val w = 8.dp.toPx()
                val box = Size(size.width - w, size.height - w)
                val corner = Offset(w / 2, w / 2)
                drawArc(Color(0xFF2C2C2C), 135f, 270f, false, corner, box, style = Stroke(w, cap = StrokeCap.Round))
                drawArc(color, 135f, 270f * part, false, corner, box, style = Stroke(w, cap = StrokeCap.Round))
                val a = Math.toRadians((135f + 270f * part).toDouble())
                val r = size.width / 2 - w * 2
                val c = Offset(size.width / 2, size.height / 2)
                drawLine(Color.White, c, Offset(c.x + r * cos(a).toFloat(), c.y + r * sin(a).toFloat()), 2.dp.toPx(), StrokeCap.Round)
                drawCircle(color, 4.dp.toPx(), c)
            }
            Text(value, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 50.dp))
        }
        Text(caption, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
