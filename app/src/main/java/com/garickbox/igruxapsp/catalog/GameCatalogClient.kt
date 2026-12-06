package com.garickbox.igruxapsp.catalog

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class CatalogEntry(
    val id: String,
    val title: String,
    val category: String,
    val fileName: String,
    val downloadUrl: String,
    val sizeBytes: Long,
    val genre: String,
    val description: String
) {
    fun sizeLabel(): String {
        if (sizeBytes <= 0L) return "URL"
        val mb = sizeBytes / (1024.0 * 1024.0)
        return if (mb >= 1.0) "%.1f МБ".format(mb) else "${sizeBytes / 1024} КБ"
    }
}

data class CatalogLoadResult(
    val sourceLabel: String,
    val items: List<CatalogEntry>
)

object GameCatalogClient {

    private const val PREFS = "igruxa_psp_catalog"
    private const val KEY_REPO = "custom_repo"
    const val DEFAULT_REPO = "Garickbox/IGRUXA_PSP"

    private val SUPPORTED_EXTS = setOf("chd", "pbp", "zip", "iso", "img", "cue", "bin", "exe", "rom")

    fun getCustomRepo(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_REPO, DEFAULT_REPO)
            ?.ifBlank { DEFAULT_REPO }
            ?: DEFAULT_REPO

