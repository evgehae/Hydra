package app.hydra

import android.content.Context
import java.io.File
import java.util.concurrent.Executors

/**
 * «Живой hosts» (root): свой hosts (системный без чужих блоков + карта Гидры) монтируется поверх /system/etc/hosts
 * без перезагрузки и без модуля Magisk. Файлу нужна метка SELinux system_file, иначе системная служба DNS его игнорирует.
 * Обновления пишутся в тот же файл (тот же inode), поэтому перемонтировать не нужно.
 * После применения Гидра сама читает /system/etc/hosts из СВОЕГО процесса: если блока там нет, приложения монтирование не видят.
 * Весь ход работы (какой su, есть ли nsenter, что смонтировано) возвращается подробным текстом — его видно в статусе и в журнале.
 */
object RootHosts {
    private const val F = "/data/local/tmp/hydra.hosts"
    private const val B = "/data/local/tmp/hydra.hosts.base"
    private const val KEY = "live_hosts"
    private val ex = Executors.newSingleThreadExecutor()
    @Volatile private var lastHash = 0
    @Volatile private var lastOk = false
    @Volatile var lastMessage = ""
        private set

    fun enabled(ctx: Context) = Ext.bool(ctx, KEY, false)

    fun setEnabled(ctx: Context, v: Boolean, onDone: (String) -> Unit = {}) {
        Ext.setBool(ctx, KEY, v)
        if (v || Ads.hostsOn(ctx)) syncAsync(ctx, force = true, onDone = onDone) else removeAsync(onDone)
    }

    private val ipRe = Regex("""\d{1,3}(\.\d{1,3}){3}""")

    private fun block(ctx: Context, empty: Boolean): String {
        val sb = StringBuilder("# HYDRA-LIVE-BEGIN\n")
        if (!empty && enabled(ctx)) for (l in AiDns.overrideText(ctx).lines()) {
            val d = l.substringBefore('=').trim()
            if (d.isEmpty() || d.startsWith("*") || !d.contains('.')) continue
            val ips = l.substringAfter('=', "").split(',').map { it.trim() }.filter { it.matches(ipRe) }
            for (ip in ips.take(2)) sb.append(ip).append(' ').append(d).append('\n')
        }
        sb.append("# HYDRA-LIVE-END\n")
        return sb.toString()
    }

    /** § в тексте скрипта = знак доллара (чтобы не путаться с шаблонами Kotlin). */
    private fun script(blkPath: String): String = """
F=$F
B=$B
BLK=$blkPath
echo "UID=§(id -u)"
MY=§(readlink /proc/self/ns/mnt); INIT=§(readlink /proc/1/ns/mnt)
echo "NS_SU=§MY"
echo "NS_INIT=§INIT"
if command -v nsenter >/dev/null 2>&1; then NS="nsenter --mount=/proc/1/ns/mnt --"; echo "NSENTER=yes"; else NS=""; echo "NSENTER=no"; fi
MNT=§(§NS grep -cF hydra.hosts /proc/self/mountinfo 2>/dev/null); [ -z "§MNT" ] && MNT=0
echo "MNT_BEFORE=§MNT"
sed -i '/HYDRA-AI-DNS-BEGIN/,/HYDRA-AI-DNS-END/d' /data/adb/modules/hosts/system/etc/hosts 2>/dev/null
if [ "§MNT" = "0" ]; then
  cp /system/etc/hosts §B 2>/dev/null
  [ -s §B ] || printf '127.0.0.1 localhost\n::1 ip6-localhost\n' > §B
  sed -i '/HYDRA-AI-DNS-BEGIN/,/HYDRA-AI-DNS-END/d;/HYDRA-LIVE-BEGIN/,/HYDRA-LIVE-END/d' §B
fi
cat §B §BLK > §F.tmp
if [ "§MNT" = "0" ]; then
  cp §F.tmp §F; chmod 644 §F; chcon u:object_r:system_file:s0 §F 2>&1
  §NS mount --bind §F /system/etc/hosts 2>&1
else
  cat §F.tmp > §F
fi
echo "MNT_AFTER=§(§NS grep -cF hydra.hosts /proc/self/mountinfo 2>/dev/null)"
echo "INIT_SEES=§(§NS grep -c HYDRA-LIVE-BEGIN /system/etc/hosts 2>/dev/null)"
echo "LABEL=§(ls -Z /system/etc/hosts 2>&1 | head -1)"
echo "SELINUX=§(getenforce 2>&1)"
echo "END=1"
""".trim().replace('§', '$')

    private fun appSees(): Boolean = try { File("/system/etc/hosts").readText().contains("HYDRA-LIVE-BEGIN") } catch (_: Throwable) { false }

