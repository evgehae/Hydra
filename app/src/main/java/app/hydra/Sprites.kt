package app.hydra

import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/**
 * Патч 169: картинки из assets/sprites. Чтобы заменить тварь на свою, достаточно положить PNG
 * с прозрачным фоном под тем же именем. 3D-значки: Microsoft Fluent Emoji (лицензия MIT).
 */
object Sprites {
    private var app: Context? = null
    private val cache = HashMap<String, ImageBitmap?>()

    fun init(ctx: Context) { app = ctx.applicationContext }

    fun get(name: String): ImageBitmap? {
        val ctx = app ?: return null
        return cache.getOrPut(name) {
            try {
                ctx.assets.open("sprites/$name.png").use { BitmapFactory.decodeStream(it)?.asImageBitmap() }
            } catch (_: Throwable) { null }
        }
    }
}

/** Картинка шириной [width] с центром в [center]. */
fun DrawScope.sprite(img: ImageBitmap, center: Offset, width: Float, flip: Boolean = false, angle: Float = 0f) {
    val k = width / img.width
    translate(center.x, center.y) {
        rotate(angle, Offset.Zero) {
            scale(if (flip) -k else k, k, Offset.Zero) {
                drawImage(img, Offset(-img.width / 2f, -img.height / 2f))
            }
        }
    }
}

private fun fr(x: Float) = x - floor(x)
private fun rn(i: Int, k: Int) = fr(sin(i * 12.9898f + k * 78.233f) * 43758.547f)

fun DrawScope.aquarium(effect: String, t: Float): Boolean {
    val fish = when (effect) {
        "aq_tropic" -> listOf("tropical_fish", "fish", "blowfish", "tropical_fish")
        "aq_sea" -> listOf("fish", "octopus", "crab", "blowfish")
        "aq_hunt" -> listOf("shark", "fish", "tropical_fish", "fish")
        else -> return false
    }
    val d = density
    val w = size.width
    val h = size.height
    val back = Sprites.get("aq_bg")
    if (back != null) {
        // риф заполняет экран целиком, дно прижато к низу
        val k = maxOf(w / back.width, h / back.height)
        translate((w - back.width * k) / 2f, h - back.height * k) {
            scale(k, k, Offset.Zero) { drawImage(back, Offset.Zero, alpha = 0.85f) }
        }
    } else drawRect(Brush.verticalGradient(listOf(Color(0x66167FB5), Color(0x99052338))))
    for (i in 0 until 5) {
        val x = w * (0.1f + 0.22f * i) + sin(t * 0.3f + i) * 30f * d
        drawLine(Color.White.copy(alpha = 0.05f), Offset(x, 0f), Offset(x - 90f * d, h), 46f * d, StrokeCap.Round)
    }
    for (i in 0 until 12) {
        var prev = Offset(w * rn(i, 7), h)
        for (j in 1..8) {
            val next = Offset(w * rn(i, 7) + sin(t * 1.2f + i + j * 0.6f) * j * 2.5f * d, h - j * (10f + 12f * rn(i, 8)) * d)
            drawLine(Color(0xFF1F9E55).copy(alpha = 0.75f), prev, next, (9f - j) * d, StrokeCap.Round)
            prev = next
        }
    }
    for (i in 0 until 11) {
        val name = fish[i % fish.size]
        val img = Sprites.get(name) ?: continue
        val crawl = name == "crab"
        val span = w + 160f * d
        val go = rn(i, 1) * 2f + t * (0.025f + 0.04f * rn(i, 2))
        val right = i % 2 == 0
        val p = fr(go)
        val x = (if (right) p else 1f - p) * span - 80f * d
        val y = if (crawl) h - 24f * d else h * (0.08f + 0.8f * rn(i, 3)) + sin(t * 1.4f + i) * 12f * d
        val big = if (name == "shark") 110f else 34f + 30f * rn(i, 4)
        // рыбы на картинках смотрят влево
        sprite(img, Offset(x, y), big * d, flip = right && !crawl, angle = sin(t * 4f + i) * 4f)
    }
    for (i in 0 until 30) {
        val p = fr(rn(i, 5) + t * (0.05f + 0.05f * rn(i, 6)))
        drawCircle(Color.White.copy(alpha = 0.35f), (1.5f + 3f * rn(i, 9)) * d, Offset(w * rn(i, 10) + sin(t * 2f + i) * 6f * d, h * (1f - p)))
    }
    return true
}

