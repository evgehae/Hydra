package app.hydra

import android.content.Context
import android.graphics.Typeface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontFamily

/** Патч 136/138: всё оформление в одном месте. Меняется сразу, хранится отдельно от настроек VPN. */
object Look {
    class Choice(val code: String, val label: String)

    val accents = listOf(
        "blue" to Color(0xFF2F6BFF), "cyan" to Color(0xFF0FA3C8), "violet" to Color(0xFF8B5CF6),
        "pink" to Color(0xFFE0479E), "green" to Color(0xFF2E9E5B), "orange" to Color(0xFFE87B1E), "red" to Color(0xFFD93A3A),
    )
    val backgrounds = listOf(
        Choice("black", "AMOLED чёрный"), Choice("blue", "Синий, как на Windows"), Choice("violet", "Фиолетовый"),
        Choice("graphite", "Графит"), Choice("blood", "Кровавый"), Choice("toxic", "Ядовитый лес"),
        Choice("ocean", "Океан"), Choice("sunset", "Закат"), Choice("custom", "Свой цвет"),
    )
    val effects = listOf(
        Choice("none", "Нет"), Choice("snow", "Снегопад"), Choice("stars", "Звёзды"), Choice("fireworks", "Салют"),
        Choice("sparks", "Искры снизу"), Choice("bubbles", "Пузыри"), Choice("rain", "Дождь"),
        Choice("matrix", "Матрица"), Choice("aurora", "Северное сияние"),
    )
    val creatures = listOf(Choice("none", "Никого"), Choice("snake", "Змея"), Choice("spider", "Паук"), Choice("both", "Змея и паук"))
    val eyes = listOf(
        Choice("none", "Без глаз"), Choice("evil", "Злые с ухмылкой"), Choice("cartoon", "Мультяшные"),
        Choice("cat", "Кошачьи"), Choice("cyclops", "Циклоп"), Choice("robot", "Робот"),
    )
    val titles = listOf(
        Choice("classic", "Обычный"), Choice("fire", "Огонь переливается"), Choice("rainbow", "Радуга"),
        Choice("neon", "Неон пульсирует"), Choice("ice", "Лёд"), Choice("glitch", "Помехи"),
    )
    val fonts = listOf(
        Choice("default", "Обычный"), Choice("serif", "С засечками"), Choice("mono", "Моноширинный"),
        Choice("cursive", "Рукописный"), Choice("condensed", "Узкий"), Choice("light", "Тонкий"), Choice("black", "Жирный"),
        Choice("casual", "Небрежный"), Choice("smallcaps", "Капителью"),
        Choice("RussoOne-Regular", "Russo One"), Choice("Lobster-Regular", "Lobster"), Choice("Pacifico-Regular", "Pacifico"),
        Choice("Neucha", "От руки"), Choice("PressStart2P-Regular", "8 бит"),
        Choice("RubikGlitch-Regular", "Глитч"), Choice("RubikWetPaint-Regular", "Потёки краски"),
    )
    val toggles = listOf(
        Choice("classic", "Ползунок"), Choice("square", "Квадратный"), Choice("power", "Круглая кнопка"),
        Choice("ring", "Кнопка с вращением"), Choice("orbit", "Орбита"), Choice("star", "Крутящаяся звезда"),
        Choice("neon", "Неоновый"), Choice("eye", "Глаз открывается"),
    )
    val shapes = listOf(Choice("sharp", "Прямые"), Choice("soft", "Мягкие"), Choice("round", "Круглые"), Choice("cut", "Срезанные"))
    val borders = listOf(Choice("none", "Без рамки"), Choice("accent", "Цветная"), Choice("neon", "Неоновая"), Choice("rainbow", "Бегущая радуга"))
    val transitions = listOf(Choice("none", "Без анимации"), Choice("fade", "Плавно"), Choice("slide", "Сдвиг"), Choice("zoom", "Увеличение"))
    val blocks = listOf(
        "meters" to "Скорость и качество", "colo" to "Дата-центр и пинг", "switch" to "Кнопка «Сменить конфиг»",
        "services" to "Статус Telegram и YouTube", "ai" to "Карточка обхода ИИ",
    )
    val settingsSections = listOf(
        "apps" to "Приложения и сайты", "conn" to "Подключение", "colo" to "Серверы (дата-центры)",
        "work" to "Работа в фоне", "expert" to "Для опытных", "notif" to "Уведомления",
        "backup" to "Бэкап и тест", "other" to "Прочее",
    )
    // свои цвета: ключ -> название; пока не выбран, берётся цвет темы
    val colorKeys = listOf(
        "accent" to "Основной цвет", "on" to "Ползунок включён", "thumb" to "Кружок ползунка",
        "title" to "Надпись WARP", "subtitle" to "Надпись CLAUDE", "text" to "Текст", "card" to "Окошки и строки",
        "bg" to "Фон (верх)", "bg2" to "Фон (низ)", "fx" to "Снег и частицы", "eyes" to "Глаза", "snake" to "Змея и паук",
    )

