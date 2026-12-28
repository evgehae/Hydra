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
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/** Патч 146: большие «миры». Всё рисуется кодом, без картинок: APK не растёт. */

private fun fr(x: Float) = x - floor(x)
private fun r(i: Int, k: Int) = fr(sin(i * 12.9898f + k * 78.233f) * 43758.547f)

private fun DrawScope.glow(c: Offset, radius: Float, color: Color, a: Float) {
    drawCircle(Brush.radialGradient(listOf(color.copy(alpha = a), Color.Transparent), c, radius), radius, c)
}

private fun DrawScope.label(text: String, x: Float, y: Float, size: Float, color: Color) {
    val p = android.graphics.Paint()
    p.isAntiAlias = true
    p.textSize = size
    p.typeface = android.graphics.Typeface.MONOSPACE
    p.color = color.toArgb()
    drawContext.canvas.nativeCanvas.drawText(text, x, y, p)
}

/** Летящие вверх или вниз частицы: пепел, искры, снег, пыль. */
private fun DrawScope.flakes(t: Float, n: Int, color: Color, speed: Float, up: Boolean, big: Float, drift: Float) {
    val d = density
    for (i in 0 until n) {
        val p = fr(r(i, 1) + t * speed * (0.5f + r(i, 2)))
        val y = if (up) size.height * (1f - p) else size.height * p
        val x = fr(r(i, 3) + t * drift) * size.width + sin(t + i) * 10f * d
        drawCircle(color.copy(alpha = 0.25f + 0.55f * r(i, 4)), (0.8f + big * r(i, 5)) * d, Offset(x, y))
    }
}

private fun DrawScope.meteors(t: Float, n: Int, color: Color) {
    val d = density
    for (i in 0 until n) {
        val p = fr(t / (2.2f + i) + r(i, 9))
        val cycle = floor(t / (2.2f + i) + r(i, 9)).toInt()
        val head = Offset((r(cycle, i + 1) * 1.4f - 0.2f) * size.width + p * size.width * 0.5f, p * size.height * 0.8f)
        drawLine(color.copy(alpha = 1f - p), head - Offset(46f * d, 62f * d), head, 2.5f * d, StrokeCap.Round)
        drawCircle(Color.White.copy(alpha = 1f - p), 2.5f * d, head)
    }
}

private fun DrawScope.skyline(t: Float, window: Color, broken: Boolean) {
    val d = density
    val w = size.width
    var x = 0f
    var i = 0
    while (x < w) {
        val bw = (28f + 34f * r(i, 1)) * d
        val bh = size.height * (0.08f + 0.2f * r(i, 2))
        val top = size.height - bh
        val path = Path()
        path.moveTo(x, size.height)
        path.lineTo(x, top)
        if (broken) {
            path.lineTo(x + bw * 0.3f, top + 22f * d * r(i, 3))
            path.lineTo(x + bw * 0.6f, top - 8f * d)
            path.lineTo(x + bw, top + 30f * d * r(i, 4))
        } else path.lineTo(x + bw, top)
        path.lineTo(x + bw, size.height)
        path.close()
        drawPath(path, Color(0xFF05060A))
        var wy = top + 36f * d
        var k = 0
        while (wy < size.height - 8f * d) {
            var wx = x + 5f * d
            while (wx < x + bw - 8f * d) {
                val lit = r(i * 97 + k, floor(t * 0.4f + r(k, i)).toInt() % 13) > if (broken) 0.93f else 0.6f
                if (lit) drawRect(window.copy(alpha = 0.7f), Offset(wx, wy), Size(4f * d, 6f * d))
                wx += 10f * d
                k++
            }
            wy += 13f * d
        }
        x += bw + 3f * d
        i++
    }
}

