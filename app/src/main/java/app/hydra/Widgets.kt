package app.hydra

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.net.VpnService
import android.os.Build
import android.widget.RemoteViews
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/** Патч 154: шесть виджетов и общий их вид. Картинка виджета рисуется целиком, поэтому прозрачность и формы любые. */
object Widgets {
    const val BUTTON = 0
    const val POWER = 1
    const val STATUS = 2
    const val PANEL = 3
    const val TRAFFIC = 4
    const val EYES = 5

    val names = listOf("Кнопка", "Круглая кнопка", "Строка статуса", "Пульт из трёх кнопок", "Трафик", "Глаза")
    private val classes: List<Class<*>> = listOf(
        WarpWidget::class.java, WidgetPower::class.java, WidgetStatus::class.java,
        WidgetPanel::class.java, WidgetTraffic::class.java, WidgetEyes::class.java,
    )
    val colorModes = listOf("state" to "По состоянию", "accent" to "Цвет темы", "black" to "Чёрный", "glass" to "Стекло")
    val shapeModes = listOf("round" to "Круглые углы", "soft" to "Мягкие", "sharp" to "Прямые")

    private fun sp(ctx: Context) = ctx.getSharedPreferences("widget", Context.MODE_PRIVATE)
    fun alpha(ctx: Context) = sp(ctx).getInt("alpha", 88)
    fun color(ctx: Context) = sp(ctx).getString("color", "state") ?: "state"
    fun shape(ctx: Context) = sp(ctx).getString("shape", "round") ?: "round"
    fun border(ctx: Context) = sp(ctx).getBoolean("border", false)
    fun showColo(ctx: Context) = sp(ctx).getBoolean("colo", true)
    fun set(ctx: Context, key: String, v: Any) {
        val e = sp(ctx).edit()
        when (v) {
            is Int -> e.putInt(key, v)
            is Boolean -> e.putBoolean(key, v)
            else -> e.putString(key, v.toString())
        }
        e.apply()
        updateAll(ctx)
    }

    private fun accent(ctx: Context): Int =
        ctx.getSharedPreferences("look", Context.MODE_PRIVATE).getInt("c_accent", 0xFF2F6BFF.toInt())

