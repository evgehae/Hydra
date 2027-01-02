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
        Choice("galaxy", "Космос с НЛО"), Choice("war", "Поле боя"), Choice("city", "Киберпанк-город"),
        Choice("ruins", "Апокалипсис"), Choice("frost", "Метель и узоры"), Choice("darknet", "Даркнет"),
        Choice("hell", "Адское пламя"), Choice("ocean", "Океан с акулой"), Choice("forest", "Волшебный лес"),
        Choice("steam", "Шестерёнки и пар"), Choice("petals", "Лепестки роз"), Choice("silk", "Шёлк"),
        Choice("candles", "Свечи"), Choice("sakura", "Сакура"), Choice("leaves", "Листопад"), Choice("bokeh", "Огни боке"),
        Choice("storm", "Гроза с молнией"), Choice("confetti", "Конфетти"), Choice("warp", "Гиперскорость"),
        Choice("aq_tropic", "Аквариум: тропики"), Choice("aq_sea", "Аквариум: море"), Choice("aq_hunt", "Аквариум: хищники"),
    )
    val creatures = listOf(Choice("none", "Никого"), Choice("snake", "Змея"), Choice("spider", "Паук"), Choice("both", "Змея и паук"),
        Choice("tanks", "Танки"), Choice("jets", "Истребители"), Choice("salvo", "Ракетные залпы"), Choice("ufos", "Летающие тарелки"),
        Choice("aliens", "Пришельцы"), Choice("asteroids", "Астероиды"), Choice("dragon", "Дракон"), Choice("bats", "Летучие мыши"),
        Choice("ghosts", "Призраки"), Choice("fish", "Стая рыб"), Choice("drones", "Дроны"), Choice("penguins", "Пингвины"),
        Choice("butterflies", "Бабочки"), Choice("fireflies", "Светлячки"), Choice("jellyfish", "Медузы"),
        Choice("phoenix", "Феникс"), Choice("hearts", "Сердца"),
        Choice("rats", "Крысы и мыши 3D"), Choice("roaches", "Тараканы 3D"), Choice("horror", "Демоны и ужасы 3D"))
    val edges = listOf(Choice("none", "Нет"), Choice("comet", "Бегущая полоска"), Choice("twins", "Две кометы"),
        Choice("rainbow", "Радуга по кругу"), Choice("breath", "Весь край светится"), Choice("sides", "Боковые волны"),
        Choice("fireflies", "Светлячки по краям"), Choice("garland", "Гирлянда"), Choice("runner", "Бегущие штрихи"),
        Choice("fire", "Огонь"), Choice("frost", "Иней"), Choice("wave", "Неоновые волны"), Choice("electric", "Молнии"),
        Choice("aurora", "Северное сияние"), Choice("hearts", "Сердечки"), Choice("bubbles", "Пузырьки"),
        Choice("corners", "Свет из углов"), Choice("equalizer", "Эквалайзер"))
    val edgeSizes = listOf(Choice("thin", "Тонкий"), Choice("mid", "Средний"), Choice("thick", "Широкий"))
    val eyes = listOf(
        Choice("none", "Без глаз"), Choice("evil", "Злые с ухмылкой"), Choice("cartoon", "Мультяшные"),
        Choice("cat", "Кошачьи"), Choice("cyclops", "Циклоп"), Choice("robot", "Робот"),
        Choice("alien", "Инопланетные"), Choice("scanner", "Сканер"), Choice("demon", "Демон с рогами"), Choice("frosty", "Ледяные"),
        Choice("sight", "Прицелы"), Choice("skull", "Череп"), Choice("owl", "Сова"), Choice("hypno", "Гипноз"),
    )
    val titles = listOf(
        Choice("classic", "Обычный"), Choice("fire", "Огонь переливается"), Choice("rainbow", "Радуга"),
        Choice("neon", "Неон пульсирует"), Choice("ice", "Лёд"), Choice("glitch", "Помехи"),
        Choice("cosmic", "Космическое свечение"), Choice("metal", "Армейский металл"), Choice("holo", "Голограмма"),
        Choice("burnt", "Обгоревшая"), Choice("terminal", "Терминал"),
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
        Choice("planet", "Планета со спутником"), Choice("radar", "Радар"), Choice("crystal", "Кристалл"), Choice("gear", "Шестерня"),
        Choice("tank", "Танк"), Choice("rocket", "Ракета"), Choice("saucer", "Тарелка"), Choice("fish", "Рыбка"), Choice("snowflake", "Снежинка"),
    )
    val shapes = listOf(Choice("sharp", "Прямые"), Choice("soft", "Мягкие"), Choice("round", "Круглые"), Choice("cut", "Срезанные"))
    val borders = listOf(Choice("none", "Без рамки"), Choice("accent", "Цветная"), Choice("neon", "Неоновая"), Choice("rainbow", "Бегущая радуга"))
    val transitions = listOf(Choice("none", "Без анимации"), Choice("fade", "Плавно"), Choice("slide", "Сдвиг"), Choice("zoom", "Увеличение"),
        Choice("warp", "Гиперпрыжок"), Choice("boot", "Загрузка системы"))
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
        "bg" to "Фон (верх)", "bg2" to "Фон (низ)", "fx" to "Снег и частицы", "eyes" to "Глаза", "snake" to "Змея и паук", "edge" to "Обвод экрана",
    )

    val presets = listOf(
        "galaxy" to "🚀 Космос", "war" to "🪖 Военный", "cyber" to "🌆 Киберпанк", "apocalypse" to "☄️ Апокалипсис",
        "frost" to "❄️ Лёд", "hacker" to "💻 Хакер", "demon" to "😈 Демон", "ocean" to "🦈 Океан",
        "forest" to "🌲 Волшебный лес", "steam" to "⚙️ Стимпанк", "newyear" to "🎄 Новый год", "halloween" to "🎃 Жуть",
        "passion" to "🌹 Страсть", "sakura" to "🌸 Сакура", "storm" to "⚡ Гроза", "neon" to "💜 Неон", "matrix" to "🟩 Матрица", "quiet" to "🌑 Тихий AMOLED", "default" to "↩ Как было",
    )
    // живые темы: часть суток -> название
    val dayParts = listOf("morning" to "Утро (6–11)", "day" to "День (11–18)", "evening" to "Вечер (18–23)", "night" to "Ночь (23–6)")
    var living by mutableStateOf(false)
    var parts by mutableStateOf(mapOf("morning" to "forest", "day" to "ocean", "evening" to "cyber", "night" to "galaxy"))
    private var lastPart = ""

    var background by mutableStateOf("black")
    var effect by mutableStateOf("none")
    var creature by mutableStateOf("none")
    var eye by mutableStateOf("none")
    var edge by mutableStateOf("none")
    var edgeSize by mutableStateOf("mid")
    // патч 174: выбранный руками обвод не сбрасывают наборы и «Авто» всей темы
    var edgeUser by mutableStateOf("")
    val shownEdge: String get() = edgeUser.ifEmpty { edge }
    var title by mutableStateOf("fire")
    var font by mutableStateOf("default")
    var toggle by mutableStateOf("classic")
    var shape by mutableStateOf("soft")
    var border by mutableStateOf("none")
    var transition by mutableStateOf("fade")
    var animate by mutableStateOf(true)
    // патч 149: кнопка ближе к центру — удобнее одной рукой
    var toggleLow by mutableStateOf(true)
    var hidden by mutableStateOf(setOf<String>())
    var order by mutableStateOf(settingsSections.map { it.first })
    var colors by mutableStateOf(mapOf<String, Int>())

    // палец на экране: за ним следят глаза
    // патч 160: вид спидометров и режим «Авто»
    var gauge by mutableStateOf(0)
    var auto by mutableStateOf(false)

    // патч 169: «Авто» у отдельных пунктов оформления
    var autoKeys by mutableStateOf(setOf<String>())
    var autoSec by mutableStateOf(60)

    fun toggleAuto(id: String) {
        autoKeys = if (id in autoKeys) autoKeys - id else autoKeys + id
        save()
    }

    private fun other(list: List<Choice>, now: String): String =
        list.map { it.code }.filter { it != "none" && it != "custom" && it != now }.randomOrNull() ?: now

    fun autoStep() {
        for (id in autoKeys) when (id) {
            "background" -> background = other(backgrounds, background)
            "effect" -> effect = other(effects, effect)
            "edge" -> edgeUser = other(edges, shownEdge)
            "edgeSize" -> edgeSize = other(edgeSizes, edgeSize)
            "creature" -> creature = other(creatures, creature)
            "eye" -> eye = other(eyes, eye)
            "title" -> title = other(titles, title)
            "toggle" -> toggle = other(toggles, toggle)
            "font" -> font = other(fonts, font)
            "shape" -> shape = other(shapes, shape)
            "border" -> border = other(borders, border)
            "transition" -> transition = other(transitions, transition)
        }
    }

    private fun after(list: List<Choice>, now: String, skip: Set<String> = emptySet()): String {
        val codes = list.map { it.code }.filter { it !in skip }
        return codes[(codes.indexOf(now) + 1) % codes.size]
    }

    fun nextEye() { eye = after(eyes, eye, setOf("none")); save() }
    fun nextTitle() { title = after(titles, title); save() }
    fun nextToggle() { toggle = after(toggles, toggle); save() }
    fun nextBackground() { background = after(backgrounds, background, setOf("custom")); save() }
    fun nextCreature() { creature = after(creatures, creature); save() }
    fun nextGauge() { gauge = (gauge + 1) % 6; save() }

    fun setAutoOn(on: Boolean) {
        auto = on
        if (on) living = false
        lastPart = ""
        save()
    }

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
        autoKeys = s("auto_keys", "").split(",").filter { it.isNotEmpty() }.toSet(); autoSec = p.getInt("auto_sec", 60)
        edge = s("edge", "none"); edgeSize = s("edge_size", "mid")
        edgeUser = s("edge_user", if (edge == "none") "" else edge)
        shape = s("shape", "soft"); border = s("border", "none"); transition = s("transition", "fade")
        animate = p.getBoolean("animate", true)
        toggleLow = p.getBoolean("toggle_low", true)
        hidden = s("hidden", "").split(',').filter { it.isNotEmpty() }.toSet()
        val all = settingsSections.map { it.first }
        val saved = s("order", "").split(',').filter { it in all }.distinct()
        order = saved + all.filter { it !in saved }
        living = p.getBoolean("living", false)
        auto = p.getBoolean("auto", false)
        gauge = p.getInt("gauge", 0)
        lastPart = s("last_part", "")
        parts = dayParts.associate { it.first to s("part_" + it.first, parts.getValue(it.first)) }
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
            .putString("edge", edge).putString("edge_user", edgeUser).putString("edge_size", edgeSize)
            .putBoolean("animate", animate).putString("hidden", hidden.joinToString(","))
            .putString("order", order.joinToString(","))
        for ((k, v) in colors) e.putInt("c_$k", v)
        e.putBoolean("toggle_low", toggleLow)
        e.putBoolean("living", living).putString("last_part", lastPart)
        e.putBoolean("auto", auto).putInt("gauge", gauge)
        e.putString("auto_keys", autoKeys.joinToString(",")).putInt("auto_sec", autoSec)
        for ((k, v) in parts) e.putString("part_$k", v)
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

    /** Случайное сочетание всего сразу. */
    fun random() {
        fun any(list: List<Choice>) = list.filter { it.code != "custom" }.random().code
        background = any(backgrounds); effect = any(effects); eye = any(eyes); title = any(titles); toggle = any(toggles)
        font = any(fonts); shape = any(shapes); border = any(borders); transition = any(transitions); edge = any(edges)
        creature = if (kotlin.random.Random.nextInt(4) == 0) any(creatures) else "none"
        val main = Color.hsv(kotlin.random.Random.nextFloat() * 359f, 0.8f, 0.9f)
        colors = mapOf("accent" to main.toArgb())
        animate = true
        save()
    }

    /** Живые темы: вызывается раз в минуту; меняет оформление только при смене части суток. */
    fun tick(hour: Int) {
        if (auto) {
            // новый набор каждый час, без настройки
            val key = "auto" + System.currentTimeMillis() / 3_600_000L
            if (key == lastPart) return
            lastPart = key
            preset(presets.map { it.first }.filter { it != "default" && it != "quiet" }.random())
            return
        }
        if (!living) return
        val now = when (hour) { in 6..10 -> "morning"; in 11..17 -> "day"; in 18..22 -> "evening"; else -> "night" }
        if (now == lastPart) return
        lastPart = now
        preset(parts.getValue(now))
    }

    fun setLivingOn(on: Boolean) {
        living = on
        if (on) auto = false
        lastPart = ""
        save()
    }

    fun setPart(part: String, theme: String) {
        parts = parts + (part to theme)
        lastPart = ""
        save()
    }

    /** Готовые наборы: одним нажатием. */
    fun preset(code: String) {
        colors = mapOf(); edge = "none"; background = "black"; effect = "none"; creature = "none"; eye = "none"; title = "fire"
        font = "default"; toggle = "classic"; shape = "soft"; border = "none"; transition = "fade"; animate = true
        fun c(vararg p: Pair<String, Long>) { colors = p.associate { it.first to Color(it.second).toArgb() } }
        when (code) {
            "passion" -> { background = "custom"; effect = "silk"; creature = "hearts"; title = "neon"; font = "Lobster-Regular"; toggle = "neon"; shape = "round"; border = "neon"; edge = "breath"; c("bg" to 0xFF3D0614, "bg2" to 0xFF0A0004, "accent" to 0xFFE0243F, "edge" to 0xFFD1123A) }
            "sakura" -> { background = "custom"; effect = "sakura"; creature = "butterflies"; title = "neon"; font = "Pacifico-Regular"; shape = "round"; edge = "aurora"; c("bg" to 0xFF3A1830, "bg2" to 0xFF0E050C, "accent" to 0xFFFF7FAE, "title" to 0xFFFF9CC2) }
            "storm" -> { background = "graphite"; effect = "storm"; title = "ice"; shape = "cut"; border = "accent"; edge = "electric"; c("accent" to 0xFF5AA9FF) }
            "newyear" -> { edge = "garland"; background = "blue"; effect = "snow"; title = "ice"; toggle = "star"; border = "neon"; c("accent" to 0xFFD93A3A, "on" to 0xFF1F9D55) }
            "halloween" -> { background = "toxic"; effect = "sparks"; creature = "both"; eye = "evil"; font = "RubikWetPaint-Regular"; toggle = "eye"; border = "neon"; c("accent" to 0xFF57E32C, "eyes" to 0xFF8CFF2E, "snake" to 0xFF3FBF3F) }
            "neon" -> { background = "violet"; effect = "stars"; title = "neon"; toggle = "neon"; border = "rainbow"; transition = "zoom"; c("accent" to 0xFFFF2EC4) }
            "matrix" -> { effect = "matrix"; title = "glitch"; font = "mono"; shape = "sharp"; border = "accent"; toggle = "square"; c("accent" to 0xFF22C55E, "text" to 0xFFB9FFC9, "title" to 0xFF39FF6A) }
            "quiet" -> { title = "classic"; animate = false; transition = "none" }
            "galaxy" -> { effect = "galaxy"; eye = "cyclops"; title = "cosmic"; toggle = "planet"; border = "neon"; transition = "warp"; c("accent" to 0xFF7C5CFF, "eyes" to 0xFF6FFFB0); creature = "ufos"; eye = "alien"; toggle = "saucer" }
            "war" -> { background = "custom"; effect = "war"; eye = "robot"; title = "metal"; font = "RussoOne-Regular"; toggle = "radar"; shape = "cut"; border = "accent"; transition = "boot"; c("bg" to 0xFF2C3320, "bg2" to 0xFF0C0F08, "accent" to 0xFF8FA83A, "eyes" to 0xFFFF2B2B); creature = "salvo"; eye = "sight"; toggle = "tank" }
            "cyber" -> { background = "violet"; effect = "city"; eye = "robot"; title = "holo"; toggle = "neon"; shape = "cut"; border = "rainbow"; transition = "warp"; c("accent" to 0xFF00D8FF, "eyes" to 0xFF00F0FF); creature = "drones"; eye = "scanner" }
            "apocalypse" -> { background = "blood"; effect = "ruins"; eye = "evil"; title = "burnt"; font = "RubikWetPaint-Regular"; toggle = "power"; border = "accent"; c("accent" to 0xFFE8661A, "eyes" to 0xFFFF3B1F); creature = "jets"; eye = "skull" }
            "frost" -> { background = "custom"; effect = "frost"; eye = "cat"; title = "ice"; toggle = "crystal"; shape = "cut"; border = "neon"; c("bg" to 0xFF1C4A66, "bg2" to 0xFF04121C, "accent" to 0xFF4FC3FF, "eyes" to 0xFF9FE8FF); creature = "penguins"; eye = "frosty"; toggle = "snowflake" }
            "hacker" -> { effect = "darknet"; eye = "robot"; title = "terminal"; font = "mono"; toggle = "square"; shape = "sharp"; border = "accent"; transition = "boot"; c("accent" to 0xFF1FBF52, "text" to 0xFFB9FFC9, "eyes" to 0xFF39FF6A) }
            "demon" -> { background = "blood"; effect = "hell"; eye = "evil"; title = "fire"; toggle = "eye"; creature = "snake"; border = "neon"; c("accent" to 0xFFFF3B12, "eyes" to 0xFFFFB01F, "snake" to 0xFF8A1208); creature = "dragon"; eye = "demon" }
            "ocean" -> { background = "ocean"; effect = "ocean"; eye = "cartoon"; title = "ice"; toggle = "orbit"; shape = "round"; c("accent" to 0xFF12A8C8); creature = "fish"; toggle = "fish" }
            "forest" -> { background = "toxic"; effect = "forest"; eye = "cat"; title = "neon"; font = "Neucha"; toggle = "ring"; shape = "round"; c("accent" to 0xFF5DBB46, "title" to 0xFFC8FF5A); creature = "bats"; eye = "owl" }
            "steam" -> { background = "custom"; effect = "steam"; title = "metal"; font = "RussoOne-Regular"; toggle = "gear"; border = "accent"; c("bg" to 0xFF3A2414, "bg2" to 0xFF0E0804, "accent" to 0xFFC2803A); eye = "hypno" }
        }
        save()
    }
}
