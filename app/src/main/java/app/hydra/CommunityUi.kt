package app.hydra

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/** Патч 121: канал и обсуждение в Telegram на главном экране, а не в свёрнутом «Прочем» в конце длинной страницы настроек. */
@Composable
fun CommunityRow() {
    val ctx = LocalContext.current
    Row(
        Modifier.fillMaxWidth(), // колонка главного экрана уже даёт боковые поля; свои отступы делали ряд уже карточки «Обход ИИ»
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        OutlinedButton(onClick = { ReportSender.openLink(ctx, ReportSender.CHANNEL) }, modifier = Modifier.weight(1f)) { Text("📢 Канал") }
        OutlinedButton(onClick = { ReportSender.openLink(ctx, ReportSender.CHAT) }, modifier = Modifier.weight(1f)) { Text("💬 Чат") }
    }
}
