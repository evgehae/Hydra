package app.hydra

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** Патч 102: TG-туннель сейчас принят в работу (Telegram идёт через него). */
fun tgTunnelUp(): Boolean = try { mobile.Mobile.tgTunnelState().startsWith("up") } catch (_: Throwable) { false }

/** Строка состояния из ответа ядра: "up|дата-центр|стратегия|мс|аккаунт" или "search|сообщение". */
fun tgTunnelText(st: String): String {
    val p = st.split("|")
    return when (p.firstOrNull()) {
        "up" -> if (p.getOrElse(5) { "" } == "main") "Telegram: через основной туннель ✔ · TG-туннель (${p.getOrElse(1) { "?" }}) в запасе"
                else "Telegram: через ${p.getOrElse(1) { "?" }} ✔ · ${p.getOrElse(3) { "?" }} мс"
        "search" -> "Telegram: ищу рабочий вход… " + p.getOrElse(1) { "" }
        else -> ""
    }
}

@Composable
fun TgTunnelStatusRow() {
    var st by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        while (true) {
            st = try { mobile.Mobile.tgTunnelState() } catch (_: Throwable) { "off" }
            delay(3000)
        }
    }
    val text = tgTunnelText(st)
    if (text.isNotEmpty()) {
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = if (st.startsWith("up")) Color(0xFF4CAF50) else Color(0xFFFFC107),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
        )
    }
}
