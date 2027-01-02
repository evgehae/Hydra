package app.hydra

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sin

/** Патч 167: переливающиеся обводы экрана. Только внутри приложения, нажатиям не мешают. */

private fun fr(x: Float) = x - floor(x)
private fun rn(i: Int, k: Int) = fr(sin(i * 12.9898f + k * 78.233f) * 43758.547f)
private fun hsv(h: Float, a: Float = 1f) = Color.hsv(fr(h / 360f) * 359.9f, 0.85f, 1f, a.coerceIn(0f, 1f))
private const val TAU = (2.0 * PI).toFloat()

/** Точка на краю экрана: p от 0 до 1 по часовой стрелке от левого верхнего угла, inside: отступ внутрь. */
private fun DrawScope.rim(p: Float, inside: Float): Offset {
    val w = size.width
    val h = size.height
    var s = fr(p) * 2f * (w + h)
    if (s < w) return Offset(s, inside)
    s -= w
    if (s < h) return Offset(w - inside, s)
    s -= h
    if (s < w) return Offset(w - s, h - inside)
    return Offset(inside, h - (s - w))
}

private fun DrawScope.dot(c: Offset, r: Float, color: Color, a: Float) {
    if (r <= 0f) return
    drawCircle(Brush.radialGradient(listOf(color.copy(alpha = a.coerceIn(0f, 1f)), Color.Transparent), c, r), r, c)
}

/** Рамка по краю: несколько слоёв дают мягкое свечение. */
private fun DrawScope.frame(brush: Brush, width: Float, alpha: Float) {
    val corner = CornerRadius(34f * density, 34f * density)
    for (k in 4 downTo 1) {
        val line = width * k
        drawRoundRect(
            brush, Offset(width / 2f, width / 2f), Size(size.width - width, size.height - width), corner,
            style = Stroke(line), alpha = (alpha / k).coerceIn(0f, 1f),
        )
    }
}

private fun DrawScope.comet(head: Float, length: Float, width: Float, color: (Float) -> Color) {
    val n = 44
    for (i in n downTo 0) {
        val q = 1f - i / n.toFloat()
        val a = rim(head - length * i / n, width)
        dot(a, width * (1f + 2.2f * q), color(i / n.toFloat()), 0.25f + 0.75f * q)
    }
    dot(rim(head, width), width * 2f, Color.White, 0.9f)
}

private fun DrawScope.heart(c: Offset, s: Float, color: Color) {
    val path = Path()
    path.moveTo(c.x, c.y + s)
    path.cubicTo(c.x - s * 1.6f, c.y - s * 0.2f, c.x - s * 0.7f, c.y - s * 1.3f, c.x, c.y - s * 0.4f)
    path.cubicTo(c.x + s * 0.7f, c.y - s * 1.3f, c.x + s * 1.6f, c.y - s * 0.2f, c.x, c.y + s)
    path.close()
    drawPath(path, color)
}

