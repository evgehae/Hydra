package app.hydra

import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Патч 177: 4PDA лечится сама. Адрес прокси из пакета может принимать соединение и молчать,
 * поэтому каждые 3 минуты проверяем настоящим запросом и переключаемся на живой.
 */
object FourPda {
    private const val HOST = "appbk.4pda.to"
    private val spare = listOf("103.27.157.38", "143.20.64.55")

    @Volatile var good: String = ""
        private set
    @Volatile var note: String = "ещё не проверяли"
        private set
    @Volatile private var last: String = ""
    @Volatile private var watcher: Thread? = null

    private fun isOurs(name: String) =
        name == "4pda.to" || name.endsWith(".4pda.to") && name != "app.4pda.to" || name == "4pda.ru"

    /** Подменяет адреса 4PDA в списке для ядра на проверенный. */
    fun rewrite(text: String): String {
        val ip = good
        if (ip.isEmpty()) return text
        return text.lineSequence().joinToString("\n") { line ->
            val name = line.substringBefore('=')
            if (line.contains('=') && isOurs(name)) "$name=$ip" else line
        }
    }

    /** Проходит ли настоящий запрос через этот адрес (451 и тишина не считаются). */
    private fun works(ip: String): Boolean = try {
        Socket().use { plain ->
            plain.connect(InetSocketAddress(ip, 443), 4000)
            plain.soTimeout = 6000
            val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(plain, HOST, 443, true) as SSLSocket
            tls.sslParameters = tls.sslParameters.apply {
                serverNames = listOf(SNIHostName(HOST))
                endpointIdentificationAlgorithm = "HTTPS"
            }
            tls.startHandshake()
            tls.outputStream.write("GET / HTTP/1.1\r\nHost: $HOST\r\nConnection: close\r\n\r\n".toByteArray())
            tls.outputStream.flush()
            val status = tls.inputStream.bufferedReader().readLine().orEmpty()
            status.startsWith("HTTP/") && !status.contains(" 451")
        }
    } catch (_: Throwable) { false }

    private fun check(text: String) {
        val current = text.lineSequence().filter { it.startsWith("$HOST=") }
            .map { it.substringAfter('=').substringBefore(',') }.firstOrNull() ?: return
        val found = (listOf(good, current) + spare).filter { it.isNotEmpty() }.distinct().firstOrNull { works(it) }
        if (found == null) {
            note = "ни один прокси не отвечает"
            return
        }
        note = "рабочий прокси $found"
        if (found != good) {
            good = found
            try { mobile.Mobile.setDnsOverrides(rewrite(last)) } catch (_: Throwable) { }
        }
    }

    /** Вызывается при каждой передаче списка ядру; сам заводит проверку. */
    @Synchronized
    fun watch(text: String) {
        last = text
        if (watcher?.isAlive == true || !text.contains("$HOST=")) return
        watcher = Thread {
            try {
                while (last.contains("$HOST=")) {
                    check(last)
                    Thread.sleep(180_000L)
                }
            } catch (_: InterruptedException) { }
        }.also { it.isDaemon = true; it.start() }
    }
}
