package app.hydra

import android.content.Context
import android.os.Build

/**
 * Патч 157: адреса голосовых серверов, молчащих через туннель, идут напрямую (Android 13+).
 * Такой сервер видит настоящий IP телефона — как и без VPN. Выключается удалением файла настроек «voice_direct».
 */
object VoiceDirect {
    private const val MAX = 24
    private fun sp(ctx: Context) = ctx.getSharedPreferences("voice_direct", Context.MODE_PRIVATE)

    fun list(ctx: Context): List<String> =
        (sp(ctx).getString("ips", "") ?: "").split(',').filter { it.isNotEmpty() }

    /** true, если появился новый адрес и туннель надо пересобрать. */
    fun learn(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 33) return false
        val dead = try { mobile.Mobile.deadVoiceIPs() } catch (_: Throwable) { "" }
        if (dead.isEmpty()) return false
        val have = list(ctx)
        val fresh = dead.split(',').filter { it.isNotEmpty() && it !in have }
        if (fresh.isEmpty()) return false
        sp(ctx).edit().putString("ips", (have + fresh).takeLast(MAX).joinToString(",")).apply()
        return true
    }
}