    var background by mutableStateOf("black")
    var effect by mutableStateOf("none")
    var creature by mutableStateOf("none")
    var eye by mutableStateOf("none")
    var title by mutableStateOf("fire")
    var font by mutableStateOf("default")
    var toggle by mutableStateOf("classic")
    var shape by mutableStateOf("soft")
    var border by mutableStateOf("none")
    var transition by mutableStateOf("fade")
    var animate by mutableStateOf(true)
    var hidden by mutableStateOf(setOf<String>())
    var order by mutableStateOf(settingsSections.map { it.first })
    var colors by mutableStateOf(mapOf<String, Int>())

    // палец на экране: за ним следят глаза
    var touch by mutableStateOf(Offset.Zero)
    var touchAt = 0L

    private var app: Context? = null
    private val families = HashMap<String, FontFamily>()

    private fun sp(ctx: Context) = ctx.getSharedPreferences("look", Context.MODE_PRIVATE)

    fun load(ctx: Context) {
        app = ctx.applicationContext
        val p = sp(ctx)
        fun s(k: String, d: String) = p.getString(k, d) ?: d
        background = s("background", "black"); effect = s("effect", "none"); creature = s("creature", "none")
        eye = s("eye", "none"); title = s("title", "fire"); font = s("font", "default"); toggle = s("toggle", "classic")
        shape = s("shape", "soft"); border = s("border", "none"); transition = s("transition", "fade")
        animate = p.getBoolean("animate", true)
        hidden = s("hidden", "").split(',').filter { it.isNotEmpty() }.toSet()
        val all = settingsSections.map { it.first }
        val saved = s("order", "").split(',').filter { it in all }.distinct()
        order = saved + all.filter { it !in saved }
        val map = HashMap<String, Int>()
        for ((key, _) in colorKeys) if (p.contains("c_$key")) map[key] = p.getInt("c_$key", 0)
        // патч 136 хранил цвет кодом
        if ("accent" !in map) accents.firstOrNull { it.first == p.getString("accent", "") }?.let { map["accent"] = it.second.toArgb() }
        colors = map
    }

    fun save() {
        val ctx = app ?: return
        val e = sp(ctx).edit().clear()
            .putString("background", background).putString("effect", effect).putString("creature", creature)
            .putString("eye", eye).putString("title", title).putString("font", font).putString("toggle", toggle)
            .putString("shape", shape).putString("border", border).putString("transition", transition)
            .putBoolean("animate", animate).putString("hidden", hidden.joinToString(","))
            .putString("order", order.joinToString(","))
        for ((k, v) in colors) e.putInt("c_$k", v)
        e.apply()
    }

    fun shows(block: String) = block !in hidden

