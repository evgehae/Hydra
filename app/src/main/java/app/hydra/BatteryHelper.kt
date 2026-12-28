package app.hydra

import android.content.Context
import android.os.Build
import android.os.PowerManager

/** Патч 144: исключение из экономии батареи на любых прошивках. */
object BatteryHelper {
    fun exempt(ctx: Context): Boolean = try {
        (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(ctx.packageName)
    } catch (t: Throwable) {
        false
    }

    /** Человек сам выставил «без ограничений» в окне производителя: системный список этого не показывает. */
    fun manual(ctx: Context): Boolean = Ext.bool(ctx, "bat_manual")

    fun ok(ctx: Context): Boolean = exempt(ctx) || manual(ctx)

    /** С root выдаём исключение сами, без окон. Блокирующий вызов — не из главного потока. */
    fun byRoot(ctx: Context): Boolean {
        if (!RootHelper.hasRoot()) return false
        val p = ctx.packageName
        RootHelper.su(listOf("dumpsys deviceidle whitelist +$p", "cmd appops set $p RUN_ANY_IN_BACKGROUND allow"))
        return exempt(ctx)
    }

    /** Что нажать в окне своей прошивки. */
    fun steps(): String {
        val m = (Build.MANUFACTURER + " " + Build.BRAND).lowercase()
        return when {
            "xiaomi" in m || "redmi" in m || "poco" in m -> "Выбери «Без ограничений» и включи «Автозапуск»."
            "huawei" in m || "honor" in m -> "Батарея → «Запуск приложений» → выключи автоуправление и включи все три пункта."
            "samsung" in m -> "Батарея → «Без ограничений»; убери приложение из «спящих»."
            "oppo" in m || "realme" in m || "oneplus" in m -> "Батарея → разреши фоновую работу и автозапуск."
            "vivo" in m || "iqoo" in m -> "Батарея → «Высокий расход в фоне» → разрешить; включи автозапуск."
            "tecno" in m || "infinix" in m || "itel" in m -> "Батарея → «Без ограничений»; включи автозапуск в диспетчере телефона."
            else -> "Найди пункт про батарею и разреши работу в фоне без ограничений. На телевизоре выключи очистку памяти в режиме ожидания."
        }
    }
}
