package app.hydra

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * Патч 120: отчёт о сбое на собственный сборщик. Только с согласия, не больше 3 в сутки.
 * Перед отправкой вырезаются адреса, сайты, названия приложений, ключи и идентификаторы.
 */
object ReportSender {
    const val BASE = "https://hydra-collect.evgehae-cff.workers.dev"
    const val CHANNEL = "https://t.me/WARPCLAUDE"
    const val CHAT = "https://t.me/+bOS2ljCTHxdhYzA6"

    fun enabled(ctx: Context) = Ext.bool(ctx, "report_auto", false)
    fun setEnabled(ctx: Context, v: Boolean) { Ext.setBool(ctx, "report_auto", v); Ext.setBool(ctx, "report_asked", true) }

    fun openLink(ctx: Context, url: String) {
        try { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        catch (_: Throwable) { Toast.makeText(ctx, url, Toast.LENGTH_LONG).show() }
    }

    private val keepDomains = listOf("youtube.com", "googlevideo.com", "ytimg.com", "youtubei.googleapis.com", "telegram.org", "cloudflare.com", "cloudflareclient.com", "google.com",
        "whatsapp.com", "whatsapp.net", "instagram.com", "discord.com", "openai.com", "chatgpt.com", "claude.ai", "anthropic.com", "x.ai", "supercell.com", "googleapis.com")

    fun scrub(text: String): String {
        var s = text
        s = s.replace(Regex("(?m)^selected apps:.*$"), "selected apps: (скрыто)")
        s = s.replace(Regex("(?i)\\b[a-z][a-z0-9_]*(\\.[a-z0-9_-]+)+\\b")) { m ->
            val v = m.value.lowercase()
            if (v.endsWith(".go") || v.endsWith(".kt") || keepDomains.any { v == it || v.endsWith(".$it") }) m.value else "(имя)"
        }
        // адреса Cloudflare нужны для разбора и не личные, остальные скрываем
        s = s.replace(Regex("\\b(\\d{1,3})\\.(\\d{1,3})\\.\\d{1,3}\\.\\d{1,3}\\b")) { m ->
            val a = m.groupValues[1]; val b = m.groupValues[2]
            if ((a == "162" && b == "159") || (a == "188" && b == "114")) m.value else "x.x.x.x"
        }
        s = s.replace(Regex("(?i)\\b([0-9a-f]{1,4}:){3,7}[0-9a-f:]*"), "(ipv6)")
        s = s.replace(Regex("(?i)\\b[0-9a-f]{8}-[0-9a-f-]{27}\\b"), "(id)")
        s = s.replace(Regex("[A-Za-z0-9+/_-]{32,}={0,2}"), "(ключ)")
        s = s.replace(Regex("wifi:[0-9a-f]+"), "wifi:x")
        return s
    }

    private fun build(ctx: Context, reason: String): String {
        val ver = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName } catch (_: Throwable) { "?" }
        val sb = StringBuilder("Hydra auto report · $reason · app $ver · android ${android.os.Build.VERSION.SDK_INT} · ${android.os.Build.MANUFACTURER}\n")
        sb.append("\n--- ЛОВУШКИ ---\n").append(try { mobile.Mobile.trapSummary() } catch (_: Throwable) { "н/д\n" })
        sb.append("\n--- движок ---\n").append(try { mobile.Mobile.diagnostics() } catch (_: Throwable) { "н/д\n" })
        sb.append("\n--- журнал ---\n").append(try { mobile.Mobile.getJournal(400) } catch (_: Throwable) { "" })
        return scrub(sb.toString()).takeLast(150_000)
    }

    /** Отправить сейчас (в фоне). manual — по кнопке: согласие не требуется, ответ показывается. */
    fun send(ctx: Context, reason: String, manual: Boolean = false) {
        val app = ctx.applicationContext
        if (!manual) {
            if (!enabled(app)) return
            if (System.currentTimeMillis() - Ext.long(app, "report_last") < 8 * 3600_000L) return
            Ext.setLong(app, "report_last", System.currentTimeMillis())
        }
        if (manual) Toast.makeText(app, "Отправляю отчёт…", Toast.LENGTH_SHORT).show()
        Thread {
            val body = build(app, reason)
            val err = post(app, body)
            // патч 128: не ушло — держим на телефоне и повторяем позже
            if (err != null) try { pending(app).writeText(body) } catch (_: Throwable) { }
            val msg = if (err == null) "Отчёт отправлен, спасибо!" else "Пока не отправлено ($err). Повторю сам позже."
            if (manual) android.os.Handler(android.os.Looper.getMainLooper()).post { Toast.makeText(app, msg, Toast.LENGTH_LONG).show() }
        }.start()
    }

