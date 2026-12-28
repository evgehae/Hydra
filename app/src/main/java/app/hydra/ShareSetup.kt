package app.hydra

import android.content.Context
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Патч 145: «что работает у меня» по QR. Только адреса и способы подключения — без ключей и аккаунтов. */
object ShareSetup {
    private const val PREFIX = "HYDRA1:"
    private val ID = Regex("^(wg|h2|h3)/[0-9a-fA-F.:]+(/[a-z0-9+]+)?$")

    fun payload(): String? {
        return try {
            val all = JSONObject(Priors.export())
            val out = JSONObject()
            var left = 24
            for (net in all.keys()) {
                if (net.endsWith("#tg") || left <= 0) continue
                val seeds = all.optJSONObject(net)?.optJSONArray("seeds") ?: continue
                val pick = JSONArray()
                for (i in 0 until minOf(seeds.length(), 4, left)) pick.put(seeds.optString(i))
                if (pick.length() > 0) out.put(net, pick)
                left -= pick.length()
            }
            if (out.length() == 0) null else PREFIX + out.toString()
        } catch (t: Throwable) {
            null
        }
    }

    /** Возвращает, сколько способов подключения принято. */
    fun accept(ctx: Context, text: String): Int {
        if (!text.startsWith(PREFIX) || text.length > 4000) return 0
        return try {
            val o = JSONObject(text.removePrefix(PREFIX))
            val saved = JSONObject()
            var n = 0
            for (net in o.keys()) {
                val a = o.optJSONArray(net) ?: continue
                val good = JSONArray()
                for (i in 0 until a.length()) {
                    val s = a.optString(i)
                    if (ID.matches(s)) { good.put(s); n++ }
                }
                if (good.length() > 0) saved.put(net, good)
            }
            if (n > 0) {
                File(ctx.filesDir, "shared.json").writeText(saved.toString())
                Priors.load(ctx)
            }
            n
        } catch (t: Throwable) {
            0
        }
    }

    /** Добавляет полученное от друга к общей базе: своя суточная загрузка это не затирает. */
    fun merge(ctx: Context, base: String): String = try {
        val f = File(ctx.filesDir, "shared.json")
        if (!f.exists()) base
        else {
            val all = JSONObject(base)
            val extra = JSONObject(f.readText())
            for (net in extra.keys()) {
                val entry = all.optJSONObject(net) ?: JSONObject().also { all.put(net, it) }
                val old = entry.optJSONArray("seeds") ?: JSONArray()
                val merged = LinkedHashSet<String>()
                val add = extra.getJSONArray(net)
                for (i in 0 until add.length()) merged.add(add.getString(i))
                for (i in 0 until old.length()) merged.add(old.getString(i))
                entry.put("seeds", JSONArray(merged.toList()))
            }
            all.toString()
        }
    } catch (t: Throwable) {
        base
    }

    fun qr(text: String, side: Int = 600): Bitmap {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, side, side)
        val px = IntArray(side * side) { i -> if (m.get(i % side, i / side)) -0x1000000 else -1 }
        return Bitmap.createBitmap(px, side, side, Bitmap.Config.ARGB_8888)
    }
}

@Composable
fun ShareDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var note by remember { mutableStateOf("") }
    val image = remember { ShareSetup.payload()?.let { try { ShareSetup.qr(it) } catch (t: Throwable) { null } } }
    val scan = rememberLauncherForActivityResult(ScanContract()) { result ->
        val text = result.contents
        if (text != null) {
            val n = ShareSetup.accept(ctx, text)
            note = if (n > 0) "Принято способов подключения: $n. Переподключись." else "Это не QR от Гидры."
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Поделиться настройкой") },
        text = {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                if (image != null) Image(image.asImageBitmap(), contentDescription = "QR", modifier = Modifier.size(240.dp))
                else Text("Пока нечем делиться: подключись и поработай несколько минут.")
                Text(note.ifEmpty { "Друг открывает этот же пункт и жмёт «Сканировать». Ключи и аккаунт не передаются." })
            }
        },
        confirmButton = {
            TextButton(onClick = { scan.launch(ScanOptions().setBeepEnabled(false).setOrientationLocked(false)) }) { Text("Сканировать") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Закрыть") } },
    )
}
