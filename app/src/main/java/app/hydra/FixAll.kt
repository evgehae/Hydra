package app.hydra

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Патч 145: «Почини всё» — та же лестница, что у самолечения, но сразу и с понятным итогом. */
@Composable
fun FixButton(vpn: VpnController, up: Boolean, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val isUp by rememberUpdatedState(up)
    var shown by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var log by remember { mutableStateOf("") }

    fun say(s: String) { log += s + "\n" }

    suspend fun waitUp(): Boolean {
        for (i in 0 until 45) {
            if (isUp) return true
            delay(1000)
        }
        return false
    }

    suspend fun broken(): List<String> = withContext(Dispatchers.IO) {
        try {
            mobile.Mobile.serviceCheck().lines().filter { it.contains("✘") }
        } catch (t: Throwable) {
            listOf("✘ проверка не прошла: ${t.message}")
        }
    }

    fun startFix() {
        shown = true
        if (busy) return
        busy = true
        log = ""
        scope.launch {
            if (!isUp) {
                say("Подключаюсь…")
                vpn.start()
                delay(1500)
            }
            if (!waitUp()) {
                say("Туннель не поднялся, пересоздаю…")
                vpn.resetTunnel("full", "почини всё")
                delay(3000)
            }
            if (!waitUp()) {
                say("✘ Подключиться не вышло. Проверь, есть ли интернет без VPN и дано ли разрешение на VPN. Гидра продолжит пробовать сама.")
                busy = false
                return@launch
            }
            say("✔ Туннель поднят. Проверяю сервисы…")
            var bad = broken()
            for (level in listOf("soft", "full")) {
                if (bad.isEmpty()) break
                say("Не открывается: ${bad.size}. Меняю путь…")
                vpn.resetTunnel(level, "почини всё: сервисы")
                delay(14_000)
                waitUp()
                bad = broken()
            }
            if (bad.isEmpty()) say("✔ Сервисы открываются") else bad.take(8).forEach { say(it) }
            say("Проверяю обход ИИ…")
            AiDns.rescue(ctx.applicationContext, force = true) { }
            withContext(Dispatchers.IO) { Priors.maybeSync(ctx.applicationContext, force = true) }
            say("✔ Списки и база опыта обновляются, серверы ИИ перепроверяются в фоне")
            say(if (bad.isEmpty()) "Готово, всё в порядке." else "Что смог, сделал. Остальное Гидра будет чинить сама.")
            busy = false
        }
    }

    IconButton(onClick = { startFix() }, modifier = modifier) {
        Icon(Icons.Filled.Build, contentDescription = "Почини всё", tint = Look.accentColor)
    }
    if (shown) {
        AlertDialog(
            onDismissRequest = { shown = false },
            title = { Text(if (busy) "Чиню…" else "Почини всё") },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) { Text(log) } },
            confirmButton = { TextButton(onClick = { shown = false }) { Text(if (busy) "Скрыть" else "Закрыть") } },
        )
    }
}

/** То же без кнопки: вызывает служба, когда смена пути не помогла. Паузы внутри самих шагов. */
fun selfRepair(ctx: Context, log: (String) -> Unit) {
    Thread {
        try {
            Priors.maybeSync(ctx)
            AiDns.rescue(ctx) { log(it) }
        } catch (_: Throwable) {
        }
    }.start()
}