fun DrawScope.spriteBeast(kind: String, t: Float): Boolean {
    val d = density
    fun way(time: Float, i: Int) = Offset(
        size.width * (0.5f + 0.46f * sin(time * (0.21f + 0.13f * rn(i, 1)) + i * 2.1f)),
        size.height * (0.5f + 0.46f * cos(time * (0.17f + 0.11f * rn(i, 2)) + i * 1.7f)),
    )
    when (kind) {
        "rats" -> for (i in 0 until 6) {
            val img = Sprites.get(if (i % 2 == 0) "rat" else "mouse") ?: continue
            val c = way(t, i)
            val right = way(t + 0.05f, i).x > c.x
            sprite(img, c + Offset(0f, abs(sin(t * 12f + i)) * -3f * d), (if (i % 2 == 0) 58f else 38f) * d, flip = right)
        }
        "roaches" -> for (i in 0 until 12) {
            val img = Sprites.get(if (i == 0) "scorpion" else "cockroach") ?: continue
            val c = way(t * 2f, i)
            val n = way(t * 2f + 0.05f, i)
            val turn = atan2(n.y - c.y, n.x - c.x) * 180f / 3.14159f
            // таракан смотрит вверх, скорпион вниз
            sprite(img, c, (if (i == 0) 60f else 26f + 14f * rn(i, 3)) * d, angle = turn + (if (i == 0) -90f else 90f) + sin(t * 25f + i) * 5f)
        }
        "horror" -> for (i in 0 until 8) {
            val img = Sprites.get(listOf("ogre", "skull", batFrame(t, i), batFrame(t, i))[i % 4]) ?: continue
            val beat = 1f + 0.12f * sin(t * 3f + i)
            sprite(img, way(t * 0.8f, i), (36f + 30f * rn(i, 3)) * d * beat, angle = sin(t * 2f + i) * 14f)
        }
        "fish" -> for (i in 0 until 7) {
            val img = Sprites.get(listOf("tropical_fish", "fish", "blowfish")[i % 3]) ?: continue
            val c = way(t * 0.8f, i)
            // рыбы смотрят влево
            sprite(img, c, (40f + 28f * rn(i, 3)) * d, flip = way(t * 0.8f + 0.1f, i).x > c.x, angle = sin(t * 4f + i) * 5f)
        }
        "bats" -> for (i in 0 until 8) {
            val img = Sprites.get(batFrame(t, i)) ?: continue
            val c = way(t * 1.6f, i) + Offset(0f, sin(t * 10f + i) * 5f * d)
            sprite(img, c, (52f + 44f * rn(i, 3)) * d, angle = (way(t * 1.6f + 0.1f, i).x - c.x) / d * 1.2f)
        }
        "spider" -> spiderSprite(t)
        "snake" -> snakeSprite(t * 1.5f)
        "both" -> { snakeSprite(t * 1.5f); spiderSprite(t) }
        else -> return false
    }
    return true
}

private fun batFrame(t: Float, i: Int) = "bat_${(t * 11f + i * 1.3f).toInt() % 4}"

private fun DrawScope.spiderSprite(t: Float) {
    val d = density
    fun at(x: Float) = Offset(
        size.width * (0.5f + 0.40f * sin(x * 0.31f + 3f) + 0.08f * sin(x * 1.13f)),
        size.height * (0.5f + 0.39f * sin(x * 0.23f + 4.7f) + 0.07f * cos(x * 0.97f)),
    )
    val c = at(t)
    val n = at(t + 0.05f)
    val img = Sprites.get("spider_${(t * 8f).toInt() % 2}") ?: return
    // паук на картинке смотрит вверх
    sprite(img, c, 76f * d, angle = atan2(n.y - c.y, n.x - c.x) * 180f / 3.14159f + 90f)
}

private fun DrawScope.snakeSprite(t: Float) {
    val d = density
    val head = Sprites.get("snake_head") ?: return
    val body = Sprites.get("snake_body") ?: return
    fun at(x: Float) = Offset(
        size.width * (0.5f + 0.40f * sin(x * 0.31f) + 0.08f * sin(x * 1.13f)),
        size.height * (0.5f + 0.39f * sin(x * 0.23f + 1.7f) + 0.07f * cos(x * 0.97f)),
    )
    val n = 52
    for (i in n downTo 1) {
        val p = at(t - i * 0.048f)
        val v = p - at(t - i * 0.048f - 0.02f)
        val len = v.getDistance().coerceAtLeast(0.001f)
        val wave = Offset(-v.y / len, v.x / len) * (sin(t * 7f - i * 0.45f) * 7f * d)
        sprite(body, p + wave, (30f - 22f * i / n) * d, angle = atan2(v.y, v.x) * 180f / 3.14159f - 90f)
    }
    val c = at(t)
    val v = c - at(t - 0.05f)
    // голова на картинке смотрит влево
    sprite(head, c, 54f * d, angle = atan2(v.y, v.x) * 180f / 3.14159f + 180f)
}
