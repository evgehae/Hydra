package app.hydra

import android.content.Context
import android.util.Log
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import android.os.SystemClock

/**
 * Root-режим: iptables / nftables / ipset для жёсткого anti-leak и политики маршрутов.
 * Работает только если на устройстве есть su (Magisk и т.п.).
 * Без root все методы безопасно возвращают false / пустую строку.
 */
object RootHelper {
    private const val TAG = "HydraRoot"

    @Volatile private var rootState = 0      // 0 — не проверяли, 1 — есть, -1 — нет
    @Volatile private var rootCheckedAt = 0L
    @Volatile private var backendCache = ""
    @Volatile private var backendAt = 0L

    /** Есть ли рабочий su. Патч 54: с таймаутом и кэшем (5 мин «есть», 30 с «нет») — не блокирует поток на каждый вызов. */
    fun hasRoot(): Boolean {
        val now = SystemClock.elapsedRealtime()
        val st = rootState
        val ttl = if (st > 0) 300_000L else 30_000L
        val fresh = ttl > (now - rootCheckedAt)
        if (st != 0 && fresh) return st > 0
        val (c, o) = su(listOf("id"), 4000)
        val ok = c == 0 && o.contains("uid=0")
        rootState = if (ok) 1 else -1
        rootCheckedAt = now
        return ok
    }

