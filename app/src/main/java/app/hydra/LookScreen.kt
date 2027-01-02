package app.hydra

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Форма окошек по выбору. */
fun lookShape(): Shape = when (Look.shape) {
    "sharp" -> RoundedCornerShape(2.dp)
    "round" -> RoundedCornerShape(28.dp)
    "cut" -> CutCornerShape(14.dp)
    else -> RoundedCornerShape(12.dp)
}

/** Рамка окошек по выбору; бегущая радуга крутится сама. */
@Composable
fun lookBorder(): BorderStroke? {
    val kind = Look.border
    return when (kind) {
        "accent" -> BorderStroke(1.5.dp, Look.accentColor)
        "neon" -> BorderStroke(2.5.dp, Brush.linearGradient(listOf(Look.accentColor, Color.White, Look.accentColor)))
        "rainbow" -> {
            val t = animSeconds().value
            BorderStroke(
                2.dp,
                Brush.linearGradient(
                    List(7) { Color.hsv((it * 60f) % 360f, 0.85f, 1f) },
                    Offset(t * 260f, 0f), Offset(t * 260f + 600f, 300f), androidx.compose.ui.graphics.TileMode.Repeated,
                )
            )
        }
        else -> null
    }
}

@Composable
fun LookScreen(onBack: () -> Unit) {
    var dlg by remember { mutableStateOf("") }
    var colorKey by remember { mutableStateOf("") }
    var dayPart by remember { mutableStateOf("") }

    class Pick(val id: String, val name: String, val list: List<Look.Choice>, val value: () -> String, val set: (String) -> Unit)
    val picks = listOf(
        Pick("background", "Фон", Look.backgrounds, { Look.background }, { Look.background = it }),
        Pick("effect", "Эффект на фоне", Look.effects, { Look.effect }, { Look.effect = it }),
        Pick("edge", "Обвод экрана", Look.edges, { Look.shownEdge }, { Look.edgeUser = it }),
        Pick("edgeSize", "Ширина обвода", Look.edgeSizes, { Look.edgeSize }, { Look.edgeSize = it }),
        Pick("creature", "Кто ползает", Look.creatures, { Look.creature }, { Look.creature = it }),
        Pick("eye", "Глаза на главном", Look.eyes, { Look.eye }, { Look.eye = it }),
        Pick("title", "Надпись WARP", Look.titles, { Look.title }, { Look.title = it }),
        Pick("toggle", "Ползунок", Look.toggles, { Look.toggle }, { Look.toggle = it }),
        Pick("font", "Шрифт", Look.fonts, { Look.font }, { Look.font = it }),
        Pick("shape", "Углы окошек", Look.shapes, { Look.shape }, { Look.shape = it }),
        Pick("border", "Рамка окошек", Look.borders, { Look.border }, { Look.border = it }),
        Pick("transition", "Переходы между экранами", Look.transitions, { Look.transition }, { Look.transition = it }),
    )

    SubPage("Оформление", onBack = onBack) {
        SectionLabel("Готовые наборы")
        SettingRow("🎲 Случайная тема", subtitle = "Жми, пока не понравится", onClick = { Look.random() })
        var all by remember { mutableStateOf(false) }
        SettingRow(if (all) "Свернуть наборы ▲" else "Все наборы (${Look.presets.size}) ▼", onClick = { all = !all })
        if (all) Look.presets.forEach { (code, name) -> SettingRow(name, onClick = { Look.preset(code) }) }

        SectionLabel("Живые темы по времени суток")
        SettingSwitchRow("Авто", subtitle = "Тема меняется сама: каждый час новый набор", checked = Look.auto, onChange = { Look.setAutoOn(it) })
        SettingSwitchRow("Менять тему самой", subtitle = "Утром, днём, вечером и ночью — свой набор", checked = Look.living, onChange = { Look.setLivingOn(it) })
        if (Look.living) Look.dayParts.forEach { (part, name) ->
            SettingRow(name, value = Look.presets.firstOrNull { it.first == Look.parts[part] }?.second, onClick = { dayPart = part })
        }

        SectionLabel("Проверь ползунок")
        var demo by remember { mutableStateOf(true) }
        Box(Modifier.fillMaxWidth().padding(8.dp), contentAlignment = Alignment.Center) {
            BigToggle(on = demo, busy = false, onClick = { demo = !demo })
        }

        SectionLabel("Конструктор: смешивай как хочешь")
        SettingSwitchRow("Кнопка включения ниже", subtitle = "Ближе к центру, удобно одной рукой", checked = Look.toggleLow, onChange = { Look.toggleLow = it; Look.save() })
        SettingSwitchRow("Анимации", subtitle = "Выключи, чтобы беречь батарею", checked = Look.animate, onChange = { Look.animate = it; Look.save() })
        picks.forEach { p ->
            SettingRow(p.name, value = (if (p.id in Look.autoKeys) "🔁 " else "") + (p.list.firstOrNull { it.code == p.value() }?.label ?: ""), onClick = { dlg = p.id })
        }

        SettingRow(
            "🔁 Как часто меняет «Авто»",
            value = if (Look.autoSec < 60) "${Look.autoSec} сек" else "${Look.autoSec / 60} мин",
            onClick = {
                Look.autoSec = when (Look.autoSec) { 15 -> 30; 30 -> 60; 60 -> 300; else -> 15 }
                Look.save()
            },
        )

        SectionLabel("Цвета")
        Look.colorKeys.forEach { (key, name) ->
            Row(
                Modifier.fillMaxWidth().clickable { colorKey = key }.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(name, modifier = Modifier.weight(1f))
                val chosen = Look.colors[key]
                if (chosen == null) Text("как в теме", color = MaterialTheme.colorScheme.onSurfaceVariant)
                else Box(Modifier.size(28.dp).clip(CircleShape).background(Color(chosen)).border(1.dp, Color.White, CircleShape))
            }
        }

        WidgetSettings()

        SectionLabel("Что показывать на главном")
        Look.blocks.forEach { (code, name) ->
            SettingSwitchRow(name, checked = Look.shows(code), onChange = { on ->
                Look.hidden = if (on) Look.hidden - code else Look.hidden + code
                Look.save()
            })
        }

        SectionLabel("Разделы настроек: порядок и видимость")
        Look.order.forEach { id ->
            val key = "set_$id"
            val name = Look.settingsSections.first { it.first == id }.second
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    name, modifier = Modifier.weight(1f).padding(start = 8.dp),
                    color = if (Look.shows(key)) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(onClick = { Look.move(id, true) }) { Text("▲") }
                TextButton(onClick = { Look.move(id, false) }) { Text("▼") }
                TextButton(onClick = {
                    Look.hidden = if (Look.shows(key)) Look.hidden + key else Look.hidden - key
                    Look.save()
                }) { Text(if (Look.shows(key)) "скрыть" else "вернуть") }
            }
        }
    }

    picks.firstOrNull { it.id == dlg }?.let { p ->
        AlertDialog(
            onDismissRequest = { dlg = "" },
            title = { Text(p.name) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        (if (p.id in Look.autoKeys) "● " else "○ ") + "🔁 Авто (меняется само)",
                        color = if (p.id in Look.autoKeys) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.fillMaxWidth().clickable { Look.toggleAuto(p.id); dlg = "" }.padding(vertical = 12.dp),
                    )
                    p.list.forEach { c ->
                        Text(
                            (if (p.value() == c.code) "● " else "○ ") + c.label,
                            fontFamily = if (p.id == "font") Look.familyOf(c.code) else null,
                            color = if (p.value() == c.code) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.fillMaxWidth().clickable { Look.autoKeys = Look.autoKeys - p.id; p.set(c.code); Look.save(); dlg = "" }.padding(vertical = 12.dp),
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { dlg = "" }) { Text("Закрыть") } }
        )
    }

    if (dayPart.isNotEmpty()) {
        ChoiceDialog(
            title = "Какой набор",
            options = Look.presets.map { it.first to it.second },
            selected = Look.parts[dayPart] ?: "",
            onPick = { Look.setPart(dayPart, it); dayPart = "" },
            onDismiss = { dayPart = "" },
        )
    }

    if (colorKey.isNotEmpty()) {
        val key = colorKey
        ColorDialog(
            start = Look.color(key, Color.White),
            onDismiss = { colorKey = "" },
            onReset = { Look.setColor(key, null); colorKey = "" },
            onPick = {
                Look.setColor(key, it)
                if (key == "bg" || key == "bg2") { Look.background = "custom"; Look.save() }
                colorKey = ""
            },
        )
    }
}

