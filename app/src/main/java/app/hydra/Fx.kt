package app.hydra

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Патч 138: часы анимации. Стоят, если анимации выключены; кадры идут только пока экран виден. */
@Composable
fun animSeconds(): State<Float> {
    val time = remember { mutableStateOf(0f) }
    val on = Look.animate
    LaunchedEffect(on) {
        if (!on) return@LaunchedEffect
        val start = withFrameNanos { it }
        while (true) withFrameNanos { time.value = (it - start) / 1_000_000_000f }
    }
    return time
}

private fun frac(x: Float) = x - floor(x)
private fun rnd(i: Int, k: Int) = frac(sin(i * 12.9898f + k * 78.233f) * 43758.547f)
private fun hue(h: Float, a: Float = 1f) = Color.hsv(((h % 360f) + 360f) % 360f, 0.85f, 1f, a)

@Composable
fun FxBackground() {
    val effect = Look.effect
    if (effect == "none" || !Look.animate) return
    val time = animSeconds()
    Canvas(Modifier.fillMaxSize()) {
        val t = time.value
        val w = size.width
        val h = size.height
        val d = density
        val tint = Look.color("fx", Color.White)
        when (effect) {
            "snow" -> for (i in 0 until 110) {
                val y = frac(rnd(i, 1) + t * (0.03f + 0.07f * rnd(i, 2))) * h
                val x = rnd(i, 3) * w + sin(t * (0.5f + rnd(i, 4)) + i) * 14f * d
                drawCircle(tint.copy(alpha = 0.35f + 0.5f * rnd(i, 5)), (1f + 2.6f * rnd(i, 6)) * d, Offset(x, y))
            }
            "stars" -> {
                for (i in 0 until 120) {
                    val a = 0.2f + 0.8f * abs(sin(t * (0.4f + rnd(i, 2)) + i))
                    drawCircle(tint.copy(alpha = a), (0.6f + 1.4f * rnd(i, 3)) * d, Offset(rnd(i, 4) * w, rnd(i, 5) * h))
                }
                // падающая звезда раз в несколько секунд
                val p = frac(t / 5f) * 4f
                if (p < 1f) {
                    val n = floor(t / 5f).toInt()
                    val from = Offset(rnd(n, 7) * w, rnd(n, 8) * h * 0.5f)
                    val head = from + Offset(p * w * 0.5f, p * h * 0.2f)
                    drawLine(tint.copy(alpha = 1f - p), head - Offset(w * 0.08f, h * 0.032f), head, 2f * d, StrokeCap.Round)
                }
            }
            "fireworks" -> for (b in 0 until 3) {
                val period = 2.6f + b * 0.7f
                val n = floor((t + b * 0.9f) / period).toInt()
                val p = frac((t + b * 0.9f) / period)
                val c = Offset((0.15f + 0.7f * rnd(n, b + 1)) * w, (0.08f + 0.45f * rnd(n, b + 2)) * h)
                val color = hue(rnd(n, b + 3) * 360f, (1f - p).coerceIn(0f, 1f))
                val r = sqrt(p) * w * 0.28f
                for (i in 0 until 36) {
                    val a = i * (2f * PI.toFloat() / 36f)
                    val k = 0.55f + 0.45f * rnd(i, n)
                    val end = c + Offset(cos(a) * r * k, sin(a) * r * k + p * p * 60f * d)
                    drawCircle(color, 2.4f * d * (1f - p * 0.5f), end)
                }
            }
            "sparks" -> for (i in 0 until 80) {
                val p = frac(rnd(i, 1) + t * (0.05f + 0.12f * rnd(i, 2)))
                val x = rnd(i, 3) * w + sin(t * 1.7f + i) * 18f * d * p
                drawCircle(hue(8f + 40f * rnd(i, 4), (1f - p) * 0.9f), (1f + 2f * rnd(i, 5)) * d * (1f - p * 0.5f), Offset(x, h * (1f - p)))
            }
            "bubbles" -> for (i in 0 until 30) {
                val p = frac(rnd(i, 1) + t * (0.025f + 0.05f * rnd(i, 2)))
                val x = rnd(i, 3) * w + sin(t + i) * 12f * d
                drawCircle(tint.copy(alpha = 0.35f), (6f + 16f * rnd(i, 4)) * d, Offset(x, h * (1.1f - p * 1.2f)), style = Stroke(1.5f * d))
            }
            "rain" -> for (i in 0 until 110) {
                val y = frac(rnd(i, 1) + t * (0.6f + 0.6f * rnd(i, 2))) * h
                val x = rnd(i, 3) * w
                drawLine(tint.copy(alpha = 0.28f), Offset(x, y), Offset(x - 3f * d, y + 18f * d), 1.2f * d)
            }
            "matrix" -> {
                val cols = (w / (16f * d)).toInt()
                for (c in 0 until cols) {
                    val head = frac(rnd(c, 1) + t * (0.08f + 0.2f * rnd(c, 2))) * (h * 1.3f)
                    for (k in 0 until 16) {
                        val y = head - k * 15f * d
                        if (y < 0f || y > h) continue
                        val on = rnd(c * 31 + k, floor(t * 6f).toInt() % 17)
                        val color = if (k == 0) Color(0xFFCCFFD8) else Look.color("fx", Color(0xFF22C55E)).copy(alpha = (1f - k / 16f) * 0.75f)
                        drawRect(color, Offset(c * 16f * d + 4f * d, y), Size((2f + 6f * on) * d, 9f * d))
                    }
                }
            }
            "aurora" -> for (i in 0 until 3) {
                val c = Offset(w * (0.5f + 0.45f * sin(t * 0.17f + i * 2.1f)), h * (0.18f + 0.12f * i + 0.08f * cos(t * 0.23f + i)))
                val color = listOf(Color(0xFF2CF59A), Color(0xFF3BA7FF), Color(0xFFB04CFF))[i]
                drawCircle(Brush.radialGradient(listOf(color.copy(alpha = 0.28f), Color.Transparent), c, w * 0.75f), w * 0.75f, c)
            }
            else -> if (!extraEffect(effect, t, tint)) scene(effect, t, tint)
        }
        Unit
    }
}

