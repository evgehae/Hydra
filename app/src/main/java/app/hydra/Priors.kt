package app.hydra

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Общая база опыта («priors»): что работает у разных операторов и в Wi-Fi.
 * Зашита в сборку (assets/priors.json), поверх неё раз в сутки подтягивается свежий priors.json из репозитория Гидры.
 * Новый пользователь с Билайном/МТС получает уже готовые подсказки с первого запуска; личный опыт сети всегда важнее.
 */
object Priors {

    fun load(ctx: Context) {
        try {
            val f = File(ctx.filesDir, "priors.json")
            val text = if (f.exists() && f.length() > 10) f.readText()
            else ctx.assets.open("priors.json").bufferedReader().readText()
            if (text.isNotBlank()) mobile.Mobile.setPriors(ShareSetup.merge(ctx, text))
        } catch (_: Throwable) {}
    }

    /** Раз в сутки: скачать свежий priors.json. Возвращает текст-итог или пусто, если рано. */
    fun maybeSync(ctx: Context, force: Boolean = false): String {
        val now = System.currentTimeMillis()
        if (!force && now - Ext.long(ctx, "priors_ts") < 24 * 3600_000L) return ""
        return try {
            val body = Mirror.repoFile("priors.json", "/v1/priors") ?: return "priors: не скачались"
            if (body.length > 256 * 1024) return "priors: файл слишком большой"
            val o = JSONObject(body)
            if (o.length() == 0) return "priors: пусто"
            File(ctx.filesDir, "priors.json").writeText(body)
            Ext.setLong(ctx, "priors_ts", now)
            load(ctx)
            "priors обновлены: ${o.length()} сетей"
        } catch (e: Exception) { "priors: ${e.message}" }
    }

    /** Накопленный опыт этого телефона в формате priors.json — можно отправить автору, чтобы он попал в общую базу. */
    fun export(): String = try { mobile.Mobile.exportPriors() } catch (t: Throwable) { "{}" }
}
