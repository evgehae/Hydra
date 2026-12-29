package app.hydra

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Один экран «DNS и обход ИИ».
 *  - Тумблер включается сразу: запоминается последний сервер и его проверка (ничего ждать не надо).
 *  - Результаты проверки и порядок «лучшие сверху» сохраняются между открытиями.
 *  - Автопоиск: раз в 30 минут проверяет все серверы и сам переходит на лучший.
 *  - Приложения ИИ автоматически добавляются в туннель.
 *  - Системный частный DNS не включается сам (из-за него пропадал интернет).
 */
@Composable
fun AiDnsScreen(prefs: Prefs, vpn: VpnController, onBack: () -> Unit) {
    val ctx = LocalContext.current

    var tick by remember { mutableStateOf(0) }
    var on by remember { mutableStateOf(prefs.aiDnsEnabled) }
    var providerId by remember { mutableStateOf(prefs.aiDnsProvider.ifBlank { "comss" }) }
    var enabledSvc by remember { mutableStateOf(AiDns.enabledServices(ctx)) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    // Патч 84: статусы сервисов обновляются сами (проверка раз в ~20 с и сразу после изменения карты)
    LaunchedEffect(on) {
        var n = 0
        while (true) {
            if (on && !AiDns.scanRunning && (n % 14 == 0 || AiDns.liveOutdated(ctx))) {
                withContext(Dispatchers.IO) { try { AiDns.refreshLive(ctx) } catch (_: Throwable) {} }
            }
            n++
            tick++
            delay(1500)
        }
    }
    var probes by remember { mutableStateOf<List<AiDns.ProviderProbe>>(emptyList()) }
    var customText by remember { mutableStateOf("") }
    var adv by remember { mutableStateOf(false) }
    var showServers by remember { mutableStateOf(false) }
    var hostsInput by remember { mutableStateOf("") }
    var auto by remember { mutableStateOf(AiDns.autoOn(ctx)) }
    var ownDnsOn by remember { mutableStateOf(prefs.customDnsOn) }
    var ownDns by remember { mutableStateOf(prefs.customDns) }
    var sysDns by remember {
        mutableStateOf(AiDns.readPrivateDns(ctx).let { (m, h) -> if (h.isBlank()) m else "$m · $h" })
    }

    // загрузить список и сохранённые результаты (порядок «лучшие сверху» остаётся)
    LaunchedEffect(Unit) {
        AiDns.reload(ctx)
        probes = AiDns.sortedProbes(AiDns.loadProbes(ctx))
        tick++
    }

    fun refreshSys() {
        sysDns = AiDns.readPrivateDns(ctx).let { (m, h) -> if (h.isBlank()) m else "$m · $h" }
    }

    fun toast(s: String) = Toast.makeText(ctx, s.take(160), Toast.LENGTH_LONG).show()

    fun turnOn(id: String) {
        // тумблер включается сразу; серверы проверяются в фоне и переключаются на лучший сами
        status = "Включаю…"
        AiDns.enable(ctx, id, enabledSvc, { r ->
            status = r.message
            on = true
            prefs.aiDnsEnabled = true
            prefs.aiDnsProvider = id
            AiDns.startAuto(ctx)
            if (AiDns.overrideText(ctx).isNotBlank()) vpn.restartIfActive()
            refreshSys()
        }, { m ->
            status = m
            probes = AiDns.sortedProbes(AiDns.loadProbes(ctx))
            tick++
        })
    }

    fun findBest() {
        if (busy) return
        busy = true
        status = "Проверяю серверы…"
        AiDns.findBestAndApply(ctx) { msg ->
            status = msg
            providerId = prefs.aiDnsProvider.ifBlank { providerId }
            probes = AiDns.sortedProbes(AiDns.loadProbes(ctx))
            tick++
            busy = false
        }
    }

    // Патч 42: скан живёт в AiDns — экран только показывает его состояние (в том числе после возврата с главного экрана)
    LaunchedEffect(Unit) {
        while (true) {
            val r = AiDns.scanRunning
            if (r) {
                busy = true
                status = "Проверено ${AiDns.scanDone} из ${AiDns.scanTotal}…"
            } else if (busy) {
                busy = false
                probes = AiDns.sortedProbes(AiDns.loadProbes(ctx))
                providerId = prefs.aiDnsProvider.ifBlank { providerId }
                if (AiDns.scanMessage.isNotBlank()) status = AiDns.scanMessage
                tick++
            }
            delay(500)
        }
    }

    SubPage("DNS и обход ИИ", onBack = onBack) {
        val title = AiDns.activeProviderTitle(ctx)
        NoteText(
            if (on) "Обход ИИ включён" + (if (title.isNotEmpty()) ": $title" else "") +
                ". Для каждого сервиса работает свой лучший сервер; остальное идёт через WARP."
            else "Обход выключен. Включай — ничего ждать не нужно, последний сервер запоминается."
        )

        SettingSwitchRow(
            "Обход ИИ",
            subtitle = "ChatGPT / Claude / Grok / Gemini через Smart DNS, остальное через WARP",
            checked = on
        ) { v ->
            if (v) turnOn(providerId)
            else {
                AiDns.deactivate(ctx)
                prefs.aiDnsEnabled = false
                on = false
                status = "Обход выключен"
                vpn.restartIfActive()
            }
        }

        SettingSwitchRow(
            "Автопоиск лучшего сервера",
            subtitle = "Каждые 30 минут проверяет все серверы и пересобирает карту; если ИИ перестал открываться — раньше",
            checked = auto
        ) { v ->
            auto = v
            AiDns.setAuto(ctx, v)
            if (v && on) AiDns.startAuto(ctx)
        }

        if (status.isNotBlank()) {
            Text(
                status,
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(16.dp)
            )
        }

        SectionTitle("Hosts — запасной путь", modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 6.dp))
        NoteText("Если DNS-сервер для сервиса не работает (например, для игр Supercell), Гидра сама берёт готовые адреса из hosts-пакетов — " +
            "без DNS и без root, прямо в ядре. Сейчас в пакетах: ${tick.let { AiDns.packSummary() }}. " +
            "Свежие списки GeoHide подтягиваются раз в сутки.")
        SettingSwitchRow(
            "Игры Supercell — только через hosts",
            subtitle = "Адреса игр берутся прямо из hosts-пакета (твой список, затем GeoHide), DNS-серверы для игр не нужны. ИИ при этом работают на своих серверах — всё сразу.",
            checked = tick.let { AiDns.hostsMode(ctx, "supercell") }
        ) { v ->
            AiDns.setHostsMode(ctx, "supercell", v)
            if (on) AiDns.refreshAsync(ctx) { m -> status = m; tick++ }
            tick++
        }
        SettingSwitchRow(
            "Gemini — через hosts",
            subtitle = "Адреса Gemini из списка GeoHide вместо DNS-сервера. Включай, если Gemini отваливается на DNS.",
            checked = tick.let { AiDns.hostsMode(ctx, "gemini") }
        ) { v ->
            AiDns.setHostsMode(ctx, "gemini", v)
            if (on) AiDns.refreshAsync(ctx) { m -> status = m; tick++ }
            tick++
        }
        SettingSwitchRow(
            "4PDA — через hosts",
            subtitle = "Включено по умолчанию: 4PDA идёт через прокси вне РФ (143.20.64.55). Адрес встроен в пакет; приложение 4PDA и браузер должны идти через туннель.",
            checked = tick.let { AiDns.hostsMode(ctx, "4pda") }
        ) { v ->
            AiDns.setHostsMode(ctx, "4pda", v)
            if (on) AiDns.refreshAsync(ctx) { m -> status = m; tick++ }
            tick++
        }
        SettingSwitchRow(
            "Живой hosts (root)",
            subtitle = "Карта Гидры монтируется поверх /system/etc/hosts: подмена работает для ВСЕХ приложений и меняется мгновенно, без перезагрузки. " +
                "Требуется root; сама следит, чтобы монтирование не слетело.",
            checked = tick.let { RootHosts.enabled(ctx) }
        ) { v ->
            status = if (v) "Включаю живой hosts…" else "Выключаю живой hosts…"
            RootHosts.setEnabled(ctx, v) { m -> status = m; tick++ }
            tick++
        }
        SettingRow("Обновить hosts из сети", subtitle = "GeoHide (Internet-Helper/GeoHideDNS) — ChatGPT, Claude, Gemini, игры и др.", onClick = {
            status = "Скачиваю hosts…"
            Thread { val m = AiDns.syncGeoHide(ctx); status = m; tick++ }.start()
        })
        SettingRow("Удалить старый hosts-блок (root)", subtitle = "Остаток старого режима «Только домены ИИ» в /etc/hosts перебивает подбор серверов", onClick = {
            status = "Чищу hosts…"
            RootHosts.cleanNow(ctx) { m -> status = m; tick++ }
        })
        SettingRow("Диагностика hosts (root)", subtitle = "Применить и показать подробный ход: su, nsenter, монтирование, видят ли приложения", onClick = {
            status = "Проверяю hosts…"
            RootHosts.syncAsync(ctx, force = true) { m -> status = m; tick++ }
        })
        SettingRow("Проверить игры", subtitle = "Какие адреса сейчас отдаёт Гидра для Supercell и отвечают ли они", onClick = {
            status = "Проверяю игры…"
            AiDns.gameCheck(ctx) { m -> status = m; tick++ }
        })
        OutlinedTextField(
            value = hostsInput,
            onValueChange = { hostsInput = it },
            label = { Text("Ссылка на hosts или текст «ip домен»") },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
        )
        Button(
            onClick = {
                val v = hostsInput
                if (v.isBlank()) { toast("Вставь ссылку или список"); return@Button }
                status = "Добавляю hosts…"
                AiDns.importHosts(ctx, v) { m -> status = m; if (m.startsWith("Добавлено")) hostsInput = ""; tick++ }
            },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
        ) { Text("Добавить в hosts-пакет") }
        TextButton(onClick = { AiDns.clearImportedHosts(ctx); status = "Свои hosts удалены"; tick++ },
            modifier = Modifier.padding(horizontal = 8.dp)) { Text("Удалить свои hosts") }

        SectionTitle("Сервер", modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 6.dp))
        val age = AiDns.lastProbeAgeMin(ctx)
        SettingRow(
            if (busy) "Проверяю…" else "Найти лучший",
            subtitle = "Реальная проверка адреса ИИ. Зелёный — открывает, жёлтый — живой, но ИИ нет, красный — не отвечает." +
                if (age >= 0) " Последняя проверка: ${if (age < 1) "только что" else "$age мин назад"}." else "",
            onClick = { findBest() }
        )
        SettingRow(
            "Обновить список из репозитория",
            subtitle = "Новые серверы и вычеркнутые мёртвые, без новой сборки приложения",
            onClick = {
                if (busy) return@SettingRow
                status = "Обновляю список…"
                AiDns.syncAll(ctx) { msg -> status = msg; tick++ }
            }
        )

        val allProviders = tick.let { AiDns.providers.filter { p -> p.id != "cloudflare" } }
        val byId = probes.associateBy { it.providerId }
        // порядок: сначала проверенные по рейтингу (как сохранили), потом непроверенные
        val ordered = allProviders.sortedByDescending { p -> if (byId[p.id] == null) -2000 else AiDns.score(byId[p.id]) }

        SettingRow(
            (if (showServers) "Серверы ▲" else "Серверы ▼") + " (${ordered.size})",
            subtitle = if (showServers) "Нажми, чтобы свернуть" else "Список DNS-серверов с результатами проверки; выбирать вручную обычно не нужно",
            onClick = { showServers = !showServers }
        )
        if (showServers) ordered.forEach { p ->
            val pr = byId[p.id]
            val aiCount = AiDns.openCount(pr)
            val tunnelOk = pr == null || pr.dnsIps.isNotEmpty()
            val dot = when {
                pr == null -> Color(0xFF757575)
                !pr.alive -> Color(0xFFE53935)
                aiCount > 0 -> Color(0xFF43A047)
                else -> Color(0xFFFDD835)
            }
            val line = if (pr == null) p.hostname + (if (p.note.isNotBlank()) " · ${p.note}" else "")
            else if (!pr.alive) "не отвечает"
            else run {
                AiDns.services.filter { s -> s.id in pr.marks.keys }
                    .joinToString(" · ") { s -> s.title + " " + (pr.marks[s.id] ?: "") } +
                    " · ${pr.via} ${pr.latencyMs} мс" + (if (!tunnelOk) " · только DoH/DoT" else "") +
                    (if (pr.udpHijacked) " · UDP перехвачен" else "")
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.size(10.dp).background(dot, CircleShape))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        (if (on && AiDns.activeProviderId(ctx) == p.id) "● " else "") + p.title,
                        style = MaterialTheme.typography.bodyLarge
                    )
                    Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (providerId == p.id) Text("✓", color = MaterialTheme.colorScheme.primary)
                else TextButton(onClick = {
                    providerId = p.id
                    status = "Применяю ${p.title}…"
                    AiDns.selectProvider(ctx, p.id) { m -> status = m; tick++ }
                }) { Text("основной") }
                if (p.custom) TextButton(onClick = { AiDns.removeCustom(ctx, p.id); tick++ }) { Text("✕") }
            }
            RowDivider()
        }

        SectionTitle("Свой сервер", modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 6.dp))
        OutlinedTextField(
            value = customText,
            onValueChange = { customText = it },
            label = { Text("hostname, IP или https://…/dns-query") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
        )
        Button(
            onClick = {
                val err = AiDns.addCustom(ctx, customText)
                if (err == null) { status = "Добавлен: ${customText.trim()}. Нажми «Найти лучший»."; customText = ""; tick++ }
                else toast(err)
            },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
        ) { Text("Добавить") }

        SectionTitle("Мои сервисы", modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 6.dp))
        NoteText("Приложение пишет ошибку, а стоит ✔? Нажми «Сменить»: проверяется только сайт, не приложение и не голос. ✔ обход ок — адрес отвечает и страница открывается. Крутилка — идёт проверка или обновление, подожди. " +
            "✘ — сервис не открывается: нажми «Сменить», Гидра возьмёт другой сервер без перезапуска VPN. " +
            "Важно: ✔ не гарантирует, что приложение пустит по стране (например, Gemini может проверять и аккаунт).")
        val srvInfo = tick.let { AiDns.mappingText(ctx) }
        AiDns.services.forEach { svc ->
            val sOn = svc.id in enabledSvc
            val st = tick.let { AiDns.serviceStatus(ctx, svc.id) }
            Row(Modifier.fillMaxWidth()) {
                Box(Modifier.weight(1f)) {
                    SettingSwitchRow(
                        svc.title,
                        subtitle = if (!sOn) "выключен" else if (st.hint.isNotBlank() && st.level != 0) st.label + "\n" + st.hint else st.label,
                        checked = sOn
                    ) { v ->
                        enabledSvc = if (v) enabledSvc + svc.id else enabledSvc - svc.id
                        prefs.aiDnsServices = enabledSvc.joinToString(",")
                        if (on) AiDns.refreshAsync(ctx) { m -> status = m; tick++ }
                    }
                }
                if (sOn && on) {
                    when (st.level) {
                        // патч 155: ✔ проверяет только сайт, поэтому сервер можно сменить и при зелёной галочке
                        0 -> TextButton(
                            onClick = { AiDns.reportBroken(ctx, svc.id) { m -> status = m; tick++ } },
                            colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFF43A047)),
                            modifier = Modifier.align(Alignment.CenterVertically)
                        ) { Text("✔ Сменить") }
                        1 -> CircularProgressIndicator(strokeWidth = 2.dp,
                            modifier = Modifier.align(Alignment.CenterVertically).padding(horizontal = 18.dp).size(22.dp))
                        else -> TextButton(
                            onClick = { AiDns.reportBroken(ctx, svc.id) { m -> status = m; tick++ } },
                            colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFE53935)),
                            modifier = Modifier.align(Alignment.CenterVertically)
                        ) { Text("✘ Сменить") }
                    }
                }
            }
        }
        if (srvInfo.isBlank()) NoteText("Карта пока пуста — нажми «Найти лучший».")
        TextButton(onClick = { AiDns.clearSkip(ctx); status = "Отметки о нерабочих серверах сброшены"; tick++ },
            modifier = Modifier.padding(horizontal = 8.dp)) { Text("Сбросить отметки о нерабочих серверах") }
        NoteText("4PDA открывается через прокси с нероссийским выходом (его подбирает Гидра, как для ИИ). Telegram, YouTube и др. подмены DNS не требуют. " +
            "Приложения ИИ, игр и 4PDA попадают в туннель сами. Браузеры добавь вручную.")

        SectionTitle("Свои приложения и домены (эксперимент)", modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 6.dp))
        NoteText("Хочешь проверить, заработает ли Telegram, YouTube или любое приложение через DNS обхода? В Android DNS общий для всех приложений, " +
            "поэтому подмена идёт по доменам: впиши домены (или нажми заготовку) и выбери приложения — они попадут в туннель. " +
            "Работает при включённом «Обходе ИИ». Что-то сломалось — «Очистить».")
        var domainsText by remember { mutableStateOf(Ext.str(ctx, "custom_domains")) }
        var outside by remember { mutableStateOf(Ext.bool(ctx, "custom_outside")) }
        var geminiExt by remember { mutableStateOf(Ext.bool(ctx, "gemini_ext")) }
        var pickApps by remember { mutableStateOf(false) }
        var appsCount by remember { mutableStateOf(Ext.str(ctx, "custom_apps").split(',').count { it.isNotBlank() }) }
        OutlinedTextField(
            value = domainsText,
            onValueChange = { domainsText = it },
            label = { Text("Домены: youtube.com, *.googlevideo.com, t.me …") },
            minLines = 2,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
        )
        Row(Modifier.padding(horizontal = 8.dp)) {
            TextButton(onClick = {
                domainsText = (domainsText + "\nyoutube.com *.youtube.com youtubei.googleapis.com *.ytimg.com yt3.ggpht.com *.googlevideo.com").trim()
            }) { Text("+ YouTube") }
            TextButton(onClick = {
                domainsText = (domainsText + "\ntelegram.org t.me web.telegram.org api.telegram.org *.telegram.org").trim()
            }) { Text("+ Telegram") }
            TextButton(onClick = {
                domainsText = ""
                Ext.setStr(ctx, "custom_domains", "")
                status = "Свои домены очищены, пересобираю карту…"
                AiDns.rebuildNow(ctx) { msg -> status = msg }
            }) { Text("Очистить") }
        }
        Button(
            onClick = {
                Ext.setStr(ctx, "custom_domains", domainsText.trim())
                status = "Пересобираю карту со своими доменами…"
                AiDns.rebuildNow(ctx) { msg -> status = msg }
            },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
        ) { Text("Применить домены") }
        SettingSwitchRow(
            "Адреса своих доменов — мимо туннеля",
            subtitle = "Выкл: имена отвечает умный DNS, а трафик идёт через WARP. Вкл: адреса ещё и исключаются из туннеля (общие диапазоны Google и Cloudflare — никогда).",
            checked = outside
        ) {
            outside = it
            Ext.setBool(ctx, "custom_outside", it)
            AiDns.rebuildNow(ctx) { msg -> status = msg }
            vpn.restartIfActive()
        }
        SettingRow(
            "Свои приложения: $appsCount",
            subtitle = "Любые приложения — они пойдут через туннель (как приложения ИИ)",
            onClick = { pickApps = true }
        )
        if (pickApps) AppPickerDialog(
            initial = Ext.str(ctx, "custom_apps").split(',').filter { it.isNotBlank() }.toSet(),
            onDismiss = { pickApps = false },
            onSave = { sel ->
                Ext.setStr(ctx, "custom_apps", sel.joinToString(","))
                appsCount = sel.size
                pickApps = false
                Thread { try { AiDns.ensureAppsInTunnel(ctx, enabledSvc) } catch (_: Throwable) {} }.start()
                vpn.restartIfActive()
            }
        )
        SettingSwitchRow(
            "Gemini: расширенный набор доменов Google",
            subtitle = "Нужен, только если Gemini в вебе не открывается. Эти имена общие с YouTube и аккаунтом Google и могут их ломать, поэтому по умолчанию выключено.",
            checked = geminiExt
        ) {
            geminiExt = it
            Ext.setBool(ctx, "gemini_ext", it)
            AiDns.geminiExtOn = it
            AiDns.rebuildNow(ctx) { msg -> status = msg }
        }

        SectionTitle("DNS туннеля (когда обход ИИ выключен)", modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 6.dp))
        NoteText("Обычный DNS внутри WARP. При включённом обходе ИИ его заменяет Smart DNS, поэтому этот пункт не трогай.")
        SettingSwitchRow("Свой DNS", checked = ownDnsOn) {
            ownDnsOn = it; prefs.customDnsOn = it; vpn.restartIfActive()
        }
        OutlinedTextField(
            value = ownDns,
            onValueChange = { ownDns = it; prefs.customDns = it },
            label = { Text("IP через запятую, например 1.1.1.1,1.0.0.1") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
        )
        SettingRow("Cloudflare 1.1.1.1", onClick = {
            ownDns = "1.1.1.1,1.0.0.1"; prefs.customDns = ownDns; ownDnsOn = true; prefs.customDnsOn = true; vpn.restartIfActive()
        })
        SettingRow("Google 8.8.8.8", onClick = {
            ownDns = "8.8.8.8,8.8.4.4"; prefs.customDns = ownDns; ownDnsOn = true; prefs.customDnsOn = true; vpn.restartIfActive()
        })

        SettingRow(
            if (adv) "Дополнительно ▲" else "Дополнительно ▼",
            subtitle = "Системный частный DNS, hosts и local DNS (root) — запасные пути",
            onClick = { adv = !adv }
        )
        if (adv) {
            NoteText("Сейчас в системе: $sysDns. Приложение больше не включает частный DNS само: с ним в VPN может пропасть интернет.")
            SettingRow("Сбросить системный частный DNS", subtitle = "Вернуть «Автоматически» — если интернет пропал", onClick = {
                val r = AiDns.disablePrivateDns(ctx)
                refreshSys(); status = r.message; toast(r.message)
            })
            SettingRow("Применить сервер как частный DNS (на свой риск)",
                subtitle = "Только для серверов с DoT; в VPN часто ломает сайты и Telegram", onClick = {
                val r = AiDns.applyPrivateDns(ctx, providerId)
                refreshSys(); status = r.message; toast(r.message)
            })
            SettingRow("Только домены ИИ (hosts / local DNS, root)", onClick = {
                if (busy) return@SettingRow
                busy = true; status = "Строю карту имён…"
                AiDns.activateAiOnly(ctx, providerId, enabledSvc) { r -> busy = false; status = r.message }
            })
            SettingRow("Сбросить всё (частный DNS, hosts, redirect)", onClick = {
                val r = AiDns.disablePrivateDns(ctx)
                RootHelper.disableDnsRedirect()
                AiDns.clearHosts()
                LocalDnsServer.stop()
                AiDns.deactivate(ctx)
                on = false
                refreshSys(); status = r.message
                vpn.restartIfActive()
            })
        }
    }
}

