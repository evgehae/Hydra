package app.hydra

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * Экран «Особые подключения».
 * Свой UI, не копия чужого VPN.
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

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Особые подключения") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Text("←", fontSize = 22.sp)
                    }
                },
            )
        }
    ) { pad ->
        LazyColumn(
            Modifier
                .fillMaxSize()
                .padding(pad)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Spacer(Modifier.height(8.dp))
                Text(
                    "Режим держит пул WARP-конфигов и сам меняет их, " +
                        "если YouTube или Telegram перестают отвечать. " +
                        "Обычные стратегии при этом отходят на второй план.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            item {
                Card(Modifier.fillMaxWidth()) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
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
                                        // перезапуск VPN чтобы подхватить режим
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
                }
            }

            item {
                SettingSwitchRow(
                    title = "Строгая проверка TG / YouTube",
                    subtitle = "Если любой из них не отвечает — сразу смена конфига. Рекомендуется.",
                    checked = strict,
                ) {
                    strict = it
                    prefs.specialWarpStrictGate = it
                }
            }

            item {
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
            }

            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            busy = true
                            scope.launch {
                                status = "Обновляю пул…"
                                pool.maintainOnce { status = it; refresh() }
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
            }

            if (status.isNotBlank()) {
                item {
                    Text(status, style = MaterialTheme.typography.bodySmall)
                }
            }

            item {
                Spacer(Modifier.height(4.dp))
                Text("Пул конфигов", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            }

            if (entries.isEmpty()) {
                item {
                    Text(
                        if (enabled) "Пул пуст — идёт создание…"
                        else "Включите режим, чтобы создать пул.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            items(entries, key = { it.id }) { e ->
                Card(
                    Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = if (e.active)
                            MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceVariant,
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
                            "${typeLabel(e.type)}" +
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

            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

private fun typeLabel(t: String) = when (t) {
    "amnezia" -> "AmneziaWG"
    "amnezia_quic" -> "AmneziaWG + QUIC"
    "masque_h3" -> "MASQUE HTTP/3"
    "masque_h2" -> "MASQUE HTTP/2"
    "wireguard" -> "WireGuard"
    else -> t
}
