package app.hydra

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput

/** Патч 160: скрытые жесты оформления на главном. */
fun Modifier.onTapOnly(action: () -> Unit): Modifier = pointerInput(Unit) { detectTapGestures { action() } }

/** Двойной тап и удержание по пустому месту. */
fun Modifier.secretGestures(): Modifier = pointerInput(Unit) {
    detectTapGestures(onDoubleTap = { Look.nextBackground() }, onLongPress = { Look.nextCreature() })
}

/** Удержание поверх кнопки: обычное нажатие проходит к кнопке, удержание её не включает. */
fun Modifier.onHold(action: () -> Unit): Modifier = pointerInput(Unit) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        val ended = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
            while (true) {
                val c = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                if (!c.pressed || (c.position - down.position).getDistance() > viewConfiguration.touchSlop) break
            }
            true
        }
        if (ended == null) {
            action()
            do {
                val e = awaitPointerEvent(PointerEventPass.Initial)
                e.changes.forEach { it.consume() }
            } while (e.changes.any { it.pressed })
        }
    }
}