    fun color(key: String, fallback: Color): Color = colors[key]?.let { Color(it) } ?: fallback

    fun setColor(key: String, value: Color?) {
        colors = if (value == null) colors - key else colors + (key to value.toArgb())
        save()
    }

    fun move(id: String, up: Boolean) {
        val list = order.toMutableList()
        val i = list.indexOf(id)
        val j = if (up) i - 1 else i + 1
        if (i < 0 || j < 0 || j >= list.size) return
        list[i] = list[j]; list[j] = id
        order = list
        save()
    }

    val accentColor: Color get() = color("accent", Color(0xFF2F6BFF))

    fun familyOf(code: String): FontFamily = families.getOrPut(code) {
        fun sys(name: String) = FontFamily(Typeface.create(name, Typeface.NORMAL))
        when (code) {
            "default" -> FontFamily.Default
            "serif" -> FontFamily.Serif
            "mono" -> FontFamily.Monospace
            "cursive" -> FontFamily.Cursive
            "condensed" -> sys("sans-serif-condensed")
            "light" -> sys("sans-serif-light")
            "black" -> sys("sans-serif-black")
            "casual" -> sys("casual")
            "smallcaps" -> sys("sans-serif-smallcaps")
            else -> try {
                FontFamily(Typeface.createFromAsset(app!!.assets, "fonts/$code.ttf"))
            } catch (t: Throwable) {
                FontFamily.Default
            }
        }
    }

    val family: FontFamily get() = familyOf(font)

    private fun gradient(a: Long, b: Long): Pair<Color, Color> = Color(a) to Color(b)

    val brush: Brush get() {
        val (top, bottom) = when (background) {
            "blue" -> gradient(0xFF12305C, 0xFF050D1C)
            "violet" -> gradient(0xFF2A1650, 0xFF07040F)
            "graphite" -> gradient(0xFF22262B, 0xFF101214)
            "blood" -> gradient(0xFF4A0A0E, 0xFF080000)
            "toxic" -> gradient(0xFF0E3B1C, 0xFF010704)
            "ocean" -> gradient(0xFF06454F, 0xFF021016)
            "sunset" -> gradient(0xFF5A2250, 0xFF2A0F08)
            "custom" -> color("bg", Color(0xFF12305C)) to color("bg2", Color.Black)
            else -> Color.Black to Color.Black
        }
        return Brush.verticalGradient(listOf(top, bottom))
    }

    /** Готовые наборы: одним нажатием. */
    fun preset(code: String) {
        colors = mapOf(); background = "black"; effect = "none"; creature = "none"; eye = "none"; title = "fire"
        font = "default"; toggle = "classic"; shape = "soft"; border = "none"; transition = "fade"; animate = true
        fun c(vararg p: Pair<String, Long>) { colors = p.associate { it.first to Color(it.second).toArgb() } }
        when (code) {
            "newyear" -> { background = "blue"; effect = "snow"; title = "ice"; toggle = "star"; border = "neon"; c("accent" to 0xFFD93A3A, "on" to 0xFF1F9D55) }
            "halloween" -> { background = "toxic"; effect = "sparks"; creature = "both"; eye = "evil"; font = "RubikWetPaint-Regular"; toggle = "eye"; border = "neon"; c("accent" to 0xFF57E32C, "eyes" to 0xFF8CFF2E, "snake" to 0xFF3FBF3F) }
            "neon" -> { background = "violet"; effect = "stars"; title = "neon"; toggle = "neon"; border = "rainbow"; transition = "zoom"; c("accent" to 0xFFFF2EC4) }
            "matrix" -> { effect = "matrix"; title = "glitch"; font = "mono"; shape = "sharp"; border = "accent"; toggle = "square"; c("accent" to 0xFF22C55E, "text" to 0xFFB9FFC9, "title" to 0xFF39FF6A) }
            "quiet" -> { title = "classic"; animate = false; transition = "none" }
        }
        save()
    }
}