/** Змея и паук: ползают поверх экрана, нажатиям не мешают. */
@Composable
fun FxCreature() {
    val kind = Look.creature
    if (kind == "none" || !Look.animate) return
    val time = animSeconds()
    Canvas(Modifier.fillMaxSize()) {
        val t = time.value
        // свой цвет змеи и паука — прежний рисунок, иначе новые картинки
        val drawn = (kind == "snake" || kind == "spider" || kind == "both") && "snake" !in Look.colors && spriteBeast(kind, t)
        if (drawn) return@Canvas
        if (kind == "snake" || kind == "both") snake(t * 1.5f)
        if (kind == "spider" || kind == "both") spider(t)
        if (kind != "snake" && kind != "spider" && kind != "both") {
            val own = Look.colors["snake"]?.let { Color(it) }
            if (!extraBeast(kind, t, own)) beast(kind, t, own)
        }
    }
}

private fun DrawScope.path(t: Float, phase: Float): Offset = Offset(
    size.width * (0.5f + 0.40f * sin(t * 0.31f + phase) + 0.08f * sin(t * 1.13f)),
    size.height * (0.5f + 0.39f * sin(t * 0.23f + 1.7f + phase) + 0.07f * cos(t * 0.97f)),
)

private fun DrawScope.snake(t: Float) {
    val d = density
    val body = Look.color("snake", Color(0xFF4C9A2A))
    val n = 46
    for (i in n downTo 1) {
        val p = path(t - i * 0.055f, 0f)
        val q = path(t - i * 0.055f - 0.02f, 0f)
        val dir = p - q
        val len = dir.getDistance().coerceAtLeast(0.001f)
        val side = Offset(-dir.y / len, dir.x / len) * (sin(t * 7f - i * 0.55f) * 6f * d)
        val r = (13f - 10f * i / n) * d
        drawCircle(body, r, p + side)
        if (i % 3 == 0) drawCircle(Color.Black.copy(alpha = 0.45f), r * 0.55f, p + side)
    }
    val head = path(t, 0f)
    val v = head - path(t - 0.05f, 0f)
    val len = v.getDistance().coerceAtLeast(0.001f)
    val f = Offset(v.x / len, v.y / len)
    val s = Offset(-f.y, f.x)
    if (sin(t * 6f) > 0.2f) {
        val base = head + f * (20f * d)
        val tip = base + f * (14f * d)
        drawLine(Color(0xFFE5252A), head + f * (10f * d), tip, 2.5f * d, StrokeCap.Round)
        drawLine(Color(0xFFE5252A), tip, tip + f * (7f * d) + s * (5f * d), 2f * d, StrokeCap.Round)
        drawLine(Color(0xFFE5252A), tip, tip + f * (7f * d) - s * (5f * d), 2f * d, StrokeCap.Round)
    }
    drawCircle(body, 15f * d, head)
    drawCircle(body, 12f * d, head + f * (10f * d))
    for (k in listOf(-1f, 1f)) {
        val eye = head + f * (6f * d) + s * (k * 8f * d)
        drawCircle(Color(0xFFFFE21F), 4.5f * d, eye)
        drawLine(Color.Black, eye - f * (3.5f * d), eye + f * (3.5f * d), 2f * d, StrokeCap.Round)
    }
}

