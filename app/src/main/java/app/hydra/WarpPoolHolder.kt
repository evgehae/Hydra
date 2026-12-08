package app.hydra

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Доступ к пулу из VpnService и интерфейса. Патч 39: менеджер живёт на уровне процесса, а не в Activity,
 * поэтому пул (метрики, замена слотов, пополнение) работает и когда приложение закрыто.
 */
object WarpPoolHolder {
    @Volatile var manager: WarpPoolManager? = null

    /** Оставлено для совместимости: менеджер сам перезапускает службу через intent. */
    @Volatile var restartVpn: ((String) -> Unit)? = null

    private val lock = Any()

    fun get(ctx: Context): WarpPoolManager {
        manager?.let { return it }
        return synchronized(lock) {
            manager ?: run {
                val app = ctx.applicationContext
                val dir = app.filesDir.absolutePath
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val acc = AccountController(app, dir, scope) { systemDns(app) }
                WarpPoolManager(app, dir, scope, Prefs(app), acc).also { manager = it }
            }
        }
    }
}
