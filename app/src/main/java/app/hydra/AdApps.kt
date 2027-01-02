package app.hydra

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Process
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/** Доступ «История использования»: без него не узнать, какое приложение сейчас на экране. */
fun usageAllowed(ctx: Context): Boolean {
    val ops = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
    @Suppress("DEPRECATION")
    return ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName) == AppOpsManager.MODE_ALLOWED
}

private fun launchable(ctx: Context): List<Pair<String, String>> {
    val pm: PackageManager = ctx.packageManager
    val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    return pm.queryIntentActivities(main, 0)
        .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
        .filter { it.first != ctx.packageName }
        .distinctBy { it.first }
        .sortedBy { it.second.lowercase() }
}

@Composable
fun AdAppsRow() {
    val ctx = LocalContext.current
    var open by remember { mutableStateOf(false) }
    var chosen by remember { mutableStateOf(AdBlock.apps(ctx)) }
    var strong by remember { mutableStateOf(Ext.bool(ctx, "adblock_strong")) }

    var cutNote by remember { mutableStateOf("Убирает полноэкранные ролики. Награды за рекламу тоже пропадут") }
    var cut by remember { mutableStateOf(AdCut.done(ctx).isNotEmpty()) }
    SettingSwitchRow("Вырезать рекламные окна (root)", subtitle = cutNote, checked = cut, onChange = { on ->
        val pkgs = if (on) chosen else AdCut.done(ctx)
        if (pkgs.isEmpty()) cutNote = "Сначала отметь приложения ниже"
        else {
            cut = on
            cutNote = "Работаю…"
            Thread { cutNote = AdCut.apply(ctx.applicationContext, pkgs, on) }.start()
        }
    })
    SettingRow(
        "Реклама в выбранных приложениях",
        subtitle = if (chosen.isEmpty()) "Для игр с назойливой рекламой" else "Выбрано: ${chosen.size}",
        onClick = { open = true },
    )
    SettingSwitchRow(
        "Усиленная блокировка рекламы",
        subtitle = "Большой список HaGeZi Pro++ и защита от обхода по DoH. Если что-то перестало открываться, выключи",
        checked = strong,
        onChange = {
            strong = it
            Ext.setBool(ctx, "adblock_strong", it)
            AdBlock.apply(ctx)
        },
    )

    if (!open) return
    val apps = remember { launchable(ctx) }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("Где резать рекламу") },
        text = {
            LazyColumn(Modifier.height(420.dp)) {
                item {
                    Text("Работает, пока приложение на экране и идёт через VPN. Если общий выключатель рекламы включён, она режется везде.")
                    if (!usageAllowed(ctx)) TextButton(onClick = {
                        try { ctx.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Throwable) { }
                    }) { Text("Дать доступ «История использования»") }
                }
                items(apps) { (pkg, label) ->
                    val flip = {
                        chosen = if (pkg in chosen) chosen - pkg else chosen + pkg
                        AdBlock.setApps(ctx, chosen)
                        // приложение должно идти через туннель, иначе резать нечего
                        val prefs = Prefs(ctx)
                        if (pkg in chosen) prefs.splitApps = if (prefs.splitOnlySelected) prefs.splitApps + pkg else prefs.splitApps - pkg
                        AdBlock.apply(ctx)
                    }
                    Row(Modifier.fillMaxWidth().clickable { flip() }.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = pkg in chosen, onCheckedChange = { flip() })
                        Text(label)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text("Готово") } },
    )
}