private fun DrawScope.edge(kind: String, t: Float, width: Float, custom: Color?) {
    val d = density
    val w = size.width
    val h = size.height
    val main = custom ?: Look.accentColor
    when (kind) {
        "comet" -> comet(t * 0.16f, 0.28f, width) { custom ?: hsv(t * 40f + it * 140f) }
        "twins" -> {
            comet(t * 0.14f, 0.2f, width) { custom ?: Color(0xFF29D3FF) }
            comet(t * 0.14f + 0.5f, 0.2f, width) { custom ?: Color(0xFFFF3D8B) }
        }
        "rainbow" -> {
            val shift = t * 60f
            val colors = List(9) { custom?.copy(alpha = if (it % 2 == 0) 1f else 0.25f) ?: hsv(shift + it * 45f) }
            frame(Brush.sweepGradient(colors, Offset(w / 2f, h / 2f)), width * 0.7f, 0.9f)
        }
        "breath" -> {
            val a = 0.25f + 0.75f * abs(sin(t * 1.1f))
            val color = custom ?: hsv(t * 12f)
            frame(Brush.linearGradient(listOf(color, color)), width * 1.4f, a)
        }
        "sides" -> {
            // боковые дуги света, как в уведомлениях MIUI
            val color = custom ?: if (floor(t / 6f).toInt() % 2 == 0) Color(0xFF2FA8FF) else Color(0xFFFF4D7A)
            val reach = 0.2f + 0.15f * abs(sin(t * 1.4f))
            for (x in listOf(0f, w)) for (i in -8..8) {
                val k = 1f - abs(i) / 9f
                dot(Offset(x, h * 0.5f + i * h * reach / 16f), width * 5f * k, color, 0.45f * k)
            }
        }
        "fireflies" -> for (i in 0 until 130) {
            val deep = rn(i, 1) * width * 6f
            val c = rim(rn(i, 2) + t * 0.008f * (if (i % 2 == 0) 1f else -1f), deep + sin(t * 0.8f + i) * 6f * d)
            val a = abs(sin(t * (0.5f + rn(i, 3)) + i))
            val color = custom ?: if (i % 3 == 0) Color(0xFF1E7BFF) else Color(0xFF17F0D0)
            val r = (1.2f + 2.8f * rn(i, 4)) * d
            dot(c, r * 3f, color, a * 0.45f)
            drawCircle(color.copy(alpha = a), r, c)
        }
        "garland" -> for (i in 0 until 64) {
            val c = rim(i / 64f, width)
            val on = (i + floor(t * 3f).toInt()) % 3 == 0
            val color = custom ?: listOf(Color(0xFFFF3B30), Color(0xFFFFD60A), Color(0xFF30D158), Color(0xFF0A84FF))[i % 4]
            if (on) dot(c, width * 3.4f, color, 0.8f)
            drawCircle(color.copy(alpha = if (on) 1f else 0.35f), width * 0.6f, c)
        }
        "runner" -> {
            val n = 40
            for (i in 0 until n) {
                val p = i / n.toFloat() + t * 0.05f
                drawLine(custom ?: hsv(i * 9f + t * 50f), rim(p, width / 2f), rim(p + 0.4f / n, width / 2f), width, StrokeCap.Round)
            }
        }
        "fire" -> for (i in 0 until 150) {
            val p = fr(t * (0.6f + rn(i, 1)) + rn(i, 2))
            val c = rim(rn(i, 3), p * width * 7f)
            dot(c, width * 2.6f * (1f - p), custom ?: hsv(48f - 44f * p), 0.85f * (1f - p))
        }
        "frost" -> for (i in 0 until 90) {
            val base = rim(i / 90f, 0f)
            val tip = rim(i / 90f + (rn(i, 1) - 0.5f) * 0.012f, width * (1.5f + 5f * rn(i, 2)))
            val shine = 0.35f + 0.65f * abs(sin(t * (0.6f + rn(i, 3)) + i))
            val color = custom ?: Color(0xFFBDEBFF)
            drawLine(color.copy(alpha = shine), base, tip, width * 0.3f, StrokeCap.Round)
            dot(tip, width * 1.2f, color, shine * 0.6f)
        }
        "wave" -> for (line in 0 until 3) {
            val color = custom ?: listOf(Color(0xFF00E5FF), Color(0xFFB04CFF), Color(0xFFFF2EC4))[line]
            var prev = rim(0f, width)
            for (i in 1..220) {
                val p = i / 220f
                val next = rim(p, width * (1.8f + 1.4f * sin(p * TAU * 22f + t * (2f + line) + line * 2f)))
                drawLine(color.copy(alpha = 0.7f), prev, next, width * 0.35f, StrokeCap.Round)
                prev = next
            }
        }
        "electric" -> {
            val step = floor(t * 12f).toInt()
            val color = custom ?: Color(0xFF6FC3FF)
            frame(Brush.linearGradient(listOf(color, color)), width * 0.35f, 0.7f)
            for (bolt in 0 until 5) {
                val from = rn(step / 3 + bolt, 1)
                var prev = rim(from, width)
                for (i in 1..10) {
                    val next = rim(from + i * 0.008f, width * (0.3f + 4f * rn(step + i, bolt + 2)))
                    drawLine(color.copy(alpha = 0.5f), prev, next, width * 0.9f, StrokeCap.Round)
                    drawLine(Color.White, prev, next, width * 0.25f, StrokeCap.Round)
                    prev = next
                }
            }
        }
        "aurora" -> for (i in 0 until 14) {
            val color = custom ?: listOf(Color(0xFF2CF59A), Color(0xFF3BA7FF), Color(0xFFB04CFF), Color(0xFFFF5AA8))[i % 4]
            val c = rim(i / 14f + t * 0.025f, 0f)
            dot(c, width * (9f + 4f * sin(t + i)), color, 0.5f)
        }
        "hearts" -> for (i in 0 until 34) {
            val beat = 1f + 0.25f * abs(sin(t * 3f + i * 0.4f))
            val c = rim(i / 34f + t * 0.018f, width * (2f + 1.5f * rn(i, 1)))
            val color = custom ?: if (i % 2 == 0) Color(0xFFFF2D55) else Color(0xFFFF7AA2)
            dot(c, width * 2.6f * beat, color, 0.35f)
            heart(c, width * (0.7f + 0.6f * rn(i, 2)) * beat, color)
        }
        "bubbles" -> for (i in 0 until 60) {
            val p = fr(t * (0.04f + 0.08f * rn(i, 1)) + rn(i, 2))
            val x = if (i % 2 == 0) width * (1f + 4f * rn(i, 3)) else w - width * (1f + 4f * rn(i, 3))
            val color = custom ?: hsv(180f + 60f * rn(i, 4))
            drawCircle(color.copy(alpha = 0.7f * (1f - p)), width * (0.5f + 1.6f * rn(i, 5)), Offset(x, h * (1f - p)), style = Stroke(1.2f * d))
        }
        "corners" -> {
            val corners = listOf(Offset(0f, 0f), Offset(w, 0f), Offset(w, h), Offset(0f, h))
            for ((i, c) in corners.withIndex()) {
                val a = abs(sin(t * 1.2f + i * PI.toFloat() / 4f))
                dot(c, w * (0.25f + 0.25f * a), custom ?: hsv(t * 20f + i * 90f), 0.25f + 0.55f * a)
            }
        }
        "equalizer" -> for (i in 0 until 36) {
            val x = (i + 0.5f) * w / 36f
            val level = width * (1.5f + 9f * abs(sin(t * (2f + 3f * rn(i, 1)) + i)) * rn(i, 2))
            val color = custom ?: hsv(i * 10f + t * 30f)
            drawLine(color, Offset(x, h), Offset(x, h - level), w / 60f, StrokeCap.Round)
            drawLine(color.copy(alpha = 0.6f), Offset(x, 0f), Offset(x, level * 0.45f), w / 60f, StrokeCap.Round)
        }
        else -> Unit
    }
}

@Composable
fun FxEdge() {
    val kind = Look.shownEdge
    if (kind == "none" || !Look.animate) return
    val time = animSeconds()
    Canvas(Modifier.fillMaxSize()) {
        val width = when (Look.edgeSize) { "thin" -> 3f; "thick" -> 10f; else -> 6f } * density
        edge(kind, time.value, width, Look.colors["edge"]?.let { Color(it) })
    }
}