private fun DrawScope.spider(t: Float) {
    val d = density
    val color = Look.color("snake", Color(0xFF8A8A8A))
    val c = path(t * 0.9f, 3.1f)
    val v = c - path(t * 0.9f - 0.05f, 3.1f)
    val len = v.getDistance().coerceAtLeast(0.001f)
    val f = Offset(v.x / len, v.y / len)
    val s = Offset(-f.y, f.x)
    for (k in listOf(-1f, 1f)) for (i in 0 until 4) {
        val step = sin(t * 14f + i * 1.7f + k) * 4f * d
        val root = c + f * ((i - 1.5f) * 4f * d)
        val knee = c + s * (k * 17f * d) + f * ((i - 1.5f) * 11f * d + step)
        val foot = c + s * (k * 28f * d) + f * ((i - 1.5f) * 17f * d + step * 2f)
        drawLine(color, root, knee, 2.2f * d, StrokeCap.Round)
        drawLine(color, knee, foot, 1.6f * d, StrokeCap.Round)
    }
    drawCircle(color, 11f * d, c - f * (8f * d))
    drawCircle(color, 7f * d, c + f * (6f * d))
    drawCircle(Color(0xFFFF2B2B), 2f * d, c + f * (10f * d) + s * (3f * d))
    drawCircle(Color(0xFFFF2B2B), 2f * d, c + f * (10f * d) - s * (3f * d))
}

