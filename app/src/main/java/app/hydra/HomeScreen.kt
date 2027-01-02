package app.hydra

import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.navigationBarsPadding
import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

internal val TitleBlue = Color(0xFF3F5BFF)

/** Главный экран: как у 1.1.1.1 — название, большой ползунок, статус. Меню (три полоски) — справа сверху. */
@Composable
fun HomeScreen(
    prefs: Prefs,
    account: AccountController,
    vpn: VpnController,
    warpPool: WarpPoolManager? = null,
    onAdvanced: () -> Unit,
    onDiag: () -> Unit,
    onSpecialWarp: () -> Unit = {},
    onLook: () -> Unit = {},
    onAiDns: () -> Unit = {},
) {
    ReportConsentDialog() // патч 120
    val ctx = LocalContext.current
    val hasAccount = account.id.isNotEmpty() || account.wgId.isNotEmpty()
    val needAppsToast = stringResource(R.string.need_apps_toast)
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    var updateInfo by remember { mutableStateOf<UpdateChecker.Info?>(null) }
    var updateBusy by remember { mutableStateOf(false) }
    var updateProgress by remember { mutableStateOf(-1) }
    var updateStatus by remember { mutableStateOf("") }
    var wlText by remember { mutableStateOf<String?>(null) }
    var wlRelay by remember { mutableStateOf(false) }
    var wlBusy by remember { mutableStateOf(false) }
    val whitelist = vpn.message.startsWith("🛑")

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) vpn.start()
    }

    // Проверка обновления с GitHub Releases (раз в 12 ч, при старте экрана).
    LaunchedEffect(Unit) {
        UpdateChecker.check(ctx, force = false) { info ->
            if (info != null) updateInfo = info
        }
    }

    val onTap: () -> Unit = {
        when {
            account.working -> {}
            !hasAccount -> account.register()
            vpn.active -> vpn.stop()
            prefs.splitOnlySelected && prefs.splitApps.isEmpty() ->
                Toast.makeText(ctx, needAppsToast, Toast.LENGTH_LONG).show()
            else -> {
                val i = VpnService.prepare(ctx)
                if (i != null) launcher.launch(i) else vpn.start()
            }
        }
    }

    val up = vpn.state == "up"
    var netVerdict by remember { mutableStateOf("") }
    LaunchedEffect(up, vpn.strategy) {
        netVerdict = if (up) try { mobile.Mobile.netVerdict() ?: "" } catch (_: Throwable) { "" } else ""
    }
    val busy = account.working || vpn.state == "connecting" || vpn.state == "reconnecting"
    val scheme = MaterialTheme.colorScheme

    val title = when {
        account.working -> stringResource(R.string.home_status_registering)
        !hasAccount -> stringResource(R.string.home_status_need_account)
        vpn.state == "up" -> stringResource(R.string.vpn_up)
        vpn.state == "connecting" -> stringResource(R.string.vpn_connecting)
        vpn.state == "reconnecting" -> stringResource(R.string.vpn_reconnecting)
        vpn.state == "failed" -> stringResource(R.string.vpn_failed)
        else -> stringResource(R.string.vpn_off)
    }
    val sub = when {
        account.working -> stringResource(R.string.home_sub_registering)
        !hasAccount -> stringResource(R.string.home_sub_need_account)
        // На главном — только короткий статус; вердикт сети/ядра — в Диагностике
        up -> stringResource(R.string.home_private)
        vpn.state == "connecting" -> stringResource(R.string.vpn_connecting_sub)
        whitelist -> stringResource(R.string.wl_sub)
        vpn.state == "reconnecting" || vpn.state == "failed" ->
            if (vpn.message.isNotEmpty()) vpn.message else stringResource(R.string.vpn_connecting_sub)
        else -> stringResource(R.string.home_not_private)
    }

    // патч 149: «Трафик» и «Что нового»; после обновления список изменений показывается один раз
    var info by remember { mutableStateOf("") }
    val infoCtx = androidx.compose.ui.platform.LocalContext.current
    androidx.compose.runtime.LaunchedEffect(Unit) {
        val v = try { infoCtx.packageManager.getPackageInfo(infoCtx.packageName, 0).versionName ?: "" } catch (t: Throwable) { "" }
        val sp = infoCtx.getSharedPreferences("seen", android.content.Context.MODE_PRIVATE)
        if (v.isNotEmpty() && sp.getString("v", "") != v) {
            sp.edit().putString("v", v).apply()
            info = "news"
        }
    }
    if (info == "ads") AdsScreen { info = "" } else if (info.isNotEmpty()) InfoDialog(info) { info = "" }
    // патч 138: экран не прокручивается; если не влезает, всё чуть уменьшается целиком
    Column(Modifier.fillMaxSize().navigationBarsPadding().secretGestures().shrinkToFit().padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.fillMaxWidth().padding(top = 4.dp)) {
            Column(Modifier.align(Alignment.TopCenter), horizontalAlignment = Alignment.CenterHorizontally) {
                FxEyes()
                WarpTitle()
            }
            FixButton(vpn, up, Modifier.align(Alignment.TopStart))
            // три полоски справа сверху
            Box(Modifier.align(Alignment.TopEnd)) {
                IconButton(onClick = { menu = true }) {
                    Icon(Icons.Filled.Menu, contentDescription = stringResource(R.string.menu_title), modifier = Modifier.size(32.dp))
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.menu_advanced)) },
                        onClick = { menu = false; onAdvanced() }
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.menu_diag)) },
                        onClick = { menu = false; onDiag() }
                    )
                    DropdownMenuItem(
                        text = { Text("Оформление") },
                        onClick = { menu = false; onLook() }
                    )
                    DropdownMenuItem(
                        text = { Text("Реклама") },
                        onClick = { menu = false; info = "ads" }
                    )
                    DropdownMenuItem(
                        text = { Text("Трафик") },
                        onClick = { menu = false; info = "traffic" }
                    )
                }
            }
        }
        Spacer(Modifier.height(16.dp))

        if (!Look.toggleLow) {
            Box(Modifier.onHold { Look.nextToggle() }) { BigToggle(on = up, busy = busy, onClick = onTap) }
            Spacer(Modifier.height(16.dp))
        }
        Text(title, fontSize = 26.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        Spacer(Modifier.height(6.dp))
        Text(
            sub,
            fontSize = 17.sp,
            lineHeight = 22.sp,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center
        )
        // регистрация: идёт ли она сейчас или устройство ещё не зарегистрировано
        if (account.working || !hasAccount) {
            Spacer(Modifier.height(12.dp))
            Text(
                "● " + stringResource(if (account.working) R.string.reg_working else R.string.reg_none),
                style = MaterialTheme.typography.bodyMedium,
                color = NeonAmber,
                textAlign = TextAlign.Center
            )
            if (!account.working && account.failKind.isNotEmpty()) {
                Text(
                    stringResource(R.string.reg_retry),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
        }
        if (up && vpn.colo.isNotEmpty() && Look.shows("colo")) {
            Spacer(Modifier.height(10.dp))
            Text(
                coloLabel(vpn.colo) + " · " + stringResource(R.string.diag_ms, vpn.rttMs),
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant
            )
        }

        if (Look.toggleLow) {
            Spacer(Modifier.height(20.dp))
            Box(Modifier.onHold { Look.nextToggle() }) { BigToggle(on = up, busy = busy, onClick = onTap) }
            Spacer(Modifier.height(8.dp))
        }

        // Патч 50: быстрая смена конфига / стратегии
        if (up && Look.shows("switch")) {
            Spacer(Modifier.height(12.dp))
            IconButton(onClick = {
                val pool = warpPool
                if (prefs.specialWarpMode && pool != null) {
                    val msg = pool.switchNext()
                    android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_SHORT).show()
                    if (msg.startsWith("Переключаю")) vpn.resetTunnel("full", "быстрая смена слота")
                } else {
                    val old = try { mobile.Mobile.skipCurrent() } catch (_: Throwable) { "" }
                    android.widget.Toast.makeText(
                        ctx,
                        if (old.isEmpty()) "Сменить нечего: стратегия ещё не выбрана" else "Меняю стратегию: $old отодвинута на 4 минуты",
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                    // при параллельном режиме переключит горячий резерв; без него — мягкий перезапуск (отодвинутая стратегия пойдёт последней)
                    if (old.isNotEmpty() && !prefs.parallel) vpn.resetTunnel("soft", "быстрая смена стратегии")
                }
            }) {
                Icon(Icons.Filled.Refresh, contentDescription = "Сменить конфиг", tint = scheme.primary)
            }
            Text("Сменить конфиг", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        }

        // Патч 63: статус TG/YT — и в особом, и в обычном режиме (раньше в особом только YouTube, в обычном — пусто)
        if (Look.shows("services")) {
            Spacer(Modifier.height(14.dp))
            val svcAgeMin = if (prefs.lastSvcAt > 0L)
                ((System.currentTimeMillis() - prefs.lastSvcAt) / 60_000L).coerceAtLeast(0)
            else -1L
            val tgMark = when (prefs.lastSvcTg) {
                "1" -> "TG ✔"; "0" -> "TG ✘"; else -> "TG ·"
            }
            val ytMark = when (prefs.lastSvcYt) {
                "1" -> "YT ✔"; "0" -> "YT ✘"; else -> "YT ·"
            }
            if (prefs.specialWarpMode) {
                val pool = warpPool
                if (pool != null) {
                    try { pool.load() } catch (_: Throwable) {}
                }
                val active = pool?.active
                val tgOk = active?.okTg == true || prefs.lastSvcTg == "1"
                val ytOk = active?.okYt == true || prefs.lastSvcYt == "1"
                val pending = active != null && active.successes == 0 && active.fails == 0
                val healthy = ytOk && (active == null || active.okTg || prefs.lastSvcTg != "0")
                val dotColor = when {
                    !up -> Color(0xFF9E9E9E)
                    pending && prefs.lastSvcAt == 0L -> Color(0xFFFFC107)
                    ytOk && tgOk -> Color(0xFF4CAF50)
                    ytOk || tgOk -> Color(0xFFFFC107)
                    else -> Color(0xFFF44336)
                }
                val svcBits = buildString {
                    append(if (tgOk) "TG ✔" else if (pending && prefs.lastSvcTg.isEmpty()) "TG ·" else "TG ✘")
                    append(" · ")
                    append(if (ytOk) "YT ✔" else if (pending && prefs.lastSvcYt.isEmpty()) "YT ·" else "YT ✘")
                }
                val line = when {
                    active == null -> "Особое · пул пуст"
                    pending && prefs.lastSvcAt == 0L ->
                        "Особое · ${active.name} · ${WarpPoolManager.typeLabel(active.type)} · ожидает проверки"
                    else ->
                        "Особое · ${active.name} · ${WarpPoolManager.typeLabel(active.type)} · $svcBits"
                }
                Row(
                    Modifier
                        .clickable { onSpecialWarp() }
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Box(
                        Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                    Spacer(Modifier.size(8.dp))
                    Text(
                        line,
                        style = MaterialTheme.typography.bodyMedium,
                        color = dotColor,
                        textAlign = TextAlign.Center,
                        fontWeight = FontWeight.Medium,
                    )
                }
            } else if (up) {
                // обычный режим: показывать результат последней проверки сервисов
                val known = prefs.lastSvcTg.isNotEmpty() || prefs.lastSvcYt.isNotEmpty()
                val dotColor = when {
                    !known -> Color(0xFF9E9E9E)
                    prefs.lastSvcTg == "1" && prefs.lastSvcYt == "1" -> Color(0xFF4CAF50)
                    prefs.lastSvcTg == "0" && prefs.lastSvcYt == "0" -> Color(0xFFF44336)
                    else -> Color(0xFFFFC107)
                }
                val line = if (!known) {
                    "Сервисы · ожидает проверки"
                } else {
                    val age = if (svcAgeMin >= 0) " · $svcAgeMin мин назад" else ""
                    "Сервисы · $tgMark · $ytMark$age"
                }
                Row(
                    Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Box(
                        Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                    Spacer(Modifier.size(8.dp))
                    Text(
                        line,
                        style = MaterialTheme.typography.bodyMedium,
                        color = dotColor,
                        textAlign = TextAlign.Center,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }

        // ошибка регистрации: показываем причину и запасной путь
        val failKind = account.failKind
        if (!hasAccount && !account.working && failKind.isNotEmpty()) {
            Spacer(Modifier.height(16.dp))
            Text(failText(failKind), style = MaterialTheme.typography.bodySmall, color = scheme.error, textAlign = TextAlign.Center)
            Spacer(Modifier.height(8.dp))
            val isTvHome = androidx.compose.ui.platform.LocalContext.current.packageManager.hasSystemFeature("android.software.leanback")
            if (!isTvHome) { // на ТВ нет мобильной сети: кнопка бесполезна
                OutlinedButton(onClick = { account.registerViaCellular() }) {
                    Text(stringResource(R.string.action_register_cell))
                }
            }
        }

        // все маршруты ведут в запрещённый дата-центр: выход одним нажатием
        if (vpn.state == "failed" && isBlockedColo(vpn.code, vpn.message)) {
            Spacer(Modifier.height(16.dp))
            HCard {
                Text(stringResource(R.string.banner_blocked_title), fontWeight = FontWeight.SemiBold, color = NeonAmber)
                Text(
                    stringResource(R.string.banner_blocked_text),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp, bottom = 8.dp)
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            prefs.channel = "cell"
                            scope.launch { vpn.stop(); delay(1200); vpn.start() }
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text(stringResource(R.string.banner_use_cell)) }
                    OutlinedButton(
                        onClick = {
                            prefs.allowFallbackFor(30 * 60_000L)
                            scope.launch { vpn.stop(); delay(1200); vpn.start() }
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text(stringResource(R.string.banner_allow)) }
                }
            }
        }
        // режим белых списков: оператор пропускает только российские сайты
        if (whitelist) {
            Spacer(Modifier.height(16.dp))
            HCard {
                Text(stringResource(R.string.wl_title), fontWeight = FontWeight.SemiBold, color = NeonAmber)
                Text(
                    stringResource(R.string.wl_text),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp, bottom = 8.dp)
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            if (!wlBusy) {
                                wlBusy = true
                                scope.launch {
                                    val t = withContext(Dispatchers.IO) { try { mobile.Mobile.whitelistCheck() } catch (e: Throwable) { "н/д" } }
                                    try { mobile.Mobile.logLine("🔎 проверка белых списков:\n" + t) } catch (e: Throwable) { }
                                    wlText = t
                                    wlBusy = false
                                }
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text(if (wlBusy) "…" else stringResource(R.string.wl_check)) }
                    OutlinedButton(onClick = { wlRelay = true }, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.wl_relay))
                    }
                }
            }
        }
        // строгий частный DNS (DoT) часто не работает через VPN: из-за него не открываются сайты и Telegram
        val pdnsHost = try {
            if (Settings.Global.getString(ctx.contentResolver, "private_dns_mode") == "hostname")
                Settings.Global.getString(ctx.contentResolver, "private_dns_specifier") ?: "" else ""
        } catch (t: Throwable) { "" }
        if (pdnsHost.isNotEmpty()) {
            Spacer(Modifier.height(16.dp))
            HCard {
                Text(stringResource(R.string.pdns_title), fontWeight = FontWeight.SemiBold, color = NeonAmber)
                Text(
                    stringResource(R.string.pdns_text, pdnsHost),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp, bottom = 8.dp)
                )
                OutlinedButton(onClick = {
                    try { ctx.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) } catch (t: Throwable) { }
                }) { Text(stringResource(R.string.pdns_open)) }
            }
        }
        if (prefs.tgTunnel && vpn.active) {
            Spacer(Modifier.height(8.dp))
            TgTunnelStatusRow()
        }
        if (prefs.aiDnsEnabled && Look.shows("ai")) {
            Spacer(Modifier.height(16.dp))
            Box(Modifier.clickable { onAiDns() }) { AiStatusRow(prefs, vpn.active) }
        }
        if (up && Look.shows("meters")) {
            Spacer(Modifier.height(12.dp))
            MetersPanel(vpn.rttMs)
        }
        Spacer(Modifier.height(8.dp))
    }
    updateInfo?.let { info ->
        AlertDialog(
            onDismissRequest = { if (!updateBusy) updateInfo = null },
            title = { Text("WARP CLAUDE — обновление") },
            text = {
                Text(
                    "${info.marketingLabel()}\n" +
                        "Сейчас: WARP CLAUDE 3.${UpdateChecker.currentVersionCode(ctx)}\n\n" +
                        (if (updateStatus.isNotEmpty()) updateStatus + "\n" else "") +
                        (if (updateProgress in 0..100) "Прогресс: $updateProgress%\n\n" else "\n") +
                        info.name
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !updateBusy,
                    onClick = {
                        if (!UpdateChecker.canRequestInstall(ctx)) {
                            UpdateChecker.openUnknownSourcesSettings(ctx)
                            updateStatus = "Разреши установку из этого источника и нажми «Обновить» снова"
                            return@TextButton
                        }
                        updateBusy = true
                        updateProgress = 0
                        updateStatus = "Скачиваю… 0%"
                        scope.launch {
                            try {
                                val file = withContext(Dispatchers.IO) {
                                    UpdateChecker.downloadApk(ctx, info.apkUrl) { p ->
                                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                                            updateProgress = p
                                            updateStatus = "Скачиваю… $p%"
                                        }
                                    }
                                }
                                updateStatus = "Устанавливаю…"
                                withContext(Dispatchers.IO) { UpdateChecker.installApk(ctx, file) }
                                updateStatus = "Жди системное окно установки"
                            } catch (e: Throwable) {
                                updateStatus = "Ошибка: ${e.message}"
                                updateBusy = false
                            }
                        }
                    }
                ) { Text(if (updateBusy) "…" else "Обновить") }
            },
            dismissButton = {
                TextButton(enabled = !updateBusy, onClick = { updateInfo = null }) { Text("Позже") }
            }
        )
    }

    wlText?.let { t ->
        AlertDialog(
            onDismissRequest = { wlText = null },
            title = { Text(stringResource(R.string.wl_title)) },
            text = { Text(t, fontSize = 12.sp, lineHeight = 16.sp, modifier = Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) },
            confirmButton = { TextButton(onClick = { wlText = null }) { Text(stringResource(R.string.btn_ok)) } }
        )
    }
    if (wlRelay) {
        AlertDialog(
            onDismissRequest = { wlRelay = false },
            title = { Text(stringResource(R.string.wl_relay_title)) },
            text = { Text(stringResource(R.string.wl_relay_text), fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) },
            confirmButton = { TextButton(onClick = { wlRelay = false }) { Text(stringResource(R.string.btn_ok)) } }
        )
    }
}

/** Если содержимое выше экрана, уменьшает его целиком вместо прокрутки: ничего не ездит и не обрезается. */
private fun Modifier.shrinkToFit(): Modifier = this.layout { measurable, c ->
    val p = measurable.measure(c.copy(minHeight = 0, maxHeight = Constraints.Infinity))
    val k = if (p.height > c.maxHeight && p.height > 0) c.maxHeight.toFloat() / p.height else 1f
    layout(p.width, c.maxHeight) {
        p.placeWithLayer(0, 0) {
            scaleX = k
            scaleY = k
            transformOrigin = TransformOrigin(0.5f, 0f)
        }
    }
}
