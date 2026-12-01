package app.hydra

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * Экран «Особые подключения» (PATCH34).
 * Использует SubPage как остальные экраны приложения.
 */
@Composable
fun SpecialWarpScreen(
    prefs: Prefs,
    pool: WarpPoolManager,
    vpn: VpnController,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(prefs.specialWarpMode) }
    var poolSize by remember { mutableStateOf(prefs.specialWarpPoolSize) }
    var strict by remember { mutableStateOf(prefs.specialWarpStrictGate) }
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var entries by remember { mutableStateOf(pool.pool) }

    fun refresh() {
        pool.load()
        entries = pool.pool
    }

    SubPage("Особые подключения", onBack) {
        Text(
            "Режим держит пул WARP-конфигов и сам меняет их, " +
                "если YouTube или Telegram перестают отвечать. " +
                "Обычные стратегии при этом отходят на второй план.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))

        Row(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Особое подключение (WARP)", fontWeight = FontWeight.SemiBold)
                Text(
                    if (enabled) "Активно · пул ${entries.size} конфигов"
                    else "Выключено",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = enabled,
                onCheckedChange = { on ->
                    enabled = on
                    prefs.specialWarpMode = on
                    if (on) {
                        busy = true
                        status = "Запускаю пул…"
                        scope.launch {
                            pool.enableAndBootstrap {
                                status = it
                                refresh()
                            }
                            busy = false
                            refresh()
                            vpn.resetTunnel("full", "особое подключение включено")
                        }
                    } else {
                        pool.disable()
                        status = "Особый режим выключен"
                        vpn.resetTunnel("full", "особое подключение выключено")
                    }
                },
            )
        }

        SettingSwitchRow(
            "Строгая проверка TG / YouTube",
            "Если любой из них не отвечает — сразу смена конфига. Рекомендуется.",
            strict,
        ) {
            strict = it
            prefs.specialWarpStrictGate = it
        }

        Spacer(Modifier.height(8.dp))
        Text("Размер пула: $poolSize", fontWeight = FontWeight.Medium)
        Slider(
            value = poolSize.toFloat(),
            onValueChange = {
                poolSize = it.toInt().coerceIn(3, 16)
                prefs.specialWarpPoolSize = poolSize
            },
            valueRange = 3f..16f,
            steps = 12,
        )
        Text(
            "Активный + резервы. Больше — надёжнее, но дольше первое наполнение.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    busy = true
                    scope.launch {
                        status = "Обновляю пул…"
                        pool.maintainOnce {
                            status = it
                            refresh()
                        }
                        busy = false
                        refresh()
                    }
                },
                enabled = enabled && !busy,
            ) { Text("Обновить пул") }

            OutlinedButton(
                onClick = {
                    busy = true
                    scope.launch {
                        status = "Создаю конфиг…"
                        pool.createOne("amnezia") { status = it }
                        busy = false
                        refresh()
                    }
                },
                enabled = enabled && !busy,
            ) { Text("Создать ещё") }
        }

        if (status.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(status, style = MaterialTheme.typography.bodySmall)
        }

        Spacer(Modifier.height(16.dp))
        Text("Пул конфигов", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
        Spacer(Modifier.height(8.dp))

        if (entries.isEmpty()) {
            Text(
                if (enabled) "Пул пуст — идёт создание…"
                else "Включите режим, чтобы создать пул.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        entries.forEach { e ->
            Card(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (e.active)
                        MaterialTheme.colorScheme.primaryContainer
                    else
                        MaterialTheme.colorScheme.surfaceVariant,
                ),
            ) {
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            e.name,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        if (e.active) {
                            Text("● активный", color = Color(0xFF4CAF50), fontSize = 12.sp)
                        }
                    }
                    Text(
                        typeLabel(e.type) +
                            (if (e.colo.isNotBlank()) " · ${e.colo}" else "") +
                            (if (e.rttMs > 0) " · ${e.rttMs} мс" else ""),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        "TG ${if (e.okTg) "✔" else "✘"}  YT ${if (e.okYt) "✔" else "✘"}  " +
                            "успехов ${e.successes} / сбоев ${e.fails}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (!e.active && enabled) {
                        TextButton(
                            onClick = {
                                pool.setActive(e.id)
                                refresh()
                                vpn.resetTunnel("full", "ручной выбор WARP ${e.name}")
                            },
                        ) { Text("Сделать активным") }
                    }
                }
            }
        }

        Spacer(Modifier.height(24.dp))
    }
}

private fun typeLabel(t: String): String = when (t) {
    "amnezia" -> "AmneziaWG"
    "amnezia_quic" -> "AmneziaWG + QUIC"
    "masque_h3" -> "MASQUE HTTP/3"
    "masque_h2" -> "MASQUE HTTP/2"
    "wireguard" -> "WireGuard"
    else -> t
}
