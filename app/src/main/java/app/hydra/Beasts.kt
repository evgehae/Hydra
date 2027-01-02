package app.hydra

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/** Патч 148: твари и техника поверх экрана, новые глаза и ползунки-машинки. Всё рисуется кодом. */

private fun fr(x: Float) = x - floor(x)
private fun rn(i: Int, k: Int) = fr(sin(i * 12.9898f + k * 78.233f) * 43758.547f)

// Offset — value-класс, vararg из него Kotlin запрещает: до семи точек перечислены явно
private fun DrawScope.poly(color: Color, a: Offset, b: Offset, c: Offset, d: Offset? = null, e: Offset? = null, f: Offset? = null, g: Offset? = null) {
    val path = Path()
    path.moveTo(a.x, a.y)
    path.lineTo(b.x, b.y)
    path.lineTo(c.x, c.y)
    for (p in listOfNotNull(d, e, f, g)) path.lineTo(p.x, p.y)
    path.close()
    drawPath(path, color)
}

private fun DrawScope.glowAt(c: Offset, r: Float, color: Color, a: Float) {
    drawCircle(Brush.radialGradient(listOf(color.copy(alpha = a), Color.Transparent), c, r), r, c)
}

// ---------- техника и твари ----------

/** Танк: o — левый нижний угол гусениц, s — масштаб, смотрит вправо. */
fun DrawScope.tankShape(o: Offset, s: Float, body: Color, t: Float, fire: Boolean) {
    val dark = Color(0xFF1C200E)
    drawOval(dark, Offset(o.x, o.y - 14f * s), Size(62f * s, 16f * s))
    for (i in 0 until 4) {
        val c = Offset(o.x + (9f + i * 14.5f) * s, o.y - 6f * s)
        drawCircle(body, 5f * s, c)
        drawLine(dark, c, c + Offset(cos(t * 8f) * 5f * s, sin(t * 8f) * 5f * s), 1.5f * s)
    }
    poly(body, Offset(o.x + 4f * s, o.y - 14f * s), Offset(o.x + 58f * s, o.y - 14f * s), Offset(o.x + 52f * s, o.y - 23f * s), Offset(o.x + 10f * s, o.y - 23f * s))
    drawOval(body, Offset(o.x + 17f * s, o.y - 34f * s), Size(27f * s, 17f * s))
    drawLine(body, Offset(o.x + 40f * s, o.y - 28f * s), Offset(o.x + 70f * s, o.y - 30f * s), 4.5f * s, StrokeCap.Round)
    if (fire && fr(t * 0.9f) < 0.18f) glowAt(Offset(o.x + 75f * s, o.y - 30f * s), 17f * s, Color(0xFFFFC23F), 1f)
}

private fun DrawScope.jet(o: Offset, s: Float, color: Color) {
    poly(color, o + Offset(26f * s, 0f), o + Offset(-18f * s, -4f * s), o + Offset(-18f * s, 4f * s))
    poly(color, o + Offset(4f * s, 0f), o + Offset(-10f * s, -18f * s), o + Offset(-6f * s, 0f), o + Offset(-10f * s, 18f * s))
    poly(color, o + Offset(-14f * s, 0f), o + Offset(-22f * s, -9f * s), o + Offset(-20f * s, 0f), o + Offset(-22f * s, 9f * s))
    glowAt(o + Offset(-24f * s, 0f), 9f * s, Color(0xFFFF8A2A), 0.9f)
}

private fun DrawScope.saucer(c: Offset, s: Float, t: Float) {
    glowAt(c + Offset(0f, 12f * s), 30f * s, Color(0xFF8CFFB0), 0.35f)
    drawOval(Color(0xFF6FE7FF), c + Offset(-11f * s, -15f * s), Size(22f * s, 18f * s))
    drawOval(Color(0xFFB8C4D6), c + Offset(-27f * s, -7f * s), Size(54f * s, 14f * s))
    for (i in -2..2) drawCircle(if ((i + floor(t * 5f).toInt()) % 2 == 0) Color.Yellow else Color(0xFFFF4FD8), 2.2f * s, c + Offset(i * 9f * s, 0f))
}