    fun render(ctx: Context, kind: Int): Bitmap {
        val w = when (kind) { POWER, TRAFFIC, EYES -> 300; BUTTON -> 360; else -> 640 }
        val h = when (kind) { POWER, TRAFFIC, EYES -> 300; BUTTON -> 180; STATUS -> 160; else -> 220 }
        val prefs = Prefs(ctx)
        val want = prefs.wantConnected
        val up = want && (prefs.lastVpnState == "up" || prefs.lastVpnState == "connected")
        val stateColor = if (!want) 0xFF444A52.toInt() else if (up) 0xFF1F8A4C.toInt() else 0xFFC98A12.toInt()
        val bg = when (color(ctx)) {
            "accent" -> accent(ctx)
            "black" -> 0xFF000000.toInt()
            "glass" -> 0xFFB9D6FF.toInt()
            else -> stateColor
        }
        val a = if (color(ctx) == "glass") alpha(ctx) / 3 else alpha(ctx)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bitmap)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val radius = when (shape(ctx)) { "sharp" -> 4f; "soft" -> 28f; else -> 70f }
        val box = RectF(4f, 4f, w - 4f, h - 4f)
        p.color = (bg and 0x00FFFFFF) or ((a.coerceIn(0, 100) * 255 / 100) shl 24)
        if (kind == POWER) c.drawCircle(w / 2f, h / 2f, w / 2f - 6f, p) else c.drawRoundRect(box, radius, radius, p)
        if (border(ctx)) {
            p.style = Paint.Style.STROKE
            p.strokeWidth = 6f
            p.color = accent(ctx)
            if (kind == POWER) c.drawCircle(w / 2f, h / 2f, w / 2f - 6f, p) else c.drawRoundRect(box, radius, radius, p)
            p.style = Paint.Style.FILL
        }
        fun text(s: String, x: Float, y: Float, size: Float, color: Int = -1, bold: Boolean = true) {
            p.color = color
            p.textSize = size
            p.textAlign = Paint.Align.CENTER
            p.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            p.setShadowLayer(4f, 0f, 2f, 0xAA000000.toInt())
            c.drawText(s, x, y, p)
            p.clearShadowLayer()
        }
        val state = if (!want) "ВЫКЛ" else if (up) "ВКЛ" else "…"
        val colo = if (up && showColo(ctx)) prefs.lastColo else ""
        when (kind) {
            BUTTON -> {
                text("WARP", w / 2f, 75f, 54f)
                text(if (colo.isEmpty()) state else "$state · $colo", w / 2f, 135f, 40f, bold = false)
            }
            POWER -> {
                p.style = Paint.Style.STROKE
                p.strokeWidth = 18f
                p.strokeCap = Paint.Cap.ROUND
                p.color = if (up) 0xFF7CFFB0.toInt() else -1
                c.drawArc(RectF(95f, 62f, 205f, 172f), -60f, 300f, false, p)
                c.drawLine(150f, 45f, 150f, 108f, p)
                p.style = Paint.Style.FILL
                text(state, 150f, 232f, 46f)
            }
            STATUS -> {
                p.color = if (up) 0xFF5CFF8F.toInt() else if (want) 0xFFFFC23F.toInt() else 0xFF9AA0A6.toInt()
                c.drawCircle(70f, h / 2f, 24f, p)
                text(if (!want) "Выключено" else if (up) "Подключено" else "Подключаюсь…", w / 2f + 30f, 72f, 46f)
                text(if (colo.isEmpty()) "WARP CLAUDE" else "WARP CLAUDE · $colo", w / 2f + 30f, 122f, 32f, bold = false)
            }
            PANEL -> {
                val third = w / 3f
                text(state, third * 0.5f, 105f, 52f)
                text("вкл / выкл", third * 0.5f, 165f, 28f, bold = false)
                text("↻", third * 1.5f, 110f, 80f)
                text("переподключить", third * 1.5f, 165f, 26f, bold = false)
                text(colo.ifEmpty { "☰" }, third * 2.5f, 105f, 52f)
                text("открыть", third * 2.5f, 165f, 28f, bold = false)
                p.color = 0x55FFFFFF
                c.drawRect(third - 2f, 40f, third + 2f, h - 40f, p)
                c.drawRect(third * 2 - 2f, 40f, third * 2 + 2f, h - 40f, p)
            }
            TRAFFIC -> {
                val (today, week) = TrafficLog.totals(ctx)
                text("Сегодня", 150f, 62f, 32f, bold = false)
                text(TrafficLog.size(today), 150f, 128f, 52f)
                text("7 дней", 150f, 192f, 32f, bold = false)
                text(TrafficLog.size(week), 150f, 250f, 44f)
            }
            else -> {
                val eye = if (up) 0xFF9CFF2E.toInt() else if (want) 0xFFFFC23F.toInt() else 0xFF7A8088.toInt()
                val open = if (up) 1f else if (want) 0.5f else 0.12f
                for (k in listOf(-1f, 1f)) {
                    val outer = 150f + k * 130f
                    val inner = 150f + k * 22f
                    val mid = 150f + k * 74f
                    val path = Path()
                    path.moveTo(outer, 80f)
                    path.quadTo(mid, 135f - 80f * open, inner, 140f)
                    path.quadTo(mid, 135f + 70f * open, outer, 80f)
                    path.close()
                    p.color = eye
                    c.drawPath(path, p)
                    p.color = 0xFF000000.toInt()
                    c.drawOval(RectF(mid - 7f, 130f - 28f * open, mid + 7f, 130f + 28f * open), p)
                }
                if (up) {
                    val teeth = Path()
                    teeth.moveTo(55f, 190f)
                    for (i in 1..12) teeth.lineTo(55f + i * 190f / 12f, 190f + (if (i % 2 == 1) 26f else 6f))
                    teeth.quadTo(150f, 270f, 55f, 190f)
                    teeth.close()
                    p.color = -1
                    c.drawPath(teeth, p)
                } else text(state, 150f, 240f, 46f)
            }
        }
        return bitmap
    }

    private fun action(ctx: Context, name: String, code: Int): PendingIntent = PendingIntent.getBroadcast(
        ctx, code, Intent(ctx, WarpWidget::class.java).setAction(name),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun open(ctx: Context): PendingIntent = PendingIntent.getActivity(
        ctx, 9, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    fun updateAll(ctx: Context) {
        val manager = AppWidgetManager.getInstance(ctx) ?: return
        for ((kind, cls) in classes.withIndex()) {
            try {
                val ids = manager.getAppWidgetIds(ComponentName(ctx, cls))
                if (ids.isEmpty()) continue
                val views = RemoteViews(ctx.packageName, R.layout.widget)
                views.setImageViewBitmap(R.id.widget_img, render(ctx, kind))
                val toggle = action(ctx, WarpWidget.TOGGLE, 1)
                val zones = when (kind) {
                    PANEL -> listOf(toggle, action(ctx, WarpWidget.RECONNECT, 2), open(ctx))
                    TRAFFIC -> listOf(open(ctx), open(ctx), open(ctx))
                    else -> listOf(toggle, toggle, toggle)
                }
                views.setOnClickPendingIntent(R.id.widget_z1, zones[0])
                views.setOnClickPendingIntent(R.id.widget_z2, zones[1])
                views.setOnClickPendingIntent(R.id.widget_z3, zones[2])
                manager.updateAppWidget(ids, views)
            } catch (_: Throwable) {
            }
        }
    }

    /** Кладёт виджет на рабочий стол одним нажатием, если лончер это умеет. */
    fun pin(ctx: Context, kind: Int) {
        val ok = Build.VERSION.SDK_INT >= 26 && try {
            AppWidgetManager.getInstance(ctx).requestPinAppWidget(ComponentName(ctx, classes[kind]), null, null)
        } catch (t: Throwable) {
            false
        }
        if (!ok) Toast.makeText(ctx, "Добавь вручную: долгое нажатие на рабочем столе → Виджеты", Toast.LENGTH_LONG).show()
    }
}

open class WarpWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        Widgets.updateAll(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action != TOGGLE && intent.action != RECONNECT) return
        try {
            if (VpnService.prepare(context) != null) {
                // разрешения на VPN ещё нет: его даёт только окно приложения
                context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            }
            val prefs = Prefs(context)
            val s = Intent(context, HydraVpnService::class.java).putExtra("src", "виджет")
            if (intent.action == RECONNECT && prefs.wantConnected) {
                s.action = HydraVpnService.ACTION_RESET
                s.putExtra("level", "soft")
            } else {
                val want = !prefs.wantConnected
                prefs.wantConnected = want
                s.action = if (want) HydraVpnService.ACTION_START else HydraVpnService.ACTION_STOP
            }
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(s) else context.startService(s)
            Widgets.updateAll(context)
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val TOGGLE = "app.hydra.widget.TOGGLE"
        const val RECONNECT = "app.hydra.widget.RECONNECT"

        fun update(ctx: Context) = Widgets.updateAll(ctx)
    }
}

