package com.garickbox.igruxapsp.core

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream

data class BiosValidation(
    val canonicalName: String,
    val regionLabel: String,
    val md5: String,
    val sizeBytes: Long
)

data class BiosStatus(
    val hasRealBios: Boolean,
    val files: List<String>,
    val primaryName: String?,
    val preferHle: Boolean,
    val customBiosUrl: String,
    val lastAutoMessage: String?
) {
    fun shortLabel(): String = when {
        preferHle -> "BIOS: HLE (встроен)"
        hasRealBios -> "BIOS: ${primaryName ?: "Real"} ✓"
        else -> "BIOS: Авто (HLE встроен)"
    }
}

object BiosManager {

    private const val PREFS_NAME = "igruxa_psp_bios"
    private const val KEY_PREFER_HLE = "prefer_hle"
    private const val KEY_BIOS_URL = "custom_bios_url"
    private const val KEY_LAST_MSG = "last_auto_msg"

    private val KNOWN_MD5: Map<String, Pair<String, String>> = mapOf(
        "490f666e1afb15b7362b406ed1cea246" to ("scph5501.bin" to "NTSC-U (SCPH-5501)"),
        "8dd7d5296a650fac7319bce665a6a53c" to ("scph5500.bin" to "NTSC-J (SCPH-5500)"),
        "32736f17079d0b2b7024407c39bd3050" to ("scph5502.bin" to "PAL (SCPH-5502)"),
        "e56ec1b027e2fe8a49217d9678f7f6bb" to ("scph5502.bin" to "PAL (SCPH-5502B)"),
        "924e392ed05558ffdb115408c263dccf" to ("scph1001.bin" to "NTSC-U (SCPH-1001)"),
        "1e68c231d0896b7eadcad1d7d8e76129" to ("psxonpsp660.bin" to "PSP PSX BIOS 6.60"),
        "c53ca5908936d412331790f4426c6c33" to ("psxonpsp660.bin" to "PSP PSX BIOS 6.60"),
        "6e3735ff4c7dc899ee98981385f6f3d0" to ("scph101.bin" to "PSone (SCPH-101)"),
        "1e240415c9e03052b1f29a9f5bc9c907" to ("scph7001.bin" to "NTSC-U (SCPH-7001)")
    )

    private val STANDARD_BIOS_FILES = listOf(
        "scph5501.bin",
        "scph5500.bin",
        "scph5502.bin",
        "psxonpsp660.bin",
        "scph1001.bin",
        "scph7001.bin",
        "scph101.bin"
    )

    fun getSystemDir(context: Context): File =
        File(context.filesDir, "system").apply { mkdirs() }

    fun getPreferHle(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_PREFER_HLE, false)

