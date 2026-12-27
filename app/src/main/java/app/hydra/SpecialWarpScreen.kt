package app.hydra

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SpecialWarpScreen(
    prefs: Prefs,
    pool: WarpPoolManager,
    vpn: VpnController,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    var manual by remember { mutableStateOf(Ext.bool(ctx, "pool_manual")) }
    var enabled by remember { mutableStateOf(prefs.specialWarpMode) }
    var poolSize by remember { mutableStateOf(prefs.specialWarpPoolSize) }
    var checkMin by remember { mutableStateOf(prefs.specialWarpCheckMin) }
    var strict by remember { mutableStateOf(prefs.specialWarpStrictGate) }
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var entries by remember { mutableStateOf(pool.pool) }
    var detailsId by remember { mutableStateOf<String?>(null) }
    var editId by remember { mutableStateOf<String?>(null) }
    var editName by remember { mutableStateOf("") }
    var editType by remember { mutableStateOf("") }
    var editSpec by remember { mutableStateOf("") }
    var editEndpoint by remember { mutableStateOf("") }
    var editError by remember { mutableStateOf("") }
    var showImport by remember { mutableStateOf(false) }
    var importText by remember { mutableStateOf("") }
    var importError by remember { mutableStateOf("") }

    fun refresh() {
        pool.load()
        entries = pool.pool
    }

    fun doImport(raw: String) {
        val r = pool.importFromConfig(raw)
        if (r.startsWith("OK:")) {
            status = "Импортирован ${r.removePrefix("OK:")} (под замком «Не удалять»)"
            showImport = false
            importText = ""
            importError = ""
            refresh()
        } else {
            importError = r.removePrefix("ERR:")
        }
    }

    val importFile = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        try {
            val text = ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
            doImport(text)
        } catch (t: Throwable) {
            importError = t.message ?: "не удалось прочитать файл"
        }
    }

    // Патч 63: встроенный QR-сканер (zxing-android-embedded)
    val qrScan = androidx.activity.compose.rememberLauncherForActivityResult(
        com.journeyapps.barcodescanner.ScanContract()
    ) { result ->
        val contents = result.contents
        if (contents.isNullOrBlank()) {
            if (result.originalIntent == null) {
                // пользователь отменил — молча
            } else {
                importError = "QR пуст или не распознан"
            }
            return@rememberLauncherForActivityResult
        }
        importText = contents
        doImport(contents)
    }
    val camPerm = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            val opts = com.journeyapps.barcodescanner.ScanOptions()
                .setDesiredBarcodeFormats(com.journeyapps.barcodescanner.ScanOptions.QR_CODE)
                .setPrompt("Наведи камеру на QR с конфигом WireGuard / WARP")
                .setBeepEnabled(false)
                .setOrientationLocked(true)
                .setBarcodeImageEnabled(false)
            qrScan.launch(opts)
        } else {
            importError = "Нет доступа к камере — разреши в настройках или вставь текст / файл"
            showImport = true
        }
    }
    fun launchQr() {
        val ok = androidx.core.content.ContextCompat.checkSelfPermission(
            ctx, android.Manifest.permission.CAMERA
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (ok) {
            val opts = com.journeyapps.barcodescanner.ScanOptions()
                .setDesiredBarcodeFormats(com.journeyapps.barcodescanner.ScanOptions.QR_CODE)
                .setPrompt("Наведи камеру на QR с конфигом WireGuard / WARP")
                .setBeepEnabled(false)
                .setOrientationLocked(true)
            qrScan.launch(opts)
        } else {
            camPerm.launch(android.Manifest.permission.CAMERA)
        }
    }

    // живой монитор: обновлять список раз в 5 с
    LaunchedEffect(enabled) {
        while (true) {
            refresh()
            delay(5_000)
        }
    }

    SubPage("Особые подключения", onBack) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(
            "Первый рабочий слот держит туннель; проверка YouTube (сайт + медиа) и Telegram идёт через него. " +
                "Запасные слоты опрашиваются в фоне отдельным движком — основной интернет не мигает. " +
                "Два красных опроса подряд → слот удаляется, на его место создаётся новый.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))

        Row(
            Modifier.fillMaxWidth().padding(vertical = 8.dp),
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
            "Строгая проверка YouTube",
            "Критичен только YouTube. TG/WhatsApp конфиг не роняют. Без root.",
            strict,
        ) {
            strict = it
            prefs.specialWarpStrictGate = it
        }

        SettingSwitchRow(
            "Ручной режим",
            "Пул ничего не создаёт, не удаляет, не опрашивает и не переключает сам. Всё делаешь кнопками. Выключено — полностью автоматический режим.",
            manual,
        ) {
            manual = it
            Ext.setBool(ctx, "pool_manual", it)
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
            "Интервал автоопроса: " + if (checkMin == 0) "только при сбое" else "каждые $checkMin мин",
            fontWeight = FontWeight.Medium,
        )
        Slider(
            value = checkMin.toFloat(),
            onValueChange = {
                checkMin = it.toInt().coerceIn(0, 30)
                prefs.specialWarpCheckMin = checkMin
            },
            valueRange = 0f..30f,
            steps = 29,
        )
        Text(
            "Фон удаляет мёртвые и создаёт новые. Проверка TG/YT привязана к активному туннелю.",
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
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = {
                busy = true
                scope.launch {
                    status = "Опрашиваю запасные в фоне…"
                    pool.probeReserves(99, force = true) {
                        status = it
                        refresh()
                    }
                    busy = false
                    refresh()
                }
            },
            enabled = enabled && !busy,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Опросить запасные сейчас (без мигания)") }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = {
                busy = true
                scope.launch {
                    status = "Полный опрос всех конфигов…"
                    pool.probeAll {
                        status = it
                        refresh()
                    }
                    busy = false
                    refresh()
                }
            },
            enabled = enabled && !busy,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Проверить все (с переключением)") }
        Text(
            "Старый способ: по очереди ~20 с на слот, интернет мигает. В авто режиме не нужен.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // Патч 63: импорт сторонних конфигов (файл / буфер / вставка текста; QR → скопировать текст)
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = { showImport = true },
            enabled = enabled && !busy,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Импорт конфига (файл / буфер / QR)") }
        var fetching by remember { mutableStateOf(false) }
        OutlinedButton(
            onClick = {
                fetching = true
                status = "Беру конфиг с awgconfig.com…"
                scope.launch {
                    val raw = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { pool.fetchFallbackConf() }
                    if (raw.startsWith("ERR:")) {
                        status = "Запасной путь не сработал: ${raw.removePrefix("ERR:")}"
                    } else {
                        doImport(raw)
                        if (importError.isNotEmpty()) status = "Конфиг не подошёл: $importError"
                    }
                    fetching = false
                }
            },
            enabled = enabled && !busy && !fetching,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Запасной путь: конфиг с awgconfig.com") }
        Text(
            "Если свои конфиги не создаются. Ключ делает сторонний сайт, а не телефон.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        listOf(
            "awgconfig.com", "warp-generation-config.github.io", "warp-ru.vercel.app", "lanrat.github.io/wireguard-warp-generator",
        ).forEach { site ->
            TextButton(onClick = {
                try {
                    ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("https://$site")))
                } catch (t: Throwable) { status = "Нет браузера" }
            }) { Text("Открыть $site") }
        }
        Text(
            "Свой .conf из AmneziaWG, WireGuard или QR-кода: слот под замком «Не удалять», можно проверить TG/YT и учиться на рабочих.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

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

        pool.sorted(entries).forEach { e ->
            val dot = when (e.statusColor()) {
                "green" -> Color(0xFF4CAF50)
                "red" -> Color(0xFFF44336)
                else -> Color(0xFFFFC107)
            }
            Card(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
                    .clickable { detailsId = e.id },
                colors = CardDefaults.cardColors(
                    containerColor = if (e.active)
                        MaterialTheme.colorScheme.primaryContainer
                    else
                        MaterialTheme.colorScheme.surfaceVariant,
                ),
            ) {
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(dot)
                        )
                        Spacer(Modifier.size(8.dp))
                        Text(
                            e.name,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        if (e.active) {
                            Text("активный", color = Color(0xFF4CAF50), fontSize = 12.sp)
                            Spacer(Modifier.size(4.dp))
                        }
                        // Патч 68: «Удалить» сразу на карточке справа
                        TextButton(
                            onClick = {
                                if (e.locked) {
                                    status = "Сначала сними «Не удалять» у ${e.name}"
                                } else if (e.active) {
                                    status = "Нельзя удалить активный — сначала другой слот"
                                } else {
                                    pool.remove(e.id)
                                    refresh()
                                    status = "Удалён ${e.name}"
                                }
                            },
                            enabled = !e.locked && !e.active,
                        ) {
                            Text(
                                "Удалить",
                                color = if (!e.locked && !e.active) Color(0xFFF44336)
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 13.sp,
                            )
                        }
                    }
                    // Патч 63: ползунок слева у подписи «Не удалять» (раньше справа — непонятно, что делает)
                    Row(
                        Modifier.fillMaxWidth().padding(top = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Switch(
                            checked = e.locked,
                            onCheckedChange = { on ->
                                pool.setLocked(e.id, on)
                                refresh()
                            },
                        )
                        Spacer(Modifier.size(8.dp))
                        Text(
                            "Не удалять",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        WarpPoolManager.typeLabel(e.type) +
                            (if (e.customSpec.isNotBlank()) " [${e.customSpec}]" else "") +
                            (if (e.colo.isNotBlank()) " · ${e.colo}" else "") +
                            (if (e.rttMs > 0) " · ${e.rttMs} мс" else "") +
                            " · ${e.statusLabel()}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        "TG ${if (e.okTg || (e.active && tgTunnelUp())) "✔" else "✘"}  YT ${if (e.okYt) "✔" else "✘"}  " +
                            "успехов ${e.successes} / сбоев ${e.fails}" +
                            (if (e.lastCheck > 0) " · проверен ${((System.currentTimeMillis() - e.lastCheck) / 60_000L).coerceAtLeast(0)} мин назад" else " · ещё не проверен"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row {
                        if (!e.active && enabled) {
                            TextButton(
                                onClick = {
                                    pool.setActive(e.id)
                                    refresh()
                                    vpn.resetTunnel("full", "ручной выбор ${e.name}")
                                },
                            ) { Text("Сделать активным") }
                        }
                        TextButton(onClick = { detailsId = e.id }) {
                            Text("Подробно")
                        }
                        TextButton(onClick = {
                            editId = e.id
                            editName = e.name
                            editType = e.type
                            editSpec = e.customSpec
                            editEndpoint = e.endpoint
                            editError = ""
                        }) { Text("Изменить") }
                    }
                }
            }
        }

        Spacer(Modifier.height(24.dp))
        }
    }

    val det = detailsId?.let { pool.entry(it) }
    if (det != null) {
        val df = remember { SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()) }
        AlertDialog(
            onDismissRequest = { detailsId = null },
            title = { Text("${det.name} — свойства") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        "Статус: ${det.statusLabel()}" + if (det.active) " · активный" else "",
                        fontWeight = FontWeight.Medium,
                    )
                    Text("TG ${if (det.okTg || (det.active && tgTunnelUp())) "✔" else "✘"}  YT ${if (det.okYt) "✔" else "✘"}  · успехов ${det.successes} / сбоев ${det.fails}")
                    if (det.colo.isNotBlank() || det.rttMs > 0) {
                        Text(
                            listOfNotNull(
                                det.colo.takeIf { it.isNotBlank() },
                                det.rttMs.takeIf { it > 0 }?.let { "$it мс" },
                            ).joinToString(" · ")
                        )
                    }
                    Text("Создан: ${df.format(Date(det.createdAt))}")
                    if (det.lastCheck > 0) Text("Проверка: ${df.format(Date(det.lastCheck))}")
                    Spacer(Modifier.height(10.dp))
                    Text("Конфигурация", fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        det.confText.ifBlank {
                            buildString {
                                append("# Конфиг ещё не сохранён\n")
                                append("# Тип слота: ")
                                append(WarpPoolManager.typeLabel(det.type))
                                append("\n# Endpoint: ")
                                append(det.endpoint.ifBlank { "—" })
                                append("\n# Создайте слот заново или экспортируйте WG из аккаунта.")
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                        lineHeight = 16.sp,
                    )
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    val confShare = det.confText
                    if (confShare.isNotBlank()) {
                        TextButton(onClick = {
                            shareTextFile(ctx, confShare, "hydra-${det.name}", "text/plain")
                        }) { Text("Скачать .conf") }
                    }
                    TextButton(onClick = { detailsId = null }) { Text("Закрыть") }
                }
            },
            dismissButton = {
                if (det.locked) {
                    Text("Включено «Не удалять» — сними ползунок, чтобы удалить", style = MaterialTheme.typography.bodySmall)
                } else if (!det.active) {
                    TextButton(
                        onClick = {
                            pool.remove(det.id)
                            detailsId = null
                            refresh()
                        },
                    ) { Text("Удалить") }
                }
            },
        )
    }

    // Патч 50: правка слота
    val ed = editId?.let { pool.entry(it) }
    if (ed != null) {
        AlertDialog(
            onDismissRequest = { editId = null },
            title = { Text("${ed.name} — изменить") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    OutlinedTextField(
                        value = editName,
                        onValueChange = { editName = it },
                        label = { Text("Название") },
                        singleLine = true,
                    )
                    Spacer(Modifier.height(8.dp))
                    val types = pool.typesOfSameKind(ed.type)
                    TextButton(onClick = {
                        val i = types.indexOf(editType)
                        editType = types[(i + 1).coerceAtLeast(0) % types.size]
                    }) { Text("Тип: ${WarpPoolManager.typeLabel(editType)}  ▸") }
                    Text(
                        "Тип задаёт набор рабочих путей. Сам конфиг (ключи, endpoint) создаёт ядро — его текст смотри в «Подробно».",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = editSpec,
                        onValueChange = { editSpec = it },
                        label = { Text("Доп. фильтр путей (обычно не нужно)") },
                        placeholder = { Text("wg:h3") },
                        singleLine = true,
                    )
                    Text(
                        "На МТС лучше wg:h3. Пусто — по типу слота. Примеры: wg:h3 · wg:h3,j4 · h3:*",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = editEndpoint,
                        onValueChange = { editEndpoint = it },
                        label = { Text("Endpoint (host:port)") },
                        placeholder = { Text("162.159.192.6:2408") },
                        singleLine = true,
                    )
                    Text(
                        "Край Cloudflare. На МТС чаще :2408. Пусто — из сгенерированного конфига.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (editError.isNotEmpty()) {
                        Text(editError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val err = pool.updateEntry(ed.id, editName, editType, editSpec)
                    if (err.isNotEmpty()) {
                        editError = err
                    } else {
                        val err2 = pool.setEndpoint(ed.id, editEndpoint)
                        if (err2.isNotEmpty()) {
                            editError = err2
                        } else {
                            val wasActive = ed.active
                            editId = null
                            refresh()
                            if (wasActive) vpn.resetTunnel("full", "изменён слот ${ed.name}")
                        }
                    }
                }) { Text("Сохранить") }
            },
            dismissButton = { TextButton(onClick = { editId = null }) { Text("Отмена") } },
        )
    }

    // Патч 63: диалог импорта .conf
    if (showImport) {
        AlertDialog(
            onDismissRequest = { showImport = false },
            title = { Text("Импорт конфига") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        "Вставь WireGuard/WARP .conf (AmneziaWG, официальный WG, текст из QR). " +
                            "Слот появится в пуле с включённым «Не удалять».",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = importText,
                        onValueChange = { importText = it; importError = "" },
                        label = { Text("Текст конфигурации") },
                        minLines = 6,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (importError.isNotBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Text(importError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            try {
                                val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                val t = cm.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty()
                                if (t.isBlank()) importError = "Буфер обмена пуст"
                                else {
                                    importText = t
                                    doImport(t)
                                }
                            } catch (t: Throwable) {
                                importError = t.message ?: "буфер недоступен"
                            }
                        }) { Text("Из буфера") }
                        OutlinedButton(onClick = {
                            importFile.launch(arrayOf("text/*", "application/octet-stream", "*/*"))
                        }) { Text("Из файла") }
                    }
                    Spacer(Modifier.height(6.dp))
                    Button(
                        onClick = { launchQr() },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Сканировать QR") }
                    Text(
                        "Камера откроется в приложении. Если в QR не весь .conf — вставь текст вручную или из файла.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { doImport(importText) }) { Text("Импортировать") }
            },
            dismissButton = {
                TextButton(onClick = { showImport = false; importError = "" }) { Text("Отмена") }
            },
        )
    }
}
