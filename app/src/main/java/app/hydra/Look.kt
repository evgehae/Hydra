package app.hydra

import android.content.Context
import android.content.Intent
import android.net.TrafficStats
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin

/** Патч 136: оформление — цвет, фон, шрифт, ползунок и что показывать на главном. Меняется сразу. */
object Look {
    class Choice(val code: String, val label: String)

    val accents = listOf(
        "blue" to Color(0xFF2F6BFF), "cyan" to Color(0xFF0FA3C8), "violet" to Color(0xFF8B5CF6),
        "pink" to Color(0xFFE0479E), "green" to Color(0xFF2E9E5B), "orange" to Color(0xFFE87B1E), "red" to Color(0xFFD93A3A),
    )
    val backgrounds = listOf(Choice("black", "Чёрный"), Choice("blue", "Синий, как на Windows"), Choice("violet", "Фиолетовый"), Choice("graphite", "Графит"))
    val fonts = listOf(Choice("default", "Обычный"), Choice("serif", "С засечками"), Choice("mono", "Моноширинный"), Choice("cursive", "Рукописный"))
    val toggles = listOf(Choice("classic", "Ползунок"), Choice("power", "Круглая кнопка"), Choice("square", "Квадратный ползунок"))
    val blocks = listOf(
        "meters" to "Скорость и качество", "colo" to "Дата-центр и пинг", "switch" to "Кнопка «Сменить конфиг»",
        "services" to "Статус Telegram и YouTube", "ai" to "Карточка обхода ИИ",
    )

    var accent by mutableStateOf("blue")
    var background by mutableStateOf("black")
    var font by mutableStateOf("default")
    var toggle by mutableStateOf("classic")
    var hidden by mutableStateOf(setOf<String>())

    private fun sp(ctx: Context) = ctx.getSharedPreferences("look", Context.MODE_PRIVATE)

    fun load(ctx: Context) {
        val p = sp(ctx)
        accent = p.getString("accent", "blue") ?: "blue"
        background = p.getString("background", "black") ?: "black"
        font = p.getString("font", "default") ?: "default"
        toggle = p.getString("toggle", "classic") ?: "classic"
        hidden = (p.getString("hidden", "") ?: "").split(',').filter { it.isNotEmpty() }.toSet()
    }

    fun save(ctx: Context) {
        sp(ctx).edit().putString("accent", accent).putString("background", background).putString("font", font)
            .putString("toggle", toggle).putString("hidden", hidden.joinToString(",")).apply()
    }

    fun shows(block: String) = block !in hidden

    val accentColor: Color get() = accents.firstOrNull { it.first == accent }?.second ?: Color(0xFF2F6BFF)

    val family: FontFamily get() = when (font) {
        "serif" -> FontFamily.Serif
        "mono" -> FontFamily.Monospace
        "cursive" -> FontFamily.Cursive
        else -> FontFamily.Default
    }

    val brush: Brush get() = when (background) {
        "blue" -> Brush.verticalGradient(listOf(Color(0xFF12305C), Color(0xFF07142B), Color.Black))
        "violet" -> Brush.verticalGradient(listOf(Color(0xFF2A1650), Color(0xFF120A26), Color.Black))
        "graphite" -> Brush.verticalGradient(listOf(Color(0xFF22262B), Color(0xFF101214)))
        else -> Brush.verticalGradient(listOf(Color.Black, Color.Black))
    }
}

@Composable
fun LookScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    var dlg by remember { mutableStateOf("") }
    fun label(list: List<Look.Choice>, code: String) = list.firstOrNull { it.code == code }?.label ?: code

    SubPage("Оформление", onBack = onBack) {
        SectionLabel("Цвет")
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Look.accents.forEach { (code, color) ->
                Box(
                    Modifier.size(38.dp).clip(CircleShape).background(color)
                        .border(if (Look.accent == code) 3.dp else 0.dp, if (Look.accent == code) Color.White else color, CircleShape)
                        .clickable { Look.accent = code; Look.save(ctx) }
                )
            }
        }
        SectionLabel("Вид")
        SettingRow("Фон", value = label(Look.backgrounds, Look.background), onClick = { dlg = "bg" })
        SettingRow("Шрифт", value = label(Look.fonts, Look.font), onClick = { dlg = "font" })
        SettingRow("Ползунок", value = label(Look.toggles, Look.toggle), onClick = { dlg = "toggle" })
        SectionLabel("Что показывать на главном")
        Look.blocks.forEach { (code, title) ->
            SettingSwitchRow(title, checked = Look.shows(code), onChange = { on ->
                Look.hidden = if (on) Look.hidden - code else Look.hidden + code
                Look.save(ctx)
            })
        }
        TextButton(onClick = {
            Look.accent = "blue"; Look.background = "black"; Look.font = "default"; Look.toggle = "classic"
            Look.hidden = emptySet(); Look.save(ctx)
        }) { Text("Вернуть как было") }
    }

    val options = when (dlg) { "bg" -> Look.backgrounds; "font" -> Look.fonts; "toggle" -> Look.toggles; else -> null }
    if (options != null) {
        val selected = when (dlg) { "bg" -> Look.background; "font" -> Look.font; else -> Look.toggle }
        ChoiceDialog(
            title = when (dlg) { "bg" -> "Фон"; "font" -> "Шрифт"; else -> "Ползунок" },
            options = options.map { it.code to it.label },
            selected = selected,
            onPick = { code ->
                when (dlg) { "bg" -> Look.background = code; "font" -> Look.font = code; else -> Look.toggle = code }
                Look.save(ctx)
                dlg = ""
            },
            onDismiss = { dlg = "" },
        )
    }
}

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