/** Глаза на главном: моргают, следят за пальцем, без пальца оглядываются сами. */
@Composable
fun FxEyes() {
    val kind = Look.eye
    if (kind == "none") return
    val time = animSeconds()
    val center = remember { mutableStateOf(Offset.Zero) }
    Canvas(
        Modifier.size(width = 190.dp, height = 84.dp).onTapOnly { Look.nextEye() }.onGloballyPositioned {
            center.value = it.positionInRoot() + Offset(it.size.width / 2f, it.size.height / 2f)
        }
    ) {
        val t = time.value
        val d = density
        val touching = Look.touchAt > 0L && System.currentTimeMillis() - Look.touchAt < 2500L
        val look = if (touching) {
            val v = Look.touch - center.value
            val len = v.getDistance().coerceAtLeast(1f)
            v * (min(1f, len / (120f * d)) / len)
        } else {
            Offset(sin(t * 0.9f) * 0.8f, sin(t * 0.57f) * 0.5f)
        }
        val phase = (t + 1f) % 3.7f
        val lid = if (phase < 0.22f) (abs(phase - 0.11f) / 0.11f).coerceIn(0.06f, 1f) else 1f
        val cx = size.width / 2f
        val cy = size.height * if (kind == "evil") 0.3f else 0.5f
        when (kind) {
            "cartoon" -> for (k in listOf(-1f, 1f)) {
                val c = Offset(cx + k * 44f * d, cy)
                drawOval(Color.White, c - Offset(30f * d, 34f * d * lid), Size(60f * d, 68f * d * lid))
                val pupil = c + Offset(look.x * 13f * d, look.y * 15f * d * lid)
                drawCircle(Look.color("eyes", Color(0xFF1B1B1B)), 12f * d * lid, pupil)
                drawCircle(Color.White, 3.5f * d * lid, pupil + Offset(4f * d, -4f * d))
            }
            "cat" -> for (k in listOf(-1f, 1f)) {
                val c = Offset(cx + k * 46f * d, cy)
                drawOval(Look.color("eyes", Color(0xFFFFC21A)), c - Offset(34f * d, 24f * d * lid), Size(68f * d, 48f * d * lid))
                val slit = c + Offset(look.x * 16f * d, look.y * 7f * d)
                drawOval(Color.Black, slit - Offset(5f * d, 19f * d * lid), Size(10f * d, 38f * d * lid))
                drawCircle(Color.White, 3f * d * lid, slit + Offset(6f * d, -8f * d * lid))
            }
            "cyclops" -> {
                val c = Offset(cx, cy)
                drawOval(Color.White, c - Offset(46f * d, 40f * d * lid), Size(92f * d, 80f * d * lid))
                val iris = c + Offset(look.x * 20f * d, look.y * 16f * d * lid)
                drawCircle(Look.color("eyes", Color(0xFF2E9E5B)), 20f * d * lid, iris)
                drawCircle(Color.Black, 10f * d * lid, iris)
                drawCircle(Color.White, 4f * d * lid, iris + Offset(7f * d, -7f * d))
            }
            "robot" -> for (k in listOf(-1f, 1f)) {
                val c = Offset(cx + k * 46f * d, cy)
                val color = Look.color("eyes", Color(0xFFFF2B2B))
                drawRect(color, c - Offset(34f * d, 22f * d), Size(68f * d, 44f * d), style = Stroke(3f * d))
                val p = c + Offset(look.x * 18f * d, look.y * 9f * d)
                drawRect(color, p - Offset(12f * d, 10f * d * lid), Size(24f * d, 20f * d * lid))
                val scan = c.y - 20f * d + 40f * d * frac(t * 0.6f)
                drawLine(color.copy(alpha = 0.5f), Offset(c.x - 32f * d, scan), Offset(c.x + 32f * d, scan), 1.5f * d)
            }
            "alien", "scanner", "demon", "frosty", "sight", "skull", "owl", "hypno" ->
                extraEyes(kind, t, lid, look, cx, cy, Look.colors["eyes"]?.let { Color(it) })
            else -> {
                val color = Look.color("eyes", Color(0xFF9CFF2E))
                for (k in listOf(-1f, 1f)) {
                    val outer = Offset(cx + k * 76f * d, cy - 18f * d)
                    val inner = Offset(cx + k * 16f * d, cy + 10f * d)
                    val mid = Offset(cx + k * 48f * d, cy + 2f * d)
                    val eye = Path().apply {
                        moveTo(outer.x, outer.y)
                        quadraticBezierTo(mid.x, mid.y - 8f * d * lid, inner.x, inner.y)
                        quadraticBezierTo(mid.x, mid.y + 24f * d * lid, outer.x, outer.y)
                        close()
                    }
                    drawCircle(Brush.radialGradient(listOf(color.copy(alpha = 0.35f), Color.Transparent), mid, 42f * d), 42f * d, mid)
                    drawPath(eye, color)
                    val pupil = mid + Offset(look.x * 9f * d, 5f * d + look.y * 4f * d)
                    drawOval(Color.Black, pupil - Offset(3f * d, 8f * d * lid), Size(6f * d, 16f * d * lid))
                }
                // ухмылка: ряд зубов по дуге, время от времени скалится шире
                val wide = if ((t % 9f) > 7f) 1.6f else 1f
                val teeth = Path()
                val top = size.height * 0.62f
                val half = 66f * d
                teeth.moveTo(cx - half, top)
                for (i in 1..16) {
                    val x = cx - half + i * half / 8f
                    val curve = 14f * d * (1f - ((x - cx) / half) * ((x - cx) / half))
                    teeth.lineTo(x, top + curve + if (i % 2 == 1) 9f * d * wide else 0f)
                }
                teeth.quadraticBezierTo(cx, top + 46f * d * wide, cx - half, top)
                teeth.close()
                drawPath(teeth, Color.White.copy(alpha = 0.92f))
            }
        }
        Unit
    }
}

