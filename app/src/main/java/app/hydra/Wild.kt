package app.hydra

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/** Патч 167: новые эффекты фона и новая живность. */

private fun fr(x: Float) = x - floor(x)
private fun rn(i: Int, k: Int) = fr(sin(i * 12.9898f + k * 78.233f) * 43758.547f)

private fun DrawScope.shine(c: Offset, r: Float, color: Color, a: Float) {
    drawCircle(Brush.radialGradient(listOf(color.copy(alpha = a.coerceIn(0f, 1f)), Color.Transparent), c, r), r, c)
}

/** Лепестки и листья: падают, кружатся и переворачиваются. */
private fun DrawScope.falling(t: Float, n: Int, colors: List<Color>, s: Float) {
    val d = density
    for (i in 0 until n) {
        val p = fr(rn(i, 1) + t * (0.035f + 0.05f * rn(i, 2)))
        val c = Offset(rn(i, 3) * size.width + sin(t * 0.8f + i) * 30f * d, p * size.height * 1.1f - 20f * d)
        val wide = (0.25f + 0.75f * abs(sin(t * (1f + rn(i, 4)) + i))) * s * d
        val long = s * 1.5f * d
        rotate(t * (20f + 50f * rn(i, 5)) + i * 47f, c) {
            val leaf = Path()
            leaf.moveTo(c.x, c.y - long)
            leaf.quadraticBezierTo(c.x + wide * 1.6f, c.y, c.x, c.y + long)
            leaf.quadraticBezierTo(c.x - wide * 1.6f, c.y, c.x, c.y - long)
            drawPath(leaf, colors[i % colors.size].copy(alpha = 0.85f))
        }
    }
}

