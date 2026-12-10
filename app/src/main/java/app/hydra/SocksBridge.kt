package app.hydra

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Локальный SOCKS5 на 127.0.0.1 — «мост Telegram».
 *
 * Исходящие сокеты создаются через [Network.getSocketFactory] VPN-сети,
 * поэтому трафик идёт через туннель (Гидра сама исключена из VPN, обычный
 * Socket ушёл бы мимо). Без bindSocket(fd) — тот путь давал EPERM.
 *
 * Telegram: tg://socks?server=127.0.0.1&port=PORT
 */
object SocksBridge {
    private const val TAG = "SocksBridge"
    const val DEFAULT_PORT = 1449

    private val running = AtomicBoolean(false)
    private val active = AtomicInteger(0)
    @Volatile private var server: ServerSocket? = null
    @Volatile private var listenPort: Int = 0
    @Volatile private var lastErr: String = ""
    @Volatile private var lastOk: String = ""
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "hydra-socks").apply { isDaemon = true }
    }

    /** Кто отдаёт текущую VPN Network (из VpnService). null = ещё нет туннеля. */
    @Volatile var vpnNetwork: (() -> Network?)? = null

    fun port(): Int = listenPort
    fun isRunning(): Boolean = running.get()
    fun status(): String {
        if (!running.get()) return "выключен"
        val n = active.get()
        val p = listenPort
        var s = "SOCKS5 127.0.0.1:$p · соединений $n"
        if (lastOk.isNotEmpty()) s += " · $lastOk"
        if (lastErr.isNotEmpty() && n == 0) s += " · $lastErr"
        return s
    }

    fun start(ctx: Context, preferredPort: Int = DEFAULT_PORT): String {
        if (running.get() && server?.isClosed == false) {
            return ""
        }
        stop()
        val ports = listOf(preferredPort, 1449, 1450, 1080, 9050, 10808).distinct()
        var ss: ServerSocket? = null
        var used = 0
        var err: Exception? = null
        for (p in ports) {
            try {
                val s = ServerSocket()
                s.reuseAddress = true
                s.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), p))
                ss = s
                used = p
                break
            } catch (e: Exception) {
                err = e
            }
        }
        if (ss == null) {
            val msg = "порты заняты: ${err?.message}"
            lastErr = msg
            Log.e(TAG, msg)
            return msg
        }
        server = ss
        listenPort = used
        running.set(true)
        lastErr = ""
        lastOk = ""
        Log.i(TAG, "listen 127.0.0.1:$used")
        pool.execute {
            try {
                while (running.get()) {
                    val client = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    pool.execute { handle(client) }
                }
            } finally {
                try { ss.close() } catch (_: Exception) {}
            }
        }
        return ""
    }

    fun stop() {
        running.set(false)
        try { server?.close() } catch (_: Exception) {}
        server = null
        listenPort = 0
        active.set(0)
    }

    private fun handle(client: Socket) {
        active.incrementAndGet()
        var remote: Socket? = null
        try {
            client.soTimeout = 20000
            val inp = client.getInputStream()
            val out = client.getOutputStream()

            // SOCKS5 greeting
            val head = ByteArray(2)
            if (!readFully(inp, head) || head[0] != 0x05.toByte()) {
                return
            }
            val nMethods = head[1].toInt() and 0xff
            if (nMethods > 0) {
                val methods = ByteArray(nMethods)
                if (!readFully(inp, methods)) return
            }
            // no auth
            out.write(byteArrayOf(0x05, 0x00))
            out.flush()

            // request
            val req = ByteArray(4)
            if (!readFully(inp, req) || req[0] != 0x05.toByte()) return
            val cmd = req[1].toInt() and 0xff
            val atyp = req[3].toInt() and 0xff
            if (cmd != 0x01) { // only CONNECT
                reply(out, 0x07)
                return
            }
            val host: String
            val port: Int
            when (atyp) {
                0x01 -> { // IPv4
                    val addr = ByteArray(4)
                    if (!readFully(inp, addr)) return
                    host = InetAddress.getByAddress(addr).hostAddress ?: return
                    port = readPort(inp)
                }
                0x03 -> { // domain
                    val len = inp.read()
                    if (len <= 0) return
                    val name = ByteArray(len)
                    if (!readFully(inp, name)) return
                    host = String(name, Charsets.UTF_8)
                    port = readPort(inp)
                }
                0x04 -> { // IPv6
                    val addr = ByteArray(16)
                    if (!readFully(inp, addr)) return
                    host = InetAddress.getByAddress(addr).hostAddress ?: return
                    port = readPort(inp)
                }
                else -> {
                    reply(out, 0x08)
                    return
                }
            }
            if (port <= 0) {
                reply(out, 0x01)
                return
            }

            remote = dialThroughVpn(host, port)
            if (remote == null) {
                lastErr = "не открылся $host:$port"
                reply(out, 0x05) // connection refused
                return
            }
            lastOk = "$host:$port ✔"
            lastErr = ""
            reply(out, 0x00)
            client.soTimeout = 0
            remote.soTimeout = 0
            // pipe
            val r = remote
            pool.execute {
                try {
                    copy(r.getInputStream(), out)
                } catch (_: Exception) {
                } finally {
                    try { client.close() } catch (_: Exception) {}
                    try { r.close() } catch (_: Exception) {}
                }
            }
            copy(inp, r.getOutputStream())
        } catch (e: Exception) {
            lastErr = e.message ?: "ошибка"
            Log.w(TAG, "handle: ${e.message}")
        } finally {
            try { client.close() } catch (_: Exception) {}
            try { remote?.close() } catch (_: Exception) {}
            active.decrementAndGet()
        }
    }

    /** Сокет через VPN Network.socketFactory — трафик в туннель. */
    private fun dialThroughVpn(host: String, port: Int): Socket? {
        val net = try { vpnNetwork?.invoke() } catch (_: Exception) { null }
        return try {
            val s = if (net != null) {
                net.socketFactory.createSocket()
            } else {
                // туннеля ещё нет — обычный сокет (скорее всего DPI)
                Socket()
            }
            s.connect(InetSocketAddress(host, port), 12000)
            s.tcpNoDelay = true
            s
        } catch (e: Exception) {
            lastErr = "$host:$port ${e.message}"
            Log.w(TAG, "dial $host:$port viaVpn=${net != null}: ${e.message}")
            null
        }
    }

    private fun reply(out: OutputStream, rep: Int) {
        // VER REP RSV ATYP BND.ADDR BND.PORT — 0.0.0.0:0
        out.write(byteArrayOf(0x05, rep.toByte(), 0x00, 0x01, 0, 0, 0, 0, 0, 0))
        out.flush()
    }

    private fun readPort(inp: InputStream): Int {
        val b = ByteArray(2)
        if (!readFully(inp, b)) return -1
        return ((b[0].toInt() and 0xff) shl 8) or (b[1].toInt() and 0xff)
    }

    private fun readFully(inp: InputStream, buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = inp.read(buf, off, buf.size - off)
            if (n <= 0) return false
            off += n
        }
        return true
    }

    private fun copy(from: InputStream, to: OutputStream) {
        val buf = ByteArray(32 * 1024)
        try {
            while (true) {
                val n = from.read(buf)
                if (n < 0) break
                if (n > 0) {
                    to.write(buf, 0, n)
                    to.flush()
                }
            }
        } catch (_: IOException) {
        }
    }

    fun findVpnNetwork(cm: ConnectivityManager): Network? {
        for (n in cm.allNetworks) {
            val c = cm.getNetworkCapabilities(n) ?: continue
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return n
        }
        return null
    }
}
