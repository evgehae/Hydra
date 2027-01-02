package app.hydra

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Патч 173: танк, ракета, тарелка, рыбка и снежинка — крупные отдельные выключатели, как глаз. */
@Composable
fun BigVehicle(kind: String, on: Boolean, busy: Boolean, onClick: () -> Unit) {
    val time = animSeconds()
    val live = on || busy
    Column(Modifier.clickable(onClick = onClick), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.width(280.dp).height(150.dp)) {
            Canvas(Modifier.width(280.dp).height(150.dp)) {
                val t = time.value
                when (kind) {
                    "tank" -> tank(t, live, on)
                    "rocket" -> rocket(t, live, busy)
                    "saucer" -> saucer(t, live)
                    "fish" -> bigFish(t, live)
                    else -> flake(t, live)
                }
            }
        }
        Text(
            if (on) "ВКЛ" else if (busy) "…" else "ВЫКЛ",
            color = if (on) Look.accentColor else Color.Gray, fontWeight = FontWeight.Bold, fontSize = 18.sp,
        )
    }
}

private fun DrawScope.light(c: Offset, r: Float, color: Color, a: Float) {
    if (r > 0f) drawCircle(Brush.radialGradient(listOf(color.copy(alpha = a.coerceIn(0f, 1f)), Color.Transparent), c, r), r, c)
}

private fun DrawScope.tank(t: Float, live: Boolean, on: Boolean) {
    val body = Sprites.get("tank_body") ?: return
    val barrel = Sprites.get("tank_barrel") ?: return
    val width = size.width * 0.82f
    val k = width / body.width
    val center = Offset(size.width * 0.45f, size.height * 0.58f + if (live) sin(t * 40f) * 0.5f * density else 0f)
    // точки на картинке танка: ось ствола и дульный срез
    fun at(x: Float, y: Float) = center + Offset((x - body.width / 2f) * k, (y - body.height / 2f) * k)
    val pivot = at(255f, 58f)
    val lift = if (live) sin(t * 0.8f) * 8f else 0f
    val shot = t % 3.5f
    val recoil = if (on && shot < 0.35f) (1f - shot / 0.35f) * 9f * density else 0f
    rotate(lift, pivot) { sprite(barrel, center - Offset(recoil, -recoil * 0.16f), width) }
    sprite(body, center - Offset(recoil * 0.25f, 0f), width)
    if (on && shot < 0.5f) {
        val a = (lift - 9f) * PI.toFloat() / 180f
        val dir = Offset(cos(a), sin(a))
        val muzzle = pivot + dir * (152f * k)
        if (shot < 0.16f) {
            val power = 1f - shot / 0.16f
            light(muzzle, 46f * density * power, Color(0xFFFF8A1F), 1f)
            light(muzzle, 20f * density * power, Color.White, 1f)
        }
        val fly = muzzle + dir * (shot * 320f * density)
        drawLine(Color(0xFFFFD257).copy(alpha = 1f - shot * 2f), fly - dir * (18f * density), fly, 4f * density, StrokeCap.Round)
        for (i in 0 until 4) light(muzzle + dir * (i * 9f * density) - Offset(0f, shot * 30f * density), (8f + shot * 40f) * density, Color.Gray, 0.5f - shot)
    }
}

private fun DrawScope.rocket(t: Float, live: Boolean, busy: Boolean) {
    val img = Sprites.get("rocket") ?: return
    val d = density
    val h = size.height * 0.82f
    val w = h * img.width / img.height
    val up = if (live) sin(t * 2.2f) * 7f * d else 10f * d
    val shake = if (busy) sin(t * 60f) * 2f * d else 0f
    val c = Offset(size.width / 2f + shake, size.height * 0.43f + up)
    if (live) {
        val base = c + Offset(0f, h * 0.5f)
        for (i in 0 until 14) {
            val p = (t * 2.4f + i / 14f) % 1f
            val at = base + Offset(sin(i * 7f + t * 9f) * 9f * d * p, p * 34f * d)
            light(at, (15f - 10f * p) * d, if (p < 0.25f) Color.White else Color(0xFFFF7A18), 1f - p)
        }
        for (i in 0 until 10) {
            val p = (t * 0.9f + i / 10f) % 1f
            val x = size.width * ((i * 0.37f) % 1f)
            drawLine(Color.White.copy(alpha = 0.5f), Offset(x, p * size.height), Offset(x, p * size.height + 14f * d), 1.5f * d)
        }
    }
    sprite(img, c, w)
}

private fun DrawScope.saucer(t: Float, live: Boolean) {
    val img = Sprites.get("saucer") ?: return
    val d = density
    val c = Offset(size.width / 2f + if (live) sin(t * 0.9f) * 26f * d else 0f, size.height * 0.4f + if (live) sin(t * 2.3f) * 7f * d else 12f * d)
    if (live) {
        val beam = Path()
        beam.moveTo(c.x - 22f * d, c.y + 22f * d)
        beam.lineTo(c.x + 22f * d, c.y + 22f * d)
        beam.lineTo(c.x + 55f * d, size.height)
        beam.lineTo(c.x - 55f * d, size.height)
        beam.close()
        drawPath(beam, Color(0xFF9CFFE0).copy(alpha = 0.18f + 0.1f * sin(t * 5f)))
    }
    sprite(img, c, size.width * 0.6f, angle = if (live) sin(t * 1.7f) * 5f else 0f)
    if (live) light(c + Offset(cos(t * 6f) * 70f * d, 14f * d), 12f * d, Color(0xFFFFF27A), 0.9f)
}

private fun DrawScope.bigFish(t: Float, live: Boolean) {
    val img = Sprites.get("tropical_fish") ?: return
    val d = density
    val x = size.width / 2f + if (live) sin(t * 0.8f) * 55f * d else 0f
    val c = Offset(x, size.height * 0.5f + sin(t * 1.9f) * (if (live) 10f else 3f) * d)
    sprite(img, c, size.width * 0.55f, flip = live && cos(t * 0.8f) > 0f, angle = sin(t * if (live) 7f else 2f) * 4f)
    if (live) for (i in 0 until 12) {
        val p = (t * 0.5f + i / 12f) % 1f
        drawCircle(Color.White.copy(alpha = 0.6f * (1f - p)), (2f + i % 4) * d, Offset(size.width * ((i * 0.31f) % 1f), size.height * (1f - p)))
    }
}

private fun DrawScope.flake(t: Float, live: Boolean) {
    val d = density
    val c = Offset(size.width / 2f, size.height / 2f)
    val color = if (live) Color(0xFFBFEAFF) else Color(0xFF6C7A86)
    val r = size.height * 0.47f
    if (live) light(c, r * 1.5f, Color(0xFF4FB8FF), 0.35f + 0.15f * sin(t * 3f))
    rotate(if (live) t * 25f else 0f, c) {
        for (i in 0 until 6) rotate(i * 60f, c) {
            drawLine(color, c, c - Offset(0f, r), 6f * d, StrokeCap.Round)
            for (j in 1..3) {
                val p = c - Offset(0f, r * j / 4f)
                val arm = r * (0.34f - 0.06f * j)
                drawLine(color, p, p + Offset(arm * 0.8f, -arm * 0.6f), 3.5f * d, StrokeCap.Round)
                drawLine(color, p, p + Offset(-arm * 0.8f, -arm * 0.6f), 3.5f * d, StrokeCap.Round)
            }
            light(c - Offset(0f, r), 7f * d, Color.White, if (live) 1f else 0.3f)
        }
    }
}