/** «WARP» и «CLAUDE» на главном. */
@Composable
fun WarpTitle() {
    val kind = Look.title
    val moving = kind != "classic"
    val time = if (moving) animSeconds() else null
    val t = time?.value ?: 0f
    val base = Look.color("title", Color(0xFFFF3B2F))
    val custom = "title" in Look.colors
    val fire = listOf(Color(0xFFD9140B), Color(0xFFFF4D1F), Color(0xFFFFB01F), Color(0xFFFFE26A), Color(0xFFFF6A1F), Color(0xFFD9140B))
    val brush: Brush = when (kind) {
        "fire" -> {
            val x = sin(t * 2.3f) * 90f
            val y = -t * 210f
            Brush.linearGradient(if (custom) listOf(base, Color.White, base) else fire, Offset(x, y), Offset(x + 150f, y + 260f), TileMode.Mirror)
        }
        "rainbow" -> Brush.linearGradient(List(7) { hue(it * 60f) }, Offset(t * 300f, 0f), Offset(t * 300f + 700f, 120f), TileMode.Repeated)
        "ice" -> Brush.linearGradient(listOf(Color(0xFF7FD4FF), Color.White, Color(0xFF2E8BFF)), Offset(t * 160f, 0f), Offset(t * 160f + 260f, 180f), TileMode.Mirror)
        "neon" -> Brush.linearGradient(listOf(Color.White, base))
        "glitch" -> Brush.linearGradient(listOf(base, base))
        "cosmic" -> Brush.linearGradient(listOf(Color(0xFF8A5CFF), Color.White, Color(0xFF3BC8FF), Color(0xFFFF6AD5)), Offset(t * 120f, 0f), Offset(t * 120f + 420f, 200f), TileMode.Mirror)
        "metal" -> Brush.linearGradient(listOf(Color(0xFF5C6150), Color(0xFFE8E8DA), Color(0xFF7C8268), Color(0xFF3A3F30)), Offset(t * 60f, 0f), Offset(t * 60f + 200f, 220f), TileMode.Mirror)
        "holo" -> Brush.linearGradient(listOf(Color(0xCC00F0FF), Color(0x6600F0FF), Color(0xCCFF4FD8), Color(0x66FFFFFF)), Offset(0f, -t * 90f), Offset(0f, -t * 90f + 44f), TileMode.Repeated)
        "burnt" -> Brush.linearGradient(listOf(Color(0xFF2A1A12), Color(0xFFFF6A1F), Color(0xFF3A2418), Color(0xFF8A2A08), Color(0xFF1A100C)), Offset(sin(t * 0.7f) * 40f, 0f), Offset(90f, 130f), TileMode.Mirror)
        "terminal" -> Brush.linearGradient(listOf(Color(0xFF39FF6A), Color(0xFF12A83C)), Offset(0f, 0f), Offset(0f, 8f), TileMode.Mirror)
        else -> Brush.linearGradient(
            if (custom) listOf(base, base) else listOf(Color(0xFFFF3B2F), Color(0xFFFF7A33), Color(0xFFE5301F), Color(0xFFFF5A3C))
        )
    }
    val glow = when (kind) {
        "neon" -> Shadow(base, Offset.Zero, 24f + 26f * abs(sin(t * 2f)))
        "fire" -> Shadow(Color(0xFFFF5A00), Offset(sin(t * 11f) * 2f, -6f - 6f * abs(sin(t * 7f))), 28f)
        "ice" -> Shadow(Color(0xFF4FC3FF), Offset.Zero, 18f)
        "cosmic" -> Shadow(Color(0xFF8A5CFF), Offset.Zero, 26f + 14f * abs(sin(t)))
        "holo" -> Shadow(Color(0xFF00E5FF), Offset(sin(t * 9f) * 3f, 0f), 20f)
        "terminal" -> Shadow(Color(0xFF22E55C), Offset.Zero, 14f)
        "metal" -> Shadow(Color.Black, Offset(3f, 5f), 2f)
        "burnt" -> Shadow(Color(0xFFFF3B00), Offset(0f, -4f), 14f)
        else -> null
    }
    val jolt = kind == "glitch" && (t % 2.3f) < 0.25f
    val style = TextStyle(
        brush = brush, fontSize = 62.sp, fontWeight = FontWeight.Black, letterSpacing = (-2).sp,
        fontFamily = Look.family, shadow = glow, textAlign = TextAlign.Center,
    )
    Column(Modifier.onTapOnly { Look.nextTitle() }, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(contentAlignment = Alignment.Center) {
            if (jolt) {
                Text("WARP", color = Color(0xAA00F0FF), fontSize = 62.sp, fontWeight = FontWeight.Black, letterSpacing = (-2).sp, modifier = Modifier.offset(x = (-5).dp))
                Text("WARP", color = Color(0xAAFF006A), fontSize = 62.sp, fontWeight = FontWeight.Black, letterSpacing = (-2).sp, modifier = Modifier.offset(x = 5.dp, y = 2.dp))
            }
            Text("WARP", style = style)
        }
        Text(
            "CLAUDE", color = Look.color("subtitle", TitleBlue), fontSize = 22.sp, fontWeight = FontWeight.Bold,
            letterSpacing = 8.sp, textAlign = TextAlign.Center,
        )
    }
}