/** Живой индикатор обхода ИИ для главного экрана: точка + что сейчас открывается. Обновляется раз в минуту. */
@Composable
fun AiStatusRow(prefs: Prefs, active: Boolean) {
    val ctx = LocalContext.current
    var h by remember { mutableStateOf(AiDns.lastHealth) }
    LaunchedEffect(active) {
        while (active && prefs.aiDnsEnabled) {
            val r = withContext(Dispatchers.IO) { AiDns.quickHealth(ctx) }
            h = r
            delay(60_000)
        }
    }
    var scanText by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        while (true) {
            scanText = if (AiDns.scanRunning) "Поиск лучшего сервера: ${AiDns.scanDone}/${AiDns.scanTotal}…" else ""
            delay(700)
        }
    }
    if (!prefs.aiDnsEnabled) return
    val dot = if (!active) Color(0xFF757575) else when (h.state) {
        1 -> Color(0xFF43A047)
        2 -> Color(0xFFFDD835)
        3 -> Color(0xFFE53935)
        else -> Color(0xFF757575)
    }
    HCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(10.dp).background(dot, CircleShape))
            Spacer(Modifier.width(12.dp))
            Column {
                Text("Обход ИИ", style = MaterialTheme.typography.bodyMedium)
                Text(
                    if (!active) "VPN выключен" else (if (scanText.isNotEmpty()) scanText + "\n" else "") + h.text,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
