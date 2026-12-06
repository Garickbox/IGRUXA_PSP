package com.garickbox.igruxapsp.rom

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.garickbox.igruxapsp.core.BiosManager
import com.garickbox.igruxapsp.core.ConsoleSystem
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class RomEntry(
    val id: String,
    val title: String,
    val system: ConsoleSystem,
    val filePath: String,
    val dirPath: String,
    val discCount: Int,
    val sizeBytes: Long,
    val addedAt: Long
) {
    fun fileExists(): Boolean = File(filePath).exists()

    fun formattedSize(): String {
        val mb = sizeBytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) {
            "%.2f ГБ".format(mb / 1024.0)
        } else {
            "%.1f МБ".format(mb.coerceAtLeast(0.1))
        }
    }
}

class RomRepository(private val context: Context) {

    private val romsRoot = File(context.filesDir, "roms").apply { mkdirs() }
    private val systemDir = BiosManager.getSystemDir(context)
    private val savesDir = File(context.filesDir, "saves").apply { mkdirs() }
    private val statesDir = File(context.filesDir, "states").apply { mkdirs() }
    private val indexFile = File(context.filesDir, "roms_index.json")

    fun getSystemDirectory(): File = systemDir
    fun getSavesDirectory(): File = savesDir
    fun getSramFile(romId: String): File = File(savesDir, "$romId.srm")
    fun getStateFile(romId: String, slot: Int): File = File(statesDir, "${romId}_slot$slot.state")

    @Synchronized
    fun listRoms(): List<RomEntry> {
        if (!indexFile.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(indexFile.readText())
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val fp = o.optString("filePath")
                    if (fp.isNotBlank() && File(fp).exists()) {
                        add(
                            RomEntry(
                                id = o.getString("id"),
                                title = o.getString("title"),
                                system = ConsoleSystem.fromId(o.optString("system")),
                                filePath = fp,
                                dirPath = o.optString("dirPath", File(fp).parent ?: ""),
                                discCount = o.optInt("discCount", 1).coerceAtLeast(1),
                                sizeBytes = o.optLong("sizeBytes", 0L),
                                addedAt = o.optLong("addedAt", System.currentTimeMillis())
                            )
                        )
                    }
                }
            }.sortedByDescending { it.addedAt }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    private fun saveIndex(entries: List<RomEntry>) {
        val arr = JSONArray()
        for (e in entries) {
            arr.put(
                JSONObject().apply {
                    put("id", e.id)
                    put("title", e.title)
                    put("system", e.system.id)
                    put("filePath", e.filePath)
                    put("dirPath", e.dirPath)
                    put("discCount", e.discCount)
                    put("sizeBytes", e.sizeBytes)
                    put("addedAt", e.addedAt)
                }
            )
        }
        indexFile.writeText(arr.toString(2))
    }

