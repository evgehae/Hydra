package app.hydra

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Обход ИИ через Smart DNS (ChatGPT / Claude / Grok / Gemini…).
 *
 * Как это работает теперь (один способ, VPN выключать НЕ нужно):
 *  1. Приложение само (его трафик идёт мимо туннеля) спрашивает у каждого Smart DNS адреса сервисов ИИ:
 *     обычным UDP:53, а если не вышло — DoH (формат RFC 8484) и DoT.
 *  2. Настоящая проверка: подключается к выданному адресу по TLS с нужным SNI и смотрит ответ
 *     (открывается / «недоступно в вашей стране» / капча / не подключилось).
 *  3. Включение: DNS туннеля = адреса выбранного Smart DNS, а эти адреса и адреса прокси ИИ
 *     исключаются из туннеля (Android 13+). Остальной трафик идёт через WARP как обычно.
 *  Системный «Частный DNS» остаётся запасным путём (нужны root/WRITE_SECURE_SETTINGS).
 *
 * Список серверов: встроенный + файл dns-providers.json из репозитория (обновляется кнопкой) + свои.
 */
object AiDns {
    private const val TAG = "HydraAiDns"
    private const val REMOTE_URL = "https://api.github.com/repos/evgehae/Hydra/contents/dns-providers.json"
    private val io = Executors.newCachedThreadPool()

    data class Provider(
        val id: String,
        val title: String,
        /** Hostname для Android Private DNS (DoT). */
        val hostname: String,
        /** DoH endpoint. */
        val dohUrl: String,
        /** Известные обычные DNS-адреса (UDP:53) — для DNS внутри туннеля. */
        val plain: List<String> = emptyList(),
        val note: String = "",
        val custom: Boolean = false,
        /** Готовый список адресов (hosts GeoHide), DNS-запросов не требует. */
        val static: Boolean = false,
        /** Если не пусто — сервер используется только для этих сервисов (Null's Proxy — только игры). */
        val only: Set<String> = emptySet()
    )

    data class Service(
        val id: String,
        val title: String,
        val probeDomain: String,
        val domains: List<String>,
        /** Корневые домены, которые отдаём прокси целиком вместе с поддоменами (*.root). */
        val roots: List<String> = emptyList(),
        /** Порты, по которым проверяем живость адреса (игры Supercell ходят на 9339). */
        val ports: List<Int> = listOf(443),
        /** false — у сервиса не HTTPS (игровой протокол): проверяем только TCP-подключение. */
        val tls: Boolean = true
    )

    data class ResolveHit(val domain: String, val ip: String, val isProxyGuess: Boolean)

    enum class Check { OPEN, BLOCKED, TLS_FAIL, NO_CONN }

    /** Результат проверки одного провайдера. */
    data class ProviderProbe(
        val providerId: String,
        val alive: Boolean,
        val latencyMs: Long,
        /** serviceId → реально открывается (подмена + TLS + нет блока страны). */
        val bypass: Map<String, Boolean>,
        val detail: String,
        /** serviceId → короткий статус для экрана («✔», «⛔ страна», «✘»…). */
        val marks: Map<String, String> = emptyMap(),
        /** Обычные DNS-адреса (UDP:53), которые ответили. Если пусто — можно только через DoH/DoT. */
        val dnsIps: List<String> = emptyList(),
        /** Адреса прокси ИИ, которые открылись (их исключаем из туннеля). */
        val proxyIps: List<String> = emptyList(),
        val via: String = "",
        /** UDP:53 перехватывается оператором (ответ по UDP не совпал с DoH): DNS отправляем внутрь туннеля, а не мимо него. */
        val udpHijacked: Boolean = false,
        /** serviceId → адреса прокси, которые ответил сервер на главный домен сервиса и которые реально открылись. */
        val svcIps: Map<String, List<String>> = emptyMap()
    )

    // ─── Список провайдеров ────────────────────────────────────

    /** Проверено по открытым источникам 14–23.11.2026; мёртвые убираются автоматически (проверка + файл из репозитория). */
    private val builtin = listOf(
        Provider("comss", "Comss.one", "dns.comss.one", "https://dns.comss.one/dns-query",
            listOf("212.109.221.20", "212.109.195.93", "94.250.253.55"), "ChatGPT, Claude, Gemini, Grok"),
        Provider("geohide_eu", "GeoHide EU", "eu.geohide.ru", "https://eu.geohide.ru/dns-query",
            listOf("5.175.161.3", "5.175.161.40", "45.13.237.213", "31.25.239.132", "143.20.64.192"), "ChatGPT, Claude, Gemini, Grok"),
        Provider("geohide_us", "GeoHide US", "us.geohide.ru", "https://us.geohide.ru/dns-query",
            listOf("192.255.159.240", "192.255.159.241", "192.3.233.253", "107.175.76.134")),
        Provider("geohide", "GeoHide RU", "geohide.ru", "https://geohide.ru/dns-query",
            listOf("159.194.200.33", "193.233.112.67", "193.233.112.68", "193.233.112.88", "37.230.192.51", "46.8.158.6"),
            "у части узлов проблемы"),
        Provider("magic", "MagicDNS", "api.magicdns.ru", "https://api.magicdns.ru/dns-query",
            listOf("109.120.177.170", "45.88.163.92", "109.120.132.43", "94.249.177.102")),
        Provider("zapret", "Zapret DNS", "dns.zapret.moe", "https://dns.zapret.moe/dns-query", emptyList(),
            "только DoH (с 03.11.2026) — работает через ядро Гидры"),
        Provider("dagami", "Dagami", "dns.dagami.ru", "https://dns.dagami.ru/dns-query", listOf("2.56.122.194", "48.102.213.179")),
        Provider("keyoneday", "KeyOneDay", "dns.keyoneday.ru", "https://dns.keyoneday.ru/dns-query", listOf("2.58.127.63")),
        Provider("pereval", "Перевал", "free.pereval.top", "https://free.pereval.top/dns-query"),
        Provider("malw", "Malw.link", "dns.malw.link", "https://dns.malw.link/dns-query",
            listOf("84.21.189.133", "193.23.209.189")),
        Provider("dnsai", "DNS-AI", "dns.dns-ai.ru", "https://dns.dns-ai.ru/dns-query",
            listOf("194.87.196.13", "45.151.102.219")),
        Provider("dnsai_cf", "DNS-AI (через CF)", "cf.dns-ai.ru", "https://cf.dns-ai.ru/dns-query", emptyList(),
            "только DoH — работает через ядро Гидры"),
        Provider("geodema", "Geodema", "dns.geodema.love", "https://dns.geodema.love/dns-query",
            listOf("179.236.130.10", "179.236.130.11")),
        Provider("wlrus", "WLRus", "dns.wlrus.cfd", "https://dns.wlrus.cfd/dns-query",
            listOf("95.85.240.254", "138.124.254.134")),
        Provider("bezmezhau", "Bezmezhau", "dns.bezmezhau.com", "https://dns.bezmezhau.com/dns-query",
            listOf("181.215.40.49", "31.58.216.201"), "нестабильный"),
        Provider("dagami", "Dagami", "dns.dagami.ru", "https://dns.dagami.ru/dns-query", emptyList(), "найден пользователем, проверяется"),
        Provider("lunemi", "Lunemi", "lunemi.ru", "https://lunemi.ru/dns-query", emptyList(), "найден пользователем, проверяется"),
        Provider("magicdns", "MagicDNS", "dns.magicdns.ru", "https://dns.magicdns.ru:8443/dns-query", emptyList(), "найден пользователем, проверяется"),
        Provider("magicinfo", "MagicInfo", "api.magicinfo.art", "https://api.magicinfo.art:8443/dns-query", emptyList(), "найден пользователем, проверяется"),
        Provider("bezshansov", "Bezshansov", "api.bezshansov.ru", "https://api.bezshansov.ru:8443/dns-query", emptyList(), "найден пользователем, проверяется"),
        Provider("webshift", "WebShift", "d.webshiftvpn.ru", "https://d.webshiftvpn.ru/dns-query", emptyList(),
            "новый, проверен 16.10"),
        Provider("gh_packs", "Мои hosts-пакеты", "", "", emptyList(), "встроенный Supercell + свои импортированные hosts", static = true),
        Provider("gh_eu", "GeoHide EU (список адресов)", "eu.geohide.ru", "", emptyList(), "готовый список, без DNS-запросов", static = true),
        Provider("gh_us", "GeoHide US (список адресов)", "us.geohide.ru", "", emptyList(), "готовый список, без DNS-запросов", static = true),
        Provider("gh_ru", "GeoHide RU (список адресов)", "geohide.ru", "", emptyList(), "готовый список, без DNS-запросов", static = true),
        Provider("cloudflare", "Cloudflare (контроль)", "one.one.one.one", "https://cloudflare-dns.com/dns-query",
            listOf("1.1.1.1", "1.0.0.1"), "без подмены ИИ")
    )

    /** xbox-dns.ru с 10.10.2026 на ИИ отвечает 0.0.0.0, Astracat не отвечает — убраны. */
    private val builtinDead = setOf("xbox", "astracat", "magic2", "keyoneday2", "geohide_old")

    @Volatile var providers: List<Provider> = builtin
        private set

    private fun sp(ctx: Context) = ctx.getSharedPreferences("hydra_aidns", Context.MODE_PRIVATE)

