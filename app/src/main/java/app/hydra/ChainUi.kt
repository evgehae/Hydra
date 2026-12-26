package app.hydra

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.unit.dp

/** Патч 132: «Двойной VPN» — выход через свой WireGuard поверх WARP. */
@Composable
fun ChainRow() {
    val ctx = LocalContext.current
    var on by remember { mutableStateOf(Ext.bool(ctx, "chain_on", false)) }
    var open by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf(Ext.str(ctx, "chain_conf")) }
    SettingRow(
        "Двойной VPN (свой WireGuard поверх WARP)",
        subtitle = if (on) "Включено: выход в стране вашего сервера" else "Для сервисов, которым нужна другая страна",
        onClick = { open = true }
    )
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) try {
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                val buf = ByteArray(16_384) // настоящий .conf меньше
                var n = 0
                while (n < buf.size) { val r = input.read(buf, n, buf.size - n); if (r < 0) break; n += r }
                text = String(buf, 0, n, Charsets.UTF_8)
            }
        } catch (t: Exception) { Toast.makeText(ctx, "Не смог прочитать файл", Toast.LENGTH_LONG).show() }
    }
    if (!open) return
    fun apply(enable: Boolean) {
        if (enable) {
            val err = try { mobile.Mobile.checkChain(text) } catch (t: Throwable) { t.message ?: "ошибка" }
            if (err.isNotEmpty()) { Toast.makeText(ctx, err, Toast.LENGTH_LONG).show(); return }
        }
        Ext.setStr(ctx, "chain_conf", text)
        Ext.setBool(ctx, "chain_on", enable)
        on = enable
        open = false
        Toast.makeText(ctx, "Выключите и включите VPN, чтобы применить", Toast.LENGTH_LONG).show()
    }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("Двойной VPN") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Нужен файл WireGuard от второго VPN. Бесплатно у Proton: кнопка ниже → войти или зарегистрироваться → Downloads → WireGuard configuration → Android → бесплатный сервер → Create → Download. Потом вернитесь и выберите файл.")
                TextButton(onClick = { ReportSender.openLink(ctx, "https://account.protonvpn.com/downloads") }) { Text("1. Получить файл на сайте Proton") }
                TextButton(onClick = { picker.launch("*/*") }) { Text("2. Выбрать скачанный файл") }
                TextButton(onClick = {
                    val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString() ?: text
                }) { Text("…или вставить из буфера") }
                OutlinedTextField(
                    value = text, onValueChange = { text = it },
                    label = { Text("Содержимое .conf") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 100.dp, max = 200.dp)
                )
            }
        },
        confirmButton = { TextButton(onClick = { apply(true) }) { Text("Включить") } },
        dismissButton = { TextButton(onClick = { apply(false) }) { Text("Выключить") } }
    )
}
