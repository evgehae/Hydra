package app.hydra

import androidx.compose.animation.expandVertically
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.scaleIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.fadeIn
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.AnimatedContent
import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.delay
import androidx.core.content.ContextCompat
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import java.util.Locale

class MainActivity : ComponentActivity() {

    // Язык приложения: выбранный в настройках либо системный.
    override fun attachBaseContext(base: Context) {
        val lang = Prefs(base).lang
        if (lang == "system") {
            super.attachBaseContext(base)
            return
        }
        val cfg = Configuration(base.resources.configuration)
        cfg.setLocale(Locale(lang))
        super.attachBaseContext(base.createConfigurationContext(cfg))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.navigationBarColor = android.graphics.Color.BLACK
        window.statusBarColor = android.graphics.Color.BLACK
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightNavigationBars = false
            isAppearanceLightStatusBars = false
        }
        val prefs = Prefs(this)
        prefs.migrate()
        Look.load(this)
        setContent {
            HydraTheme {
                HydraBackground {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = Color.Transparent,
                        contentColor = MaterialTheme.colorScheme.onBackground
                    ) {
                        HydraApp(prefs) { recreate() }
                    }
                }
            }
        }
    }
}

enum class Dest { Home, Advanced, Dns, Routes, Apps, Diag, Errors, Journal, AiDns, SpecialWarp, Look }

@Composable
fun HydraApp(prefs: Prefs, onLanguageChanged: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val account = remember { AccountController(ctx.applicationContext, ctx.filesDir.absolutePath, scope) { systemDns(ctx) } }
    // Патч 39: пул — процессный синглтон (живёт и при закрытом приложении)
    val warpPool = remember { WarpPoolHolder.get(ctx.applicationContext) }
    // PATCH35: сервис пишет метрики в пул
    val vpn = remember { VpnController(ctx.applicationContext, scope) }
    androidx.compose.runtime.DisposableEffect(warpPool, vpn) {
        WarpPoolHolder.manager = warpPool
        WarpPoolHolder.restartVpn = { reason ->
            try { vpn.resetTunnel("soft", reason) } catch (_: Throwable) {
                try { vpn.resetTunnel("full", reason) } catch (_: Throwable) {}
            }
        }
        onDispose {
            WarpPoolHolder.restartVpn = null
        }
    }
    val stack = remember { mutableStateListOf(Dest.Home) }

    fun go(d: Dest) { stack.add(d) }
    fun back() { if (stack.size > 1) stack.removeAt(stack.lastIndex) }
    BackHandler(enabled = stack.size > 1) { back() }

    // разрешение на уведомления (Android 13+): постоянное уведомление держит VPN живым
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(Unit) {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        account.ensureAll()

        // Агрессивный запрос исключения из оптимизации батареи (Xiaomi/HyperOS и ТВ особенно).
        // Без этого VPN часто убивается в фоне.
        try {
            val pm = ctx.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
            // Спрашиваем до 3 раз, не чаще раза в 2 дня, пока исключение не выдано (Xiaomi часто закрывает окно с первого раза).
            val asks = Ext.long(ctx, "bat_asks")
            if (asks < 3 && System.currentTimeMillis() - Ext.long(ctx, "bat_last") > 2 * 24 * 3600_000L &&
                !pm.isIgnoringBatteryOptimizations(ctx.packageName) && !BatteryHelper.manual(ctx)) {
                Ext.setLong(ctx, "bat_asks", asks + 1)
                Ext.setLong(ctx, "bat_last", System.currentTimeMillis())
                prefs.batteryAsked = true
                try {
                    ctx.startActivity(
                        android.content.Intent(
                            android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            android.net.Uri.parse("package:" + ctx.packageName)
                        ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } catch (t: Throwable) {
                    try {
                        ctx.startActivity(
                            android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    } catch (t2: Throwable) { }
                }
            }
        } catch (t: Throwable) { }
    }
    // самовосстановление регистрации: если аккаунта нет, пробуем снова (то по Wi-Fi, то через мобильную сеть)
    LaunchedEffect(Unit) {
        while (true) {
            delay(5000)
            account.heal()
        }
    }

    Box(Modifier.fillMaxSize().statusBarsPadding()) {
        AnimatedContent(
            targetState = stack.last(),
            transitionSpec = {
                when (if (Look.animate) Look.transition else "none") {
                    "fade" -> fadeIn() togetherWith fadeOut()
                    "slide" -> (slideInHorizontally { it } + fadeIn()) togetherWith (slideOutHorizontally { -it / 2 } + fadeOut())
                    "zoom" -> (scaleIn(initialScale = 0.8f) + fadeIn()) togetherWith fadeOut()
                    "warp" -> (scaleIn(initialScale = 0.2f) + fadeIn()) togetherWith (scaleOut(targetScale = 2.5f) + fadeOut())
                    "boot" -> (expandVertically() + fadeIn()) togetherWith fadeOut()
                    else -> EnterTransition.None togetherWith ExitTransition.None
                }
            },
            label = "nav",
        ) { dest ->
            when (dest) {
                Dest.Home -> HomeScreen(prefs, account, vpn, warpPool, onAdvanced = { go(Dest.Advanced) }, onDiag = { go(Dest.Diag) }, onSpecialWarp = { go(Dest.SpecialWarp) }, onLook = { go(Dest.Look) }, onAiDns = { go(Dest.AiDns) })
                Dest.SpecialWarp -> SpecialWarpScreen(
                    prefs = prefs,
                    pool = warpPool,
                    vpn = vpn,
                    onBack = { back() },
                )
                Dest.Advanced -> AdvancedScreen(
                    prefs, account, vpn,
                    onBack = { back() },
                    onApps = { go(Dest.Apps) },
                    onRoutes = { go(Dest.Routes) },
                    onDns = { go(Dest.Dns) },
                    onAiDns = { go(Dest.AiDns) },
                    onResetAll = onLanguageChanged,
                    onLanguageChanged = onLanguageChanged,
                    onSpecialWarp = { go(Dest.SpecialWarp) },
                )
                Dest.Dns -> DnsScreen(prefs, vpn, onBack = { back() })
                Dest.Routes -> RoutesScreen(prefs, vpn, onBack = { back() })
                Dest.Apps -> SubPage(stringResource(R.string.conn_apps), onBack = { back() }, scroll = false) { AppsScreen(prefs) }
                Dest.Diag -> DiagnosticsScreen(
                    prefs, account, vpn, onBack = { back() },
                    onErrors = { go(Dest.Errors) }, onJournal = { go(Dest.Journal) }
                )
                Dest.Errors -> ErrorsScreen(onBack = { back() })
                Dest.Journal -> JournalScreen(onBack = { back() })
                Dest.AiDns -> AiDnsScreen(prefs, vpn, onBack = { back() })
                Dest.Look -> LookScreen(onBack = { back() })
            }
        }
    }
}