/** Главный выключатель: восемь видов. */
@Composable
fun BigToggle(on: Boolean, busy: Boolean, onClick: () -> Unit) {
    val kind = Look.toggle
    val right = on || busy
    val offset by animateDpAsState(if (right) 74.dp else 0.dp, label = "thumb")
    val track = when {
        on -> Look.color("on", Look.accentColor)
        busy -> Color(0xFFE8A317)
        else -> Color(0xFF2A2A2A)
    }
    val thumb = Look.color("thumb", Color.White)
    val label = if (on) "ВКЛ" else if (busy) "…" else "ВЫКЛ"
    if (kind in vehicleToggles) {
        BigVehicle(kind, on, busy, onClick)
        return
    }
    when (kind) {
        "power", "ring", "orbit", "neon", "eye", "planet", "radar", "crystal", "gear" -> {
            val time = animSeconds()
            Box(Modifier.size(132.dp).clip(CircleShape).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
                Canvas(Modifier.fillMaxSize()) {
                    val t = time.value
                    val d = density
                    val r = size.width / 2f
                    val c = Offset(r, r)
                    when (kind) {
                        "power" -> drawCircle(track, r, c)
                        "ring" -> {
                            drawCircle(track, r - 14f * d, c)
                            val a = t * if (busy) 420f else if (on) 140f else 40f
                            val box = Size(size.width - 8f * d, size.height - 8f * d)
                            for (k in 0..2) drawArc(if (right) track else thumb.copy(alpha = 0.5f), a + k * 120f, 70f, false, Offset(4f * d, 4f * d), box, style = Stroke(6f * d, cap = StrokeCap.Round))
                        }
                        "orbit" -> {
                            drawCircle(track, r - 20f * d, c)
                            for (i in 0 until 9) {
                                val a = t * (if (busy) 4f else if (on) 1.6f else 0.4f) + i * 0.7f
                                val rr = r - 8f * d
                                drawCircle(if (i % 3 == 0) thumb else Look.accentColor, (2f + i % 3) * d, c + Offset(cos(a) * rr, sin(a) * rr))
                            }
                        }
                        "neon" -> {
                            val color = if (right) track else Color(0xFF666666)
                            val pulse = if (right) 0.6f + 0.4f * abs(sin(t * 2.4f)) else 0.4f
                            for (k in 1..5) drawCircle(color.copy(alpha = pulse * 0.13f), r - 10f * d, c, style = Stroke(k * 5f * d))
                            drawCircle(color, r - 10f * d, c, style = Stroke(4f * d))
                        }
                        "planet" -> {
                            val body = if (right) track else Color(0xFF444444)
                            drawCircle(Brush.radialGradient(listOf(Color.White, body, Color.Black), c - Offset(14f * d, 14f * d), r), r - 24f * d, c)
                            drawOval(thumb.copy(alpha = 0.7f), c - Offset(r - 4f * d, 14f * d), Size((r - 4f * d) * 2f, 28f * d), style = Stroke(2.5f * d))
                            val a = t * if (busy) 5f else if (on) 1.8f else 0.4f
                            drawCircle(thumb, 7f * d, c + Offset(cos(a) * (r - 8f * d), sin(a) * 16f * d))
                        }
                        "radar" -> {
                            val g = if (right) track else Color(0xFF666666)
                            drawCircle(Color(0xCC000000), r - 4f * d, c)
                            for (k in 1..3) drawCircle(g.copy(alpha = 0.6f), (r - 4f * d) * k / 3f, c, style = Stroke(1.5f * d))
                            val a = t * if (busy) 320f else if (on) 120f else 30f
                            val box = Size(size.width - 8f * d, size.height - 8f * d)
                            for (k in 0..5) drawArc(g.copy(alpha = 0.5f - k * 0.08f), a - k * 9f, 9f, true, Offset(4f * d, 4f * d), box)
                        }
                        "crystal" -> {
                            val g = if (right) track else Color(0xFF555555)
                            val gem = Path()
                            for (k in 0 until 6) {
                                val a = k * PI.toFloat() / 3f - PI.toFloat() / 2f
                                val p = c + Offset(cos(a) * (r - 6f * d), sin(a) * (r - 6f * d))
                                if (k == 0) gem.moveTo(p.x, p.y) else gem.lineTo(p.x, p.y)
                            }
                            gem.close()
                            drawPath(gem, g.copy(alpha = 0.85f))
                            drawPath(gem, Color.White, style = Stroke(2f * d))
                            for (k in 0 until 6) {
                                val a = k * PI.toFloat() / 3f - PI.toFloat() / 2f
                                drawLine(Color.White.copy(alpha = if (right && floor(t * 6f).toInt() % 6 == k) 0.9f else 0.25f), c, c + Offset(cos(a) * (r - 6f * d), sin(a) * (r - 6f * d)), 1.5f * d)
                            }
                        }
                        "gear" -> {
                            val g = if (right) track else Color(0xFF555555)
                            val a = t * if (busy) 6f else if (on) 1.2f else 0f
                            for (k in 0 until 10) {
                                val b = a + k * PI.toFloat() / 5f
                                drawLine(g, c + Offset(cos(b) * (r - 22f * d), sin(b) * (r - 22f * d)), c + Offset(cos(b) * (r - 5f * d), sin(b) * (r - 5f * d)), 13f * d)
                            }
                            drawCircle(g, r - 18f * d, c)
                            drawCircle(Color(0xCC000000), r - 34f * d, c)
                        }
                        else -> {
                            val open = if (on) 1f else if (busy) 0.45f else 0.08f
                            val eye = Path().apply {
                                moveTo(4f * d, r)
                                quadraticBezierTo(r, r - 78f * d * open, size.width - 4f * d, r)
                                quadraticBezierTo(r, r + 78f * d * open, 4f * d, r)
                                close()
                            }
                            drawPath(eye, if (right) Color.White else track)
                            if (right) {
                                val look = Offset(sin(t * 1.1f) * 8f * d, 0f)
                                drawCircle(track, 25f * d * open, c + look)
                                drawOval(Color.Black, c + look - Offset(6f * d, 18f * d * open), Size(12f * d, 36f * d * open))
                            }
                            drawPath(eye, thumb.copy(alpha = 0.7f), style = Stroke(3f * d))
                        }
                    }
                    Unit
                }
                if (kind != "eye") {
                    Text(label, color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
        else -> {
            val square = kind == "square"
            Box(
                Modifier
                    .size(width = 150.dp, height = 76.dp)
                    .clip(RoundedCornerShape(if (square) 16.dp else 38.dp))
                    .background(track)
                    .clickable(onClick = onClick)
                    .padding(7.dp)
            ) {
                if (kind in vehicleToggles) {
                    val time = animSeconds()
                    Canvas(Modifier.fillMaxSize()) {
                        vehicle(kind, offset.toPx(), 62.dp.toPx(), time.value, on || busy, thumb)
                    }
                } else if (kind == "star") {
                    val time = animSeconds()
                    Canvas(Modifier.offset(x = offset).size(62.dp)) {
                        val d = density
                        val c = Offset(size.width / 2f, size.height / 2f)
                        val turn = time.value * if (busy) 6f else if (on) 1.8f else 0f
                        val star = Path()
                        for (i in 0 until 16) {
                            val a = turn + i * PI.toFloat() / 8f
                            val r = if (i % 2 == 0) 31f * d else 17f * d
                            val p = c + Offset(cos(a) * r, sin(a) * r)
                            if (i == 0) star.moveTo(p.x, p.y) else star.lineTo(p.x, p.y)
                        }
                        star.close()
                        drawPath(star, thumb)
                        drawCircle(track, 7f * d, c)
                    }
                } else {
                    Box(Modifier.offset(x = offset).size(62.dp).clip(RoundedCornerShape(if (square) 12.dp else 31.dp)).background(thumb))
                }
            }
        }
    }
}