fun DrawScope.scene(kind: String, t: Float, tint: Color) {
    val w = size.width
    val h = size.height
    val d = density
    when (kind) {
        "galaxy" -> {
            glow(Offset(w * 0.2f, h * 0.2f), w * 0.7f, Color(0xFF7B3FF2), 0.3f)
            glow(Offset(w * 0.9f, h * 0.55f), w * 0.8f, Color(0xFF1E7BFF), 0.22f)
            flakes(t, 90, Color.White, 0.006f, false, 1.4f, 0f)
            val planet = Offset(w * 0.83f, h * 0.17f)
            drawCircle(Brush.radialGradient(listOf(Color(0xFFFFB36B), Color(0xFF7A2E12)), planet - Offset(10f * d, 10f * d), 46f * d), 34f * d, planet)
            rotate(-18f, planet) {
                drawOval(Color(0xAAFFE0B0), planet - Offset(56f * d, 10f * d), Size(112f * d, 20f * d), style = Stroke(2.5f * d))
            }
            meteors(t, 3, Color(0xFF9FD0FF))
            // НЛО пролетает и светит вниз
            val x = fr(t / 14f) * (w + 160f * d) - 80f * d
            val y = h * 0.34f + sin(t * 1.3f) * 14f * d
            val beam = Path()
            beam.moveTo(x - 10f * d, y)
            beam.lineTo(x + 10f * d, y)
            beam.lineTo(x + 34f * d, y + 80f * d)
            beam.lineTo(x - 34f * d, y + 80f * d)
            beam.close()
            drawPath(beam, Color(0xFF8CFFB0).copy(alpha = 0.10f + 0.08f * abs(sin(t * 3f))))
            drawOval(Color(0xFF6FE7FF), Offset(x - 13f * d, y - 17f * d), Size(26f * d, 20f * d))
            drawOval(Color(0xFFB8C4D6), Offset(x - 32f * d, y - 8f * d), Size(64f * d, 16f * d))
            for (i in -2..2) drawCircle(if ((i + floor(t * 4f).toInt()) % 2 == 0) Color.Yellow else Color.Red, 2.5f * d, Offset(x + i * 11f * d, y))
        }
        "war" -> {
            for (i in 0 until 26) {
                val c = listOf(Color(0xFF4B5320), Color(0xFF2F3A1C), Color(0xFF6B5B3A))[i % 3]
                drawOval(c.copy(alpha = 0.22f), Offset(r(i, 1) * w - 60f * d, r(i, 2) * h), Size((60f + 120f * r(i, 3)) * d, (30f + 50f * r(i, 4)) * d))
            }
            for (i in 0 until 4) glow(Offset(fr(r(i, 5) + t * 0.01f) * w, h * (0.75f + 0.08f * i)), w * 0.35f, Color(0xFF8A8A8A), 0.14f)
            // взрывы
            for (i in 0 until 3) {
                val p = fr(t / (1.7f + i * 0.6f) + r(i, 6))
                val n = floor(t / (1.7f + i * 0.6f) + r(i, 6)).toInt()
                if (p < 0.5f) {
                    val c = Offset(r(n, i + 2) * w, h * (0.6f + 0.35f * r(n, i + 3)))
                    glow(c, (20f + 140f * p) * d, Color(0xFFFFA21F), 0.9f - p * 1.8f)
                    for (k in 0 until 10) {
                        val a = k * 0.628f
                        drawLine(Color(0xFFFFD23F).copy(alpha = 1f - p * 2f), c + Offset(cos(a), sin(a)) * (p * 60f * d), c + Offset(cos(a), sin(a)) * (p * 90f * d), 2f * d)
                    }
                }
            }
            // звено самолётов
            val x = fr(t / 9f) * (w + 200f * d) - 100f * d
            for (i in 0 until 3) {
                val o = Offset(x - abs(i - 1) * 34f * d, h * 0.14f + (i - 1) * 30f * d)
                val jet = Path()
                jet.moveTo(o.x + 22f * d, o.y)
                jet.lineTo(o.x - 16f * d, o.y - 3f * d)
                jet.lineTo(o.x - 4f * d, o.y)
                jet.lineTo(o.x - 16f * d, o.y + 3f * d)
                jet.close()
                drawPath(jet, Color(0xFFB9C2AE))
                drawLine(Color(0xFFB9C2AE), o + Offset(2f * d, -14f * d), o + Offset(-4f * d, 14f * d), 3f * d)
                drawLine(Color.White.copy(alpha = 0.25f), o - Offset(70f * d, 0f), o - Offset(18f * d, 0f), 2f * d)
            }
            // танк
            val tx = w - fr(t / 22f) * (w + 180f * d) + 40f * d
            val ty = h - 34f * d
            val green = Color(0xFF55612E)
            drawRect(green, Offset(tx, ty), Size(78f * d, 18f * d))
            drawRect(green, Offset(tx + 24f * d, ty - 14f * d), Size(34f * d, 15f * d))
            drawLine(green, Offset(tx + 26f * d, ty - 8f * d), Offset(tx - 16f * d, ty - 12f * d), 5f * d)
            for (i in 0 until 5) drawCircle(Color(0xFF20240F), 8f * d, Offset(tx + (8f + i * 16f) * d, ty + 20f * d))
            if (fr(t / 3f) < 0.08f) glow(Offset(tx - 22f * d, ty - 12f * d), 30f * d, Color(0xFFFFC23F), 1f)
            flakes(t, 40, Color(0xFFFF8A2A), 0.09f, true, 1.6f, 0.02f)
        }
        "city" -> {
            glow(Offset(w * 0.5f, h), w, Color(0xFFFF2EC4), 0.25f)
            glow(Offset(w * 0.1f, h * 0.15f), w * 0.6f, Color(0xFF00E5FF), 0.15f)
            skyline(t, Color(0xFF00E5FF), false)
            for (i in 0 until 80) {
                val y = fr(r(i, 1) + t * (0.7f + 0.5f * r(i, 2))) * h
                drawLine(Color(0x5500E5FF), Offset(r(i, 3) * w, y), Offset(r(i, 3) * w - 2f * d, y + 16f * d), 1.2f * d)
            }
            val g = floor(t * 7f).toInt()
            if (r(g, 1) > 0.8f) for (i in 0 until 4) {
                drawRect(if (i % 2 == 0) Color(0x6600F0FF) else Color(0x66FF006A), Offset(r(g, i + 2) * w * 0.7f, r(g, i + 6) * h), Size(w * 0.3f * r(g, i + 9), 3f * d))
            }
            val scan = fr(t * 0.18f) * h
            drawLine(Color(0x6600FFC8), Offset(0f, scan), Offset(w, scan), 2f * d)
        }
        "ruins" -> {
            glow(Offset(w * 0.5f, h * 0.85f), w, Color(0xFFFF3B1F), 0.35f)
            skyline(t, Color(0xFFFF7A1F), true)
            flakes(t, 90, Color(0xFFB8B0A8), 0.04f, false, 2f, 0.015f)
            flakes(t, 45, Color(0xFFFF6A1F), 0.1f, true, 1.8f, 0.02f)
            val n = floor(t / 3.5f).toInt()
            if (fr(t / 3.5f) < 0.1f) {
                var a = Offset(r(n, 1) * w, 0f)
                for (i in 0 until 7) {
                    val b = a + Offset((r(n, i + 2) - 0.5f) * 90f * d, h * 0.08f)
                    drawLine(Color(0xFFFFE9C0), a, b, 2.5f * d)
                    a = b
                }
            }
        }
        "frost" -> {
            glow(Offset(w * 0.5f, 0f), w, Color(0xFFBFEFFF), 0.2f)
            flakes(t, 150, Color.White, 0.09f, false, 2.4f, 0.12f)
            // морозные узоры из углов
            val grow = 0.75f + 0.25f * sin(t * 0.3f)
            for ((ci, c) in listOf(Offset(0f, 0f), Offset(w, 0f), Offset(0f, h), Offset(w, h)).withIndex()) {
                for (i in 0 until 7) {
                    val base = when (ci) { 0 -> 0f; 1 -> 90f; 2 -> 270f; else -> 180f }
                    val a = (base + 7f + i * 13f) * PI.toFloat() / 180f
                    val len = (50f + 90f * r(i, ci + 1)) * d * grow
                    val end = c + Offset(cos(a) * len, sin(a) * len)
                    val ice = Color(0xAAD6F4FF)
                    drawLine(ice, c, end, 1.4f * d, StrokeCap.Round)
                    for (k in 1..3) {
                        val p = c + Offset(cos(a) * len * k / 4f, sin(a) * len * k / 4f)
                        drawLine(ice, p, p + Offset(cos(a + 0.8f), sin(a + 0.8f)) * (len / (k + 4f)), 1f * d)
                        drawLine(ice, p, p + Offset(cos(a - 0.8f), sin(a - 0.8f)) * (len / (k + 4f)), 1f * d)
                    }
                }
            }
        }
        "darknet" -> {
            val green = Color(0xFF22E55C)
            val cols = (w / (15f * d)).toInt()
            for (c in 0 until cols) {
                val head = fr(r(c, 1) + t * (0.07f + 0.15f * r(c, 2))) * (h * 1.3f)
                for (k in 0 until 14) {
                    val y = head - k * 14f * d
                    if (y < 0f || y > h) continue
                    val ch = "01<>/\\#\$%&=+*"[(r(c * 31 + k, floor(t * 5f).toInt() % 19) * 13f).toInt().coerceIn(0, 12)]
                    label(ch.toString(), c * 15f * d, y, 12f * d, if (k == 0) Color(0xFFD6FFE0) else green.copy(alpha = (1f - k / 14f) * 0.55f))
                }
            }
            val words = listOf("ACCESS GRANTED", "ENCRYPTED", "CONNECTED", "TRACE BLOCKED", "HANDSHAKE OK")
            val n = floor(t / 2.8f).toInt()
            val typed = words[n % words.size]
            val shown = (fr(t / 2.8f) * 30f).toInt().coerceAtMost(typed.length)
            label("> " + typed.substring(0, shown) + "_", 16f * d, h - 18f * d, 14f * d, green)
            val scan = fr(t * 0.22f) * h
            drawRect(green.copy(alpha = 0.10f), Offset(0f, scan), Size(w, 26f * d))
        }
        "hell" -> {
            glow(Offset(w * 0.5f, h), w * 1.1f, Color(0xFFFF4A00), 0.45f)
            for (layer in 0 until 3) {
                val color = listOf(Color(0x99B81400), Color(0x99FF5A00), Color(0x88FFC21F))[layer]
                val flame = Path()
                flame.moveTo(0f, h)
                var x = 0f
                var i = 0
                while (x <= w + 20f * d) {
                    val high = (90f - layer * 24f) * d * (0.5f + 0.5f * abs(sin(t * (2f + layer) + i * 1.7f + layer)))
                    flame.quadraticBezierTo(x + 6f * d, h - high * 1.3f, x + 14f * d, h - high * (0.3f + 0.4f * r(i, layer + 1)))
                    x += 24f * d
                    flame.lineTo(x, h - high * 0.25f)
                    i++
                }
                flame.lineTo(w, h)
                flame.close()
                drawPath(flame, color)
            }
            flakes(t, 90, Color(0xFFFF8A1F), 0.11f, true, 2.2f, 0.01f)
            flakes(t, 25, Color(0xFF777777), 0.05f, true, 3.5f, -0.02f)
        }
        "ocean" -> {
            for (i in 0 until 5) {
                val x = w * (0.1f + 0.22f * i) + sin(t * 0.4f + i) * 30f * d
                val ray = Path()
                ray.moveTo(x, 0f)
                ray.lineTo(x + 26f * d, 0f)
                ray.lineTo(x + 90f * d, h)
                ray.lineTo(x + 20f * d, h)
                ray.close()
                drawPath(ray, Color(0xFF9BE8FF).copy(alpha = 0.05f))
            }
            for (i in 0 until 22) {
                val p = fr(r(i, 1) + t * (0.03f + 0.04f * r(i, 2)))
                drawCircle(Color(0x66CFF6FF), (3f + 8f * r(i, 3)) * d, Offset(r(i, 4) * w + sin(t + i) * 8f * d, h * (1.05f - p * 1.1f)), style = Stroke(1.2f * d))
            }
            for (i in 0 until 4) {
                val beat = abs(sin(t * 1.8f + i))
                val c = Offset(w * (0.12f + 0.26f * i), h * (1.1f - fr(t / (26f + i * 5f) + r(i, 5)) * 1.2f))
                val color = if (i % 2 == 0) Color(0xFFFF7AD9) else Color(0xFF8FA8FF)
                glow(c, 40f * d, color, 0.25f)
                drawArc(color.copy(alpha = 0.75f), 180f, 180f, true, c - Offset((18f + 4f * beat) * d, 16f * d), Size((36f + 8f * beat) * d, 32f * d))
                for (k in -2..2) {
                    var a = c + Offset(k * 7f * d, 0f)
                    for (s in 1..5) {
                        val b = Offset(c.x + k * 7f * d + sin(t * 3f + s + k) * 4f * d, c.y + s * 9f * d)
                        drawLine(color.copy(alpha = 0.5f), a, b, 1.2f * d)
                        a = b
                    }
                }
            }
            val x = fr(t / 17f) * (w + 240f * d) - 120f * d
            val y = h * 0.3f
            val shark = Path()
            shark.moveTo(x + 60f * d, y)
            shark.quadraticBezierTo(x + 10f * d, y - 24f * d, x - 45f * d, y - 3f * d)
            shark.lineTo(x - 68f * d, y - 22f * d + sin(t * 5f) * 5f * d)
            shark.lineTo(x - 60f * d, y)
            shark.lineTo(x - 68f * d, y + 16f * d + sin(t * 5f) * 5f * d)
            shark.lineTo(x - 45f * d, y + 4f * d)
            shark.quadraticBezierTo(x + 10f * d, y + 22f * d, x + 60f * d, y)
            shark.close()
            drawPath(shark, Color(0xFF52707F))
            val fin = Path()
            fin.moveTo(x - 8f * d, y - 15f * d)
            fin.lineTo(x - 14f * d, y - 36f * d)
            fin.lineTo(x + 14f * d, y - 15f * d)
            fin.close()
            drawPath(fin, Color(0xFF52707F))
            drawCircle(Color.Black, 2.5f * d, Offset(x + 40f * d, y - 3f * d))
        }
        "forest" -> {
            for (i in 0 until 9) {
                val x = i * w / 8f + (r(i, 1) - 0.5f) * 30f * d
                val th = h * (0.14f + 0.2f * r(i, 2))
                for (k in 0 until 3) {
                    val tree = Path()
                    val top = h - th + k * th * 0.24f
                    tree.moveTo(x, top)
                    tree.lineTo(x + (22f + k * 9f) * d, top + th * 0.45f)
                    tree.lineTo(x - (22f + k * 9f) * d, top + th * 0.45f)
                    tree.close()
                    drawPath(tree, Color(0xFF02120A))
                }
            }
            for (i in 0 until 34) {
                val c = Offset(fr(r(i, 3) + sin(t * 0.13f + i) * 0.08f) * w, fr(r(i, 4) + cos(t * 0.1f + i * 2f) * 0.06f) * h)
                val a = abs(sin(t * (0.8f + r(i, 5)) + i))
                glow(c, 12f * d, Color(0xFFD8FF5A), 0.5f * a)
                drawCircle(Color(0xFFF2FFB0).copy(alpha = a), 1.8f * d, c)
            }
            // глаза в темноте
            for (i in 0 until 4) {
                val n = floor(t / 5f + r(i, 6)).toInt()
                if (fr(t / 5f + r(i, 6)) < 0.5f && fr(t + i) > 0.08f) {
                    val c = Offset(r(n, i + 1) * w, h * (0.55f + 0.4f * r(n, i + 2)))
                    drawOval(Color(0xFFFFD23F), c - Offset(10f * d, 2.5f * d), Size(7f * d, 5f * d))
                    drawOval(Color(0xFFFFD23F), c + Offset(3f * d, -2.5f * d), Size(7f * d, 5f * d))
                }
            }
        }
        "steam" -> {
            val copper = Color(0xFFB87333)
            val gears = listOf(Triple(0.05f, 0.12f, 62f), Triple(0.3f, 0.2f, 34f), Triple(0.95f, 0.45f, 74f), Triple(0.1f, 0.85f, 54f), Triple(0.82f, 0.92f, 40f))
            for ((i, g) in gears.withIndex()) {
                val c = Offset(w * g.first, h * g.second)
                val rad = g.third * d
                rotate((if (i % 2 == 0) 1f else -1.6f) * t * 18f, c) {
                    for (k in 0 until 12) rotate(k * 30f, c) {
                        drawRect(copper.copy(alpha = 0.45f), c - Offset(5f * d, rad + 8f * d), Size(10f * d, 12f * d))
                    }
                    drawCircle(copper.copy(alpha = 0.45f), rad, c, style = Stroke(8f * d))
                    drawCircle(copper.copy(alpha = 0.45f), rad * 0.25f, c, style = Stroke(5f * d))
                    for (k in 0 until 4) rotate(k * 45f, c) { drawLine(copper.copy(alpha = 0.45f), c - Offset(rad, 0f), c + Offset(rad, 0f), 4f * d) }
                }
            }
            for (i in 0 until 9) {
                val p = fr(r(i, 1) + t * 0.08f)
                glow(Offset(w * (0.2f + 0.6f * r(i, 2)) + sin(t + i) * 16f * d, h * (1f - p)), (20f + 60f * p) * d, Color(0xFFE8E0D0), 0.14f * (1f - p))
            }
        }
        else -> drawCircle(tint.copy(alpha = 0f), 1f, Offset.Zero)
    }
}