/** Цветовой круг: оттенок по кругу, насыщенность от центра, отдельно яркость. */
@Composable
fun ColorDialog(start: Color, onDismiss: () -> Unit, onReset: () -> Unit, onPick: (Color) -> Unit) {
    val hsv = remember { FloatArray(3).also { android.graphics.Color.colorToHSV(start.toArgb(), it) } }
    var h by remember { mutableStateOf(hsv[0]) }
    var s by remember { mutableStateOf(hsv[1]) }
    var v by remember { mutableStateOf(hsv[2]) }
    val color = Color.hsv(h.coerceIn(0f, 359.9f), s.coerceIn(0f, 1f), v.coerceIn(0f, 1f))

    fun aim(p: Offset, side: Float) {
        val r = side / 2f
        val dx = p.x - r
        val dy = p.y - r
        h = ((atan2(dy, dx) * 180f / PI.toFloat()) + 360f) % 360f
        s = min(1f, sqrt(dx * dx + dy * dy) / r)
        if (v < 0.15f) v = 1f
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                Canvas(
                    Modifier.size(230.dp)
                        .pointerInput(Unit) { detectTapGestures { aim(it, size.width.toFloat()) } }
                        .pointerInput(Unit) { detectDragGestures { change, _ -> change.consume(); aim(change.position, size.width.toFloat()) } }
                ) {
                    drawCircle(Brush.sweepGradient(listOf(Color.Red, Color.Yellow, Color.Green, Color.Cyan, Color.Blue, Color.Magenta, Color.Red)))
                    drawCircle(Brush.radialGradient(listOf(Color.White, Color.Transparent)))
                    val r = size.width / 2f
                    val a = h * PI.toFloat() / 180f
                    val p = Offset(r + cos(a) * s * r, r + sin(a) * s * r)
                    drawCircle(Color.Black, 9.dp.toPx(), p, style = androidx.compose.ui.graphics.drawscope.Stroke(3.dp.toPx()))
                }
                Box(Modifier.padding(top = 12.dp).fillMaxWidth().height(44.dp).clip(RoundedCornerShape(12.dp)).background(color))
                Text("#%06X".format(color.toArgb() and 0xFFFFFF), textAlign = TextAlign.Center)
                Text("Яркость", style = MaterialTheme.typography.bodySmall)
                Slider(value = v, onValueChange = { v = it })
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { s = 0f; v = 1f }) { Text("Белый") }
                    TextButton(onClick = { v = 0f }) { Text("Чёрный") }
                    TextButton(onClick = onReset) { Text("Как в теме") }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onPick(color) }) { Text("Готово") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}
