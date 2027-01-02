package app.hydra

import android.content.Context
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.io.File

/** Патч 172: белый список и hosts-блокировка (root). Список: github.com/StevenBlack/hosts. */
object Ads {
    private const val SOURCE = "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts"

    // патч 174: рекламные сети, которых нет в общих списках (в основном российские и игровые)
    val EXTRA: String = listOf(
        "mobile.yandexadexchange.net", "yandexadexchange.net", "adsdk.yandex.ru", "an.yandex.ru", "yabs.yandex.ru",
        "adfox.yandex.ru", "ads.adfox.ru", "ad.mail.ru", "r.mradx.net", "rs.mail.ru", "target.my.com", "ad.my.com",
        "ads.vk.com", "ad.vk.com", "googleads.g.doubleclick.net", "pubads.g.doubleclick.net", "pagead2.googlesyndication.com",
        "ms.applovin.com", "a.applovin.com", "d.applovin.com", "rt.applovin.com", "a.applvn.com",
        "auction.unityads.unity3d.com", "publisher-config.unityads.unity3d.com", "adserver.unityads.unity3d.com",
        "ads.api.vungle.com", "adx.ads.vungle.com", "configure.rayjump.com", "analytics.rayjump.com", "net.rayjump.com",
        "outcome-ssp.supersonicads.com", "init.supersonicads.com", "api16-access-sg.pangle.io", "api.bigossp.com",
    ).joinToString("\n") { "0.0.0.0 $it" } + "\n"

    fun hostsOn(ctx: Context) = Ext.bool(ctx, "adblock_hosts")
    private fun file(ctx: Context) = File(ctx.filesDir, "ads2.hosts")
    fun stamp(ctx: Context): String = if (hostsOn(ctx)) "${file(ctx).lastModified()} ${file(ctx).length()}" else ""
    fun hostsText(ctx: Context): String = try { file(ctx).readText() } catch (_: Throwable) { "" }

    fun black(ctx: Context): List<String> =
        Ext.str(ctx, "ads_black").lowercase().split(' ', ',', '\n').map { it.trim() }.filter { it.contains('.') }

    private fun white(ctx: Context): List<String> =
        Ext.str(ctx, "ads_white").lowercase().split(' ', ',', '\n').map { it.trim() }.filter { it.contains('.') }

    /** Убирает из списка домены белого списка, их поддомены и родителей (иначе маска всё равно закроет). */
    fun filter(ctx: Context, list: String): String {
        val w = white(ctx)
        if (w.isEmpty()) return list
        return list.lineSequence().filterNot { line ->
            val d = line.substringAfterLast(' ').trim()
            d.contains('.') && w.any { d == it || d.endsWith(".$it") || it.endsWith(".$d") }
        }.joinToString("\n", postfix = "\n")
    }

    /** Чужая блокировка в системном hosts (AdAway, bindhosts): вторую поверх не ставим. */
    fun foreignHosts(): Boolean = try {
        var ours = false
        var n = 0
        File("/system/etc/hosts").forEachLine {
            if (it.startsWith("# HYDRA-LIVE-BEGIN")) ours = true
            else if (it.startsWith("# HYDRA-LIVE-END")) ours = false
            else if (!ours && (it.startsWith("0.0.0.0 ") || it.startsWith("127.0.0.1 "))) n++
        }
        n > 200
    } catch (_: Throwable) { false }

    @Synchronized
    private fun download(ctx: Context): Boolean {
        val body = Mirror.text("text/plain", *listOfNotNull(SOURCE, Mirror.jsdelivr(SOURCE)).toTypedArray()) ?: return false
        val lines = body.lineSequence().filter { it.startsWith("0.0.0.0 ") && it != "0.0.0.0 0.0.0.0" }.joinToString("\n", postfix = "\n")
        if (lines.length < 500_000) return false
        file(ctx).writeText(filter(ctx, lines + EXTRA + black(ctx).joinToString("") { "0.0.0.0 $it\n" }))
        return true
    }

    /** force: скачать заново сейчас; иначе раз в 3 дня. Потом применить через живой hosts. */
    fun refresh(ctx: Context, force: Boolean = false, done: (String) -> Unit = {}) {
        val app = ctx.applicationContext
        if (!hostsOn(app)) return
        Thread {
            try {
                val old = !file(app).exists() || System.currentTimeMillis() - file(app).lastModified() > 3 * 24 * 3600_000L
                if ((force || old) && !download(app) && !file(app).exists()) done("Список не скачался, попробуй ещё раз")
                else RootHosts.syncAsync(app, force = true, onDone = done)
            } catch (t: Throwable) { done("Не вышло: ${t.message}") }
        }.start()
    }

    fun setHosts(ctx: Context, on: Boolean, done: (String) -> Unit) {
        Ext.setBool(ctx, "adblock_hosts", on)
        if (on) refresh(ctx, done = done)
        else if (RootHosts.enabled(ctx)) RootHosts.syncAsync(ctx, force = true, onDone = done)
        else RootHosts.removeAsync(done)
    }
}

@Composable
fun AdsScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    var all by remember { mutableStateOf(AdBlock.enabled(ctx)) }
    var allNote by remember { mutableStateOf("Без root, через VPN") }
    var hosts by remember { mutableStateOf(Ads.hostsOn(ctx)) }
    var hostsNote by remember { mutableStateOf("Во всей системе, даже без VPN. Нужен root") }
    var white by remember { mutableStateOf(Ext.str(ctx, "ads_white")) }
    var black by remember { mutableStateOf(Ext.str(ctx, "ads_black")) }

    Dialog(onDismissRequest = onBack, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            SubPage("Реклама", onBack = onBack) {
                SectionLabel("Через VPN")
                SettingSwitchRow("Резать рекламу везде", subtitle = allNote, checked = all, onChange = {
                    all = it
                    Ext.setBool(ctx, "adblock", it)
                    allNote = if (it) "Загружаю список…" else "Выключено"
                    AdBlock.apply(ctx) { msg -> allNote = msg }
                })
                AdAppsRow()
                SectionLabel("Root")
                SettingSwitchRow("Реклама через hosts", subtitle = hostsNote, checked = hosts, onChange = { on ->
                    if (on && Ads.foreignHosts()) hostsNote = "Уже работает другая блокировка (AdAway или bindhosts). Сначала выключи её"
                    else {
                        hosts = on
                        hostsNote = if (on) "Включаю…" else "Выключаю…"
                        Ads.setHosts(ctx, on) { msg -> hostsNote = msg.substringBefore('\n') }
                    }
                })
                if (hosts) SettingRow("Обновить список сейчас", onClick = {
                    hostsNote = "Обновляю…"
                    Ads.refresh(ctx, force = true) { msg -> hostsNote = msg.substringBefore('\n') }
                })
                SectionLabel("Чёрный список")
                OutlinedTextField(
                    value = black,
                    onValueChange = { black = it },
                    label = { androidx.compose.material3.Text("Свои домены для блокировки (через пробел)") },
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                )
                SectionLabel("Белый список")
                OutlinedTextField(
                    value = white,
                    onValueChange = { white = it },
                    label = { androidx.compose.material3.Text("Домены, которые не резать (через пробел)") },
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                )
                SettingRow("Сохранить списки", onClick = {
                    Ext.setStr(ctx, "ads_white", white)
                    Ext.setStr(ctx, "ads_black", black)
                    AdBlock.apply(ctx) { msg -> allNote = msg }
                    Ads.refresh(ctx, force = true) { msg -> hostsNote = msg.substringBefore('\n') }
                })
            }
        }
    }
}
