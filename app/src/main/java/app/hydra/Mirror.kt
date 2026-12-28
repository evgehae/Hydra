package app.hydra

import java.net.HttpURLConnection
import java.net.URL

/**
 * Патч 144: запасные адреса для скачиваемого. Если GitHub не открывается или ограничил запросы,
 * берём тот же файл через зеркало jsDelivr, потом через свой сборщик.
 */
object Mirror {
    const val WORKER = "https://hydra-collect.evgehae-cff.workers.dev"

    /** Первый удачный ответ по списку адресов или null. */
    fun text(accept: String, vararg urls: String): String? {
        for (u in urls) {
            try {
                val c = (URL(u).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 12000
                    setRequestProperty("Accept", accept)
                    setRequestProperty("User-Agent", "Hydra-Mirror/1")
                }
                try {
                    if (c.responseCode in 200..299) {
                        val body = c.inputStream.bufferedReader().use { it.readText() }
                        if (body.isNotBlank()) return body
                    }
                } finally {
                    c.disconnect()
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    /** Файл из корня своего репозитория. */
    fun repoFile(path: String, workerRoute: String): String? = text(
        "application/vnd.github.raw+json",
        "https://api.github.com/repos/evgehae/Hydra/contents/$path",
        "https://cdn.jsdelivr.net/gh/evgehae/Hydra@main/$path",
        WORKER + workerRoute,
    )

    /** raw.githubusercontent.com/o/r/ветка/путь → тот же файл на jsDelivr. */
    fun jsdelivr(url: String): String? {
        val m = Regex("^https://raw\\.githubusercontent\\.com/([^/]+)/([^/]+)/([^/]+)/(.+)$").find(url) ?: return null
        val (owner, repo, branch, path) = m.destructured
        return "https://cdn.jsdelivr.net/gh/$owner/$repo@$branch/$path"
    }
}