    private fun parseProviders(arr: JSONArray?, custom: Boolean): List<Provider> {
        if (arr == null) return emptyList()
        val res = ArrayList<Provider>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val host = o.optString("host").trim()
            val doh = o.optString("doh").trim()
            if (host.isEmpty() && doh.isEmpty()) continue
            val ips = ArrayList<String>()
            val ia = o.optJSONArray("ip")
            if (ia != null) for (k in 0 until ia.length()) {
                val s = ia.optString(k).trim()
                if (s.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))) ips.add(s)
            }
            val h = host.ifEmpty { doh.substringAfter("://").substringBefore("/") }
            val id = o.optString("id").ifBlank { (if (custom) "c_" else "r_") + h }
            res.add(Provider(id, o.optString("title").ifBlank { h }, h,
                doh.ifEmpty { "https://$h/dns-query" }, ips, o.optString("note"), custom,
                only = (o.optJSONArray("only")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() } ?: emptySet())))
        }
        return res
    }

    /** Пересобрать список: встроенные + из репозитория + свои, минус мёртвые. */
    fun reload(ctx: Context) {
        val s = sp(ctx)
        val dead = HashSet<String>(builtinDead)
        val remote = ArrayList<Provider>()
        try {
            val txt = s.getString("remote", "") ?: ""
            if (txt.isNotBlank()) {
                val o = JSONObject(txt)
                remote.addAll(parseProviders(o.optJSONArray("providers"), false))
                val d = o.optJSONArray("dead")
                if (d != null) for (i in 0 until d.length()) dead.add(d.optString(i))
            }
        } catch (e: Exception) { Log.w(TAG, "remote json: ${e.message}") }
        val own = try { parseProviders(JSONArray(s.getString("custom", "[]") ?: "[]"), true) } catch (e: Exception) { emptyList() }
        val map = LinkedHashMap<String, Provider>()
        for (p in builtin + remote + own) if (p.id !in dead || p.custom) map[p.id] = p
        providers = map.values.toList()
        geminiExtOn = Ext.bool(ctx, "gemini_ext")
        customLines = withAppFallback(ctx, sp(ctx).getString("ov_custom", "") ?: "")
        loadStatics(ctx)
    }

    /** Добавить свой сервер: hostname, IPv4 или https://…/dns-query. null = ок, иначе текст ошибки. */
    fun addCustom(ctx: Context, input: String): String? {
        val t = input.trim()
        if (t.isEmpty()) return "Пусто"
        val isIp = t.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))
        val o = JSONObject()
        when {
            t.startsWith("https://") -> { o.put("doh", t); o.put("host", t.substringAfter("://").substringBefore("/").substringBefore(":")) }
            isIp -> { o.put("host", t); o.put("ip", JSONArray().put(t)); o.put("doh", "") }
            t.matches(Regex("""[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")) -> o.put("host", t)
            else -> return "Нужен hostname, IPv4 или https://…/dns-query"
        }
        o.put("title", o.optString("host"))
        o.put("id", "c_" + o.optString("host"))
        val s = sp(ctx)
        val arr = try { JSONArray(s.getString("custom", "[]") ?: "[]") } catch (e: Exception) { JSONArray() }
        val out = JSONArray()
        for (i in 0 until arr.length()) if (arr.optJSONObject(i)?.optString("id") != o.optString("id")) out.put(arr.get(i))
        out.put(o)
        s.edit().putString("custom", out.toString()).apply()
        reload(ctx)
        return null
    }

    fun removeCustom(ctx: Context, id: String) {
        val s = sp(ctx)
        val arr = try { JSONArray(s.getString("custom", "[]") ?: "[]") } catch (e: Exception) { JSONArray() }
        val out = JSONArray()
        for (i in 0 until arr.length()) if (arr.optJSONObject(i)?.optString("id") != id) out.put(arr.get(i))
        s.edit().putString("custom", out.toString()).apply()
        reload(ctx)
    }

    /** Обновить список серверов из репозитория (api.github.com отдаёт файл и там, где raw.* закрыт). */
    fun syncRemote(ctx: Context, onDone: (Boolean, String) -> Unit) {
        io.execute {
            try {
                val body = Mirror.repoFile("dns-providers.json", "/v1/providers")
                if (body == null) { onDone(false, "Список не скачался ни с GitHub, ни с зеркал"); return@execute }
                val before = providers.size
                if (JSONObject(body).optJSONArray("providers") == null) { onDone(false, "В файле нет списка providers"); return@execute }
                sp(ctx).edit().putString("remote", body).putLong("remote_ts", System.currentTimeMillis()).apply()
                reload(ctx)
                onDone(true, "Список обновлён: серверов ${providers.size} (было $before)")
            } catch (e: Exception) {
                onDone(false, "Не удалось обновить: ${e.message}")
            }
        }
    }

    private val EXACT_ONLY = setOf("claude", "chatgpt")

    val services = listOf(
        Service("chatgpt", "ChatGPT", "chatgpt.com", listOf(
            "chatgpt.com", "www.chatgpt.com", "chat.openai.com", "api.openai.com", "ab.chatgpt.com",
            "cdn.oaistatic.com", "auth.openai.com", "files.oaiusercontent.com", "sentinel.openai.com",
            "ws.chatgpt.com", "android.chat.openai.com", "ios.chat.openai.com", "persistent.oaistatic.com", "auth0.openai.com", "cdn.openai.com"
        ), listOf("chatgpt.com", "openai.com", "oaistatic.com", "oaiusercontent.com")),
        Service("claude", "Claude", "claude.ai", listOf(
            "claude.ai", "www.claude.ai", "api.claude.ai", "api.anthropic.com", "console.anthropic.com", "statsig.anthropic.com",
            "claude.com", "www.claude.com", "api.claude.com", "anthropic.com", "www.anthropic.com", "auth.anthropic.com",
            "claudeusercontent.com", "a-api.anthropic.com", "a-cdn.anthropic.com", "s-cdn.anthropic.com", "assets-proxy.anthropic.com",
            "platform.claude.com", "platform.claude.ai", "downloads.claude.ai"
        ), listOf("claude.ai", "anthropic.com", "claude.com")),
        Service("grok", "Grok", "grok.com", listOf(
            "grok.com", "www.grok.com", "assets.grok.com", "x.ai", "www.x.ai", "api.x.ai", "accounts.x.ai", "assets.x.ai", "grok.x.ai", "grok.x.com"
        ), listOf("grok.com", "x.ai")),
        Service("gemini", "Gemini", "gemini.google.com", listOf(
            "gemini.google.com", "gemini.google", "bard.google.com", "aistudio.google.com", "ai.google.dev",
            "notebooklm.google.com", "notebooklm.google", "notebook.google.com", "makersuite.google.com",
            "generativelanguage.googleapis.com", "alkalimakersuite-pa.clients6.google.com", "alkalicore-pa.clients6.google.com",
            "geminiweb-pa.clients6.google.com", "geminiweb-pa.clients.google.com", "webchannel-alkalimakersuite-pa.clients6.google.com",
            "people-pa.clients6.google.com", "waa-pa.clients6.google.com", "signaler-pa.clients6.google.com", "apis.google.com",
            "suggestqueries.google.com", "assistant-s3-pa.googleapis.com", "proactivebackend-pa.googleapis.com",
            "robinfrontend-pa.googleapis.com", "notebooklm-pa.googleapis.com", "notebook-pa.googleapis.com",
            "labs.google", "labs.google.com", "flow.google", "flow.google.com", "jules.google", "jules.google.com", "deepmind.google", "deepmind.com",
            "generativeai.google", "aisandbox-pa.googleapis.com", "aitestkitchen.withgoogle.com",
            "stitch.withgoogle.com", "opal.google", "opal.google.com", "opal.withgoogle.com",
            "lookerstudio.google.com", "datastudio.google.com", "daily-cloudcode-pa.googleapis.com",
            "appcatalyst.pa.googleapis.com", "developerprofiles-pa.googleapis.com", "geller-pa.googleapis.com"
        )),
        Service("copilot", "Copilot", "copilot.microsoft.com", listOf("copilot.microsoft.com")),
        Service("perplexity", "Perplexity", "www.perplexity.ai", listOf("www.perplexity.ai", "perplexity.ai"), listOf("perplexity.ai")),
        Service("supercell", "Игры Supercell", "gamea.clashofclans.com", listOf(
            "gamea.clashofclans.com", "game.brawlstarsgame.com", "game.clashroyaleapp.com", "game.squadbustersgame.com",
            "game.boombeachgame.com", "game.mocogame.com", "accounts.supercell.com", "id.supercell.com", "cdn.id.supercell.com",
            "security.id.supercell.com", "store.supercell.com", "clashofclans.inbox.supercell.com", "service.supercell.net",
            "game-assets.clashofclans.com", "game-assets.brawlstarsgame.com", "game-assets.clashroyaleapp.com"
        ), emptyList(), listOf(443, 9339), false),
        // 4PDA: форум отдаёт страницу 451 по стране клиента. Через WARP-выход он видит РФ, поэтому нужен прокси с нероссийским выходом.
        Service("4pda", "4PDA", "4pda.to", listOf("4pda.to", "www.4pda.to", "4pda.ws", "4pda.ru", "s.4pda.to", "cdn.4pda.to", "appbk.4pda.to"),
            listOf("4pda.to")),
    )

    /** Какие разделы списка GeoHide относятся к сервису (по слову в названии раздела). */
    private val svcSection = mapOf("chatgpt" to "chatgpt", "claude" to "claude", "grok" to "grok",
        "gemini" to "gemini", "supercell" to "supercell", "copilot" to "copilot", "4pda" to "4pda")

    /** Сервисы, включённые по умолчанию (4PDA — только для теста, включается вручную). */
    private val defaultServices = setOf("chatgpt", "claude", "grok", "gemini", "supercell", "4pda")

    /** Включённые сервисы; один раз добавляет игры Supercell тем, у кого уже сохранён старый набор. */
    fun enabledServices(ctx: Context): Set<String> {
        val prefs = Prefs(ctx)
        var cur = prefs.aiDnsServices.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        if (cur.isEmpty()) cur = defaultServices
        if (!sp(ctx).getBoolean("svc_v8", false)) {
            cur = cur + "supercell"
            prefs.aiDnsServices = cur.joinToString(",")
            sp(ctx).edit().putBoolean("svc_v8", true).apply()
        }
        if (!sp(ctx).getBoolean("svc_v14", false)) {
            cur = cur + "4pda"
            prefs.aiDnsServices = cur.joinToString(",")
            sp(ctx).edit().putBoolean("svc_v14", true).apply()
        }
        // 4PDA не должен сидеть на hosts по умолчанию — только Smart DNS (Перевал)
        if (!sp(ctx).getBoolean("hosts_4pda_off_v1", false)) {
            Ext.setBool(ctx, "hosts_4pda", false)
            sp(ctx).edit().putBoolean("hosts_4pda_off_v1", true).apply()
        }
        // Патч 81: Smart DNS (Перевал и др.) отдавал для 4PDA настоящие адреса Cloudflare, а через WARP сайт видит РФ.
        // Рабочий путь: прокси вне РФ из встроенного пакета (hosts), поэтому включаем его один раз.
        if (!sp(ctx).getBoolean("hosts_4pda_on_v2", false)) {
            Ext.setBool(ctx, "hosts_4pda", true)
            sp(ctx).edit().putBoolean("hosts_4pda_on_v2", true).apply()
        }
        cur = cur.filter { id -> services.any { it.id == id } }.toSet()
        return cur
    }

    fun provider(id: String) = providers.find { it.id == id } ?: providers.first()

    // ─── DNS: формат пакетов ───────────────────────────────────

    fun buildQuery(name: String, type: Int = 1): ByteArray {
        val out = ByteArrayOutputStream()
        val id = (System.nanoTime() and 0xffff).toInt()
        out.write(id shr 8); out.write(id and 0xff)
        out.write(0x01); out.write(0x00)           // RD
        out.write(0); out.write(1)                 // QDCOUNT
        for (i in 0 until 6) out.write(0)          // AN/NS/AR
        for (label in name.trimEnd('.').split('.')) {
            val b = label.toByteArray(Charsets.US_ASCII)
            out.write(b.size); out.write(b, 0, b.size)
        }
        out.write(0)
        out.write(type shr 8); out.write(type and 0xff)
        out.write(0); out.write(1)                 // IN
        return out.toByteArray()
    }

    private fun u16(r: ByteArray, i: Int) = ((r[i].toInt() and 0xff) shl 8) or (r[i + 1].toInt() and 0xff)

    private fun skipName(r: ByteArray, start: Int): Int {
        var i = start
        while (i < r.size) {
            val l = r[i].toInt() and 0xff
            if (l == 0) return i + 1
            if ((l and 0xC0) == 0xC0) return i + 2
            i += 1 + l
        }
        return i
    }

    fun parseA(r: ByteArray): List<String> {
        if (r.size < 12) return emptyList()
        if ((r[3].toInt() and 0x0f) != 0) return emptyList()
        val qd = u16(r, 4)
        val an = u16(r, 6)
        var i = 12
        for (q in 0 until qd) { i = skipName(r, i) + 4 }
        val res = ArrayList<String>()
        for (a in 0 until an) {
            if (i >= r.size) break
            i = skipName(r, i)
            if (i + 10 > r.size) break
            val t = u16(r, i)
            val rd = u16(r, i + 8)
            i += 10
            if (t == 1 && rd == 4 && i + 4 <= r.size) {
                res.add("${r[i].toInt() and 0xff}.${r[i + 1].toInt() and 0xff}.${r[i + 2].toInt() and 0xff}.${r[i + 3].toInt() and 0xff}")
            }
            i += rd
        }
        return res
    }

    // ─── DNS: транспорты ───────────────────────────────────────

    fun udpA(server: String, name: String, timeoutMs: Int = 2500): List<String> {
        return try {
            DatagramSocket().use { s ->
                s.soTimeout = timeoutMs
                val q = buildQuery(name)
                s.send(DatagramPacket(q, q.size, InetAddress.getByName(server), 53))
                val buf = ByteArray(1500)
                val p = DatagramPacket(buf, buf.size)
                s.receive(p)
                // Патч 54: ответ должен прийти от того же сервера и с тем же ID, что и запрос
                if (p.length < 12 || buf[0] != q[0] || buf[1] != q[1]) emptyList<String>()
                else parseA(buf.copyOf(p.length))
            }
        } catch (e: Exception) { emptyList() }
    }

    /** DoH в формате RFC 8484 (его понимают все; JSON-формат — нет, из-за него живые серверы казались «мёртвыми»). */
    fun dohWireA(dohUrl: String, name: String, timeoutMs: Int = 5000): List<String> {
        val q = Base64.encodeToString(buildQuery(name), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        val base = dohUrl.trim()
        val url = base + (if (base.contains('?')) "&" else "?") + "dns=" + q
        val conn = try { URL(url).openConnection() as HttpURLConnection } catch (e: Exception) { return emptyList() }
        return try {
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.setRequestProperty("Accept", "application/dns-message")
            conn.setRequestProperty("User-Agent", "Hydra-AiDns/2")
            if (conn.responseCode !in 200..299) emptyList() else parseA(conn.inputStream.readBytes())
        } catch (e: Exception) { emptyList() } finally { conn.disconnect() }
    }

    /** DoH JSON (запасной, для нестандартных вроде api.magicinfo.art/rpc). */
    fun dohA(dohUrl: String, name: String, timeoutMs: Int = 8000): List<String> {
        val base = dohUrl.trim()
        val url = base.trimEnd('?') + (if (base.contains('?')) "&" else "?") +
            "name=" + URLEncoder.encode(name, "UTF-8") + "&type=A"
        val conn = try { URL(url).openConnection() as HttpURLConnection } catch (e: Exception) { return emptyList() }
        return try {
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.setRequestProperty("Accept", "application/dns-json, application/json, */*")
            conn.setRequestProperty("User-Agent", "Hydra-AiDns/2")
            if (conn.responseCode !in 200..299) return emptyList()
            val ans = JSONObject(conn.inputStream.bufferedReader().readText()).optJSONArray("Answer") ?: return emptyList()
            val res = ArrayList<String>()
            for (i in 0 until ans.length()) {
                val o = ans.getJSONObject(i)
                if (o.optInt("type") == 1) {
                    val d = o.optString("data")
                    if (d.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))) res.add(d)
                }
            }
            res
        } catch (e: Exception) { emptyList() } finally { conn.disconnect() }
    }

    fun dotA(host: String, name: String, timeoutMs: Int = 5000): List<String> {
        return try {
            val raw = Socket()
            raw.connect(InetSocketAddress(host, 853), timeoutMs)
            raw.soTimeout = timeoutMs
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, 853, true) as SSLSocket
            ssl.use { s ->
                s.startHandshake()
                // Патч 54: сверяем имя в сертификате (раньше подставной ответ оператора проходил проверку)
                if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, s.session)) return@use emptyList<String>()
                val q = buildQuery(name)
                val o = s.outputStream
                o.write(q.size shr 8); o.write(q.size and 0xff); o.write(q, 0, q.size); o.flush()
                val ins = DataInputStream(s.inputStream)
                val len = ins.readUnsignedShort()
                val b = ByteArray(len)
                ins.readFully(b)
                if (b.size < 12 || b[0] != q[0] || b[1] != q[1]) emptyList<String>() else parseA(b)
            }
        } catch (e: Exception) { emptyList() }
    }

    data class Resolved(val ips: List<String>, val via: String, val ms: Long, val dnsIps: List<String> = emptyList())

    /** Кандидаты на обычный DNS: известные + адреса самого hostname. */
    private fun plainCandidates(p: Provider): List<String> {
        if (p.static) return emptyList()
        val res = LinkedHashSet<String>(p.plain)
        if (!p.hostname.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))) {
            try {
                for (a in InetAddress.getAllByName(p.hostname)) {
                    val h = a.hostAddress ?: continue
                    if (h.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))) res.add(h)
                }
            } catch (_: Exception) {}
        } else res.add(p.hostname)
        return res.toList()
    }

    /** Спросить все адреса одновременно: быстрые живые первыми, мёртвые не задерживают (раньше Geodema ждал 2,6 с из-за мёртвого адреса). */
    private fun udpRace(ips: List<String>, name: String): List<Pair<String, List<String>>> {
        val res = java.util.concurrent.CopyOnWriteArrayList<Pair<String, List<String>>>()
        if (ips.isEmpty()) return emptyList()
        val latch = java.util.concurrent.CountDownLatch(ips.size)
        ips.forEach { ip ->
            io.execute {
                try { val r = udpA(ip, name, 2500); if (r.isNotEmpty()) res.add(ip to r) } finally { latch.countDown() }
            }
        }
        try { latch.await(2800, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
        return res.toList()
    }

    /** Спросить имя у провайдера любым способом: UDP (гонка по всем адресам) → DoH(wire) → DoH(JSON) → DoT. */
    fun resolveAny(p: Provider, name: String, plain: List<String> = plainCandidates(p)): Resolved {
        val t0 = System.currentTimeMillis()
        val race = udpRace(plain.take(6), name)
        if (race.isNotEmpty()) {
            return Resolved(race[0].second, "UDP", System.currentTimeMillis() - t0, race.map { it.first }.take(2))
        }
        var r = dohWireA(p.dohUrl, name)
        if (r.isNotEmpty()) return Resolved(r, "DoH", System.currentTimeMillis() - t0)
        r = dohA(p.dohUrl, name)
        if (r.isNotEmpty()) return Resolved(r, "DoH", System.currentTimeMillis() - t0)
        r = dotA(p.hostname, name)
        if (r.isNotEmpty()) return Resolved(r, "DoT", System.currentTimeMillis() - t0)
        return Resolved(emptyList(), "", System.currentTimeMillis() - t0)
    }

    /** «Настоящие» адреса (без подмены): Cloudflare. */
    fun baselineA(name: String): List<String> {
        var r = udpA("1.1.1.1", name)
        if (r.isEmpty()) r = udpA("8.8.8.8", name)
        if (r.isEmpty()) r = dohWireA("https://cloudflare-dns.com/dns-query", name)
        return r
    }

    /** Грубо: адрес из диапазонов Amazon (настоящие серверы Supercell). Они меняются от запроса к запросу и НЕ являются прокси. */
    private val awsFirst = setOf(3, 13, 15, 16, 18, 34, 35, 44, 50, 52, 54, 98, 99)
    fun isAws(ip: String): Boolean = ip.substringBefore('.').toIntOrNull()?.let { it in awsFirst } ?: false

    /** Адреса-«заглушки» Cloudflare: на них резолвер 1.1.1.1 (и DNS внутри туннеля) отдаёт 4pda.to и chatgpt.com, а дальше идёт страница 451. */
    fun isStub(ip: String): Boolean = ip.startsWith("8.47.69.") || ip.startsWith("8.6.112.")

    private fun looksLikeProxy(ip: String, baseline: Set<String>, svcId: String = ""): Boolean {
        if (svcId == "supercell" && isAws(ip)) return false
        if (svcId == "4pda" && (isStub(ip) || isSharedRange(ip) || ip.contains(':'))) return false
        if (ip in baseline) return false
        if (ip.startsWith("10.") || ip.startsWith("192.168.") || ip.startsWith("127.") || ip == "0.0.0.0") return false
        if (ip.startsWith("172.")) {
            val second = ip.split(".").getOrNull(1)?.toIntOrNull() ?: 0
            if (second in 16..31) return false
        }
        return true
    }

    private val blockMarkers = listOf(
        "unsupported_country", "unsupported_location", "location=unsupported",
        "not available in your country", "isn't available in your country", "not available in your region",
        "unavailable in your region", "google.com/sorry", "недоступен в вашей стране"
    )

    /** Подключение к адресу с нужным SNI и взгляд на ответ: это и есть «открывается ли». Сертификат должен быть выписан на этот домен. */
    fun httpsCheck(ip: String, host: String, slow: Boolean = false): Check {
        val connectMs = if (slow) 9000 else 3500
        val readMs = if (slow) 12000 else 4500
        val raw = Socket()
        try {
            raw.connect(InetSocketAddress(ip, 443), connectMs)
            raw.soTimeout = readMs
        } catch (e: Exception) {
            try { raw.close() } catch (_: Exception) {}
            return Check.NO_CONN
        }
        return try {
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, 443, true) as SSLSocket
            ssl.use { s ->
                try { s.startHandshake() } catch (e: Exception) { return@use Check.TLS_FAIL }
                val okName = try { HttpsURLConnection.getDefaultHostnameVerifier().verify(host, s.session) } catch (e: Exception) { false }
                if (!okName) return@use Check.TLS_FAIL
                val req = "GET / HTTP/1.1\r\nHost: $host\r\nUser-Agent: Mozilla/5.0 (Linux; Android 15)\r\n" +
                    "Accept: text/html\r\nConnection: close\r\n\r\n"
                s.outputStream.write(req.toByteArray()); s.outputStream.flush()
                val buf = ByteArray(6000)
                var n = 0
                try {
                    while (n < buf.size) {
                        val k = s.inputStream.read(buf, n, buf.size - n)
                        if (k <= 0) break
                        n += k
                    }
                } catch (_: Exception) {}
                if (n == 0) return@use Check.TLS_FAIL
                val txt = String(buf, 0, n, Charsets.ISO_8859_1).lowercase()
                if (!txt.startsWith("http/")) Check.TLS_FAIL
                else if (blockMarkers.any { txt.contains(it) }) Check.BLOCKED
                else Check.OPEN
            }
        } catch (e: Exception) {
            Check.TLS_FAIL
        }
    }

    // ─── Готовые списки адресов GeoHide (hosts) ────────────────

    @Volatile private var statics: Map<String, Map<String, List<String>>> = emptyMap()    // регион → домен → адреса
    @Volatile private var sections: Map<String, Map<String, List<String>>> = emptyMap()   // регион → раздел → домены

    private fun parseHosts(text: String): Triple<String, Map<String, List<String>>, Map<String, List<String>>> {
        var region = ""
        var sec = ""
        val map = LinkedHashMap<String, MutableList<String>>()
        val secs = LinkedHashMap<String, MutableList<String>>()
        val ipRe = Regex("""\d{1,3}(\.\d{1,3}){3}""")
        for (raw in text.lineSequence()) {
            val l = raw.trim()
            if (l.isEmpty()) continue
            if (l.startsWith("#")) {
                val t = l.trimStart('#').trim()
                if (t.startsWith("Регион серверов:")) region = t.substringAfter(":").trim().lowercase()
                else if (!t.matches(Regex("""[0-9a-fA-F:.]+""")) && !t.startsWith("Последнее") && !t.startsWith("Эти IP") &&
                    !t.startsWith("Остальные") && !t.contains("hosts file")) sec = t
                continue
            }
            val parts = l.split(Regex("\\s+"))
            if (parts.size < 2 || !parts[0].matches(ipRe)) continue
            for (d in parts.drop(1)) {
                val dd = d.lowercase()
                val lst = map.getOrPut(dd) { ArrayList() }
                if (parts[0] !in lst) lst.add(parts[0])
                if (sec.isNotEmpty()) {
                    val sl = secs.getOrPut(sec) { ArrayList() }
                    if (dd !in sl) sl.add(dd)
                }
            }
        }
        return Triple(region, map, secs)
    }

    /** Загрузить списки: свежие из памяти приложения, а если их нет — встроенные (от 14.10.2026). */
    fun loadStatics(ctx: Context) {
        val st = LinkedHashMap<String, Map<String, List<String>>>()
        val sc = LinkedHashMap<String, Map<String, List<String>>>()
        for (reg in listOf("eu", "us", "ru")) {
            val text = try {
                val f = java.io.File(ctx.filesDir, "gh_$reg.hosts")
                if (f.exists() && f.length() > 100) f.readText() else ctx.assets.open("gh_$reg.hosts").bufferedReader().readText()
            } catch (e: Exception) { "" }
            if (text.isBlank()) continue
            val (r, map, secs) = parseHosts(text)
            val key = r.ifBlank { reg }
            st[key] = map; sc[key] = secs
        }
        // встроенный пакет (Supercell) + свои импортированные hosts
        val own = try { java.io.File(ctx.filesDir, "packs.hosts").let { if (it.exists()) it.readText() else "" } } catch (_: Exception) { "" }
        val (_, pm, ps) = parseHosts(BUILTIN_PACK + "\n" + own)
        st["packs"] = pm; sc["packs"] = ps
        statics = st; sections = sc
    }

    /** Адреса из hosts-пакетов, мёртвые на обоих портах (проверка игр 20.12: 9339 ✘ · 443 ✘ с трёх телефонов, МТС, МегаФон, Билайн). */
    private val DEAD_PACK_IPS = setOf("2.27.118.34")

    /** Встроенный hosts-пакет: Supercell + Gemini (рабочие IP GeoHide/сторонние) + 4PDA.
     *  Gemini: robinfrontend-pa → 194.110.174.114 (проверено через туннель 13.12); старые 45.155.204.190 / 37.230.192.51 мертвы и убраны; не трогаем youtube/accounts. */
    private const val BUILTIN_PACK = """# Supercell
62.233.36.83 game.brawlstarsgame.com
62.233.36.84 game.brawlstarsgame.com
81.17.20.82 game.clashroyaleapp.com
81.17.20.84 game.squadbustersgame.com
81.17.20.86 gamea.clashofclans.com
2.27.118.34 accounts.supercell.com
2.27.118.34 cdn.id.supercell.com
2.27.118.34 clashofclans.inbox.supercell.com
2.27.118.34 game-assets.brawlstarsgame.com
2.27.118.34 game-assets.clashofclans.com
2.27.118.34 game-assets.clashroyaleapp.com
2.27.118.34 game.boombeachgame.com
2.27.118.34 game.mocogame.com
2.27.118.34 security.id.supercell.com
2.27.118.34 store.supercell.com

# Google Gemini AI
194.110.174.114 robinfrontend-pa.googleapis.com

# 4PDA (геоблок): прокси bezmezhau, выход вне РФ. Напрямую у МТС не открывается, только через туннель.
143.20.64.55 4pda.to
143.20.64.55 www.4pda.to
143.20.64.55 appbk.4pda.to
"""

    private fun httpGetText(url: String): String? = try {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000; readTimeout = 15000
            setRequestProperty("User-Agent", "Hydra-AiDns/3")
        }
        try { if (c.responseCode in 200..299) c.inputStream.bufferedReader().readText() else null } finally { c.disconnect() }
    } catch (e: Exception) { null }

    /** Добавить свои hosts: ссылка (https://…/hosts) или вставленный текст «ip домен». Новые адреса сразу попадают в проверку. */
    fun importHosts(ctx: Context, input: String, onDone: (String) -> Unit) {
        io.execute {
            val raw = input.trim()
            val text = if (raw.startsWith("http://") || raw.startsWith("https://")) httpGetText(raw) else raw
            if (text.isNullOrBlank()) { onDone("Не удалось скачать список"); return@execute }
            val (_, map, _) = parseHosts(text)
            if (map.isEmpty()) { onDone("Не нашёл строк вида «ip домен»"); return@execute }
            try {
                val f = java.io.File(ctx.filesDir, "packs.hosts")
                f.writeText((if (f.exists()) f.readText() + "\n" else "") + text + "\n")
            } catch (_: Exception) {}
            loadStatics(ctx)
            onDone("Добавлено доменов: ${map.size}. Нажми «Найти лучший», чтобы они попали в проверку.")
        }
    }

    fun clearImportedHosts(ctx: Context) {
        try { java.io.File(ctx.filesDir, "packs.hosts").delete() } catch (_: Exception) {}
        loadStatics(ctx)
    }

    /** Коротко: какие разделы и сколько доменов в hosts-пакетах. */
    fun packSummary(): String {
        val secs = sections["packs"] ?: return "пусто"
        return secs.entries.joinToString(" · ") { "${it.key}: ${it.value.size}" }.ifEmpty { "пусто" }
    }

    /** Свежие списки GeoHide + доп. источники (ImMALWARE). Gemini/4PDA из BUILTIN_PACK всегда в packs. */
    fun syncGeoHide(ctx: Context): String {
        fun get(url: String): String? = try {
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000; readTimeout = 15000
                setRequestProperty("User-Agent", "Hydra-AiDns/3")
            }
            try { if (c.responseCode in 200..299) c.inputStream.bufferedReader().readText() else null } finally { c.disconnect() }
        } catch (e: Exception) { null }
        val urls = ArrayList<String>()
        val listing = get("https://api.github.com/repos/Internet-Helper/GeoHideDNS/contents/hosts")
        if (listing != null) try {
            val arr = JSONArray(listing)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("type") == "file") urls.add(o.optString("download_url"))
            }
        } catch (_: Exception) {}
        if (urls.isEmpty()) {
            urls.add("https://raw.githubusercontent.com/Internet-Helper/GeoHideDNS/main/hosts/hosts")
            urls.add("https://raw.githubusercontent.com/Internet-Helper/GeoHideDNS/master/hosts/hosts")
        }
        // Доп. источник: ImMALWARE (Gemini + игры)
        urls.add("https://raw.githubusercontent.com/ImMALWARE/dns.malw.link/master/hosts")
        var saved = 0
        val geminiKeys = listOf("gemini", "bard", "aistudio", "notebooklm", "makersuite", "generativelanguage",
            "alkali", "aisandbox", "aitestkitchen", "flow.google", "labs.google", "deepmind", "jules", "stitch", "opal", "lookerstudio", "datastudio")
        val mergeLines = ArrayList<String>()
        for (u in urls.filter { it.isNotBlank() }.distinct().take(10)) {
            val body = get(u) ?: Mirror.jsdelivr(u)?.let { get(it) } ?: continue
            val (region, map, _) = parseHosts(body)
            if (region in listOf("eu", "us", "ru") && map.size >= 50) {
                try { java.io.File(ctx.filesDir, "gh_$region.hosts").writeText(body); saved++ } catch (_: Exception) {}
            }
            // вытаскиваем Gemini/4PDA/игры из любого источника в packs
            for ((dom, ips) in map) {
                val d = dom.lowercase()
                val interesting = d.contains("4pda") || geminiKeys.any { d.contains(it) } ||
                    d.contains("clashofclans") || d.contains("brawlstars") || d.contains("clashroyale") ||
                    d.contains("supercell")
                if (!interesting) continue
                for (ip in ips.take(4)) {
                    if (ip == "0.0.0.0" || ip.startsWith("127.")) continue
                    mergeLines.add("$ip $d")
                }
            }
        }
        if (mergeLines.isNotEmpty()) {
            try {
                val f = java.io.File(ctx.filesDir, "packs.hosts")
                val prev = if (f.exists()) f.readText() else ""
                val block = "# auto-merged " + java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date()) + "\n" +
                    mergeLines.distinct().joinToString("\n") + "\n"
                // не раздуваем бесконечно: оставляем хвост + новый блок
                val kept = if (prev.length > 80_000) prev.takeLast(40_000) else prev
                f.writeText(kept + "\n" + block)
                saved++
            } catch (_: Exception) {}
        }
        if (saved > 0) { sp(ctx).edit().putLong("gh_ts", System.currentTimeMillis()).apply(); loadStatics(ctx) }
        return if (saved > 0) "hosts: обновлено источников $saved" else "hosts: не удалось скачать (остались прежние + встроенные)"
    }

    /** Кнопка «Обновить список»: серверы из репозитория Гидры + свежие адреса GeoHide. */
    fun syncAll(ctx: Context, onDone: (String) -> Unit) {
        syncRemote(ctx) { ok, msg ->
            io.execute {
                val gh = try { syncGeoHide(ctx) } catch (t: Throwable) { "списки GeoHide: ошибка ${t.message}" }
                reload(ctx)
                onDone((if (ok) "$msg. " else "") + gh)
            }
        }
    }

    /** Домены сервиса: свои + все из соответствующих разделов GeoHide. */
    // ─── Защита от побочного ущерба (патч 53) ──────────────────────────────────────────────────────────────
    // Отчёты 06–07.12: пока Gemini/ChatGPT/Claude шли через WebShift (один прокси 31.31.207.68 на ВСЕ имена), YouTube
    // «не грузился», хотя проверки ядра были зелёными; через «Перевал» всё работало. Виноваты общие домены Google
    // (people-pa, waa-pa, apis.google.com …), которыми пользуется YouTube и аккаунт Google, и реальные адреса Google,
    // уходившие мимо туннеля. Теперь такие имена в карту не попадают, а общие диапазоны не исключаются из туннеля.

    /** Расширенный набор Google для Gemini (может ломать YouTube/аккаунт Google). По умолчанию выключен. */
    @Volatile var geminiExtOn: Boolean = false

    private val protectedParts = listOf(
        "youtube", "ytimg", "googlevideo", "ggpht", "gstatic", "googleusercontent", "gvt1.", "gvt2.",
        "doubleclick", "googleadservices", "googlesyndication", "google-analytics", "googletagmanager",
        "play.google.com", "accounts.google.", "www.google.", "clients1.google.", "clients2.google.", "clients3.google.",
        "clients4.google.", "connectivitycheck", "android.clients.google", "mtalk.google", "fcm.googleapis", "play.googleapis",
        "firebase", "app-measurement", "telegram.org", "t.me", "whatsapp", "instagram", "facebook", "fbcdn", "discord"
    )
    private val geminiShared = setOf(
        "apis.google.com", "people-pa.clients6.google.com", "waa-pa.clients6.google.com", "signaler-pa.clients6.google.com",
        "suggestqueries.google.com", "assistant-s3-pa.googleapis.com", "geller-pa.googleapis.com"
    )

    fun isProtectedDomain(d0: String): Boolean {
        val d = d0.lowercase().removePrefix("*.")
        if (d in geminiShared) return !geminiExtOn
        return protectedParts.any { d.contains(it) }
    }

    /** Убрать из карты строки «домен=адреса» с защищёнными именами (чистит и старые сохранённые карты). */
    fun sanitize(text: String): String =
        text.lines().filter { l ->
            val d = l.substringBefore('=').trim()
            d.isEmpty() || !isProtectedDomain(d)
        }.joinToString("\n")

    private val sharedRanges: List<Pair<Long, Int>> by lazy {
        fun r(s: String): Pair<Long, Int> {
            val (ip, p) = s.split('/')
            val o = ip.split('.').map { it.toLong() }
            return ((o[0] shl 24) or (o[1] shl 16) or (o[2] shl 8) or o[3]) to p.toInt()
        }
        listOf(
            "142.250.0.0/15", "172.217.0.0/16", "74.125.0.0/16", "108.177.0.0/17", "173.194.0.0/16", "64.233.160.0/19",
            "209.85.128.0/17", "216.58.192.0/19", "216.239.32.0/19", "192.178.0.0/15", "172.253.0.0/16", "8.8.4.0/24", "8.8.8.0/24",
            "104.16.0.0/13", "104.24.0.0/14", "172.64.0.0/13", "162.159.0.0/16", "188.114.96.0/20", "8.6.112.0/24",
            "8.47.69.0/24", "1.1.1.0/24", "1.0.0.0/24", "141.101.64.0/18", "108.162.192.0/18", "190.93.240.0/20",
            "198.41.128.0/17", "103.21.244.0/22", "103.22.200.0/22", "103.31.4.0/22", "173.245.48.0/20"
        ).map { r(it) }
    }

    /** Адрес общего диапазона (Google/Cloudflare): такие адреса НЕ исключаем из туннеля — их делят тысячи других сервисов. */
    fun isSharedRange(ip: String): Boolean {
        val o = ip.split('.')
        if (o.size != 4) return false
        val v = try { (o[0].toLong() shl 24) or (o[1].toLong() shl 16) or (o[2].toLong() shl 8) or o[3].toLong() } catch (_: Exception) { return false }
        return sharedRanges.any { (base, p) -> val mask = (-1L shl (32 - p)) and 0xFFFFFFFFL; (v and mask) == (base and mask) }
    }

    fun serviceDomains(svc: Service): List<String> {
        val extra = LinkedHashSet<String>()
        val kw = svcSection[svc.id]
        if (kw != null) for (regSecs in sections.values) for ((name, doms) in regSecs) if (name.contains(kw, true)) extra.addAll(doms)
        return (svc.domains + extra).distinct().filter { !isProtectedDomain(it) }
    }

    private val resPool = java.util.concurrent.Executors.newFixedThreadPool(10)

    fun tcpAlive(ip: String, ports: List<Int>): Boolean {
        for (port in ports) {
            val s = Socket()
            try { s.connect(InetSocketAddress(ip, port), 2500); return true } catch (_: Exception) { } finally { try { s.close() } catch (_: Exception) {} }
        }
        return false
    }

    /** Страна, в которой Cloudflare «видит» нас через этот адрес (loc= из /cdn-cgi/trace). Для ChatGPT и Claude. */
    fun traceLoc(ip: String, host: String): String? {
        return try {
            val raw = Socket()
            raw.connect(InetSocketAddress(ip, 443), 3500)
            raw.soTimeout = 4500
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, 443, true) as SSLSocket
            ssl.use { s ->
                s.startHandshake()
                val req = "GET /cdn-cgi/trace HTTP/1.1\r\nHost: $host\r\nUser-Agent: Mozilla/5.0\r\nConnection: close\r\n\r\n"
                s.outputStream.write(req.toByteArray()); s.outputStream.flush()
                val buf = ByteArray(3000)
                var n = 0
                try {
                    while (n < buf.size) {
                        val k = s.inputStream.read(buf, n, buf.size - n)
                        if (k <= 0) break
                        n += k
                    }
                } catch (_: Exception) {}
                Regex("""(?m)^loc=([A-Z]{2})""").find(String(buf, 0, n, Charsets.ISO_8859_1))?.groupValues?.get(1)
            }
        } catch (e: Exception) { null }
    }

    private fun checkOpen(svc: Service, ip: String): Check =
        if (svc.tls) httpsCheck(ip, svc.probeDomain) else if (tcpAlive(ip, svc.ports)) Check.OPEN else Check.NO_CONN

    // ─── Проверка провайдеров ──────────────────────────────────

    private fun probeStatic(p: Provider, svcs: List<Service>): ProviderProbe {
        val reg = p.id.removePrefix("gh_")
        val map = statics[reg]
        if (map.isNullOrEmpty()) return ProviderProbe(p.id, false, 0, emptyMap(), "список не загружен — нажми «Обновить список»")
        val bypass = linkedMapOf<String, Boolean>()
        val marks = linkedMapOf<String, String>()
        val proxies = LinkedHashSet<String>()
        val svcIpsMap = LinkedHashMap<String, List<String>>()
        val t0 = System.currentTimeMillis()
        for (svc in svcs) {
            val ips = map[svc.probeDomain] ?: emptyList()
            if (ips.isEmpty()) { bypass[svc.id] = false; marks[svc.id] = "✘ нет в списке"; continue }
            val alive = ips.filter { tcpAlive(it, svc.ports) }
            if (alive.isEmpty()) { bypass[svc.id] = false; marks[svc.id] = "✘ прокси не отвечает"; continue }
            val chk = checkOpen(svc, alive.first())
            var loc: String? = null
            if (chk == Check.OPEN && (svc.id == "chatgpt" || svc.id == "claude")) loc = traceLoc(alive.first(), svc.probeDomain)
            val ok = chk == Check.OPEN && loc != "RU"
            bypass[svc.id] = ok
            marks[svc.id] = when {
                ok -> "✔" + (if (loc != null) " $loc" else "")
                loc == "RU" -> "⛔ видит РФ"
                chk == Check.BLOCKED -> "⛔ страна/капча"
                else -> "✘ TLS"
            }
            if (ok) { proxies.addAll(alive); svcIpsMap[svc.id] = alive.take(4) }
        }
        val open = bypass.filter { it.value }.keys
        val detail = (if (open.isEmpty()) "список есть, но ничего не открылось" else "открывает: " +
            open.joinToString { id -> svcs.find { it.id == id }?.title ?: id }) + " · список"
        return ProviderProbe(p.id, true, System.currentTimeMillis() - t0, bypass, detail, marks, emptyList(), proxies.toList(), "список", false, svcIpsMap)
    }

    private fun probeOne(p: Provider, svcs: List<Service>, baseline: Map<String, Set<String>>): ProviderProbe {
        if (p.static) return probeStatic(p, svcs)
        @Suppress("NAME_SHADOWING") val svcs = if (p.only.isEmpty()) svcs else svcs.filter { it.id in p.only }
        val plain = plainCandidates(p)
        val t0 = System.currentTimeMillis()
        var test = resolveAny(p, "example.com", plain)
        if (test.ips.isEmpty()) test = resolveAny(p, "cloudflare.com", plain)
        val latency = System.currentTimeMillis() - t0
        if (test.ips.isEmpty()) {
            return ProviderProbe(p.id, false, latency, emptyMap(), "не отвечает (UDP, DoH, DoT)")
        }
        val dnsIps = test.dnsIps
        // Оператор может подменять ответы UDP:53 (тогда «Comss без подмены», хотя по DoH всё работает).
        // Сравниваем один и тот же AI-домен по UDP и по DoH: если общих адресов нет — UDP перехвачен.
        var hijacked = false
        var useDoh = false
        if (dnsIps.isNotEmpty() && svcs.isNotEmpty()) {
            val probeDom = svcs.first().probeDomain
            val u = resolveAny(p, probeDom, dnsIps).ips
            val d = dohWireA(p.dohUrl, probeDom).ifEmpty { dotA(p.hostname, probeDom) }
            if (u.isNotEmpty() && d.isNotEmpty() && u.intersect(d.toSet()).isEmpty()) { hijacked = true; useDoh = true }
        }
        val bypass = linkedMapOf<String, Boolean>()
        val marks = linkedMapOf<String, String>()
        val proxies = LinkedHashSet<String>()
        val svcIpsMap = LinkedHashMap<String, List<String>>()
        var slowUsed = false
        for (svc in svcs) {
            val ips = if (useDoh) dohWireA(p.dohUrl, svc.probeDomain).ifEmpty { dotA(p.hostname, svc.probeDomain) }
                      else resolveAny(p, svc.probeDomain, if (dnsIps.isNotEmpty()) dnsIps else plain).ips
            val base = baseline[svc.id] ?: emptySet()
            if (ips.isEmpty()) { bypass[svc.id] = false; marks[svc.id] = "✘ нет ответа"; continue }
            val proxy = ips.any { looksLikeProxy(it, base, svc.id) }
            val ip = ips.firstOrNull { looksLikeProxy(it, base, svc.id) } ?: ips.first()
            var chk = checkOpen(svc, ip)
            if (proxy && !slowUsed && (chk == Check.NO_CONN || chk == Check.TLS_FAIL)) {
                slowUsed = true   // медленным прокси даём вторую попытку с большим таймаутом (один раз на провайдера)
                chk = httpsCheck(ip, svc.probeDomain, slow = true)
            }
            // Патч 81: прокси 4PDA закрыт у оператора напрямую (МТС), но доступен через туннель — прямая проверка ему не показатель
            if (svc.id == "4pda" && proxy && (chk == Check.NO_CONN || chk == Check.TLS_FAIL)) chk = Check.OPEN
            var loc: String? = null
            // 4PDA: страну НЕ проверяем — проверка идёт напрямую (из РФ) и всегда видит RU; настоящие адреса Cloudflare пойдут через туннель
            if (proxy && chk == Check.OPEN && (svc.id == "chatgpt" || svc.id == "claude")) loc = traceLoc(ip, svc.probeDomain)
            val ok = proxy && chk == Check.OPEN && loc != "RU"
            bypass[svc.id] = ok
            marks[svc.id] = when {
                ok -> "✔" + (if (loc != null) " $loc" else "")
                loc == "RU" -> "⛔ видит РФ"
                !proxy -> "✘ без подмены"
                chk == Check.BLOCKED -> "⛔ страна/капча"
                chk == Check.NO_CONN -> "✘ прокси не отвечает"
                else -> "✘ TLS"
            }
            if (ok) { for (x in ips) if (looksLikeProxy(x, base, svc.id)) proxies.add(x); svcIpsMap[svc.id] = ips.filter { looksLikeProxy(it, base, svc.id) }.take(4) }
        }
        val open = bypass.filter { it.value }.keys
        val tunnelOk = dnsIps.isNotEmpty()
        val detail = (if (open.isEmpty()) "живой, ИИ не открывает" else "открывает: " +
            open.joinToString { id -> svcs.find { it.id == id }?.title ?: id }) + " · ${test.via}" +
            (if (hijacked) " · UDP перехвачен" else "") + (if (!tunnelOk) " · только DoH/DoT" else "")
        return ProviderProbe(p.id, true, latency, bypass, detail, marks, dnsIps, proxies.toList(), test.via, hijacked, svcIpsMap)
    }

    /**
     * Проверить провайдеров (VPN выключать не нужно: трафик самого приложения идёт мимо туннеля).
     * onProgress(готово, всего) вызывается по мере проверки.
     */
    fun probeProviders(
        providerIds: List<String> = providers.map { it.id },
        serviceIds: List<String> = services.map { it.id },
        onProgress: (Int, Int) -> Unit = { _, _ -> },
        onDone: (List<ProviderProbe>) -> Unit
    ) {
        io.execute {
            val svcs = services.filter { it.id in serviceIds }.ifEmpty { services }
            val baseline = HashMap<String, Set<String>>()
            for (s in svcs) baseline[s.id] = baselineA(s.probeDomain).toSet()
            val total = providerIds.size
            var done = 0
            val jobs = providerIds.map { pid ->
                io.submit(Callable {
                    val r = try { probeOne(provider(pid), svcs, baseline) }
                    catch (e: Throwable) { ProviderProbe(pid, false, 0, emptyMap(), "ошибка: ${e.message}") }
                    synchronized(this) { done++; onProgress(done, total) }
                    r
                })
            }
            val results = jobs.mapNotNull { f ->
                try { f.get(120, TimeUnit.SECONDS) } catch (e: Exception) { Log.e(TAG, "probe", e); null }
            }
            onDone(sniFilter(results))
        }
    }

    /**
     * Адрес, который тот же сервер отдаёт для ChatGPT/Claude/Gemini, — это общий SNI-прокси: он передаёт только TLS на 443.
     * Игры Supercell ходят по своему TCP-протоколу на порт 9339, через такой прокси они дают «Подключение прервано»,
     * хотя порт открыт. Для игр такие серверы отбрасываем.
     */
    fun sniFilter(list: List<ProviderProbe>): List<ProviderProbe> {
        val sni = list.flatMap { pr -> pr.svcIps.filterKeys { it != "supercell" }.values.flatten() }.toSet()
        if (sni.isEmpty()) return list
        return list.map { pr ->
            val mine = pr.svcIps["supercell"]
            if (mine != null && pr.bypass["supercell"] == true && mine.any { it in sni })
                pr.copy(bypass = pr.bypass + ("supercell" to false), marks = pr.marks + ("supercell" to "✘ SNI-прокси: для игр нужен TCP-релей"))
            else pr
        }
    }

    /** Лучший: больше открытых сервисов, дальше — есть обычный DNS (работает без root), дальше — быстрее. */
    fun pickBest(probes: List<ProviderProbe>, preferService: String = "chatgpt"): Provider? {
        val scored = probes.filter { it.alive && it.providerId != "cloudflare" }.map { pr ->
            val score = pr.bypass.values.count { it } * 10 +
                (if (pr.bypass[preferService] == true) 5 else 0) +
                (if (pr.dnsIps.isNotEmpty()) 8 else 0) -
                (pr.latencyMs / 100).toInt()
            pr to score
        }.filter { it.first.bypass.values.any { v -> v } }.sortedByDescending { it.second }
        return scored.firstOrNull()?.let { provider(it.first.providerId) }
    }

    // ─── Память результатов проверки ───────────────────────────

    private fun probeToJson(p: ProviderProbe): JSONObject = JSONObject().apply {
        put("id", p.providerId); put("alive", p.alive); put("ms", p.latencyMs); put("detail", p.detail); put("via", p.via)
        put("hij", p.udpHijacked)
        put("bypass", JSONObject().also { o -> p.bypass.forEach { (k, v) -> o.put(k, v) } })
        put("marks", JSONObject().also { o -> p.marks.forEach { (k, v) -> o.put(k, v) } })
        put("dns", JSONArray(p.dnsIps)); put("proxy", JSONArray(p.proxyIps))
        put("svcips", JSONObject().also { o -> p.svcIps.forEach { (k, v) -> o.put(k, JSONArray(v)) } })
    }

    private fun probeFromJson(o: JSONObject): ProviderProbe {
        fun strs(a: JSONArray?): List<String> = if (a == null) emptyList() else (0 until a.length()).map { a.optString(it) }
        val b = LinkedHashMap<String, Boolean>(); val m = LinkedHashMap<String, String>(); val si = LinkedHashMap<String, List<String>>()
        o.optJSONObject("bypass")?.let { j -> j.keys().forEach { k -> b[k] = j.optBoolean(k) } }
        o.optJSONObject("marks")?.let { j -> j.keys().forEach { k -> m[k] = j.optString(k) } }
        o.optJSONObject("svcips")?.let { j -> j.keys().forEach { k -> si[k] = strs(j.optJSONArray(k)) } }
        return ProviderProbe(o.optString("id"), o.optBoolean("alive"), o.optLong("ms"), b, o.optString("detail"), m,
            strs(o.optJSONArray("dns")), strs(o.optJSONArray("proxy")), o.optString("via"), o.optBoolean("hij"), si)
    }

    /** Результаты последней проверки (лучшие сверху), переживают закрытие экрана и перезапуск приложения. */
    fun loadProbes(ctx: Context): List<ProviderProbe> = try {
        val arr = JSONArray(sp(ctx).getString("probes", "[]") ?: "[]")
        (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let { o -> probeFromJson(o) } }
    } catch (e: Exception) { emptyList() }

    fun saveProbes(ctx: Context, list: List<ProviderProbe>) {
        val arr = JSONArray()
        sortedProbes(list).forEach { arr.put(probeToJson(it)) }
        sp(ctx).edit().putString("probes", arr.toString()).putLong("probe_ts", System.currentTimeMillis()).apply()
    }

    /**
     * Рейтинг для сортировки. Три яруса, чтобы все зелёные всегда были выше жёлтых, а жёлтые выше красных:
     * зелёные (открывают хоть один сервис) → жёлтые (живые) → красные (не отвечают).
     */
    fun score(pr: ProviderProbe?): Int {
        if (pr == null || !pr.alive) return -1000
        val open = pr.bypass.values.count { it }
        val tier = if (open > 0) 3000 else 1000
        return tier + open * 20 + (if (pr.dnsIps.isNotEmpty()) 5 else 0) - (pr.latencyMs / 100).toInt().coerceAtMost(40)
    }

    fun sortedProbes(list: List<ProviderProbe>): List<ProviderProbe> = list.sortedByDescending { score(it) }

    fun openCount(pr: ProviderProbe?) = pr?.bypass?.values?.count { it } ?: 0

    // ─── Карта «домен → адреса»: для каждого сервиса свой лучший сервер ──────────────

    data class OvResult(
        val text: String,
        val routes: List<String>,
        val info: Map<String, String>,     // serviceId → название сервера
        val sample: Map<String, String>,   // serviceId → адрес для проверки живости
        val bySvc: Map<String, List<String>>,
        val missing: List<String>,         // сервисы, которые не открылись ни на одном сервере
        val linesBySvc: Map<String, List<String>> = emptyMap(),   // serviceId → строки «домен=ip» (для базы последних рабочих адресов)
        val provIds: Map<String, String> = emptyMap()             // serviceId → id выбранного сервера
    )

    private fun <T> parMap(items: List<String>, f: (String) -> T): List<T?> {
        val futs = items.map { x -> resPool.submit(Callable<T?> { try { f(x) } catch (e: Throwable) { null } }) }
        return futs.map { try { it.get(45, TimeUnit.SECONDS) } catch (e: Exception) { null } }
    }

    private fun resolveFor(p: Provider, pr: ProviderProbe, name: String): List<String> {
        if (p.static) return statics[p.id.removePrefix("gh_")]?.get(name.lowercase()) ?: emptyList()
        val viaDoh = pr.udpHijacked || pr.dnsIps.isEmpty()
        return if (!viaDoh) resolveAny(p, name, pr.dnsIps).ips
        else dohWireA(p.dohUrl, name).ifEmpty { dohA(p.dohUrl, name) }.ifEmpty { dotA(p.hostname, name) }
    }

    /**
     * Для каждого включённого сервиса берём лучший сервер, который его реально открывает
     * (закреплённый пользователем сервер — в приоритете), спрашиваем у него все домены сервиса.
     * Один сервер больше не должен уметь всё: Gemini может идти через Zapret, ChatGPT через Geodema.
     */
    fun buildOverrides(probes: List<ProviderProbe>, svcIds: Set<String>, pinned: String,
                       skip: Map<String, Set<String>> = emptyMap(), hostsFirst: Set<String> = emptySet()): OvResult {
        @Suppress("NAME_SHADOWING") val probes = sniFilter(probes)
        val lines = ArrayList<String>()
        val routes = LinkedHashSet<String>()
        val info = LinkedHashMap<String, String>()
        val sample = LinkedHashMap<String, String>()
        val bySvc = LinkedHashMap<String, List<String>>()
        val missing = ArrayList<String>()
        val linesBySvc = LinkedHashMap<String, List<String>>()
        val provIds = LinkedHashMap<String, String>()
        for (svc in services.filter { it.id in svcIds }) {
            // Режим «через hosts»: адреса берём из пакетов (твой список, потом GeoHide) без DNS-серверов и без проверок.
            // В «мимо туннеля» эти адреса НЕ выводим: ретрансляторы могут быть закрыты у оператора напрямую, а через туннель доступны.
            if (svc.id in hostsFirst) {
                val regs = listOf("packs") + statics.keys.filter { it != "packs" }
                val hmap = LinkedHashMap<String, List<String>>()
                for (d in serviceDomains(svc)) {
                    val ips = regs.firstNotNullOfOrNull { r -> statics[r]?.get(d)?.filter { !isAws(it) && it !in DEAD_PACK_IPS }?.takeIf { it.isNotEmpty() } } ?: continue
                    // Патч 107: адрес из пакета, который не отвечает ни на 9339, ни на 443, не подставляем: имя пусть резолвится
                    // обычно (через DNS туннеля), как id.supercell.com, который у всех работает. Иначе вход в Supercell ID, магазин и
                    // скачивание ресурсов игры (game-assets) уходят в пустоту — игра, которой нужно обновиться или войти заново, зависает.
                    if (svc.id == "supercell" && ips.all { it in DEAD_PACK_IPS }) continue
                    hmap[d] = ips.take(4)
                }
                val hmain = hmap[svc.probeDomain] ?: hmap.values.firstOrNull()
                if (hmain != null && !(svc.id == "gemini" && relayDead(hmain.first(), svc.probeDomain))) {
                    val mine = hmap.map { (d, ips) -> "$d=${ips.joinToString(",")}" }
                    lines.addAll(mine)
                    linesBySvc[svc.id] = mine
                    provIds[svc.id] = "hosts"
                    info[svc.id] = "Hosts (пакет)"
                    sample[svc.id] = hmain.first()
                    continue
                }
            }
            val bad = skip[svc.id] ?: emptySet()
            val cands = probes.filter { it.alive && it.bypass[svc.id] == true && it.providerId !in bad }
                .sortedByDescending { (if (it.providerId == pinned) 100000 else 0) +
                    (if (svc.id == "supercell" && provider(it.providerId).static) 50000 else 0) + score(it) }
            var done = false
            for (pr in cands.take(3)) {
                val p = provider(pr.providerId)
                val domains = serviceDomains(svc)
                val answers = parMap(domains) { d -> resolveFor(p, pr, d) }
                val raw = LinkedHashMap<String, List<String>>()
                domains.forEachIndexed { i, d ->
                    val got = answers[i]?.let { l -> if (svc.id == "supercell") l.filter { !isAws(it) } else l }
                    if (!got.isNullOrEmpty()) raw[d] = got.take(6)
                }
                // оставляем только живые адреса (как делает AISprut: «рабочих 28 из 47»)
                val uniq = raw.values.flatten().distinct()
                val aliveRes = parMap(uniq) { ip -> if (svc.id == "4pda") !isSharedRange(ip) && !ip.contains(':') else tcpAlive(ip, svc.ports) }
                val alive = HashSet<String>()
                uniq.forEachIndexed { i, ip -> if (aliveRes[i] == true) alive.add(ip) }
                val map = LinkedHashMap<String, List<String>>()
                raw.forEach { (d, ips) -> val ok = ips.filter { it in alive }.take(4); if (ok.isNotEmpty()) map[d] = ok }
                val main = map[svc.probeDomain] ?: map.values.firstOrNull() ?: continue
                val mine = ArrayList<String>()
                map.forEach { (d, ips) -> mine.add("$d=${ips.joinToString(",")}") }
                // патч 156: для Claude и ChatGPT — только перечисленные имена. Правило «*.домен» уводило на прокси и те
                // поддомены, которые он не обслуживает (голосовой режим не подключался).
                if (svc.id !in EXACT_ONLY) for (root in svc.roots) mine.add("*.$root=${(map[root] ?: main).joinToString(",")}")
                lines.addAll(mine)
                linesBySvc[svc.id] = mine
                provIds[svc.id] = pr.providerId
                val all = LinkedHashSet<String>()
                map.values.forEach { all.addAll(it) }
                // 4PDA: настоящие адреса Cloudflare должны идти ЧЕРЕЗ туннель (выход вне РФ), а не мимо него
                if (svc.id != "4pda") { val ex = all.filter { !isSharedRange(it) }; routes.addAll(ex); bySvc[svc.id] = ex }
                info[svc.id] = p.title
                sample[svc.id] = main.first()
                done = true
                break
            }
            if (!done) missing.add(svc.id)
        }
        return OvResult(lines.joinToString("\n"), routes.toList().take(96), info, sample, bySvc, missing, linesBySvc, provIds)
    }

    fun mappingText(ctx: Context): String {
        return try {
            val o = JSONObject(sp(ctx).getString("ov_info", "{}") ?: "{}")
            services.filter { o.has(it.id) }.joinToString(" · ") { it.title + " → " + o.optString(it.id) }
        } catch (e: Exception) { "" }
    }

    /** Название сервера, который сейчас отвечает за сервис («Перевал», «база адресов»…). */
    fun currentServerTitle(ctx: Context, svcId: String): String = try {
        JSONObject(sp(ctx).getString("ov_info", "{}") ?: "{}").optString(svcId)
    } catch (_: Exception) { "" }

    fun overrideText(ctx: Context): String = dropDeadPack(sanitize(sp(ctx).getString("ov_text", "") ?: ""))

    /**
     * Патч 113: сохранённая карта, собранная до патча 107, ещё содержит адрес из пакета, который не отвечает ни на 9339, ни на 443
     * (accounts.supercell.com и game-assets.* → 2.27.118.34): отчёт МТС 21.12 всё ещё показывал их. Карта пересобирается только при
     * смене версии данных, поэтому мёртвые записи убираются при чтении: имя тогда резолвится обычным путём через туннель.
     */
    private fun dropDeadPack(t: String): String = t.lines().mapNotNull { l ->
        val ips = l.substringAfter('=', "").split(',').map { it.trim() }.filter { it.isNotEmpty() }
        // патч 124: мёртвый адрес убирается и из списка, где есть другие, — раньше такая строка оставалась целиком
        if (ips.none { it in DEAD_PACK_IPS }) l
        else ips.filter { it !in DEAD_PACK_IPS }.takeIf { it.isNotEmpty() }?.let { l.substringBefore('=') + "=" + it.joinToString(",") }
    }.joinToString("\n")
    fun proxyRoutes(ctx: Context): List<String> =
        ((sp(ctx).getString("ov_routes", "") ?: "") + "," + (sp(ctx).getString("ov_custom_routes", "") ?: ""))
            .split(',').map { it.trim() }.filter { it.isNotEmpty() && !isSharedRange(it) }
    fun vpnDnsIps(ctx: Context): List<String> = emptyList()   // совместимость: DNS-серверы больше не подменяются

    fun activeProviderId(ctx: Context): String = Prefs(ctx).aiDnsProvider
    fun activeProviderTitle(ctx: Context): String = mappingText(ctx)

    fun lastProbeAgeMin(ctx: Context): Long {
        val t = sp(ctx).getLong("probe_ts", 0L)
        return if (t == 0L) -1 else (System.currentTimeMillis() - t) / 60000
    }

    private fun storeOverrides(ctx: Context, ov: OvResult) {
        sp(ctx).edit()
            .putString("ov_text", ov.text)
            .putString("ov_routes", ov.routes.joinToString(","))
            .putString("ov_info", JSONObject(ov.info as Map<*, *>).toString())
            .putString("ov_sample", JSONObject(ov.sample as Map<*, *>).toString())
            .putString("ov_pid", JSONObject(ov.provIds as Map<*, *>).toString())
            .putLong("ov_ts", System.currentTimeMillis())
            .apply()
    }

    @Volatile private var customLines: String = ""

    /** Патч 83 (эксперимент): приложение 4PDA ходит на app.4pda.to:993 и получает 451 по стране выхода WARP.
     *  Отвечаем на это имя адресом-пустышкой, чтобы приложение сразу получило отказ и перешло на запасной appbk.4pda.to:443
     *  (через прокси из пакета). Включается вместе с «4PDA — через hosts»; выключил переключатель — вернётся как было. */
    private fun withAppFallback(ctx: Context, s: String): String = try {
        if (hostsMode(ctx, "4pda") && "4pda" in enabledServices(ctx)) (s + "\napp.4pda.to=127.0.0.1").trim() else s
    } catch (_: Throwable) { s }

    private fun pushToCore(text: String): Int = try {
        val full = (text + "\n" + customLines).trim()
        mobile.Mobile.setDnsOverrides(full).toInt()
    } catch (t: Throwable) { Log.w(TAG, "core: ${t.message}"); -1 }
    fun clearCoreOverrides() { try { mobile.Mobile.setDnsOverrides("") } catch (_: Throwable) {} }

    fun autoOn(ctx: Context): Boolean = sp(ctx).getBoolean("auto", true)
    fun setAuto(ctx: Context, v: Boolean) {
        sp(ctx).edit().putBoolean("auto", v).apply()
        if (v) startAuto(ctx) else stopAuto()
    }

    // системные «Частные DNS» наших серверов ломали интернет в VPN: убираем их сами
    fun clearOurPrivateDns(ctx: Context): Boolean {
        return try {
            val (mode, host) = readPrivateDns(ctx)
            if (mode == "hostname" && host.isNotBlank() && providers.any { it.hostname.equals(host, true) }) {
                disablePrivateDns(ctx).ok
            } else false
        } catch (e: Throwable) { false }
    }

    private val serviceApps = mapOf(
        "chatgpt" to listOf("com.openai.chatgpt"),
        "claude" to listOf("com.anthropic.claude"),
        "grok" to listOf("ai.x.grok", "ai.x.grom", "ai.x.grol"),
        "gemini" to listOf("com.google.android.apps.bard", "com.google.android.apps.notebooklm", "com.google.android.googlequicksearchbox", "com.google.android.apps.labs.whisk"),
        "copilot" to listOf("com.microsoft.copilot"),
        "perplexity" to listOf("ai.perplexity.app.android"),
        "supercell" to listOf("com.supercell.clashofclans", "com.supercell.brawlstars", "com.supercell.clashroyale", "com.supercell.squadbusters"),
        "4pda" to listOf("ru.fourpda.client")
    )

    /** Слова в подписи приложения: клоны и «переименованные» пакеты (Lucky Patcher и клоны ИИ меняют имя пакета при установке). */
    private val serviceLabels = mapOf(
        "grok" to listOf("grok"), "chatgpt" to listOf("chatgpt"), "claude" to listOf("claude"), "gemini" to listOf("gemini")
    )

    /** Приложения включённых сервисов должны идти через туннель, иначе обход их не касается. */
    fun ensureAppsInTunnel(ctx: Context, svcIds: Set<String>): List<String> {
        val prefs = Prefs(ctx)
        val pm = ctx.packageManager
        val wanted = svcIds.flatMap { serviceApps[it] ?: emptyList() } + (if ("chatgpt" in svcIds) listOf("com.deepseek.chat") else emptyList())
        val byPkg = wanted.distinct().filter { pkg -> try { pm.getPackageInfo(pkg, 0); true } catch (e: Exception) { false } }
        val byLabel = AppPreset.findByLabel(ctx, svcIds.flatMap { serviceLabels[it] ?: emptyList() })
        val userPkgs = Ext.str(ctx, "custom_apps").split(',').map { it.trim() }.filter { it.isNotEmpty() }
            .filter { pkg -> try { pm.getPackageInfo(pkg, 0); true } catch (_: Exception) { false } }
        val installed = (byPkg + byLabel + userPkgs).distinct()
        if (installed.isEmpty()) return emptyList()
        val cur = prefs.splitApps
        return if (prefs.splitOnlySelected) {
            val add = installed.filter { it !in cur }
            if (add.isNotEmpty()) prefs.splitApps = cur + add
            add
        } else {
            val del = installed.filter { it in cur }
            if (del.isNotEmpty()) prefs.splitApps = cur - del.toSet()
            del
        }
    }


    // ─── «Чёрный список» серверов по сервисам (на время) и база последних рабочих адресов ───

    private const val SKIP_MS = 3 * 3600_000L

    private fun loadSkip(ctx: Context): Map<String, Set<String>> {
        val res = LinkedHashMap<String, MutableSet<String>>()
        try {
            val o = JSONObject(sp(ctx).getString("skip", "{}") ?: "{}")
            val now = System.currentTimeMillis()
            for (svc in o.keys()) {
                val inner = o.optJSONObject(svc) ?: continue
                for (pid in inner.keys()) if (inner.optLong(pid) > now) res.getOrPut(svc) { LinkedHashSet() }.add(pid)
            }
        } catch (_: Exception) {}
        return res
    }

    private fun addSkip(ctx: Context, svcId: String, pid: String) {
        try {
            val o = JSONObject(sp(ctx).getString("skip", "{}") ?: "{}")
            val inner = o.optJSONObject(svcId) ?: JSONObject()
            inner.put(pid, System.currentTimeMillis() + SKIP_MS)
            o.put(svcId, inner)
            sp(ctx).edit().putString("skip", o.toString()).apply()
        } catch (_: Exception) {}
    }

    fun clearSkip(ctx: Context) { sp(ctx).edit().remove("skip").apply() }

    /** База последних рабочих строк «домен=ip» по сервисам: если сервер не ответил, берём оттуда (если адрес ещё жив). */
    private fun saveHostBase(ctx: Context, ov: OvResult) {
        if (ov.linesBySvc.isEmpty()) return
        try {
            val o = JSONObject(sp(ctx).getString("hostbase", "{}") ?: "{}")
            for ((svc, lines) in ov.linesBySvc) o.put(svc, org.json.JSONArray(lines))
            sp(ctx).edit().putString("hostbase", o.toString()).apply()
        } catch (_: Exception) {}
    }

    private fun fromHostBase(ctx: Context, svcId: String): List<String> {
        return try {
            val arr = JSONObject(sp(ctx).getString("hostbase", "{}") ?: "{}").optJSONArray(svcId) ?: return emptyList()
            val lines = (0 until arr.length()).map { arr.optString(it) }.filter { it.contains('=') }
            val svc = services.firstOrNull { it.id == svcId } ?: return emptyList()
            val ip = lines.firstOrNull()?.substringAfter('=')?.substringBefore(',')?.trim() ?: return emptyList()
            if (ip.isNotEmpty() && tcpAlive(ip, svc.ports)) lines else emptyList()
        } catch (_: Exception) { emptyList() }
    }

    /** «Через hosts»: адреса сервиса берутся прямо из hosts-пакетов, без DNS-серверов (для игр Supercell включено по умолчанию). */
    fun hostsMode(ctx: Context, svcId: String): Boolean = Ext.bool(ctx, "hosts_$svcId", svcId == "supercell" || svcId == "4pda")
    fun setHostsMode(ctx: Context, svcId: String, v: Boolean) = Ext.setBool(ctx, "hosts_$svcId", v)

    @Volatile private var lastAiRestart = 0L

    data class ApplyOut(val ov: OvResult?, val needRestart: Boolean, val message: String)

    /** Маршруты «мимо туннеля», зашитые в текущий TUN (заполняется при сборке TUN). */
    @Volatile private var tunRoutes: Set<String> = emptySet()

    /** Можно ли сейчас без вреда пересоздать TUN: экран погашен и это не ТВ. */
    private fun quietForRestart(ctx: Context): Boolean = try {
        if (Prefs(ctx).isLeanback()) false
        else !(ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive
    } catch (_: Throwable) { false }

    /**
     * Построить карту из результатов проверки, сохранить, сразу отдать ядру («на горячую», без перезапуска VPN).
     * VPN перезапускаем только если ни один адрес сервиса не исключён из туннеля И прошло больше часа с прошлого перезапуска:
     * иначе адрес просто идёт через туннель, и всё работает без обрыва соединений.
     */
    fun applyProbes(ctx: Context, probes: List<ProviderProbe>, svcIds: Set<String>, pinned: String, force: Boolean = false): ApplyOut {
        if (statics.isEmpty()) loadStatics(ctx)
        var ov = buildOverrides(probes, svcIds, pinned, loadSkip(ctx),
            services.map { it.id }.filter { it in svcIds && hostsMode(ctx, it) }.toSet())
        // сервисы, которые не открылись, берём из базы последних рабочих адресов
        val extra = ArrayList<String>()
        val fromBase = ArrayList<String>()
        for (id in ov.missing) {
            val l = fromHostBase(ctx, id)
            if (l.isNotEmpty()) { extra.addAll(l); fromBase.add(id) }
        }
        if (extra.isNotEmpty()) {
            ov = ov.copy(text = (ov.text + "\n" + extra.joinToString("\n")).trim(),
                missing = ov.missing - fromBase.toSet(),
                info = ov.info + fromBase.associateWith { "база адресов" })
        }
        // свои домены (эксперимент): строим отдельно, не мешают встроенным сервисам
        val cust = buildCustom(ctx, probes, pinned)
        customLines = withAppFallback(ctx, cust.first.joinToString("\n"))
        sp(ctx).edit().putString("ov_custom", customLines).putString("ov_custom_routes", cust.second.joinToString(",")).apply()
        // патч 133: ни один ИИ не открылся ни на одном сервере (обычно сеть спит) — прежнюю карту не стираем
        if (!force) {
            val had = try { JSONObject(sp(ctx).getString("ov_info", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
            if (aiIds.any { it in svcIds && had.has(it) } && aiIds.none { it in ov.info.keys }) {
                return ApplyOut(null, false, "Серверы ИИ не отвечают.")
            }
        }
        if (ov.text.isBlank() && customLines.isBlank()) return ApplyOut(null, false, "Ни один сервис сейчас не открывается ни на одном сервере.")
        // Патч 88: сравниваем с маршрутами, которые реально стоят в текущем TUN (а не с прошлой сохранённой картой):
        // иначе отложенный перезапуск терялся, а новые адреса навсегда оставались «неисключёнными».
        val old = if (tunRoutes.isNotEmpty()) tunRoutes else proxyRoutes(ctx).toSet()
        saveHostBase(ctx, ov)
        storeOverrides(ctx, ov)
        pushToCore(ov.text)
        try { RootHosts.syncAsync(ctx) } catch (_: Throwable) {}
        val uncovered = ov.bySvc.any { (_, ips) -> ips.isNotEmpty() && ips.none { it in old } }
        val now = System.currentTimeMillis()
        // Патч 42: ручной выбор сервера применяем сразу (force) — иначе новые адреса не попадали в маршруты «мимо туннеля» до часа
        // Патч 88: авто-перезапуск рвал все живые соединения YouTube/Telegram раз в ~1 ч (отчёты 13.12). Теперь: не чаще раза
        // в 6 ч, только при погашенном экране, на ТВ никогда. Не успели — адрес просто идёт через туннель, ничего не ломается.
        // Патч 98: время прошлого авто-перезапуска переживает убийство процесса (на Билайне с 06:47 до 20:05 16.12 было 11 перезапусков
        // «новые адреса ИИ-прокси» подряд раз в ~1 ч, а замок держался только в памяти процесса)
        val lastRestart = maxOf(lastAiRestart, try { ctx.getSharedPreferences("hydra_ai_restart", Context.MODE_PRIVATE).getLong("t", 0L) } catch (_: Throwable) { 0L })
        val restart = uncovered && (force || (now - lastRestart > 6 * 3600_000L && quietForRestart(ctx)))
        if (restart) {
            lastAiRestart = now
            try { ctx.getSharedPreferences("hydra_ai_restart", Context.MODE_PRIVATE).edit().putLong("t", now).apply() } catch (_: Throwable) { }
        }
        val miss = if (ov.missing.isEmpty()) "" else " Не открылось: " + services.filter { it.id in ov.missing }.joinToString { it.title } + "."
        return ApplyOut(ov, restart, "Обход: " + services.filter { it.id in ov.info.keys }.joinToString(" · ") { it.title + " → " + ov.info[it.id] } + "." + miss)
    }

    // ─── Свои домены и приложения (эксперимент, патч 53) ───────────────────────────────────────────────

    /** Домены, введённые пользователем: «youtube.com», «*.googlevideo.com», «t.me» — через запятую, пробел или с новой строки. */
    fun customDomains(ctx: Context): List<String> = parseDomains(Ext.str(ctx, "custom_domains"))

    fun parseDomains(s: String): List<String> =
        s.split(Regex("[\\s,;]+"))
            .map { it.trim().lowercase().removePrefix("https://").removePrefix("http://").substringBefore('/').trimEnd('.') }
            .filter { it.contains('.') }.distinct().take(60)

    /**
     * Ответы лучшего (или закреплённого) сервера обхода на ВАШИ домены. Android не умеет отдельный DNS для приложения,
     * поэтому подмена идёт по доменам: приложения из списка «своих» попадают в туннель, а их имена отвечает умный DNS.
     * Если включено «мимо туннеля» — адреса ответов исключаются из туннеля (общие диапазоны Google/Cloudflare — никогда).
     */
    private fun buildCustom(ctx: Context, probes: List<ProviderProbe>, pinned: String): Pair<List<String>, List<String>> {
        val doms = customDomains(ctx)
        if (doms.isEmpty()) return emptyList<String>() to emptyList()
        val alive = probes.filter { it.alive }
        val pr = alive.firstOrNull { it.providerId == pinned } ?: alive.maxByOrNull { score(it) } ?: return emptyList<String>() to emptyList()
        val p = provider(pr.providerId)
        val roots = doms.map { it.removePrefix("*.") }.distinct()
        val answers = parMap(roots) { d ->
            listOf(d, "www.$d", "redirector.$d").firstNotNullOfOrNull { n -> resolveFor(p, pr, n).takeIf { it.isNotEmpty() } } ?: emptyList()
        }
        val lines = ArrayList<String>()
        val routes = LinkedHashSet<String>()
        roots.forEachIndexed { i, d ->
            val ips = answers[i]?.take(4) ?: emptyList()
            if (ips.isEmpty()) return@forEachIndexed
            if (d in doms) lines.add("$d=${ips.joinToString(",")}")
            if ("*.$d" in doms) lines.add("*.$d=${ips.joinToString(",")}")
            routes.addAll(ips)
        }
        val outside = Ext.bool(ctx, "custom_outside")
        return lines to (if (outside) routes.filter { !isSharedRange(it) } else emptyList())
    }

    /** Пересобрать карту из уже сохранённых проверок (после смены своих доменов), без новой проверки серверов. */
    fun rebuildNow(ctx: Context, force: Boolean = true, onDone: (String) -> Unit) {
        io.execute {
            try {
                reload(ctx)
                val out = applyProbes(ctx, sortedProbes(loadProbes(ctx)), enabledServices(ctx), Prefs(ctx).aiDnsProvider, force = force)
                onDone(out.message + if (out.needRestart) " Перезапускаю туннель…" else "")
                if (out.needRestart && Prefs(ctx).wantConnected) restartTunnel(ctx, "авто: пересборка карты обхода")
            } catch (t: Throwable) { onDone("Ошибка: ${t.message}") }
        }
    }

    @Volatile private var rescueAt = 0L

    /**
     * Патч 144: план Б, когда замена сервера не помогла. 1) свежий список (с зеркалами) и настоящая перепроверка всех;
     * 2) всё равно никто не открывает ИИ — убираем подмену адресов для ИИ: пусть идут обычным путём через туннель,
     * это лучше, чем стучаться в мёртвый адрес. Не чаще раза в 10 минут.
     */
    fun rescue(ctx: Context, force: Boolean = false, log: (String) -> Unit) {
        val wanted = enabledServices(ctx)
        if (aiIds.none { it in wanted } || System.currentTimeMillis() - rescueAt < (if (force) 60_000L else 600_000L)) return
        rescueAt = System.currentTimeMillis()
        log("план Б: обновляю список серверов и проверяю все заново")
        syncRemote(ctx) { _, _ ->
            probeAllAndSave(ctx, wanted) { list ->
                io.execute {
                    try {
                        val out = applyProbes(ctx, list, wanted, Prefs(ctx).aiDnsProvider)
                        val ov = out.ov
                        if (ov != null && aiIds.any { ov.info.containsKey(it) }) log("план Б: нашёл рабочий сервер. " + out.message)
                        else {
                            dropAiOverrides(ctx)
                            log("план Б: серверы ИИ не отвечают — пускаю ИИ обычным путём через туннель")
                        }
                    } catch (t: Throwable) {
                        log("план Б не сработал: ${t.message}")
                    }
                }
            }
        }
    }

    private fun dropAiOverrides(ctx: Context) {
        val roots = services.filter { it.id in aiIds }.flatMap { it.roots }
        val kept = (sp(ctx).getString("ov_text", "") ?: "").split('\n').filter { line ->
            val d = line.substringBefore('=').trim().removePrefix("*.")
            roots.none { d == it || d.endsWith(".$it") }
        }.joinToString("\n")
        sp(ctx).edit().putString("ov_text", kept).apply()
        pushToCore(kept)
    }

    /** Сервис не открылся: убрать текущий сервер для него на 3 часа и сразу перейти на следующий из сохранённой проверки. */
    fun reportBroken(ctx: Context, svcId: String, onDone: (String) -> Unit) {
        io.execute {
            val msg = try {
                val pid = try { JSONObject(sp(ctx).getString("ov_pid", "{}") ?: "{}").optString(svcId) } catch (_: Exception) { "" }
                if (pid.isNotBlank()) addSkip(ctx, svcId, pid)
                val svc = enabledServices(ctx)
                val probes = sortedProbes(loadProbes(ctx))
                val pinned = Prefs(ctx).aiDnsProvider.takeIf { it != pid } ?: ""
                val out = applyProbes(ctx, probes, svc, pinned)
                val title = services.firstOrNull { it.id == svcId }?.title ?: svcId
                if (out.ov == null) "Для «$title» нет другого сервера в сохранённой проверке. Нажми «Найти лучший»."
                else "«$title» → " + (out.ov.info[svcId] ?: "нет сервера")
            } catch (t: Throwable) { "Не вышло: ${t.message}" }
            logLine("🤖 вручную: $msg")
            onDone(msg)
        }
    }

    /** Применить изменения в наборе сервисов (без перезапуска VPN): если для нового сервиса нет проверки — сначала проверить. */
    fun refreshAsync(ctx: Context, onDone: (String) -> Unit) {
        io.execute {
            try {
                val svc = enabledServices(ctx)
                val saved = loadProbes(ctx)
                val known = saved.flatMap { it.bypass.keys }.toSet()
                val prefs = Prefs(ctx)
                if (svc.any { it !in known }) {
                    probeAllAndSave(ctx, svc) { sorted -> onDone(applyProbes(ctx, sorted, svc, prefs.aiDnsProvider).message) }
                } else {
                    onDone(applyProbes(ctx, sortedProbes(saved), svc, prefs.aiDnsProvider).message)
                }
            } catch (t: Throwable) { onDone("Не вышло: ${t.message}") }
        }
    }

    data class ApplyResult(val ok: Boolean, val method: String, val message: String)

    /**
     * Включить обход. Если карта уже была построена — включаем сразу, без ожидания (проверка обновится в фоне).
     * Если карты нет — проверяем все серверы и строим её. Системный частный DNS не трогаем.
     */
    /**
     * Включить обход МГНОВЕННО: тумблер сразу «вкл», проверка серверов идёт в фоне и сама переключает на лучший.
     * Если от прошлого раза осталась карта адресов, она работает с первой секунды.
     */
    fun enable(ctx: Context, providerId: String, serviceIds: Set<String>, onDone: (ApplyResult) -> Unit,
               onBackground: (String) -> Unit = {}) {
        if (statics.isEmpty()) loadStatics(ctx)
        val prefs = Prefs(ctx)
        prefs.aiDnsProvider = providerId
        val stored = overrideText(ctx)
        if (stored.isNotBlank()) pushToCore(stored)
        prefs.aiDnsEnabled = true
        clearOurPrivateDns(ctx)
        val added = ensureAppsInTunnel(ctx, serviceIds)
        onDone(ApplyResult(true, "core",
            (if (stored.isNotBlank()) "Включён сразу. " + mappingText(ctx) else "Включён. Подбираю лучшие серверы в фоне…") +
                (if (added.isNotEmpty()) " В туннель добавлены приложения: ${added.size}." else "")))
        io.execute {
            probeAllAndSave(ctx, serviceIds) { sorted ->
                val out = applyProbes(ctx, sorted, serviceIds, providerId)
                if (out.ov == null) {
                    logLine("🤖 обход ИИ: ${out.message}")
                    onBackground(out.message + " Попробую снова через 30 минут.")
                } else {
                    logLine("🤖 " + out.message)
                    onBackground(out.message)
                    if (out.needRestart && prefs.wantConnected) restartTunnel(ctx, "авто: обновились адреса ИИ")
                }
            }
        }
    }

    fun deactivate(ctx: Context) {
        // карту адресов НЕ стираем: при повторном включении она работает сразу
        clearCoreOverrides()
        Prefs(ctx).aiDnsEnabled = false
    }

    fun disable(ctx: Context) = deactivate(ctx)

    /** Полная проверка всех серверов с сохранением; возвращает отсортированный результат. */
    // Патч 42: состояние скана живёт здесь, а не в экране: при выходе на главный экран поиск не «пропадает»,
    // прогресс виден везде, второй скан не запускается поверх идущего (его обработчики дождутся общего результата).
    @Volatile var scanRunning = false
    @Volatile var scanDone = 0
    @Volatile var scanTotal = 0
    @Volatile var scanMessage = ""
    @Volatile private var scanStartedAt = 0L
    private val scanWaiters = ArrayList<(List<ProviderProbe>) -> Unit>()

    fun probeAllAndSave(ctx: Context, serviceIds: Set<String>, onProgress: (Int, Int) -> Unit = { _, _ -> },
                        onDone: (List<ProviderProbe>) -> Unit) {
        synchronized(scanWaiters) {
            scanWaiters.add(onDone)
            if (scanRunning && System.currentTimeMillis() - scanStartedAt < 300_000L) return
            scanRunning = true
            scanStartedAt = System.currentTimeMillis()
            scanDone = 0
            scanTotal = providers.size
        }
        probeProviders(providers.map { it.id }, serviceIds.toList(), { d, t -> scanDone = d; scanTotal = t; onProgress(d, t) }) { list ->
            try { saveProbes(ctx, list) } catch (_: Throwable) { }
            val sorted = sortedProbes(list)
            val waiters = synchronized(scanWaiters) {
                scanRunning = false
                ArrayList(scanWaiters).also { scanWaiters.clear() }
            }
            for (w in waiters) { try { w(sorted) } catch (t: Throwable) { Log.w(TAG, "scan waiter: ${t.message}") } }
        }
    }

    /** «Найти лучший»: полный скан → лучший сервер становится основным → карта применяется (всё внутри синглтона, не в экране). */
    fun findBestAndApply(ctx: Context, onDone: (String) -> Unit = {}) {
        val prefs = Prefs(ctx)
        val svc = enabledServices(ctx)
        probeAllAndSave(ctx, svc) { sorted ->
            val best = pickBest(sorted)
            if (best != null) prefs.aiDnsProvider = best.id
            val msg = try {
                if (prefs.aiDnsEnabled) {
                    val out = applyProbes(ctx, sorted, svc, prefs.aiDnsProvider, force = true)
                    if (out.ov != null && out.needRestart && prefs.wantConnected) restartTunnel(ctx, "обход ИИ: лучший сервер ${best?.title ?: ""}")
                    makeSnapshot(ctx)
                    out.message
                } else if (best != null) "Лучший: ${best.title}. Включи переключатель «Обход ИИ»."
                else "Ни один сервер сейчас не открывает ИИ. Нажми «Обновить список» или добавь свой сервер."
            } catch (t: Throwable) { "Не вышло: ${t.message}" }
            scanMessage = msg
            logLine("🤖 найти лучший: $msg")
            onDone(msg)
        }
    }

    /**
     * Ручной выбор основного сервера: применяется МГНОВЕННО по сохранённой проверке (без полного скана на минуты).
     * Выбор пользователя снимает «карантин» этого сервера и при смене маршрутов перезапускает туннель сразу.
     */
    fun selectProvider(ctx: Context, id: String, onDone: (String) -> Unit = {}) {
        val prefs = Prefs(ctx)
        prefs.aiDnsProvider = id
        val title = try { provider(id).title } catch (_: Throwable) { id }
        if (!prefs.aiDnsEnabled) { onDone("Основной сервер: $title"); return }
        io.execute {
            val msg = try {
                // снять карантин именно у выбранного сервера
                try {
                    val o = JSONObject(sp(ctx).getString("skip", "{}") ?: "{}")
                    for (k in o.keys().asSequence().toList()) o.optJSONObject(k)?.remove(id)
                    sp(ctx).edit().putString("skip", o.toString()).apply()
                } catch (_: Throwable) { }
                val svc = enabledServices(ctx)
                val saved = sortedProbes(loadProbes(ctx))
                if (saved.isEmpty()) "Сохранённой проверки нет — нажми «Найти лучший»."
                else {
                    val out = applyProbes(ctx, saved, svc, id, force = true)
                    if (out.ov == null) out.message
                    else {
                        if (out.needRestart && prefs.wantConnected) restartTunnel(ctx, "обход ИИ: выбран сервер $title")
                        makeSnapshot(ctx)
                        "Основной: $title. " + out.message
                    }
                }
            } catch (t: Throwable) { "Не вышло: ${t.message}" }
            logLine("🤖 вручную выбран сервер $title: $msg")
            onDone(msg)
        }
    }

    // ─── Живой статус для главного экрана ──────────────────────

    data class Health(val state: Int, val text: String, val at: Long)   // 0 неизвестно, 1 работает, 2 частично, 3 мертво

    @Volatile var lastHealth: Health = Health(0, "проверяю…", 0L)

    /** Сервисы, которые не открылись в последней быстрой проверке. */
    @Volatile var lastFailed: Set<String> = emptySet()
    @Volatile var lastChecked: Set<String> = emptySet()
    private val failStreak = HashMap<String, Int>()

    // ─── Патч 84: понятный статус каждого сервиса для экрана «DNS и обход ИИ» ──────────────

    /** level: 0 — обход ок, 1 — ждём/обновляется, 2 — не работает. */
    data class SvcStatus(val level: Int, val label: String, val hint: String)

    @Volatile var svcLive: Map<String, Boolean> = emptyMap()
    @Volatile var svcLiveAt: Long = 0L

    /** Живая проверка всех включённых сервисов (адрес из карты + TLS + страница без блока страны). */
    fun refreshLive(ctx: Context) {
        val sample = try { JSONObject(sp(ctx).getString("ov_sample", "{}") ?: "{}") } catch (e: Exception) { JSONObject() }
        val en = enabledServices(ctx)
        val ids = services.filter { sample.has(it.id) && it.id in en }
        if (ids.isEmpty()) { svcLive = emptyMap(); svcLiveAt = System.currentTimeMillis(); return }
        // Патч 85: реальный трафик идёт ЧЕРЕЗ туннель, а Гидра исключена из VPN — прямая проверка ретрансляторов
        // (4PDA, hosts-пакеты) давала ложный ✘. Поэтому при поднятом туннеле смотрим TLS через него.
        val direct = parMap(ids.map { it.id }) { id ->
            val svc = services.first { it.id == id }
            checkOpen(svc, sample.optString(id))
        }
        val prev = svcLive
        // Патч 86: «занято» (ядро как раз проверяет сервисы) — это НЕ «не работает» и НЕ «работает».
        // Раньше при «занято» бралась прямая проверка: для 4PDA прокси напрямую закрыт → красный ✘, хотя через туннель тема
        // открывалась; для Gemini прямая проверка проходила → зелёный ✔ без всякой проверки через туннель.
        // Теперь «занято» = «неизвестно»: остаётся прежний статус или крутилка «проверяется».
        val live = HashMap<String, Boolean>()
        ids.forEachIndexed { i, s ->
            val d = direct[i] ?: Check.NO_CONN
            val r: String? = if (s.tls) {
                try { mobile.Mobile.relayCheck(sample.optString(s.id), s.probeDomain) } catch (_: Throwable) { "down" }
            } else null
            val v: Boolean? = when {
                r == null -> d == Check.OPEN
                r.startsWith("ok") -> d != Check.BLOCKED
                r.startsWith("fail") -> false
                r == "busy" -> prev[s.id]
                else -> d == Check.OPEN
            }
            if (v != null) live[s.id] = v
        }
        svcLive = live
        svcLiveAt = System.currentTimeMillis()
    }

    /** Карта изменилась после последней живой проверки — пора перепроверить. */
    fun liveOutdated(ctx: Context): Boolean = svcLiveAt < sp(ctx).getLong("ov_ts", 0L)

    fun serviceStatus(ctx: Context, svcId: String): SvcStatus {
        if (scanRunning) return SvcStatus(1, "обход: обновляется ${scanDone}/${scanTotal}…", "")
        val cur = currentServerTitle(ctx, svcId)
        if (cur.isBlank()) return SvcStatus(1, "обход: ждёт проверки", "нажми «Найти лучший»")
        val ok = svcLive[svcId] ?: return SvcStatus(1, "обход: проверяется… · $cur", "")
        val okHint = if (svcId == "gemini")
            "Адрес жив, но приложение Gemini проверяет страну ещё и по аккаунту Google / Google Play — отсюда это не видно." else ""
        return if (ok) SvcStatus(0, "обход ок · $cur", okHint)
        else SvcStatus(2, "обход не работает · $cur", "нажми «Сменить»: Гидра возьмёт другой сервер")
    }

    /** Патч 85: hosts-ретранслятор мёртв, если через туннель он не отдаёт TLS (при неподнятом туннеле считаем живым). */
    private fun relayDead(ip: String, domain: String): Boolean =
        try { mobile.Mobile.relayCheck(ip, domain).startsWith("fail") } catch (_: Throwable) { false }

    fun quickHealth(ctx: Context): Health {
        val sample = try { JSONObject(sp(ctx).getString("ov_sample", "{}") ?: "{}") } catch (e: Exception) { JSONObject() }
        val ids = services.filter { sample.has(it.id) && it.id != "4pda" }.take(6)
        if (ids.isEmpty()) return Health(3, "карта адресов пуста — открой «DNS и обход ИИ»", System.currentTimeMillis()).also { lastHealth = it }
        val results = parMap(ids.map { it.id }) { id ->
            val svc = services.first { it.id == id }
            checkOpen(svc, sample.optString(id)) == Check.OPEN
        }
        lastChecked = ids.map { it.id }.toSet()
        lastFailed = ids.filterIndexed { i, _ -> results[i] != true }.map { it.id }.toSet()
        var ok = 0
        val parts = ids.mapIndexed { i, s -> val g = results[i] == true; if (g) ok++; s.title + if (g) " ✔" else " ✘" }
        val h = when {
            ok == ids.size -> Health(1, parts.joinToString(" · "), System.currentTimeMillis())
            ok > 0 -> Health(2, parts.joinToString(" · "), System.currentTimeMillis())
            else -> Health(3, parts.joinToString(" · ") + " — не отвечает", System.currentTimeMillis())
        }
        lastHealth = h
        return h
    }

    // ─── DNS-снимок для отчёта (чтобы понять, кто и что отвечает именно в тот момент) ────────

    fun snapshotText(ctx: Context): String = sp(ctx).getString("snapshot", "") ?: ""

    fun makeSnapshot(ctx: Context) {
        try {
            val names = listOf("4pda.to", "gamea.clashofclans.com", "accounts.supercell.com", "chatgpt.com", "claude.ai", "gemini.google.com", "geminiweb-pa.clients6.google.com")
            val sb = StringBuilder()
            val stamp = java.text.SimpleDateFormat("HH:mm:ss").format(java.util.Date())
            sb.append("снимок в ").append(stamp).append('\n')
            val top = loadProbes(ctx).filter { it.alive && openCount(it) > 0 }.take(2).map { provider(it.providerId) }
            for (n in names) {
                val base = baselineA(n)
                val sys = try { InetAddress.getAllByName(n).mapNotNull { it.hostAddress }.filter { it.contains('.') } } catch (e: Exception) { emptyList() }
                sb.append(n).append(": 1.1.1.1=").append(base.joinToString(",").ifEmpty { "—" })
                sb.append(" система=").append(sys.joinToString(",").ifEmpty { "—" })
                for (p in top) {
                    val r = dohWireA(p.dohUrl, n).ifEmpty { resolveAny(p, n).ips }
                    sb.append(' ').append(p.title).append('=').append(r.joinToString(",").ifEmpty { "—" })
                }
                sb.append('\n')
            }
            try { sb.append(gameCheckText(ctx)) } catch (_: Throwable) {}
            sp(ctx).edit().putString("snapshot", sb.toString()).apply()
        } catch (t: Throwable) { Log.w(TAG, "snapshot: ${t.message}") }
    }

    // ─── Автопоиск: каждые 30 минут проверка, пересборка карты и переход на лучшие серверы ──

    private val sched = ScheduledThreadPoolExecutor(1)
    private var autoFuture: ScheduledFuture<*>? = null
    @Volatile private var lastFull = 0L
    @Volatile private var autoCtx: Context? = null
    @Volatile private var deadStreak = 0

    private const val DATA_VER = 16

    /**
     * Один раз после обновления: старые результаты проверки и карта адресов были построены по прежним (ошибочным для Supercell)
     * правилам — настоящие адреса Amazon считались прокси и исключались из туннеля, из-за чего игры шли в обход VPN с российским адресом.
     * Сбрасываем их, чистим остатки старого hosts-блока Гидры (root) и сразу запускаем новую проверку.
     */
    fun migrate(ctx: Context) {
        val s = sp(ctx)
        if (s.getInt("data_ver", 0) >= DATA_VER) return
        s.edit().remove("probes").remove("probe_ts").remove("skip").remove("hostbase")
            .putString("ov_text", "").putString("ov_routes", "").putString("ov_info", "{}")
            .putString("ov_sample", "{}").putString("ov_pid", "{}")
            .putInt("data_ver", DATA_VER).apply()
        lastFull = 0L
        val prefs = Prefs(ctx)
        io.execute {
            try { RootHosts.cleanNow(ctx) } catch (_: Throwable) {}
            if (prefs.aiDnsEnabled) {
                val svc = enabledServices(ctx)
                probeAllAndSave(ctx, svc) { sorted ->
                    val out = applyProbes(ctx, sorted, svc, prefs.aiDnsProvider)
                    logLine("🤖 после обновления: " + out.message)
                    if (out.ov != null && out.needRestart && prefs.wantConnected) restartTunnel(ctx, "авто: пересобрана карта после обновления")
                }
            }
        }
    }

    /** Что сейчас отдаёт ядро для доменов игр и отвечают ли эти адреса (порт 9339 — сама игра, 443 — вход Supercell ID). */
    fun gameCheckText(ctx: Context): String {
        val map = HashMap<String, String>()
        for (l in overrideText(ctx).lines()) {
            val d = l.substringBefore('=').trim()
            val ip = l.substringAfter('=', "").split(',').map { it.trim() }.firstOrNull { it.isNotEmpty() }
            if (d.isNotEmpty() && ip != null) map[d] = ip
        }
        val sb = StringBuilder("карта игр (сервер: ${currentServerTitle(ctx, "supercell").ifBlank { "нет" }})\n")
        for (n in listOf("gamea.clashofclans.com", "game.brawlstarsgame.com", "game.clashroyaleapp.com", "accounts.supercell.com", "id.supercell.com", "game-assets.clashofclans.com")) {
            val ip = map[n]
            if (ip == null) { sb.append(n).append(": нет в карте — имя резолвит система, трафик идёт через туннель\n"); continue }
            val a = tcpAlive(ip, listOf(9339)); val b = tcpAlive(ip, listOf(443))
            sb.append(n).append(" → ").append(ip).append(if (isAws(ip)) " (Amazon: настоящий сервер, не ретранслятор!)" else "")
                .append(" · 9339 ").append(if (a) "✔" else "✘").append(" · 443 ").append(if (b) "✔" else "✘").append('\n')
        }
        return sb.toString()
    }

    fun gameCheck(ctx: Context, onDone: (String) -> Unit) {
        io.execute {
            val t = try { gameCheckText(ctx) } catch (t: Throwable) { "Не вышло: ${t.message}" }
            logLine("🎮 проверка игр: " + t.replace('\n', ' '))
            onDone(t)
        }
    }

    @Synchronized fun startAuto(ctx: Context) {
        try { migrate(ctx.applicationContext) } catch (_: Throwable) {}
        try { RootHosts.syncAsync(ctx.applicationContext, force = true) } catch (_: Throwable) {}
        if (statics.isEmpty()) loadStatics(ctx.applicationContext)
        if (!autoOn(ctx)) return
        autoCtx = ctx.applicationContext
        if (autoFuture?.isDone == false) return
        lastFull = sp(ctx).getLong("probe_ts", 0L)
        autoFuture = sched.scheduleWithFixedDelay({ try { autoTick() } catch (t: Throwable) { Log.w(TAG, "auto: ${t.message}") } },
            1, 5, TimeUnit.MINUTES)
    }

    @Synchronized fun stopAuto() { autoFuture?.cancel(false); autoFuture = null }

    private fun logLine(s: String) { try { mobile.Mobile.logLine(s) } catch (_: Throwable) {} }

    /** Фоновое обслуживание раз в сутки: свежие списки GeoHide, серверы из репозитория, общая база опыта. */
    fun maintenance(ctx: Context) {
        val now = System.currentTimeMillis()
        if (now - sp(ctx).getLong("gh_ts", 0L) > 24 * 3600_000L) {
            try { syncGeoHide(ctx) } catch (_: Throwable) {}
            try { syncRemote(ctx) { _, _ -> } } catch (_: Throwable) {}
            sp(ctx).edit().putLong("gh_ts", System.currentTimeMillis()).apply()
        }
        try { Priors.maybeSync(ctx) } catch (_: Throwable) {}
    }

    private var hostsTick = 0
    private var lostTries = 0
    private val aiIds = listOf("chatgpt", "claude", "grok", "gemini")
    @Volatile private var nudgeAt = 0L

    /** Патч 133: телефон проснулся или открыли приложение — проверяем обход сразу (не чаще раза в 2 минуты). */
    fun tickNow(ctx: Context) {
        val now = System.currentTimeMillis()
        if (autoCtx == null || now - nudgeAt < 120_000L) return
        nudgeAt = now
        lostTries = 0
        sched.schedule({ try { autoTick() } catch (t: Throwable) { Log.w(TAG, "auto: ${t.message}") } }, 8, TimeUnit.SECONDS)
    }

    private fun autoTick() {
        val ctx = autoCtx ?: return
        maintenance(ctx)
        val prefs = Prefs(ctx)
        // Патч 54: полная проверка/перемонтаж hosts — раз в 6 тиков (≈30 мин), в остальные — только если изменилось
        hostsTick++
        try { RootHosts.syncAsync(ctx, force = (hostsTick % 6 == 0)) } catch (_: Throwable) {}
        if (!prefs.aiDnsEnabled || !autoOn(ctx)) return
        val h = quickHealth(ctx)
        deadStreak = if (h.state == 3) deadStreak + 1 else 0

        // Часть сервисов отвалилась, остальные живы: значит виноват сервер именно этого сервиса. Меняем только его, на лету,
        // по сохранённой проверке (без полного перебора и без перезапуска VPN).
        if (h.state == 2) {
            val pid = try { JSONObject(sp(ctx).getString("ov_pid", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
            var changed = false
            for (id in lastChecked) {
                if (id in lastFailed) {
                    val n = (failStreak[id] ?: 0) + 1
                    failStreak[id] = n
                    if (n >= 2 && pid.optString(id).isNotBlank()) { addSkip(ctx, id, pid.optString(id)); failStreak[id] = 0; changed = true }
                } else failStreak[id] = 0
            }
            if (changed) {
                val svc = enabledServices(ctx)
                val out = applyProbes(ctx, sortedProbes(loadProbes(ctx)), svc, prefs.aiDnsProvider)
                logLine("🤖 сервис не отвечал — переключил на лету: " + out.message)
                if (out.needRestart && prefs.wantConnected) restartTunnel(ctx, "авто: новые адреса ИИ-прокси")
                return
            }
        } else if (h.state == 1) failStreak.clear()

        val due = System.currentTimeMillis() - lastFull >= 30 * 60_000L
        // патч 133: включённого ИИ нет в карте — проверка его не видит и светится зелёным. Ищем сразу, а не через 30 минут.
        val info = try { JSONObject(sp(ctx).getString("ov_info", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
        val lost = aiIds.any { it in enabledServices(ctx) && !info.has(it) }
        if (!lost) lostTries = 0
        val retryLost = lost && lostTries < 6 && System.currentTimeMillis() - lastFull >= 4 * 60_000L
        if (!due && !retryLost && (h.state != 3 || deadStreak < 2)) return
        if (retryLost) lostTries++
        lastFull = System.currentTimeMillis()
        val svc = enabledServices(ctx)
        logLine("🤖 обход ИИ: автопоиск (${if (retryLost) "пропал ИИ" else if (due) "плановый, 30 мин" else "сервер не отвечает"})")
        probeAllAndSave(ctx, svc) { sorted ->
            val out = applyProbes(ctx, sorted, svc, prefs.aiDnsProvider)
            if (out.ov == null) {
                logLine("🤖 обход ИИ: ${out.message} Оставляю прежнюю карту.")
            } else {
                logLine("🤖 " + out.message)
                if (out.needRestart && prefs.wantConnected) restartTunnel(ctx, "авто: новые адреса ИИ-прокси")
            }
            makeSnapshot(ctx)
        }
    }

    private fun restartTunnel(ctx: Context, why: String) {
        if (!Prefs(ctx).wantConnected) return
        try {
            // Патч 54: перезапуск без ACTION_STOP (раньше между STOP и START был провал: если процесс умирал в паузе, VPN оставался выключенным)
            androidx.core.content.ContextCompat.startForegroundService(ctx,
                android.content.Intent(ctx, HydraVpnService::class.java)
                    .setAction(HydraVpnService.ACTION_RESET).putExtra("level", "full").putExtra("src", why))
        } catch (t: Throwable) { Log.w(TAG, "restart: ${t.message}") }
    }

    /**
     * Хук для HydraVpnService при сборке туннеля: отдать ядру карту «домен → адреса» и вывести адреса прокси из туннеля.
     * DNS-серверы НЕ подменяем: ядро отвечает на DNS-запросы ИИ-доменов само, остальное идёт как обычно.
     * Возвращает 0 (служба поставит обычный DNS).
     */
    fun applyToBuilder(ctx: Context, b: android.net.VpnService.Builder, log: (String) -> Unit): Int {
        if (statics.isEmpty()) loadStatics(ctx)
        geminiExtOn = Ext.bool(ctx, "gemini_ext")
        customLines = withAppFallback(ctx, sp(ctx).getString("ov_custom", "") ?: "")
        val text = overrideText(ctx)
        if (text.isBlank() && customLines.isBlank()) {
            clearCoreOverrides()
            log("Обход ИИ включён, но карта адресов пуста — открой «DNS и обход ИИ» → «Найти лучший»")
            startAuto(ctx)
            return 0
        }
        if (clearOurPrivateDns(ctx)) log("Обход ИИ: сбросил системный частный DNS нашего сервера (он отключал интернет в VPN)")
        val n = pushToCore(text)
        tunRoutes = try { proxyRoutes(ctx).toSet() } catch (_: Throwable) { emptySet() }
        var k = 0
        if (Build.VERSION.SDK_INT >= 33) {
            for (ip in proxyRoutes(ctx).distinct()) {
                try { b.excludeRoute(android.net.IpPrefix(InetAddress.getByName(ip), 32)); k++ } catch (_: Exception) {}
            }
        }
        log("Обход ИИ: ядро отвечает на $n имён (${mappingText(ctx)}), мимо туннеля адресов прокси: $k" +
            if (Build.VERSION.SDK_INT < 33) " (Android <13: прокси идут через туннель)" else "")
        startAuto(ctx)
        return 0
    }

    // ─── Private DNS apply ─────────────────────────────────────


    /** Текущий системный Private DNS (mode + specifier). */
    fun readPrivateDns(ctx: Context): Pair<String, String> {
        return try {
            val cr = ctx.contentResolver
            val mode = Settings.Global.getString(cr, "private_dns_mode") ?: "off"
            val host = Settings.Global.getString(cr, "private_dns_specifier") ?: ""
            mode to host
        } catch (_: Exception) {
            "?" to ""
        }
    }

    /**
     * Включить Private DNS = hostname провайдера.
     * 1) Settings.Global (нужен WRITE_SECURE_SETTINGS)
     * 2) root: settings put global …
     * 3) иначе — clipboard + экран настроек
     */
    fun applyPrivateDns(ctx: Context, providerId: String): ApplyResult {
        val p = provider(providerId)
        val host = p.hostname

        // 1. Secure settings
        try {
            Settings.Global.putString(ctx.contentResolver, "private_dns_mode", "hostname")
            Settings.Global.putString(ctx.contentResolver, "private_dns_specifier", host)
            val (mode, spec) = readPrivateDns(ctx)
            if (mode == "hostname" && spec == host) {
                return ApplyResult(true, "settings", "Частный DNS = $host")
            }
        } catch (e: SecurityException) {
            Log.i(TAG, "no WRITE_SECURE_SETTINGS: ${e.message}")
        } catch (e: Exception) {
            Log.w(TAG, "putString: ${e.message}")
        }

        // 2. Root
        if (RootHelper.hasRoot()) {
            val (code, out) = RootHelper.su(
                listOf(
                    "settings put global private_dns_mode hostname",
                    "settings put global private_dns_specifier $host",
                    "settings get global private_dns_mode",
                    "settings get global private_dns_specifier"
                ),
                timeoutMs = 10000
            )
            Log.i(TAG, "root private dns code=$code out=$out")
            if (code == 0 && out.contains(host)) {
                return ApplyResult(true, "root", "Частный DNS = $host (root)")
            }
        }

        // 3. Clipboard + settings screen
        try {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("dns", host))
        } catch (_: Exception) {}
        openPrivateDnsSettings(ctx)
        return ApplyResult(
            false,
            "manual",
            "Скопировано: $host\nОткрой «Частный DNS» → «Имя хоста» → вставь → Сохранить"
        )
    }

    fun disablePrivateDns(ctx: Context): ApplyResult {
        try {
            Settings.Global.putString(ctx.contentResolver, "private_dns_mode", "off")
            return ApplyResult(true, "settings", "Частный DNS выключен")
        } catch (_: SecurityException) {}
        if (RootHelper.hasRoot()) {
            val (code, _) = RootHelper.su(listOf("settings put global private_dns_mode off"))
            if (code == 0) return ApplyResult(true, "root", "Частный DNS выключен (root)")
        }
        openPrivateDnsSettings(ctx)
        return ApplyResult(false, "manual", "Открой «Частный DNS» → Выкл")
    }

    fun openPrivateDnsSettings(ctx: Context) {
        val intents = listOf(
            Intent("android.settings.PRIVATE_DNS_SETTINGS"),
            Intent(Settings.ACTION_WIRELESS_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (i in intents) {
            try {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(i)
                return
            } catch (_: Exception) {}
        }
    }

    // ─── Legacy resolve (карта для локального DNS / hosts) ─────

    fun resolveAll(
        ctx: Context,
        providerId: String,
        serviceIds: Set<String>,
        onDone: (ok: Boolean, msg: String, hits: List<ResolveHit>) -> Unit
    ) {
        io.execute {
            try {
                val p = provider(providerId)
                val baseline = mutableMapOf<String, Set<String>>()
                val cf = provider("cloudflare")
                for (svc in services.filter { it.id in serviceIds }) {
                    baseline[svc.probeDomain] = baselineA(svc.probeDomain).toSet()
                }
                val all = mutableListOf<ResolveHit>()
                for (svc in services.filter { it.id in serviceIds }) {
                    for (d in svc.domains) {
                        val ips = resolveAny(p, d).ips
                        val ip = ips.firstOrNull() ?: continue
                        val base = baseline[svc.probeDomain] ?: emptySet()
                        all.add(ResolveHit(d, ip, looksLikeProxy(ip, base)))
                    }
                }
                LocalDnsServer.setMap(all)
                try {
                    Prefs(ctx).aiDnsCache =
                        all.joinToString("\n") { "${it.domain}|${it.ip}|${if (it.isProxyGuess) 1 else 0}" }
                } catch (_: Throwable) {}
                var hostsNote = ""
                if (all.isNotEmpty() && RootHelper.hasRoot()) {
                    val ok = writeHosts(all)
                    hostsNote = if (ok) " · hosts OK" else " · hosts fail"
                }
                val proxyish = all.count { it.isProxyGuess }
                val msg = "Имён: ${all.size}, подмена: $proxyish$hostsNote"
                onDone(all.isNotEmpty(), msg, all)
            } catch (e: Exception) {
                Log.e(TAG, "resolveAll", e)
                onDone(false, e.message ?: "error", emptyList())
            }
        }
    }

    private fun writeHosts(hits: List<ResolveHit>): Boolean {
        val block = buildString {
            appendLine("# HYDRA-AI-DNS-BEGIN")
            for (h in hits.distinctBy { it.domain }) {
                appendLine("${h.ip} ${h.domain}")
            }
            appendLine("# HYDRA-AI-DNS-END")
        }
        val script = buildString {
            appendLine("set -e")
            appendLine("BLOCK=/data/local/tmp/hydra-aidns-block.txt")
            appendLine("cat > \$BLOCK << 'ENDBLOCK'")
            append(block)
            appendLine("ENDBLOCK")
            appendLine("MOD=/data/adb/modules/hosts")
            appendLine("if [ -d /data/adb/modules ]; then")
            appendLine("  mkdir -p \$MOD/system/etc")
            appendLine("  printf 'id=hosts\\nname=Hydra AI-DNS\\nversion=1\\nversionCode=1\\nauthor=Hydra\\ndescription=AI DNS hosts\\n' > \$MOD/module.prop")
            appendLine("  BASE=/system/etc/hosts")
            appendLine("  [ -f \$BASE ] || BASE=/etc/hosts")
            appendLine("  if [ -f \$MOD/system/etc/hosts ]; then")
            appendLine("    sed -i '/HYDRA-AI-DNS-BEGIN/,/HYDRA-AI-DNS-END/d' \$MOD/system/etc/hosts 2>/dev/null || true")
            appendLine("  else")
            appendLine("    cp \$BASE \$MOD/system/etc/hosts 2>/dev/null || echo '127.0.0.1 localhost' > \$MOD/system/etc/hosts")
            appendLine("  fi")
            appendLine("  cat \$BLOCK >> \$MOD/system/etc/hosts")
            appendLine("  chmod 644 \$MOD/system/etc/hosts")
            appendLine("fi")
            appendLine("echo OK")
        }
        val (code, out) = RootHelper.su(listOf(script), timeoutMs = 15000)
        Log.i(TAG, "writeHosts code=$code out=$out")
        return code == 0 && out.contains("OK")
    }

    
    data class AiOnlyResult(
        val ok: Boolean,
        val message: String,
        val hits: Int,
        val hosts: Boolean,
        val localDns: Boolean,
        val redirect: Boolean
    )

    /**
     * Режим «только ИИ»:
     * 1) DoH-карта доменов
     * 2) hosts (root) — лучший узкий путь
     * 3) LocalDns + (root) iptables REDIRECT 53→local
     * Не трогает системный Private DNS.
     */
    fun activateAiOnly(
        ctx: Context,
        providerId: String,
        serviceIds: Set<String>,
        onDone: (AiOnlyResult) -> Unit
    ) {
        resolveAll(ctx, providerId, serviceIds) { ok, msg, hits ->
            if (!ok || hits.isEmpty()) {
                onDone(AiOnlyResult(false, "Нет карты: $msg", 0, false, false, false))
                return@resolveAll
            }
            LocalDnsServer.setMap(hits)
            var hosts = false
            var redir = false
            if (RootHelper.hasRoot()) {
                hosts = writeHosts(hits)
                // Local DNS + redirect, даже если hosts ок (на случай systemless delay)
                LocalDnsServer.start(null)
                try { Thread.sleep(300) } catch (_: Exception) {}
                val port = LocalDnsServer.boundPort.takeIf { it > 0 } ?: LocalDnsServer.FALLBACK_PORT
                redir = RootHelper.enableDnsRedirect(if (port == 53) 53 else LocalDnsServer.FALLBACK_PORT)
            } else {
                LocalDnsServer.start(null)
            }
            try { Thread.sleep(300) } catch (_: Exception) {}
            val local = LocalDnsServer.mapSize() > 0
            val parts = mutableListOf<String>()
            parts.add("имён ${hits.size}")
            if (hosts) parts.add("hosts")
            if (redir) parts.add("redirect :${LocalDnsServer.boundPort}")
            else if (local) parts.add("local DNS :${LocalDnsServer.boundPort} (нужен VPN или root redirect)")
            val needVpn = !hosts && !redir
            val hint = if (needVpn) " · включи/переподключи VPN" else " · Private DNS лучше выкл"
            onDone(
                AiOnlyResult(
                    true,
                    "Только ИИ: " + parts.joinToString(", ") + hint,
                    hits.size,
                    hosts,
                    local,
                    redir
                )
            )
        }
    }


    fun clearHosts(): Boolean = clearHostsReport().first

    /** Убрать старый блок Гидры из hosts (Magisk-модуль hosts и живой /system/etc/hosts). Возвращает (успех, подробности). */
    fun clearHostsReport(): Pair<Boolean, String> {
        if (!RootHelper.hasRoot()) return false to "root недоступен"
        val d = "${'$'}"
        val script = """
            MOD=/data/adb/modules/hosts/system/etc/hosts
            B=0
            for H in ${d}MOD /system/etc/hosts /etc/hosts; do
              [ -f "${d}H" ] || continue
              N=${d}(grep -c 'HYDRA-AI-DNS-BEGIN' "${d}H" 2>/dev/null)
              echo "${d}H: блоков до: ${d}N"
              [ "${d}N" != "0" ] && sed -i '/HYDRA-AI-DNS-BEGIN/,/HYDRA-AI-DNS-END/d' "${d}H" 2>/dev/null
            done
            TMP=/data/local/tmp/hydra-hosts.clean
            cp /system/etc/hosts ${d}TMP 2>/dev/null
            sed -i '/HYDRA-AI-DNS-BEGIN/,/HYDRA-AI-DNS-END/d' ${d}TMP 2>/dev/null
            chmod 644 ${d}TMP
            nsenter --mount=/proc/1/ns/mnt -- mount --bind ${d}TMP /system/etc/hosts 2>/dev/null || mount --bind ${d}TMP /system/etc/hosts 2>/dev/null
            LEFT=${d}(grep -c 'HYDRA-AI-DNS-BEGIN' /system/etc/hosts 2>/dev/null)
            echo "живой hosts, блоков осталось: ${d}LEFT"
            [ "${d}LEFT" = "0" ] && echo CLEAN || echo NEEDREBOOT
        """.trimIndent()
        val (code, out) = RootHelper.su(listOf(script), timeoutMs = 15000)
        val clean = out.contains("CLEAN")
        return (code == 0 && clean) to (out.trim().ifBlank { "нет ответа" } + if (!clean) "\nИз файла модуля блок убран — перезагрузи телефон, чтобы он пропал из системы." else "")
    }
}