/** true, если эффект нарисован здесь. */
fun DrawScope.extraEffect(effect: String, t: Float, tint: Color): Boolean {
    val d = density
    val w = size.width
    val h = size.height
    when (effect) {
        "petals" -> falling(t, 42, listOf(Color(0xFFB3001B), Color(0xFFE0243F), Color(0xFF7A0019)), 7f)
        "sakura" -> falling(t, 55, listOf(Color(0xFFFFB7D0), Color(0xFFFF8FB5), Color(0xFFFFDCE8)), 5f)
        "leaves" -> falling(t, 36, listOf(Color(0xFFE8861A), Color(0xFFC8421B), Color(0xFFE5B022)), 8f)
        "silk" -> for (band in 0 until 5) {
            val color = listOf(Color(0xFF8E0E2E), Color(0xFFC2185B), Color(0xFF5B0A4A), Color(0xFFA3122A), Color(0xFF6D1030))[band]
            var prev = Offset(0f, h * (0.15f + 0.18f * band))
            for (i in 1..40) {
                val p = i / 40f
                val next = Offset(p * w, h * (0.15f + 0.18f * band) + sin(p * 5f + t * 0.5f + band) * 46f * d + sin(p * 11f - t * 0.8f) * 12f * d)
                drawLine(color.copy(alpha = 0.16f), prev, next, 44f * d, StrokeCap.Round)
                drawLine(color.copy(alpha = 0.5f), prev, next, 2f * d, StrokeCap.Round)
                prev = next
            }
        }
        "candles" -> {
            for (i in 0 until 7) {
                val x = w * (0.07f + 0.145f * i)
                val tall = (34f + 60f * rn(i, 1)) * d
                val top = h - tall
                val flick = sin(t * 9f + i * 3f) * 0.6f + sin(t * 23f + i) * 0.4f
                shine(Offset(x, top - 14f * d), (70f + 8f * flick) * d, Color(0xFFFF9A2A), 0.28f)
                drawRect(Color(0xFF6E1423), Offset(x - 8f * d, top), Size(16f * d, tall))
                val flame = Path()
                flame.moveTo(x - 6f * d, top - 8f * d)
                flame.quadraticBezierTo(x + flick * 4f * d, top - (34f + 4f * flick) * d, x + 6f * d, top - 8f * d)
                flame.quadraticBezierTo(x, top + 2f * d, x - 6f * d, top - 8f * d)
                drawPath(flame, Color(0xFFFFB633))
                shine(Offset(x, top - 10f * d), 6f * d, Color.White, 0.9f)
            }
            for (i in 0 until 30) {
                val p = fr(rn(i, 2) + t * 0.04f)
                shine(Offset(rn(i, 3) * w + sin(t + i) * 14f * d, h * (1f - p)), 5f * d, Color(0xFFFFC266), 0.7f * (1f - p))
            }
        }
        "bokeh" -> for (i in 0 until 26) {
            val color = listOf(Color(0xFFFF5A8A), Color(0xFFFFB347), Color(0xFF7C5CFF), Color(0xFF3BC8FF))[i % 4]
            val c = Offset(rn(i, 1) * w + sin(t * 0.2f + i) * 40f * d, rn(i, 2) * h + cos(t * 0.17f + i) * 40f * d)
            shine(c, (24f + 56f * rn(i, 3)) * d, color, 0.18f + 0.22f * abs(sin(t * 0.5f + i)))
        }
        "storm" -> {
            for (i in 0 until 90) {
                val y = fr(rn(i, 1) + t * (0.8f + 0.5f * rn(i, 2))) * h
                val x = rn(i, 3) * w
                drawLine(tint.copy(alpha = 0.22f), Offset(x, y), Offset(x - 5f * d, y + 20f * d), 1.2f * d)
            }
            val n = floor(t / 3.3f).toInt()
            val p = fr(t / 3.3f)
            if (p < 0.12f) {
                val a = 1f - p / 0.12f
                drawRect(Color(0xFF9FB8FF).copy(alpha = 0.14f * a))
                var prev = Offset(w * (0.15f + 0.7f * rn(n, 4)), 0f)
                for (i in 1..11) {
                    val next = Offset(prev.x + (rn(n + i, 5) - 0.5f) * 70f * d, i * h * 0.055f)
                    drawLine(Color.White.copy(alpha = a), prev, next, 2.5f * d, StrokeCap.Round)
                    prev = next
                }
            }
        }
        "confetti" -> for (i in 0 until 90) {
            val p = fr(rn(i, 1) + t * (0.08f + 0.1f * rn(i, 2)))
            val c = Offset(rn(i, 3) * w + sin(t * 2f + i) * 16f * d, p * h)
            val color = Color.hsv(rn(i, 4) * 359f, 0.85f, 1f)
            rotate(t * 120f + i * 31f, c) { drawRect(color, c - Offset(3f * d, 6f * d), Size(6f * d, 12f * d * abs(sin(t * 3f + i)))) }
        }
        "warp" -> {
            val center = Offset(w / 2f, h / 2f)
            for (i in 0 until 130) {
                val p = fr(rn(i, 1) + t * (0.18f + 0.25f * rn(i, 2)))
                val a = rn(i, 3) * 2f * PI.toFloat()
                val dir = Offset(cos(a), sin(a))
                val far = p * p * h * 0.75f
                drawLine(tint.copy(alpha = p), center + dir * far, center + dir * (far + p * 30f * d), (0.5f + 2f * p) * d, StrokeCap.Round)
            }
        }
        else -> return aquarium(effect, t)
    }
    return true
}

private fun DrawScope.spot(t: Float, i: Int): Offset = Offset(
    size.width * (0.5f + 0.44f * sin(t * (0.17f + 0.11f * rn(i, 1)) + i * 2.4f) + 0.05f * sin(t * 1.3f + i)),
    size.height * (0.5f + 0.44f * cos(t * (0.13f + 0.09f * rn(i, 2)) + i * 1.3f) + 0.03f * cos(t * 1.7f + i)),
)