    fun setCustomRepo(context: Context, repoOrUrl: String) {
        val clean = normalizeInput(repoOrUrl).ifBlank { DEFAULT_REPO }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_REPO, clean).apply()
    }

    private fun normalizeInput(raw: String): String {
        val trimmed = raw.trim().removeSuffix("/")
        if (trimmed.startsWith("https://github.com/")) {
            val parts = trimmed.removePrefix("https://github.com/").split("/")
            if (parts.size >= 2) return "${parts[0]}/${parts[1]}"
        }
        return trimmed
    }

    fun loadCatalog(context: Context, overrideSource: String? = null): CatalogLoadResult {
        val source = normalizeInput(overrideSource ?: getCustomRepo(context))
        val items = mutableListOf<CatalogEntry>()
        var label = source

        if (source.startsWith("http://") || source.startsWith("https://")) {
            val jsonItems = runCatching { parseCatalogJson(fetchText(source)) }.getOrDefault(emptyList())
            items.addAll(jsonItems)
            label = source.substringAfter("://").substringBefore('/')
        } else if ('/' in source) {
            val jsonUrl = "https://raw.githubusercontent.com/$source/main/catalog/games.json"
            val jsonItems = runCatching { parseCatalogJson(fetchText(jsonUrl)) }.getOrDefault(emptyList())
            items.addAll(jsonItems)

            val releaseAssets = runCatching { fetchGitHubReleases(source) }.getOrDefault(emptyList())
            val seenUrls = items.map { it.downloadUrl }.toMutableSet()
            for (asset in releaseAssets) {
                if (seenUrls.add(asset.downloadUrl)) {
                    items.add(asset)
                }
            }
            label = "GitHub: $source"
        }

        if (items.isEmpty()) {
            runCatching {
                val localJson = context.assets.open("games.json").bufferedReader().use { it.readText() }
                items.addAll(parseCatalogJson(localJson))
            }
        }

        return CatalogLoadResult(label, items)
    }

    private fun fetchGitHubReleases(repo: String): List<CatalogEntry> {
        val apiUrl = "https://api.github.com/repos/$repo/releases"
        val body = fetchText(apiUrl)
        val releases = JSONArray(body)
        val out = mutableListOf<CatalogEntry>()
        for (i in 0 until releases.length()) {
            val rel = releases.getJSONObject(i)
            val tag = rel.optString("tag_name", "")
            val assets = rel.optJSONArray("assets") ?: continue
            for (j in 0 until assets.length()) {
                val a = assets.getJSONObject(j)
                val name = a.optString("name")
                val ext = name.substringAfterLast('.', "").lowercase()
                if (ext !in SUPPORTED_EXTS || name.endsWith(".apk", ignoreCase = true)) continue
                val url = a.optString("browser_download_url")
                if (url.isBlank()) continue
                val size = a.optLong("size", 0L)
                val lower = name.lowercase()
                val isBios = "scph" in lower || "bios" in lower || "psxonpsp" in lower || ext == "rom"
                out.add(
                    CatalogEntry(
                        id = "gh_${tag}_$name".replace(Regex("[^a-zA-Z0-9_]"), "_"),
                        title = name.substringBeforeLast('.').replace('_', ' '),
                        category = if (isBios) "bios" else "game",
                        fileName = name,
                        downloadUrl = url,
                        sizeBytes = size,
                        genre = if (isBios) "BIOS / System" else "Release ${tag.ifBlank { ext.uppercase() }}",
                        description = if (isBios) "Автоустановка BIOS в system/" else "PS1 образ ($ext) из GitHub Releases"
                    )
                )
            }
        }
        return out
    }

    private fun parseCatalogJson(raw: String): List<CatalogEntry> {
        val root = JSONObject(raw)
        val arr = root.optJSONArray("games") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val url = o.optString("url", o.optString("downloadUrl"))
                val title = o.optString("title")
                if (url.isBlank() || title.isBlank()) continue
                val fileName = o.optString("fileName", url.substringAfterLast('/').substringBefore('?'))
                add(
                    CatalogEntry(
                        id = o.optString("id", "cat_$i"),
                        title = title,
                        category = o.optString("category", "game"),
                        fileName = fileName.ifBlank { "game.chd" },
                        downloadUrl = url,
                        sizeBytes = o.optLong("sizeBytes", 0L),
                        genre = o.optString("genre", "PS1"),
                        description = o.optString("description", "")
                    )
                )
            }
        }
    }

    private fun fetchText(rawUrl: String): String {
        val conn = (URL(rawUrl).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 10000
            readTimeout = 15000
            setRequestProperty("User-Agent", "IGRUXA_PSP-Android")
            setRequestProperty("Accept", "application/json")
        }
        val code = conn.responseCode
        if (code !in 200..299) error("HTTP $code")
        return conn.inputStream.bufferedReader().use { it.readText() }
    }

    fun downloadFileToTemp(
        context: Context,
        rawUrl: String,
        suggestedName: String,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): Result<Pair<File, String>> {
        val url = rawUrl.trim()
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return Result.failure(IllegalArgumentException("Ссылка должна начинаться с http:// или https://"))
        }
        return runCatching {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 15000
                readTimeout = 60000
                setRequestProperty("User-Agent", "IGRUXA_PSP-Android")
            }
            val code = conn.responseCode
            if (code !in 200..299) error("HTTP $code при скачивании")

            val resolvedName = extractFileName(conn, url, suggestedName)
            val total = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: conn.contentLength.toLong()
            val tmpDir = File(context.cacheDir, "dl_tmp").apply { mkdirs() }
            val outFile = File(tmpDir, "dl_${System.currentTimeMillis()}_$resolvedName")

            conn.inputStream.use { input ->
                FileOutputStream(outFile).use { output ->
                    val buf = ByteArray(65536)
                    var readSoFar = 0L
                    var lastReport = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        readSoFar += n
                        val now = System.currentTimeMillis()
                        if (now - lastReport >= 120L) {
                            lastReport = now
                            onProgress(readSoFar, total)
                        }
                    }
                    onProgress(readSoFar, total)
                }
            }
            outFile to resolvedName
        }
    }

    private fun extractFileName(conn: HttpURLConnection, url: String, fallback: String): String {
        val disp = conn.getHeaderField("Content-Disposition") ?: ""
        val match = Regex("filename=\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(disp)
        val raw = match?.groupValues?.getOrNull(1)
            ?: url.substringAfterLast('/').substringBefore('?')
        return raw.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { fallback }
    }
}
