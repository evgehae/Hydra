package app.hydra

import android.widget.Toast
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
            OutlinedTextField(
                value = text, onValueChange = { text = it },
                label = { Text("Вставьте .conf WireGuard целиком") },
                modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp, max = 260.dp)
            )
        },
        confirmButton = { TextButton(onClick = { apply(true) }) { Text("Включить") } },
        dismissButton = { TextButton(onClick = { apply(false) }) { Text("Выключить") } }
    )
}