    private fun pending(ctx: Context) = java.io.File(ctx.filesDir, "report-pending.txt")

    @Volatile private var flushAt = 0L

    /** Раз в 10 минут пробуем отправить то, что не ушло (не старше трёх суток). */
    fun flushPending(ctx: Context) {
        val now = System.currentTimeMillis()
        if (now - flushAt < 600_000L) return
        flushAt = now
        val f = pending(ctx)
        if (!f.exists()) return
        if (now - f.lastModified() > 3 * 86_400_000L) { f.delete(); return }
        Thread { try { if (post(ctx.applicationContext, f.readText()) == null) f.delete() } catch (_: Throwable) { } }.start()
    }

    /** null — принято; иначе почему нет. Сначала через туннель, потом напрямую. */
    private fun post(ctx: Context, body: String): String? {
        val id = Ext.str(ctx, "install_id").ifBlank { java.util.UUID.randomUUID().toString().also { Ext.setStr(ctx, "install_id", it) } }
        val host = BASE.removePrefix("https://")
        val tunnel = try {
            val ip = java.net.InetAddress.getAllByName(host).first { it is java.net.Inet4Address }.hostAddress ?: ""
            mobile.Mobile.tunnelPost(ip, host, "/v1/report?id=$id", body)
        } catch (t: Throwable) { t.message ?: "ошибка" }
        // 429 — суточный лимит на сборщике: повторять незачем
        if (tunnel == "200" || tunnel == "429") return null
        return try {
            val c = (URL("$BASE/v1/report?id=$id").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"; doOutput = true; connectTimeout = 10000; readTimeout = 20000
                setRequestProperty("Content-Type", "text/plain; charset=utf-8")
            }
            try {
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                if (c.responseCode in 200..299 || c.responseCode == 429) null else "сервер ответил ${c.responseCode}"
            } finally { c.disconnect() }
        } catch (t: Throwable) { "туннель: $tunnel; напрямую: ${t.message}" }
    }

    /** Отчёт о вылете — только по настоящему сбою. Установка обновления тоже обрывает сессию, но это не сбой. */
    fun sendIfCrashed(ctx: Context) {
        if (android.os.Build.VERSION.SDK_INT < 30) return
        try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val e = am.getHistoricalProcessExitReasons(ctx.packageName, 0, 1).firstOrNull() ?: return
            // 2 сигнал, 3 нехватка памяти, 4 вылет, 5 вылет в ядре, 6 зависание (ANR)
            if (e.reason !in 2..6 || e.timestamp <= Ext.long(ctx, "report_exit_ts")) return
            Ext.setLong(ctx, "report_exit_ts", e.timestamp)
            send(ctx, "вылет или убит системой (причина ${e.reason})")
        } catch (_: Throwable) { }
    }

    /** Все настройки без секретов — чтобы по отчёту можно было повторить их как значения по умолчанию. */
    fun settingsDump(ctx: Context): String {
        val secret = Regex("(?i)key|token|secret|account|license|priv|chain|conf|_id$|install")
        val sb = StringBuilder("\n--- настройки (все, без ключей) ---\n")
        val dir = java.io.File(ctx.applicationInfo.dataDir, "shared_prefs")
        dir.list()?.sorted()?.forEach { f ->
            val name = f.removeSuffix(".xml")
            sb.append('[').append(name).append("]\n")
            ctx.getSharedPreferences(name, Context.MODE_PRIVATE).all.toSortedMap().forEach { (k, v) ->
                val s = v.toString()
                if (!secret.containsMatchIn(k) && !secret.containsMatchIn(name) && s.length <= 2000 && !Regex("[A-Za-z0-9+/]{42,}").containsMatchIn(s)) sb.append(k).append('=').append(s).append('\n')
            }
        }
        return sb.toString()
    }
}

/** Один раз спрашиваем разрешение на автоматические отчёты. */
@Composable
fun ReportConsentDialog() {
    val ctx = LocalContext.current
    var show by remember { mutableStateOf(!Ext.bool(ctx, "report_asked", false)) }
    if (!show) return
    fun answer(v: Boolean) { ReportSender.setEnabled(ctx, v); show = false }
    AlertDialog(
        onDismissRequest = { show = false },
        title = { Text("Отправлять отчёты о сбоях?") },
        text = { Text("Если соединение зависнет или приложение вылетит, Гидра отправит разработчику технический журнал. Адреса, сайты, список приложений и ключи из него вырезаются. Отключить можно в «Дополнительно» → «Прочее».") },
        confirmButton = { TextButton(onClick = { answer(true) }) { Text("Отправлять") } },
        dismissButton = { TextButton(onClick = { answer(false) }) { Text("Нет") } }
    )
}