    /** Выполнить команды от root. Возвращает stdout+stderr и код. */
    fun su(commands: List<String>, timeoutMs: Long = 8000): Pair<Int, String> {
        return try {
            val p = Runtime.getRuntime().exec("su")
            val sb = StringBuffer()
            // Патч 54: вывод читаем параллельно с ожиданием — большой вывод больше не вешает процесс
            val readers = listOf(p.inputStream, p.errorStream).map { st ->
                Thread {
                    try {
                        BufferedReader(InputStreamReader(st)).use { r ->
                            val buf = CharArray(4096)
                            while (true) {
                                val n = r.read(buf)
                                if (n < 0) break
                                sb.append(buf, 0, n)
                            }
                        }
                    } catch (_: Throwable) { }
                }.also { it.isDaemon = true; it.start() }
            }
            try {
                DataOutputStream(p.outputStream).use { os ->
                    for (c in commands) os.write((c + "\n").toByteArray(Charsets.UTF_8))
                    os.writeBytes("exit\n")
                    os.flush()
                }
            } catch (_: Throwable) { }
            val done = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!done) {
                p.destroyForcibly()
                readers.forEach { it.join(300) }
                Pair(-2, "su: таймаут ${timeoutMs} мс")
            } else {
                readers.forEach { it.join(1000) }
                p.exitValue() to sb.toString().trim()
            }
        } catch (t: Throwable) {
            -1 to (t.message ?: "su failed")
        }
    }

    fun suOne(cmd: String): Pair<Int, String> = su(listOf(cmd))

    /** Какой firewall доступен: nft | iptables | none */
    fun firewallBackend(): String {
        val now = SystemClock.elapsedRealtime()
        if (backendCache.isNotEmpty() && now - backendAt < 300_000L) return backendCache
        val r = detectBackend()
        backendCache = r; backendAt = now
        return r
    }

    private fun detectBackend(): String {
        if (!hasRoot()) return "none"
        val (c1, _) = suOne("nft list ruleset >/dev/null 2>&1 && echo nft")
        if (c1 == 0) {
            val (_, o) = suOne("nft list ruleset >/dev/null 2>&1 && echo nft || true")
            if (o.contains("nft")) return "nft"
        }
        val (c2, o2) = suOne("iptables -L -n >/dev/null 2>&1 && echo ipt || true")
        if (c2 == 0 && o2.contains("ipt")) return "iptables"
        return "none"
    }

    /**
     * Включить жёсткий kill-switch: весь трафик, кроме VPN-интерфейса и локальных подсетей,
     * режется. Вызывать после поднятия tun0 (или как он называется).
     */
    fun enableKillSwitch(tunIf: String = "tun+", uid: Int = android.os.Process.myUid(),
                         extraUids: List<Int> = emptyList(), dsts: List<String> = emptyList()): Boolean {
        if (!hasRoot()) return false
        val backend = firewallBackend()
        return when (backend) {
            "nft" -> enableKillSwitchNft(tunIf, uid, extraUids, safeDsts(dsts))
            "iptables" -> enableKillSwitchIptables(tunIf, uid, extraUids, safeDsts(dsts))
            else -> false
        }
    }

    fun disableKillSwitch(): Boolean {
        if (!hasRoot()) return false
        val backend = firewallBackend()
        return when (backend) {
            "nft" -> {
                val (c, _) = su(listOf(
                    "nft delete table inet hydra_ks 2>/dev/null || true"
                ))
                c == 0
            }
            "iptables" -> {
                val (c, _) = su(listOf(
                    "iptables -D OUTPUT -j HYDRA_KS 2>/dev/null || true",
                    "iptables -F HYDRA_KS 2>/dev/null || true",
                    "iptables -X HYDRA_KS 2>/dev/null || true",
                    "ip6tables -D OUTPUT -j HYDRA_KS 2>/dev/null || true",
                    "ip6tables -F HYDRA_KS 2>/dev/null || true",
                    "ip6tables -X HYDRA_KS 2>/dev/null || true"
                ))
                c == 0
            }
            else -> false
        }
    }

    private fun nftIf(s: String) = s.replace("+", "*")

    /** Патч 55: только адреса/подсети — защита от подстановки в команду su. */
    private fun safeDsts(l: List<String>) = l.map { it.trim() }.filter { it.isNotEmpty() && it.matches(Regex("[0-9a-fA-F:./]+")) }.distinct().take(200)

    private fun enableKillSwitchNft(tunIf: String, uid: Int, extraUids: List<Int>, dsts: List<String>): Boolean {
        val script = """
            nft delete table inet hydra_ks 2>/dev/null || true
            nft add table inet hydra_ks
            nft add chain inet hydra_ks output { type filter hook output priority 0 \; policy accept \; }
            # разрешаем loopback и VPN
            nft add rule inet hydra_ks output oif "lo" accept
            nft add rule inet hydra_ks output oifname "${nftIf(tunIf)}" accept
            # Патч 54: сама Гидра (она вне туннеля) обязана доходить до Cloudflare — иначе после обрыва не переподключиться
            nft add rule inet hydra_ks output meta skuid $uid accept
            nft add rule inet hydra_ks output ip6 daddr fe80::/10 accept
            nft add rule inet hydra_ks output ip6 daddr fc00::/7 accept
            nft add rule inet hydra_ks output ip6 daddr ::1 accept
            # локальные сети
            nft add rule inet hydra_ks output ip daddr 10.0.0.0/8 accept
            nft add rule inet hydra_ks output ip daddr 172.16.0.0/12 accept
            nft add rule inet hydra_ks output ip daddr 192.168.0.0/16 accept
            nft add rule inet hydra_ks output ip daddr 127.0.0.0/8 accept
            nft add rule inet hydra_ks output ip daddr 169.254.0.0/16 accept
            # DHCP / DNS к роутеру иногда нужны до туннеля — оставляем established
            nft add rule inet hydra_ks output ct state established,related accept
            # всё остальное режем
            nft add rule inet hydra_ks output drop
        """.trimIndent().lines().filter { it.isNotBlank() && !it.trimStart().startsWith("#") }
        val extra = extraUids.distinct().map { "nft add rule inet hydra_ks output meta skuid $it accept" } +
            dsts.map { if (it.contains(':')) "nft add rule inet hydra_ks output ip6 daddr $it accept" else "nft add rule inet hydra_ks output ip daddr $it accept" }
        val full = script.dropLast(1) + extra + script.last()   // последняя строка — drop
        val (c, out) = su(full)
        if (c != 0) Log.w(TAG, "nft kill-switch: $out")
        return c == 0
    }

    private fun enableKillSwitchIptables(tunIf: String, uid: Int, extraUids: List<Int>, dsts: List<String>): Boolean {
        val cmds = listOf(
            "iptables -N HYDRA_KS 2>/dev/null || iptables -F HYDRA_KS",
            "iptables -F HYDRA_KS",
            "iptables -A HYDRA_KS -o lo -j ACCEPT",
            "iptables -A HYDRA_KS -o $tunIf -j ACCEPT",
            "iptables -A HYDRA_KS -m owner --uid-owner $uid -j ACCEPT",
            "iptables -A HYDRA_KS -d 10.0.0.0/8 -j ACCEPT",
            "iptables -A HYDRA_KS -d 172.16.0.0/12 -j ACCEPT",
            "iptables -A HYDRA_KS -d 192.168.0.0/16 -j ACCEPT",
            "iptables -A HYDRA_KS -d 127.0.0.0/8 -j ACCEPT",
            "iptables -A HYDRA_KS -d 169.254.0.0/16 -j ACCEPT",
            "iptables -A HYDRA_KS -m state --state ESTABLISHED,RELATED -j ACCEPT",
            "iptables -A HYDRA_KS -j DROP",
            "iptables -D OUTPUT -j HYDRA_KS 2>/dev/null || true",
            "iptables -I OUTPUT -j HYDRA_KS",
            // IPv6
            "ip6tables -N HYDRA_KS 2>/dev/null || ip6tables -F HYDRA_KS",
            "ip6tables -F HYDRA_KS",
            "ip6tables -A HYDRA_KS -o lo -j ACCEPT",
            "ip6tables -A HYDRA_KS -o $tunIf -j ACCEPT",
            "ip6tables -A HYDRA_KS -m owner --uid-owner $uid -j ACCEPT",
            "ip6tables -A HYDRA_KS -d fe80::/10 -j ACCEPT",
            "ip6tables -A HYDRA_KS -d fc00::/7 -j ACCEPT",
            "ip6tables -A HYDRA_KS -d ::1/128 -j ACCEPT",
            "ip6tables -A HYDRA_KS -m state --state ESTABLISHED,RELATED -j ACCEPT",
            "ip6tables -A HYDRA_KS -j DROP",
            "ip6tables -D OUTPUT -j HYDRA_KS 2>/dev/null || true",
            "ip6tables -I OUTPUT -j HYDRA_KS"
        )
        val ex4 = extraUids.distinct().map { "iptables -A HYDRA_KS -m owner --uid-owner $it -j ACCEPT" } +
            dsts.filter { !it.contains(':') }.map { "iptables -A HYDRA_KS -d $it -j ACCEPT" }
        val ex6 = extraUids.distinct().map { "ip6tables -A HYDRA_KS -m owner --uid-owner $it -j ACCEPT" } +
            dsts.filter { it.contains(':') }.map { "ip6tables -A HYDRA_KS -d $it -j ACCEPT" }
        val full = cmds.flatMap {
            when (it) {
                "iptables -A HYDRA_KS -j DROP" -> ex4 + it
                "ip6tables -A HYDRA_KS -j DROP" -> ex6 + it
                else -> listOf(it)
            }
        }
        val (c, out) = su(full)
        if (c != 0) Log.w(TAG, "iptables kill-switch: $out")
        return c == 0
    }

    /**
     * ipset с «плохими» адресами (опционально) — для будущего блокинга/маршрутизации.
     */
    fun ensureIpset(name: String = "hydra_block"): Boolean {
        if (!hasRoot()) return false
        val (c, _) = su(listOf(
            "ipset list $name >/dev/null 2>&1 || ipset create $name hash:ip family inet maxelem 65536",
            "ipset list ${name}6 >/dev/null 2>&1 || ipset create ${name}6 hash:ip family inet6 maxelem 65536 || true"
        ))
        return c == 0
    }


    /**
     * Root-защита от убийства VPN системой (Xiaomi/HyperOS и др.):
     *  - whitelist в battery optimization
     *  - oom_score_adj = -1000 для текущего процесса
     *  - попытка autostart permission (MIUI)
     */
    fun protectProcess(pkg: String, pid: Int = android.os.Process.myPid()): String {
        if (!hasRoot()) return "root: нет"
        val cmds = mutableListOf(
            // не убивать по OOM
            "echo -1000 > /proc/$pid/oom_score_adj 2>/dev/null || true",
            "echo -1000 > /proc/$pid/oom_adj 2>/dev/null || true",
            // whitelist батареи (Android 6+)
            "dumpsys deviceidle whitelist +$pkg 2>/dev/null || true",
            // MIUI autostart / background
            "cmd appops set $pkg RUN_IN_BACKGROUND allow 2>/dev/null || true",
            "cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow 2>/dev/null || true",
            "cmd appops set $pkg START_FOREGROUND allow 2>/dev/null || true",
            // снять ограничения standby
            "am set-inactive $pkg false 2>/dev/null || true"
        )
        val (c, out) = su(cmds)
        return if (c == 0) "protect: ok" else "protect: $out"
    }

    /** Поднять приоритет сетевых очередей для tun (если есть). */
    fun boostTun(tunIf: String = "tun0"): Boolean {
        if (!hasRoot()) return false
        val (c, _) = su(listOf(
            "ip link set dev $tunIf txqueuelen 1000 2>/dev/null || true",
            // fq_codel снижает bufferbloat на VPN
            "tc qdisc replace dev $tunIf root fq_codel 2>/dev/null || true"
        ))
        return c == 0
    }

    fun statusReport(): String {
        if (!hasRoot()) return "root: нет"
        val backend = firewallBackend()
        val (c, out) = when (backend) {
            "nft" -> suOne("nft list table inet hydra_ks 2>/dev/null | head -20 || echo 'hydra_ks не активна'")
            "iptables" -> suOne("iptables -S HYDRA_KS 2>/dev/null | head -20 || echo 'HYDRA_KS не активна'")
            else -> 0 to "firewall backend не найден"
        }
        return "root: да\nbackend: $backend\n$out"
    }


    /**
     * Перенаправить исходящий DNS (UDP/TCP 53) на локальный порт (LocalDnsServer).
     * Только AI-имена подменяются сервером; остальное он форвардит на 1.1.1.1.
     */
    fun enableDnsRedirect(localPort: Int = 5353): Boolean {
        if (!hasRoot()) return false
        val (code, out) = su(listOf(
            "iptables -t nat -N HYDRA_DNS 2>/dev/null || iptables -t nat -F HYDRA_DNS",
            "iptables -t nat -F HYDRA_DNS",
            "iptables -t nat -A HYDRA_DNS -p udp --dport 53 -j REDIRECT --to-ports ${localPort}",
            "iptables -t nat -A HYDRA_DNS -p tcp --dport 53 -j REDIRECT --to-ports ${localPort}",
            "iptables -t nat -C OUTPUT -j HYDRA_DNS 2>/dev/null || iptables -t nat -I OUTPUT 1 -j HYDRA_DNS",
            "echo DNS_REDIR_OK"
        ), timeoutMs = 10000)
        Log.i(TAG, "enableDnsRedirect code=$code out=$out")
        return code == 0 && out.contains("DNS_REDIR_OK")
    }

    fun disableDnsRedirect(): Boolean {
        if (!hasRoot()) return false
        val (code, out) = su(listOf(
            "iptables -t nat -D OUTPUT -j HYDRA_DNS 2>/dev/null || true",
            "iptables -t nat -F HYDRA_DNS 2>/dev/null || true",
            "iptables -t nat -X HYDRA_DNS 2>/dev/null || true",
            "echo DNS_REDIR_OFF"
        ), timeoutMs = 8000)
        Log.i(TAG, "disableDnsRedirect code=$code out=$out")
        return code == 0
    }

    /**
     * Очистить cacheDir приложения (эквивалент «Очистить кеш» в настройках Android).
     * Без root недоступно на уровне системы; здесь — через su.
     */
    fun clearAppCache(pkg: String): Boolean {
        if (!hasRoot()) return false
        val (c, out) = su(listOf(
            "rm -rf /data/data/$pkg/cache/* 2>/dev/null || true",
            "rm -rf /data/data/$pkg/code_cache/* 2>/dev/null || true",
            "echo CACHE_CLEARED"
        ), timeoutMs = 10000)
        Log.i(TAG, "clearAppCache code=$c out=$out")
        return c == 0 && out.contains("CACHE_CLEARED")
    }

    /**
     * Принудительно остановить процесс приложения. Служба START_STICKY / автозапуск
     * должны поднять её снова, если wantConnected=true.
     */
    fun forceStopPackage(pkg: String): Boolean {
        if (!hasRoot()) return false
        val (c, out) = su(listOf(
            "am force-stop $pkg",
            "echo FORCE_STOPPED"
        ), timeoutMs = 8000)
        Log.i(TAG, "forceStopPackage code=$c out=$out")
        return c == 0 && out.contains("FORCE_STOPPED")
    }

}