/** true, если живность нарисована здесь. */
fun DrawScope.extraBeast(kind: String, t: Float, custom: Color?): Boolean {
    val d = density
    when (kind) {
        "butterflies" -> for (i in 0 until 7) {
            val c = spot(t, i)
            val open = 0.2f + 0.8f * abs(sin(t * 7f + i))
            val color = custom ?: Color.hsv(rn(i, 3) * 359f, 0.8f, 1f)
            for (k in listOf(-1f, 1f)) {
                drawOval(color, Offset(c.x + minOf(0f, k * 16f * d * open), c.y - 14f * d), Size(16f * d * open, 15f * d))
                drawOval(color.copy(alpha = 0.75f), Offset(c.x + minOf(0f, k * 11f * d * open), c.y), Size(11f * d * open, 11f * d))
            }
            drawLine(Color(0xFF1A1A1A), c - Offset(0f, 11f * d), c + Offset(0f, 9f * d), 3f * d, StrokeCap.Round)
        }
        "fireflies" -> for (i in 0 until 40) {
            val c = spot(t * 0.7f, i)
            val a = abs(sin(t * (0.8f + rn(i, 3)) + i))
            val color = custom ?: Color(0xFFD8FF5A)
            shine(c, 14f * d, color, a * 0.6f)
            drawCircle(color.copy(alpha = a), 2.2f * d, c)
        }
        "jellyfish" -> for (i in 0 until 5) {
            val p = fr(rn(i, 1) + t * (0.018f + 0.012f * rn(i, 2)))
            val c = Offset(size.width * rn(i, 3) + sin(t * 0.6f + i) * 26f * d, size.height * (1.15f - p * 1.3f))
            val squeeze = 0.85f + 0.15f * sin(t * 2.4f + i)
            val color = custom ?: listOf(Color(0xFF7CE8FF), Color(0xFFFF8FD8), Color(0xFFB79CFF))[i % 3]
            val wide = 38f * d * squeeze
            shine(c, 42f * d, color, 0.25f)
            drawArc(color.copy(alpha = 0.65f), 180f, 180f, true, Offset(c.x - wide / 2f, c.y - 17f * d), Size(wide, 34f * d))
            for (k in -2..2) {
                var prev = Offset(c.x + k * 7f * d * squeeze, c.y)
                for (j in 1..6) {
                    val next = Offset(c.x + k * 7f * d * squeeze + sin(t * 3f - j * 0.8f + k) * 4f * d, c.y + j * 7f * d)
                    drawLine(color.copy(alpha = 0.55f - j * 0.06f), prev, next, 1.6f * d, StrokeCap.Round)
                    prev = next
                }
            }
        }
        "phoenix" -> {
            val c = spot(t * 1.4f, 3)
            val flap = sin(t * 4f)
            for (i in 1..28) {
                val q = spot(t * 1.4f - i * 0.07f, 3)
                shine(q, (20f - i * 0.6f) * d, Color.hsv(45f - i * 1.4f, 0.9f, 1f), 0.8f - i * 0.025f)
            }
            val color = custom ?: Color(0xFFFF7A1F)
            for (k in listOf(-1f, 1f)) {
                val wing = Path()
                wing.moveTo(c.x, c.y)
                wing.quadraticBezierTo(c.x + k * 26f * d, c.y - (30f + 16f * flap) * d, c.x + k * 54f * d, c.y - 24f * d * flap)
                wing.quadraticBezierTo(c.x + k * 24f * d, c.y + 2f * d, c.x, c.y + 10f * d)
                wing.close()
                drawPath(wing, color)
            }
            drawOval(Color(0xFFFFD23F), c - Offset(7f * d, 12f * d), Size(14f * d, 26f * d))
            drawCircle(Color.Black, 1.8f * d, c - Offset(0f, 6f * d))
        }
        "hearts" -> for (i in 0 until 14) {
            val p = fr(rn(i, 1) + t * (0.03f + 0.03f * rn(i, 2)))
            val c = Offset(size.width * rn(i, 3) + sin(t + i) * 20f * d, size.height * (1.1f - p * 1.2f))
            val s = (7f + 8f * rn(i, 4)) * d * (1f + 0.15f * abs(sin(t * 3f + i)))
            val color = (custom ?: Color(0xFFFF2D55)).copy(alpha = 0.85f * (1f - p * 0.6f))
            val path = Path()
            path.moveTo(c.x, c.y + s)
            path.cubicTo(c.x - s * 1.6f, c.y - s * 0.2f, c.x - s * 0.7f, c.y - s * 1.3f, c.x, c.y - s * 0.4f)
            path.cubicTo(c.x + s * 0.7f, c.y - s * 1.3f, c.x + s * 1.6f, c.y - s * 0.2f, c.x, c.y + s)
            path.close()
            drawPath(path, color)
        }
        else -> return spriteBeast(kind, t)
    }
    return true
}