    fun setPreferHle(context: Context, prefer: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_PREFER_HLE, prefer).apply()
    }

    fun getCustomBiosUrl(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_BIOS_URL, "") ?: ""

    fun setCustomBiosUrl(context: Context, url: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_BIOS_URL, url.trim()).apply()
    }

    private fun setLastMessage(context: Context, msg: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_LAST_MSG, msg).apply()
    }

    fun getStatus(context: Context): BiosStatus {
        val dir = getSystemDir(context)
        val found = dir.listFiles()
            ?.filter { it.isFile && (it.length() == 524288L || it.length() == 4194304L) }
            ?.map { it.name }
            ?.sortedBy {
                val idx = STANDARD_BIOS_FILES.indexOf(it.lowercase())
                if (idx >= 0) idx else 99
            }
            ?: emptyList()
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return BiosStatus(
            hasRealBios = found.isNotEmpty(),
            files = found,
            primaryName = found.firstOrNull(),
            preferHle = prefs.getBoolean(KEY_PREFER_HLE, false),
            customBiosUrl = prefs.getString(KEY_BIOS_URL, "") ?: "",
            lastAutoMessage = prefs.getString(KEY_LAST_MSG, null)
        )
    }

    fun ensureBiosReady(context: Context): BiosStatus {
        val sysDir = getSystemDir(context)
        sysDir.listFiles()?.filter { it.isFile }?.forEach { file ->
            if (file.name.lowercase() !in STANDARD_BIOS_FILES &&
                (file.length() == 524288L || file.length() == 4194304L)
            ) {
                val bytes = runCatching { file.readBytes() }.getOrNull()
                if (bytes != null) {
                    val v = inspectBiosBytes(bytes, file.name)
                    if (v != null) {
                        val target = File(sysDir, v.canonicalName)
                        if (!target.exists()) file.copyTo(target, overwrite = true)
                    }
                }
            }
        }

        if (listValidBiosFiles(sysDir).isEmpty()) {
            val scanDirs = buildList {
                @Suppress("DEPRECATION")
                runCatching { Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS) }
                    .getOrNull()?.let { add(it) }
                add(File("/sdcard/Download"))
                add(File("/sdcard/Downloads"))
                add(File("/sdcard/PS1"))
                add(File("/sdcard/PS1/bios"))
                context.getExternalFilesDir(null)?.let { add(it); add(File(it, "bios")) }
            }.distinctBy { it.absolutePath }

            var installedCount = 0
            for (dir in scanDirs) {
                if (!dir.exists() || !dir.isDirectory || !dir.canRead()) continue
                val candidates = dir.listFiles()?.filter {
                    it.isFile && (it.length() == 524288L || it.length() == 4194304L)
                }.orEmpty()
                for (cand in candidates) {
                    val bytes = runCatching { cand.readBytes() }.getOrNull() ?: continue
                    val validation = inspectBiosBytes(bytes, cand.name) ?: continue
                    File(sysDir, validation.canonicalName).writeBytes(bytes)
                    installedCount++
                }
                if (installedCount > 0) {
                    setLastMessage(context, "Авто-настройка: найден BIOS в ${dir.name}")
                    break
                }
            }
        }

        ensureRegionFallbacks(sysDir)
        return getStatus(context)
    }

    private fun listValidBiosFiles(sysDir: File): List<File> =
        sysDir.listFiles()?.filter {
            it.isFile && (it.length() == 524288L || it.length() == 4194304L)
        }.orEmpty()

    private fun ensureRegionFallbacks(sysDir: File) {
        val fiveTwelve = sysDir.listFiles()?.firstOrNull {
            it.isFile && it.length() == 524288L
        } ?: return

        val requiredAliases = listOf("scph5501.bin", "scph5500.bin", "scph5502.bin")
        val bytes by lazy { runCatching { fiveTwelve.readBytes() }.getOrNull() }
        for (alias in requiredAliases) {
            val f = File(sysDir, alias)
            if (!f.exists()) {
                val b = bytes ?: return
                if (looksLikePs1Bios(b)) {
                    runCatching { f.writeBytes(b) }
                }
            }
        }
    }

    fun inspectBiosBytes(bytes: ByteArray, fileNameHint: String = ""): BiosValidation? {
        val len = bytes.size.toLong()
        if (len != 524288L && len != 4194304L) return null
        if (!looksLikePs1Bios(bytes)) return null

        val md5 = md5Hex(bytes)
        val known = KNOWN_MD5[md5]
        if (known != null) {
            return BiosValidation(known.first, known.second, md5, len)
        }
        val lower = fileNameHint.lowercase()
        val guessedName = when {
            len == 4194304L -> "psxonpsp660.bin"
            "5500" in lower || "jp" in lower -> "scph5500.bin"
            "5502" in lower || "7502" in lower || "eu" in lower || "pal" in lower -> "scph5502.bin"
            "1001" in lower -> "scph1001.bin"
            else -> when (if (bytes.size > 0x7ff51) bytes[0x7ff51].toInt() else 0) {
                0x45 -> "scph5502.bin"
                0x4a -> "scph5500.bin"
                else -> "scph5501.bin"
            }
        }
        val regionLabel = when (guessedName) {
            "scph5500.bin" -> "NTSC-J"
            "scph5502.bin" -> "PAL"
            "psxonpsp660.bin" -> "PSP PSX 6.60"
            else -> "NTSC-U / Universal"
        }
        return BiosValidation(guessedName, regionLabel, md5, len)
    }

    private fun looksLikePs1Bios(bytes: ByteArray): Boolean {
        if (bytes.size < 0x200) return false
        val hasResetHeader = bytes[1] == 0x00.toByte() &&
            bytes[2] == 0x08.toByte() &&
            bytes[3] == 0x3C.toByte() &&
            bytes[4] == 0x3F.toByte()
        if (hasResetHeader) return true

        val slice = String(bytes, 0, minOf(bytes.size, 0x300), Charsets.ISO_8859_1)
        if ("PS compatible" in slice || "Sony Computer Entertainment" in slice || "CEX-" in slice) {
            return true
        }
        if (bytes.size == 4194304) {
            val pspHeader = String(bytes, 0, 64, Charsets.ISO_8859_1)
            return "SCE" in pspHeader || "PSX" in pspHeader || bytes.size == 4194304
        }
        return false
    }

    fun installBiosBytes(context: Context, bytes: ByteArray, fileNameHint: String): Result<BiosValidation> {
        val v = inspectBiosBytes(bytes, fileNameHint)
            ?: return Result.failure(IllegalArgumentException("Файл не похож на BIOS PS1 (нужен 512 КБ .bin или 4 МБ psxonpsp660.bin)"))
        val sysDir = getSystemDir(context)
        File(sysDir, v.canonicalName).writeBytes(bytes)
        ensureRegionFallbacks(sysDir)
        setPreferHle(context, false)
        setLastMessage(context, "Установлен ${v.canonicalName} (${v.regionLabel})")
        return Result.success(v)
    }

    fun importFromUri(context: Context, uri: Uri): Result<String> {
        val displayName = resolveDisplayName(context, uri) ?: "bios.bin"
        return runCatching {
            val raw = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: error("Не удалось прочитать файл BIOS")
            installFromBytesOrZip(context, raw, displayName)
        }
    }

    fun installFromFile(context: Context, file: File): Result<String> {
        return runCatching {
            installFromBytesOrZip(context, file.readBytes(), file.name)
        }
    }

    fun installFromBytesOrZip(context: Context, raw: ByteArray, nameHint: String): String {
        val lower = nameHint.lowercase()
        if (lower.endsWith(".zip") || (raw.size > 4 && raw[0] == 0x50.toByte() && raw[1] == 0x4B.toByte())) {
            val installed = mutableListOf<String>()
            ZipInputStream(raw.inputStream()).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (entry.isDirectory) continue
                    val entryName = File(entry.name).name
                    val entryBytes = zis.readBytes()
                    val res = installBiosBytes(context, entryBytes, entryName)
                    if (res.isSuccess) {
                        installed.add(res.getOrThrow().canonicalName)
                    }
                    zis.closeEntry()
                }
            }
            if (installed.isEmpty()) {
                error("В архиве $nameHint не найден валидный PS1 BIOS (.bin 512 КБ)")
            }
            return "Установлено из ZIP: ${installed.distinct().joinToString(", ")}"
        }
        val res = installBiosBytes(context, raw, nameHint).getOrThrow()
        return "Установлен BIOS: ${res.canonicalName} (${res.regionLabel})"
    }

    fun downloadBiosFromUrl(
        context: Context,
        rawUrl: String,
        onProgress: (Int) -> Unit = {}
    ): Result<String> {
        val cleanUrl = rawUrl.trim()
        if (!cleanUrl.startsWith("http://") && !cleanUrl.startsWith("https://")) {
            return Result.failure(IllegalArgumentException("Укажите http:// или https:// ссылку на .bin или .zip"))
        }
        return runCatching {
            val conn = (URL(cleanUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 15000
                readTimeout = 60000
                setRequestProperty("User-Agent", "IGRUXA_PSP-Android")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                error("HTTP $code при загрузке BIOS")
            }
            val total = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: conn.contentLength.toLong()
            val maxBytes = 16L * 1024L * 1024L
            if (total > maxBytes) error("Файл слишком большой для BIOS (>16 МБ)")
            val bytes = conn.inputStream.use { input -> readBounded(input, total, maxBytes, onProgress) }
            val nameHint = cleanUrl.substringAfterLast('/').substringBefore('?').ifBlank { "scph5501.bin" }
            setCustomBiosUrl(context, cleanUrl)
            installFromBytesOrZip(context, bytes, nameHint)
        }
    }

    fun getPrimaryBiosBytes(context: Context): Pair<String, ByteArray>? {
        val sysDir = getSystemDir(context)
        val primary = STANDARD_BIOS_FILES.firstNotNullOfOrNull { name ->
            File(sysDir, name).takeIf { it.exists() && it.isFile }
        } ?: sysDir.listFiles()?.firstOrNull {
            it.isFile && (it.length() == 524288L || it.length() == 4194304L)
        } ?: return null
        return primary.name to primary.readBytes()
    }

    fun clearCustomBios(context: Context) {
        getSystemDir(context).listFiles()?.forEach {
            if (it.isFile && (it.name.lowercase().endsWith(".bin") || it.name.lowercase().endsWith(".rom"))) {
                it.delete()
            }
        }
        setLastMessage(context, "Внешний BIOS очищен · работает встроенный HLE")
    }

    private fun readBounded(
        input: InputStream,
        total: Long,
        maxBytes: Long,
        onProgress: (Int) -> Unit
    ): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16384)
        var readTotal = 0L
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            readTotal += n
            if (readTotal > maxBytes) error("Файл превышает 16 МБ")
            out.write(buf, 0, n)
            if (total > 0) {
                onProgress(((readTotal * 100) / total).toInt().coerceIn(0, 100))
            }
        }
        return out.toByteArray()
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String? {
        if (uri.scheme == "file") return uri.lastPathSegment
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) return c.getString(0)
        }
        return uri.lastPathSegment
    }

    private fun md5Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("MD5").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}