private fun DrawScope.alien(c: Offset, s: Float, t: Float, body: Color) {
    val step = sin(t * 6f) * 4f * s
    drawLine(body, c + Offset(-4f * s, 14f * s), c + Offset(-6f * s - step, 28f * s), 3f * s, StrokeCap.Round)
    drawLine(body, c + Offset(4f * s, 14f * s), c + Offset(6f * s + step, 28f * s), 3f * s, StrokeCap.Round)
    drawOval(body, c + Offset(-7f * s, 2f * s), Size(14f * s, 16f * s))
    drawOval(body, c + Offset(-15f * s, -22f * s), Size(30f * s, 25f * s))
    drawOval(Color.Black, c + Offset(-11f * s, -12f * s), Size(9f * s, 7f * s))
    drawOval(Color.Black, c + Offset(2f * s, -12f * s), Size(9f * s, 7f * s))
    drawLine(body, c + Offset(0f, -22f * s), c + Offset(sin(t * 3f) * 5f * s, -32f * s), 1.5f * s)
    drawCircle(Color(0xFFFF4FD8), 3f * s, c + Offset(sin(t * 3f) * 5f * s, -32f * s))
}

private fun DrawScope.bat(c: Offset, s: Float, flap: Float, color: Color) {
    val y = flap * 11f * s
    for (k in listOf(-1f, 1f)) poly(color, c, c + Offset(k * 24f * s, -10f * s + y), c + Offset(k * 17f * s, y * 0.5f), c + Offset(k * 11f * s, 6f * s), c + Offset(k * 4f * s, 4f * s))
    drawOval(color, c + Offset(-5f * s, -6f * s), Size(10f * s, 14f * s))
    drawCircle(Color.Red, 1.6f * s, c + Offset(-2.5f * s, -2f * s))
    drawCircle(Color.Red, 1.6f * s, c + Offset(2.5f * s, -2f * s))
}

private fun DrawScope.fish(c: Offset, s: Float, dir: Float, wag: Float, color: Color) {
    drawOval(color, c + Offset(-13f * s, -7f * s), Size(26f * s, 14f * s))
    poly(color, c + Offset(-dir * 11f * s, 0f), c + Offset(-dir * 22f * s, -8f * s + wag), c + Offset(-dir * 22f * s, 8f * s + wag))
    drawCircle(Color.White, 2.6f * s, c + Offset(dir * 7f * s, -2f * s))
    drawCircle(Color.Black, 1.3f * s, c + Offset(dir * 7.5f * s, -2f * s))
}