    fun importFromUris(uris: List<Uri>, customTitle: String? = null): Result<RomEntry> {
        if (uris.isEmpty()) {
            return Result.failure(IllegalArgumentException("Не выбраны файлы"))
        }
        if (uris.size == 1) {
            return importSingleUri(uris.first(), customTitle)
        }
        return runCatching {
            val id = UUID.randomUUID().toString().take(8)
            val gameDir = File(romsRoot, id).apply { mkdirs() }
            try {
                for (uri in uris) {
                    val name = sanitizeFileName(resolveDisplayName(uri) ?: "disc_${System.currentTimeMillis()}.bin")
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        if (name.lowercase().endsWith(".zip")) {
                            extractZipInto(input, gameDir)
                        } else {
                            FileOutputStream(File(gameDir, name)).use { out ->
                                input.copyTo(out, 65536)
                            }
                        }
                    } ?: error("Не удалось открыть $name")
                }
                finalizeGameDirectory(id, gameDir, customTitle)
            } catch (t: Throwable) {
                gameDir.deleteRecursively()
                throw t
            }
        }
    }

    private fun importSingleUri(uri: Uri, customTitle: String?): Result<RomEntry> {
        return runCatching {
            val displayName = sanitizeFileName(resolveDisplayName(uri) ?: "game.chd")
            val id = UUID.randomUUID().toString().take(8)
            val gameDir = File(romsRoot, id).apply { mkdirs() }
            try {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    if (displayName.lowercase().endsWith(".zip")) {
                        extractZipInto(input, gameDir)
                    } else {
                        FileOutputStream(File(gameDir, displayName)).use { out ->
                            input.copyTo(out, 65536)
                        }
                    }
                } ?: error("Не удалось прочитать файл")
                finalizeGameDirectory(id, gameDir, customTitle ?: cleanTitle(displayName))
            } catch (t: Throwable) {
                gameDir.deleteRecursively()
                throw t
            }
        }
    }

    fun importLocalFile(sourceFile: File, originalName: String, customTitle: String? = null): Result<RomEntry> {
        return runCatching {
            val safeName = sanitizeFileName(originalName)
            val id = UUID.randomUUID().toString().take(8)
            val gameDir = File(romsRoot, id).apply { mkdirs() }
            try {
                if (safeName.lowercase().endsWith(".zip")) {
                    sourceFile.inputStream().use { extractZipInto(it, gameDir) }
                } else {
                    sourceFile.copyTo(File(gameDir, safeName), overwrite = true)
                }
                finalizeGameDirectory(id, gameDir, customTitle ?: cleanTitle(safeName))
            } catch (t: Throwable) {
                gameDir.deleteRecursively()
                throw t
            }
        }
    }

    private fun extractZipInto(input: java.io.InputStream, destDir: File) {
        val canonicalRoot = destDir.canonicalPath
        ZipInputStream(input).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.isDirectory) {
                    zis.closeEntry()
                    continue
                }
                val fileName = sanitizeFileName(File(entry.name).name)
                if (fileName.isBlank()) {
                    zis.closeEntry()
                    continue
                }
                val outFile = File(destDir, fileName)
                if (!outFile.canonicalPath.startsWith(canonicalRoot)) {
                    zis.closeEntry()
                    continue
                }
                FileOutputStream(outFile).use { out ->
                    zis.copyTo(out, 65536)
                }
                val lower = outFile.name.lowercase()
                if ((lower.endsWith(".bin") || lower.endsWith(".rom")) &&
                    (outFile.length() == 524288L || outFile.length() == 4194304L)
                ) {
                    val bytes = runCatching { outFile.readBytes() }.getOrNull()
                    if (bytes != null && BiosManager.inspectBiosBytes(bytes, outFile.name) != null) {
                        BiosManager.installBiosBytes(context, bytes, outFile.name)
                        outFile.delete()
                    }
                }
                zis.closeEntry()
            }
        }
    }

    private fun finalizeGameDirectory(id: String, gameDir: File, titleHint: String?): RomEntry {
        val files = gameDir.listFiles()?.filter { it.isFile }.orEmpty()
        if (files.isEmpty()) error("Внутри пусто — нет файлов PS1")

        if (files.size == 1) {
            val f = files.first()
            if (f.length() == 524288L || f.length() == 4194304L) {
                val bytes = runCatching { f.readBytes() }.getOrNull()
                if (bytes != null && BiosManager.inspectBiosBytes(bytes, f.name) != null) {
                    BiosManager.installBiosBytes(context, bytes, f.name)
                    error("Это файл PS1 BIOS — он автоматически установлен в System/BIOS!")
                }
            }
        }

        val cueFiles = files.filter { it.extension.equals("cue", ignoreCase = true) }.sortedBy { it.name }
        val existingCcdFiles = files.filter { it.extension.equals("ccd", ignoreCase = true) }.sortedBy { it.name }
        for (cue in cueFiles) {
            repairCueSheet(cue, files)
        }

        if (cueFiles.isEmpty() && existingCcdFiles.isEmpty()) {
            val bareImages = files.filter {
                (it.extension.equals("bin", ignoreCase = true) || it.extension.equals("img", ignoreCase = true)) &&
                    it.length() > 1024L * 1024L
            }.sortedBy { it.name }
            for (img in bareImages) {
                val generatedCue = File(gameDir, "${img.nameWithoutExtension}.cue")
                if (!generatedCue.exists()) {
                    generatedCue.writeText(
                        "FILE \"${img.name}\" BINARY\n  TRACK 01 MODE2/2352\n    INDEX 01 00:00:00\n"
                    )
                }
            }
        }

        val updatedFiles = gameDir.listFiles()?.filter { it.isFile }.orEmpty()
        val m3uExisting = updatedFiles.firstOrNull { it.extension.equals("m3u", ignoreCase = true) }

        val chdFiles = updatedFiles.filter { it.extension.equals("chd", ignoreCase = true) }.sortedBy { it.name }
        val pbpFiles = updatedFiles.filter { it.extension.equals("pbp", ignoreCase = true) }.sortedBy { it.name }
        val allCues = updatedFiles.filter { it.extension.equals("cue", ignoreCase = true) }.sortedBy { it.name }
        val ccdFiles = updatedFiles.filter { it.extension.equals("ccd", ignoreCase = true) }.sortedBy { it.name }
        val isoFiles = updatedFiles.filter { it.extension.equals("iso", ignoreCase = true) }.sortedBy { it.name }
        val exeFiles = updatedFiles.filter { it.extension.equals("exe", ignoreCase = true) }.sortedBy { it.name }

        val discCandidates = when {
            chdFiles.isNotEmpty() -> chdFiles
            allCues.isNotEmpty() -> allCues
            pbpFiles.isNotEmpty() -> pbpFiles
            ccdFiles.isNotEmpty() -> ccdFiles
            isoFiles.isNotEmpty() -> isoFiles
            else -> updatedFiles.filter { ConsoleSystem.detectByExtension(it.name) != null }
        }

        if (discCandidates.isEmpty() && m3uExisting == null && exeFiles.isEmpty()) {
            error("Не найдены поддерживаемые файлы PS1 (.chd, .pbp, .cue, .bin, .iso, .m3u)")
        }

        val bootFile: File
        val discCount: Int
        if (m3uExisting != null) {
            bootFile = m3uExisting
            discCount = m3uExisting.readLines().count { it.trim().isNotEmpty() && !it.trim().startsWith("#") }.coerceAtLeast(1)
        } else if (discCandidates.size > 1) {
            val autoM3u = File(gameDir, "playlist.m3u")
            autoM3u.writeText(discCandidates.joinToString("\n") { it.name } + "\n")
            bootFile = autoM3u
            discCount = discCandidates.size
        } else {
            bootFile = discCandidates.firstOrNull() ?: exeFiles.first()
            discCount = 1
        }

        val totalSize = updatedFiles.sumOf { it.length() }
        val finalTitle = (titleHint?.takeIf { it.isNotBlank() } ?: cleanTitle(bootFile.name))
            .replace("playlist", "", ignoreCase = true)
            .trim()
            .ifBlank { cleanTitle(discCandidates.firstOrNull()?.name ?: bootFile.name) }

        val entry = RomEntry(
            id = id,
            title = finalTitle,
            system = ConsoleSystem.PS1,
            filePath = bootFile.absolutePath,
            dirPath = gameDir.absolutePath,
            discCount = discCount,
            sizeBytes = totalSize,
            addedAt = System.currentTimeMillis()
        )
        val current = listRoms().toMutableList()
        current.add(0, entry)
        saveIndex(current)
        return entry
    }

    private fun repairCueSheet(cue: File, allFiles: List<File>) {
        val byLower = allFiles.associateBy { it.name.lowercase() }
        val lines = runCatching { cue.readLines() }.getOrNull() ?: return
        var changed = false
        val fixed = lines.map { line ->
            val m = Regex("^(\\s*FILE\\s+\")([^\"]+)(\".*)$", RegexOption.IGNORE_CASE).find(line)
            if (m != null) {
                val rawRef = m.groupValues[2]
                val baseName = rawRef.substringAfterLast('/').substringAfterLast('\\')
                val matched = byLower[baseName.lowercase()]
                if (matched != null && matched.name != rawRef) {
                    changed = true
                    "${m.groupValues[1]}${matched.name}${m.groupValues[3]}"
                } else {
                    line
                }
            } else {
                line
            }
        }
        if (changed) {
            cue.writeText(fixed.joinToString("\n") + "\n")
        }
    }

    fun prepareFileForTvStreaming(rom: RomEntry): Pair<File, Boolean> {
        val dir = File(rom.dirPath)
        val files = dir.listFiles()?.filter { it.isFile }.orEmpty()
        if (files.size <= 1) {
            return File(rom.filePath) to false
        }
        val tmpZip = File(context.cacheDir, "tv_send_${rom.id}.zip")
        ZipOutputStream(FileOutputStream(tmpZip)).use { zos ->
            for (f in files) {
                zos.putNextEntry(ZipEntry(f.name))
                f.inputStream().use { it.copyTo(zos, 65536) }
                zos.closeEntry()
            }
        }
        return tmpZip to true
    }

    fun deleteRom(romId: String) {
        val current = listRoms()
        val victim = current.firstOrNull { it.id == romId }
        if (victim != null) {
            val dir = File(victim.dirPath)
            if (dir.exists() && dir.canonicalPath.startsWith(romsRoot.canonicalPath)) {
                dir.deleteRecursively()
            } else {
                runCatching { File(victim.filePath).delete() }
            }
        }
        saveIndex(current.filterNot { it.id == romId })
    }

    private fun resolveDisplayName(uri: Uri): String? {
        if (uri.scheme == "file") return uri.lastPathSegment
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) return c.getString(0)
        }
        return uri.lastPathSegment
    }

    private fun sanitizeFileName(raw: String): String =
        raw.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifBlank { "game.chd" }

    companion object {
        fun cleanTitle(fileName: String): String {
            return fileName.substringBeforeLast('.')
                .replace('_', ' ')
                .replace(Regex("\\[(.*?)\\]"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
                .ifBlank { "PS1 Game" }
        }
    }
}