class WidgetPower : WarpWidget()
class WidgetStatus : WarpWidget()
class WidgetPanel : WarpWidget()
class WidgetTraffic : WarpWidget()
class WidgetEyes : WarpWidget()

@Composable
fun WidgetSettings() {
    val ctx = LocalContext.current
    var version by remember { mutableStateOf(0) }
    var dlg by remember { mutableStateOf("") }
    var alpha by remember { mutableStateOf(Widgets.alpha(ctx).toFloat()) }
    fun put(key: String, v: Any) {
        Widgets.set(ctx, key, v)
        version++
    }
    SectionLabel("Виджеты на рабочий стол")
    Column(Modifier.padding(horizontal = 16.dp)) {
        Text("Прозрачность фона: ${100 - alpha.toInt()}%")
        Slider(value = alpha, onValueChange = { alpha = it }, valueRange = 0f..100f, onValueChangeFinished = { put("alpha", alpha.toInt()) })
    }
    // version перечитывает выбранное после изменения
    SettingRow("Цвет виджетов", value = remember(version) { Widgets.colorModes.firstOrNull { it.first == Widgets.color(ctx) }?.second }, onClick = { dlg = "color" })
    SettingRow("Углы виджетов", value = remember(version) { Widgets.shapeModes.firstOrNull { it.first == Widgets.shape(ctx) }?.second }, onClick = { dlg = "shape" })
    SettingSwitchRow("Рамка цвета темы", checked = remember(version) { Widgets.border(ctx) }, onChange = { put("border", it) })
    SettingSwitchRow("Показывать дата-центр", checked = remember(version) { Widgets.showColo(ctx) }, onChange = { put("colo", it) })
    Widgets.names.forEachIndexed { kind, name ->
        val preview = remember(version, kind) { try { Widgets.render(ctx, kind).asImageBitmap() } catch (t: Throwable) { null } }
        Column(Modifier.fillMaxWidth().padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            if (preview != null) Image(preview, contentDescription = name, modifier = Modifier.height(90.dp))
            androidx.compose.material3.TextButton(onClick = { Widgets.pin(ctx, kind) }) { Text("Добавить: $name") }
        }
    }
    if (dlg.isNotEmpty()) {
        val list = if (dlg == "color") Widgets.colorModes else Widgets.shapeModes
        ChoiceDialog(
            title = if (dlg == "color") "Цвет" else "Углы",
            options = list,
            selected = if (dlg == "color") Widgets.color(ctx) else Widgets.shape(ctx),
            onPick = { put(dlg, it); dlg = "" },
            onDismiss = { dlg = "" },
        )
    }
}