fun DrawScope.beast(kind: String, t: Float, custom: Color?) {
    val d = density
    val w = size.width
    val h = size.height
    when (kind) {
        "tanks" -> {
            val body = custom ?: Color(0xFF6B7A3A)
            tankShape(Offset(fr(t / 16f) * (w + 160f * d) - 90f * d, h - 6f * d), 1.3f * d, body, t, true)
            tankShape(Offset(fr(t / 16f + 0.45f) * (w + 160f * d) - 90f * d, h - 2f * d), 0.9f * d, body, t + 0.4f, true)
        }
        "jets" -> for (i in 0 until 3) {
            val x = fr(t / 6f - i * 0.05f) * (w + 240f * d) - 120f * d
            val y = h * 0.2f + (i - 1) * 40f * d + sin(t + i) * 5f * d - abs(i - 1) * 4f * d
            drawLine(Color.White.copy(alpha = 0.25f), Offset(x - 110f * d, y), Offset(x - 30f * d, y), 2.5f * d)
            jet(Offset(x - abs(i - 1) * 40f * d, y), 1.1f * d, custom ?: Color(0xFFB9C2AE))
        }
        "salvo" -> for (i in 0 until 5) {
            val period = 1.8f + 0.35f * i
            val p = fr(t / period + rn(i, 1))
            val n = floor(t / period + rn(i, 1)).toInt()
            val from = Offset(if (i % 2 == 0) 0f else w, h)
            val to = Offset(w * (0.15f + 0.7f * rn(n, i + 2)), h * (0.1f + 0.45f * rn(n, i + 3)))
            fun at(q: Float) = Offset(from.x + (to.x - from.x) * q, from.y + (to.y - from.y) * q - sin(q * PI.toFloat()) * 90f * d)
            if (p < 0.75f) {
                val q = p / 0.75f
                for (k in 1..6) drawCircle(Color.Gray.copy(alpha = 0.4f - k * 0.05f), (2f + k) * d, at((q - k * 0.025f).coerceAtLeast(0f)))
                drawLine(custom ?: Color(0xFFD9DCC8), at((q - 0.04f).coerceAtLeast(0f)), at(q), 5f * d, StrokeCap.Round)
                drawCircle(Color(0xFFFF7A1F), 3f * d, at((q - 0.05f).coerceAtLeast(0f)))
            } else {
                val q = (p - 0.75f) * 4f
                glowAt(to, (25f + 70f * q) * d, Color(0xFFFFA21F), (1f - q).coerceIn(0f, 1f))
                for (k in 0 until 12) {
                    val a = k * PI.toFloat() / 6f
                    drawCircle(Color(0xFFFFE26A).copy(alpha = (1f - q).coerceIn(0f, 1f)), 2.5f * d, to + Offset(cos(a) * q * 70f * d, sin(a) * q * 70f * d + q * q * 30f * d))
                }
            }
        }
        "ufos" -> for (i in 0 until 3) {
            val c = Offset(w * (0.5f + 0.42f * sin(t * (0.25f + i * 0.09f) + i * 2f)), h * (0.14f + 0.27f * i + 0.05f * sin(t * 1.4f + i)))
            saucer(c, (1.2f - i * 0.2f) * d, t + i)
        }
        "aliens" -> for (i in 0 until 3) {
            val x = fr(t / (14f + i * 4f) + i * 0.33f) * (w + 80f * d) - 40f * d
            alien(Offset(x, h - (36f + i * 4f) * d), (1.1f - i * 0.15f) * d, t + i, custom ?: Color(0xFF7CFF6B))
        }
        "asteroids" -> for (i in 0 until 6) {
            val p = fr(t / (9f + i) + rn(i, 1))
            val c = Offset(w * rn(i, 2) + (p - 0.5f) * w * 0.5f, p * (h + 80f * d) - 40f * d)
            val r = (9f + 16f * rn(i, 3)) * d
            drawLine(Color(0x66FF8A2A), c - Offset(r * 1.2f, r * 3f), c, r * 0.8f, StrokeCap.Round)
            rotate(t * (30f + 20f * i), c) {
                val path = Path()
                for (k in 0 until 8) {
                    val a = k * PI.toFloat() / 4f
                    val rr = r * (0.7f + 0.5f * rn(i * 8 + k, 4))
                    val x = c.x + cos(a) * rr
                    val y = c.y + sin(a) * rr
                    if (k == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                path.close()
                drawPath(path, custom ?: Color(0xFF7D6B5D))
                drawCircle(Color(0xFF4A3F38), r * 0.22f, c + Offset(r * 0.25f, -r * 0.2f))
            }
        }
        "dragon" -> {
            val color = custom ?: Color(0xFFB3200C)
            fun at(q: Float) = Offset(w * (0.5f + 0.42f * sin(q * 0.5f)), h * (0.35f + 0.25f * sin(q * 0.83f + 1f)))
            for (i in 30 downTo 1) {
                val p = at(t - i * 0.07f)
                drawCircle(color, (14f - i * 0.35f) * d, p)
                if (i % 3 == 0) poly(Color(0xFFFFB01F), p + Offset(-4f * d, -9f * d), p + Offset(0f, -20f * d + i * 0.3f * d), p + Offset(4f * d, -9f * d))
            }
            val head = at(t)
            val dir = if (at(t + 0.1f).x > head.x) 1f else -1f
            val body = at(t - 0.6f)
            for (k in listOf(-1f, 1f)) poly(color.copy(alpha = 0.85f), body, body + Offset(k * 55f * d, -40f * d + sin(t * 7f) * 30f * d), body + Offset(k * 35f * d, 4f * d))
            drawCircle(color, 17f * d, head)
            drawOval(color, head + Offset(if (dir > 0) 4f * d else -28f * d, -7f * d), Size(24f * d, 15f * d))
            for (k in listOf(-1f, 1f)) poly(Color(0xFFFFE0A0), head + Offset(k * 6f * d, -13f * d), head + Offset(k * 16f * d, -30f * d), head + Offset(k * 13f * d, -9f * d))
            drawCircle(Color(0xFFFFE21F), 4f * d, head + Offset(dir * 7f * d, -5f * d))
            if (fr(t / 3f) < 0.35f) for (k in 1..9) {
                val p = head + Offset(dir * (26f + k * 10f) * d, sin(t * 20f + k) * k * 1.5f * d)
                glowAt(p, (5f + k * 2f) * d, if (k < 4) Color(0xFFFFE26A) else Color(0xFFFF5A00), 1f - k * 0.09f)
            }
        }
        "bats" -> for (i in 0 until 9) {
            val c = Offset(
                w * (0.5f + 0.48f * sin(t * (0.3f + rn(i, 1) * 0.4f) + i * 1.7f)),
                h * (0.4f + 0.38f * sin(t * (0.2f + rn(i, 2) * 0.3f) + i)) + sin(t * 4f + i) * 9f * d,
            )
            bat(c, (0.6f + 0.6f * rn(i, 3)) * d, sin(t * 11f + i), custom ?: Color(0xFF0B0B12))
        }
        "ghosts" -> for (i in 0 until 3) {
            val c = Offset(w * (0.5f + 0.4f * sin(t * 0.23f + i * 2.3f)), h * (0.25f + 0.25f * i + 0.04f * sin(t * 2f + i)))
            val a = 0.35f + 0.3f * abs(sin(t * 0.8f + i))
            val color = (custom ?: Color(0xFFE8F4FF)).copy(alpha = a)
            val s = (1.3f - i * 0.2f) * d
            val path = Path()
            path.moveTo(c.x - 18f * s, c.y + 24f * s)
            path.lineTo(c.x - 18f * s, c.y)
            path.quadraticBezierTo(c.x - 18f * s, c.y - 26f * s, c.x, c.y - 26f * s)
            path.quadraticBezierTo(c.x + 18f * s, c.y - 26f * s, c.x + 18f * s, c.y)
            path.lineTo(c.x + 18f * s, c.y + 24f * s)
            for (k in 0 until 4) {
                val x = c.x + 18f * s - (k + 0.5f) * 9f * s
                path.quadraticBezierTo(x, c.y + (14f + sin(t * 6f + k) * 3f) * s, x - 4.5f * s, c.y + 24f * s)
            }
            path.close()
            drawPath(path, color)
            drawOval(Color.Black.copy(alpha = a + 0.2f), c + Offset(-10f * s, -12f * s), Size(7f * s, 10f * s))
            drawOval(Color.Black.copy(alpha = a + 0.2f), c + Offset(3f * s, -12f * s), Size(7f * s, 10f * s))
            drawOval(Color.Black.copy(alpha = a), c + Offset(-4f * s, 3f * s), Size(8f * s, 9f * s))
        }
        "fish" -> for (i in 0 until 10) {
            val dir = if (i % 2 == 0) 1f else -1f
            val p = fr(t / (11f + 6f * rn(i, 1)) + rn(i, 2))
            val x = if (dir > 0) p * (w + 80f * d) - 40f * d else (1f - p) * (w + 80f * d) - 40f * d
            val y = h * (0.1f + 0.8f * rn(i, 3)) + sin(t * 1.5f + i) * 12f * d
            val color = custom ?: listOf(Color(0xFFFF8A1F), Color(0xFF4FD0FF), Color(0xFFFFD83F), Color(0xFFFF6AC8))[i % 4]
            fish(Offset(x, y), (0.7f + 0.6f * rn(i, 4)) * d, dir, sin(t * 9f + i) * 3f * d, color)
        }
        "drones" -> for (i in 0 until 3) {
            val c = Offset(w * (0.5f + 0.4f * sin(t * (0.4f + 0.1f * i) + i * 2f)), h * (0.18f + 0.3f * i + 0.04f * sin(t * 3f + i)))
            val color = custom ?: Color(0xFFAAB4C0)
            poly(Color(0xFFFF2B2B).copy(alpha = 0.10f + 0.08f * abs(sin(t * 4f + i))), c, c + Offset(-34f * d, 90f * d), c + Offset(34f * d, 90f * d))
            drawLine(color, c + Offset(-24f * d, -6f * d), c + Offset(24f * d, -6f * d), 3f * d)
            for (k in listOf(-1f, 1f)) {
                val hub = c + Offset(k * 24f * d, -10f * d)
                val len = (4f + 13f * abs(sin(t * 40f))) * d
                drawLine(Color.White.copy(alpha = 0.7f), hub - Offset(len, 0f), hub + Offset(len, 0f), 2f * d)
            }
            drawOval(color, c + Offset(-12f * d, -8f * d), Size(24f * d, 16f * d))
            drawCircle(Color(0xFFFF2B2B), 3.5f * d, c + Offset(0f, 2f * d))
        }
        "penguins" -> for (i in 0 until 4) {
            val x = fr(t / 24f + i * 0.14f) * (w + 80f * d) - 40f * d
            val c = Offset(x, h - 26f * d)
            val s = (if (i == 3) 0.7f else 1f) * d
            rotate(sin(t * 6f + i) * 9f, c + Offset(0f, 20f * d)) {
                drawOval(Color(0xFF15181F), c + Offset(-13f * s, -22f * s), Size(26f * s, 42f * s))
                drawOval(Color.White, c + Offset(-8f * s, -8f * s), Size(16f * s, 26f * s))
                drawCircle(Color.White, 3f * s, c + Offset(-3f * s, -14f * s))
                drawCircle(Color.White, 3f * s, c + Offset(5f * s, -14f * s))
                drawCircle(Color.Black, 1.5f * s, c + Offset(-2f * s, -14f * s))
                drawCircle(Color.Black, 1.5f * s, c + Offset(6f * s, -14f * s))
                poly(Color(0xFFFFA21F), c + Offset(1f * s, -11f * s), c + Offset(12f * s, -8f * s), c + Offset(1f * s, -6f * s))
                drawOval(Color(0xFFFFA21F), c + Offset(-11f * s, 17f * s), Size(10f * s, 5f * s))
                drawOval(Color(0xFFFFA21F), c + Offset(2f * s, 17f * s), Size(10f * s, 5f * s))
            }
        }
    }
}

// ---------- новые глаза ----------

fun DrawScope.extraEyes(kind: String, t: Float, lid: Float, look: Offset, cx: Float, cy: Float, custom: Color?) {
    val d = density
    when (kind) {
        "alien" -> for (k in listOf(-1f, 1f)) {
            val c = Offset(cx + k * 42f * d, cy)
            glowAt(c, 46f * d, custom ?: Color(0xFF6FFF9A), 0.45f)
            rotate(k * 24f, c) {
                drawOval(Color.Black, c - Offset(32f * d, 21f * d * lid), Size(64f * d, 42f * d * lid))
                drawOval(custom ?: Color(0xFF6FFF9A), c - Offset(32f * d, 21f * d * lid), Size(64f * d, 42f * d * lid), style = Stroke(2f * d))
                drawCircle(Color.White.copy(alpha = 0.85f), 5f * d * lid, c + Offset(look.x * 16f * d, look.y * 9f * d))
            }
        }
        "scanner" -> {
            val color = custom ?: Color(0xFFFF2B2B)
            val top = cy - 15f * d
            drawRoundRect(Color(0xFF14161C), Offset(cx - 88f * d, top), Size(176f * d, 30f * d), androidx.compose.ui.geometry.CornerRadius(15f * d, 15f * d))
            val x = cx + (sin(t * 2.2f) * 0.6f + look.x * 0.4f) * 68f * d
            glowAt(Offset(x, cy), 34f * d, color, 0.9f)
            drawRect(color, Offset(x - 9f * d, cy - 5f * d * lid), Size(18f * d, 10f * d * lid))
        }
        "demon" -> {
            val color = custom ?: Color(0xFFFF2A12)
            for (k in listOf(-1f, 1f)) {
                poly(Color(0xFF5A0A05), Offset(cx + k * 62f * d, cy - 14f * d), Offset(cx + k * 92f * d, cy - 40f * d), Offset(cx + k * 80f * d, cy - 4f * d))
                val c = Offset(cx + k * 40f * d, cy)
                glowAt(c, 44f * d, color, 0.6f + 0.3f * abs(sin(t * 3f)))
                poly(color, c + Offset(k * 30f * d, -16f * d * lid), c + Offset(-k * 24f * d, 6f * d), c + Offset(k * 4f * d, 17f * d * lid))
                val p = c + Offset(look.x * 8f * d, 2f * d + look.y * 4f * d)
                drawOval(Color(0xFFFFF2A0), p - Offset(2.5f * d, 9f * d * lid), Size(5f * d, 18f * d * lid))
            }
        }
        "frosty" -> for (k in listOf(-1f, 1f)) {
            val c = Offset(cx + k * 46f * d, cy)
            val color = custom ?: Color(0xFF6FD8FF)
            glowAt(c, 46f * d, color, 0.55f)
            drawOval(Color(0xFFEAF9FF), c - Offset(28f * d, 20f * d * lid), Size(56f * d, 40f * d * lid))
            val p = c + Offset(look.x * 12f * d, look.y * 7f * d)
            for (i in 0 until 6) {
                val a = i * PI.toFloat() / 3f + t * 0.6f
                drawLine(color, p, p + Offset(cos(a) * 14f * d * lid, sin(a) * 14f * d * lid), 2.5f * d, StrokeCap.Round)
            }
            drawCircle(Color(0xFF0B3A55), 5f * d * lid, p)
        }
        "sight" -> for (k in listOf(-1f, 1f)) {
            val c = Offset(cx + k * 48f * d, cy)
            val color = custom ?: Color(0xFF9CFF3A)
            drawCircle(Color(0xAA000000), 34f * d, c)
            drawCircle(color, 34f * d, c, style = Stroke(2.5f * d))
            val p = c + Offset(look.x * 13f * d, look.y * 13f * d)
            drawCircle(color, 12f * d * lid, p, style = Stroke(1.5f * d))
            drawLine(color, p - Offset(20f * d, 0f), p - Offset(5f * d, 0f), 2f * d)
            drawLine(color, p + Offset(5f * d, 0f), p + Offset(20f * d, 0f), 2f * d)
            drawLine(color, p - Offset(0f, 20f * d), p - Offset(0f, 5f * d), 2f * d)
            drawLine(color, p + Offset(0f, 5f * d), p + Offset(0f, 20f * d), 2f * d)
            drawCircle(Color.Red, 2.5f * d, p)
        }
        "skull" -> {
            val bone = Color(0xFFE9E4D2)
            drawOval(bone, Offset(cx - 52f * d, cy - 42f * d), Size(104f * d, 74f * d))
            drawRect(bone, Offset(cx - 28f * d, cy + 18f * d), Size(56f * d, 24f * d))
            for (i in 0 until 5) drawLine(Color.Black, Offset(cx - 20f * d + i * 10f * d, cy + 28f * d), Offset(cx - 20f * d + i * 10f * d, cy + 42f * d), 2f * d)
            poly(Color.Black, Offset(cx, cy + 6f * d), Offset(cx - 7f * d, cy + 18f * d), Offset(cx + 7f * d, cy + 18f * d))
            for (k in listOf(-1f, 1f)) {
                val c = Offset(cx + k * 22f * d, cy - 8f * d)
                drawCircle(Color.Black, 16f * d, c)
                val p = c + Offset(look.x * 6f * d, look.y * 6f * d)
                glowAt(p, 15f * d, custom ?: Color(0xFFFF3B1F), 1f)
                drawCircle(Color.White, 2.5f * d * lid, p)
            }
        }
        "owl" -> for (k in listOf(-1f, 1f)) {
            val c = Offset(cx + k * 38f * d, cy)
            drawCircle(Color(0xFF6B4A2A), 38f * d, c)
            drawCircle(custom ?: Color(0xFFFFB81F), 30f * d, c)
            val p = c + Offset(look.x * 9f * d, look.y * 9f * d)
            drawCircle(Color.Black, 15f * d, p)
            drawCircle(Color.White, 4f * d, p + Offset(5f * d, -5f * d))
            drawRect(Color(0xFF8A6238), c + Offset(-32f * d, -32f * d), Size(64f * d, 64f * d * (1f - lid)))
            if (k > 0) poly(Color(0xFFE88A1F), Offset(cx - 8f * d, cy + 16f * d), Offset(cx + 8f * d, cy + 16f * d), Offset(cx, cy + 36f * d))
        }
        "hypno" -> for (k in listOf(-1f, 1f)) {
            val c = Offset(cx + k * 46f * d, cy)
            val color = custom ?: Color(0xFFB04CFF)
            drawCircle(Color.White, 34f * d, c)
            for (i in 0 until 7) {
                val r = (i * 5f + fr(t * 0.9f) * 5f) * d
                if (r < 33f * d) drawCircle(if (i % 2 == 0) color else Color.Black, r, c, style = Stroke(2.5f * d))
            }
            drawCircle(Color.Black, 5f * d, c + Offset(look.x * 8f * d, look.y * 8f * d))
        }
    }
}

// ---------- ползунки-машинки ----------

val vehicleToggles = setOf("tank", "rocket", "saucer", "fish", "snowflake")

/** Рисуется внутри дорожки ползунка; x — левый край «кружка», side — его размер. */
fun DrawScope.vehicle(kind: String, x: Float, side: Float, t: Float, on: Boolean, thumb: Color) {
    val s = side / 62f
    val cy = size.height / 2f
    val c = Offset(x + side / 2f, cy)
    when (kind) {
        "tank" -> {
            for (i in 0 until 9) drawLine(Color.Black.copy(alpha = 0.3f), Offset(i * size.width / 8f, size.height - 2f * s), Offset(i * size.width / 8f + 6f * s, size.height - 8f * s), 2f * s)
            val img = Sprites.get("tank")
            if (img != null) {
                val shake = if (on) sin(t * 30f) * 0.6f * s else 0f
                sprite(img, c + Offset(6f * s, shake), 92f * s)
                if (on) glowAt(c + Offset(52f * s, -10f * s), (6f + 5f * abs(sin(t * 5f))) * s, Color(0xFFFFB02A), 0.9f)
            } else tankShape(Offset(x - 4f * s, cy + 20f * s), s, Color(0xFF7D8F45), if (on) t else 0f, on)
        }
        "rocket" -> {
            if (on) {
                for (k in 0 until 3) {
                    val flame = c + Offset((-32f - k * 11f) * s, sin(t * 25f + k) * 3f * s)
                    glowAt(flame, (13f - k * 3f) * s, Color(0xFFFF8A1F), 1f)
                }
            }
            poly(thumb, c + Offset(32f * s, 0f), c + Offset(10f * s, -13f * s), c + Offset(-24f * s, -13f * s), c + Offset(-24f * s, 13f * s), c + Offset(10f * s, 13f * s))
            poly(Color(0xFFE5332A), c + Offset(-12f * s, -13f * s), c + Offset(-30f * s, -27f * s), c + Offset(-24f * s, -8f * s))
            poly(Color(0xFFE5332A), c + Offset(-12f * s, 13f * s), c + Offset(-30f * s, 27f * s), c + Offset(-24f * s, 8f * s))
            drawCircle(Color(0xFF4FD0FF), 7f * s, c + Offset(4f * s, 0f))
        }
        "saucer" -> saucer(c + Offset(0f, if (on) sin(t * 3f) * 5f * s else 0f), 1.15f * s, if (on) t else 0f)
        "fish" -> fish(c, 2f * s, 1f, if (on) sin(t * 10f) * 4f * s else 0f, thumb)
        "snowflake" -> rotate(if (on) t * 60f else 0f, c) {
            for (i in 0 until 6) rotate(i * 60f, c) {
                drawLine(thumb, c, c + Offset(30f * s, 0f), 4f * s, StrokeCap.Round)
                drawLine(thumb, c + Offset(17f * s, 0f), c + Offset(26f * s, -9f * s), 3f * s, StrokeCap.Round)
                drawLine(thumb, c + Offset(17f * s, 0f), c + Offset(26f * s, 9f * s), 3f * s, StrokeCap.Round)
            }
        }
    }
}