    private fun run(ctx: Context, empty: Boolean): Pair<Boolean, String> {
        if (!RootHelper.hasRoot()) return false to "root недоступен"
        val blkFile = File(ctx.filesDir, "hydra.hosts.blk")
        val blk = block(ctx, empty)
        val ads = if (Ads.hostsOn(ctx)) Ads.hostsText(ctx) else ""
        blkFile.writeText(blk.replace("# HYDRA-LIVE-END\n", ads + "# HYDRA-LIVE-END\n"))
        val (code, out) = RootHelper.su(listOf(script(blkFile.absolutePath)), timeoutMs = 20000)
        val kv = HashMap<String, String>()
        val extra = ArrayList<String>()
        for (l in out.lines()) {
            val k = l.indexOf('=')
            if (k > 0 && l.substring(0, k).all { it.isUpperCase() || it == '_' }) kv[l.substring(0, k)] = l.substring(k + 1) else if (l.isNotBlank()) extra.add(l)
        }
        val inInit = kv["INIT_SEES"]?.trim()?.toIntOrNull() ?: 0
        val visible = appSees()
        val ok = code == 0 && inInit >= 1
        val records = blk.lines().count { it.isNotBlank() && !it.startsWith("#") } + ads.count { it == '\n' }
        val head = when {
            ok && visible -> "Живой hosts включён: $records записей, приложения его видят"
            ok -> "Смонтировано, но Гидра (как обычное приложение) блок НЕ видит: прошивка изолирует монтирование"
            else -> "Живой hosts не встал"
        }
        val detail = buildString {
            append("root: uid ").append(kv["UID"] ?: "?").append(", nsenter: ").append(if (kv["NSENTER"] == "yes") "есть" else "нет").append('\n')
            append("монтирований до/после: ").append(kv["MNT_BEFORE"] ?: "?").append(" / ").append(kv["MNT_AFTER"] ?: "?").append('\n')
            append("блок виден init: ").append(inInit).append(", виден приложению: ").append(if (visible) "да" else "нет").append('\n')
            append("метка: ").append(kv["LABEL"] ?: "?").append(", selinux: ").append(kv["SELINUX"] ?: "?")
            if (kv["NS_SU"] != null && kv["NS_SU"] == kv["NS_INIT"]) append("\nsu работает в общем пространстве имён")
            if (extra.isNotEmpty()) append("\nошибки: ").append(extra.joinToString(" | ").take(300))
        }
        lastOk = ok && visible
        return lastOk to head + "\n" + detail
    }

    /** Применить (или проверить) живой hosts. force — игнорировать «ничего не менялось». */
    fun syncAsync(ctx: Context, force: Boolean = false, onDone: (String) -> Unit = {}) {
        if (!enabled(ctx) && !Ads.hostsOn(ctx)) return
        val app = ctx.applicationContext
        ex.execute {
            try {
                val h = block(app, false).hashCode() * 31 + Ads.stamp(app).hashCode()
                if (!force && h == lastHash && lastOk) { onDone(lastMessage); return@execute }
                val (ok, msg) = run(app, false)
                if (ok) lastHash = h
                lastMessage = msg
                try { mobile.Mobile.logLine("🧷 " + msg.replace("\n", " | ")) } catch (_: Throwable) {}
                onDone(msg)
            } catch (t: Throwable) { lastMessage = "Живой hosts: ${t.message}"; onDone(lastMessage) }
        }
    }

    /** Убрать из hosts всё старое от Гидры (в т.ч. блок «Только домены ИИ»), независимо от переключателя; остаётся чистый hosts. */
    fun cleanNow(ctx: Context, onDone: (String) -> Unit = {}) {
        val app = ctx.applicationContext
        ex.execute {
            try {
                val (_, msg) = run(app, true)
                try { mobile.Mobile.logLine("🧹 " + msg.replace("\n", " | ")) } catch (_: Throwable) {}
                onDone(msg)
            } catch (t: Throwable) { onDone("hosts: ${t.message}") }
        }
    }

    fun removeAsync(onDone: (String) -> Unit = {}) {
        ex.execute {
            try {
                if (!RootHelper.hasRoot()) { onDone("нет root"); return@execute }
                val s = """
if command -v nsenter >/dev/null 2>&1; then NS="nsenter --mount=/proc/1/ns/mnt --"; else NS=""; fi
for i in 1 2 3; do C=§(§NS grep -cF hydra.hosts /proc/self/mountinfo 2>/dev/null); [ -z "§C" -o "§C" = "0" ] && break; §NS umount /system/etc/hosts; done
rm -f $F $F.tmp $B
echo REMOVED
""".trim().replace('§', '$')
                val (_, out) = RootHelper.su(listOf(s), timeoutMs = 15000)
                lastHash = 0; lastOk = false
                lastMessage = if (out.contains("REMOVED")) "Живой hosts выключен" else "Не удалось снять: " + out.trim().take(160)
                onDone(lastMessage)
            } catch (t: Throwable) { onDone("hosts: ${t.message}") }
        }
    }
}
