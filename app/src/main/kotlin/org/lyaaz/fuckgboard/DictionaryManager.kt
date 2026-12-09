package org.lyaaz.fuckgboard

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class DictionaryFile(val name: String, val modifiedMillis: Long)
data class DictionarySnapshot(val directory: String, val files: List<DictionaryFile>)
data class DictionaryImportResult(val imported: Int, val failures: List<String>)
data class BaselineFileInfo(val name: String, val sizeBytes: Long, val sha256: String)
data class BaselinePackInfo(
    val language: String,
    val packDir: String,
    val modifiedMillis: Long,
    val files: Map<String, BaselineFileInfo>,
) {
    val hasRequiredCompileFiles: Boolean
        get() = DictionaryCommands.BASELINE_REQUIRED_FILES.all { it in files }

    val requiredSha256Map: Map<String, String>
        get() = DictionaryCommands.BASELINE_REQUIRED_FILES.mapNotNull { name ->
            files[name]?.let { name to it.sha256 }
        }.toMap()
}

data class BaselineInventory(
    val packsByLanguage: Map<String, BaselinePackInfo>,
    val languages: List<String>,
)

/** SAF streams stay in app cache until complete; only root commands touch Gboard's data. */
class DictionaryManager(
    context: Context,
    private val executor: DictionaryExecutor = DirectRootDictionaryExecutor(context),
) : Closeable {
    private val context = context.applicationContext

    suspend fun list(language: String): DictionarySnapshot = withContext(Dispatchers.IO) {
        val target = target(language)
        val lines = execute(DictionaryRequest(DictionaryAction.LIST, target, language))
        val files = lines.mapNotNull { line ->
            val separator = line.indexOf('\t')
            if (separator <= 0) throw error(R.string.dictionary_error_io)
            val name = line.substring(separator + 1)
            if (!DictionaryCommands.validName(name)) return@mapNotNull null
            val seconds = line.substring(0, separator).toLongOrNull()
                ?: throw error(R.string.dictionary_error_io)
            if (seconds !in Long.MIN_VALUE / 1000..Long.MAX_VALUE / 1000) {
                throw error(R.string.dictionary_error_io)
            }
            DictionaryFile(name, seconds * 1000)
        }.sortedBy { it.name }
        DictionarySnapshot("${target.dataDir}/files/fuckgboard/$language", files)
    }

    suspend fun import(language: String, uris: List<Uri>): DictionaryImportResult =
        withContext(Dispatchers.IO) {
            val target = target(language)
            var imported = 0
            val failures = ArrayList<String>()
            for (uri in uris) {
                var label = uri.toString()
                var staging: File? = null
                try {
                    val document = document(uri)
                    label = document.name
                    if (!DictionaryCommands.validName(document.name)) {
                        throw error(R.string.dictionary_error_name)
                    }
                    val stage = File.createTempFile("dictionary-", ".tmp", context.cacheDir)
                    staging = stage
                    val input = context.contentResolver.openInputStream(uri)
                        ?: throw error(R.string.dictionary_error_provider)
                    input.use { source ->
                        FileOutputStream(stage).use { destination ->
                            source.copyTo(destination)
                            destination.flush()
                            destination.fd.sync()
                        }
                    }
                    execute(DictionaryRequest(
                        DictionaryAction.IMPORT, target, language, document.name,
                        stage.absolutePath, document.modifiedMillis,
                    ))
                    imported++
                } catch (exception: Exception) {
                    if (exception is CancellationException) throw exception
                    val reason = context.getString(R.string.dictionary_error_io)
                    val detail = exception.message?.let { "（$it）" }.orEmpty()
                    failures.add("$label：$reason$detail")
                } finally {
                    staging?.delete()
                }
            }
            DictionaryImportResult(imported, failures)
        }

    suspend fun delete(language: String, name: String): Unit = withContext(Dispatchers.IO) {
        if (!DictionaryCommands.validName(name)) throw error(R.string.dictionary_error_name)
        val target = target(language)
        execute(DictionaryRequest(DictionaryAction.DELETE, target, language, name))
        Unit
    }

    /** Atomically installs an already-staged local file (e.g. compiler output) into Gboard's overlay dir. */
    suspend fun importLocalFile(
        language: String,
        name: String,
        sourceFile: File,
        modifiedMillis: Long? = System.currentTimeMillis(),
    ): Unit = withContext(Dispatchers.IO) {
        if (!DictionaryCommands.validName(name)) throw error(R.string.dictionary_error_name)
        val target = target(language)
        val stage = File.createTempFile("dictionary-", ".tmp", context.cacheDir)
        try {
            sourceFile.inputStream().use { input ->
                FileOutputStream(stage).use { output ->
                    input.copyTo(output)
                    output.flush()
                    output.fd.sync()
                }
            }
            execute(DictionaryRequest(
                DictionaryAction.IMPORT,
                target,
                language,
                name,
                stage.absolutePath,
                modifiedMillis,
            ))
            Unit
        } finally {
            stage.delete()
        }
    }

    /** Scans Gboard's official superpacks/hmmdictionary packs without touching custom overlays. */
    suspend fun inspectBaselines(): BaselineInventory = withContext(Dispatchers.IO) {
        val target = target("zh_CN")
        val lines = execute(DictionaryRequest(DictionaryAction.INSPECT_BASELINES, target, "zh_CN"))
        val packs = LinkedHashMap<String, Long>()
        val filesByPack = LinkedHashMap<String, MutableMap<String, BaselineFileInfo>>()
        for (line in lines) {
            val parts = line.split('\t')
            when (parts.firstOrNull()) {
                "PACK" -> if (parts.size == 3) {
                    val pack = parts[1]
                    val seconds = parts[2].toLongOrNull() ?: continue
                    if (DictionaryCommands.validPackDir(pack)) {
                        packs[pack] = seconds * 1000L
                    }
                }
                "FILE" -> if (parts.size == 5) {
                    val pack = parts[1]
                    val name = parts[2]
                    val size = parts[3].toLongOrNull() ?: continue
                    val sha = parts[4].lowercase()
                    if (name in DictionaryCommands.BASELINE_ALLOWED_FILES && sha.length == 64) {
                        filesByPack.getOrPut(pack) { LinkedHashMap() }[name] =
                            BaselineFileInfo(name, size, sha)
                    }
                }
            }
        }
        val grouped = LinkedHashMap<String, MutableList<BaselinePackInfo>>()
        for ((packDir, mtime) in packs) {
            val lang = DictionaryCommands.languagePrefixOfPack(packDir) ?: continue
            val info = BaselinePackInfo(
                language = lang,
                packDir = packDir,
                modifiedMillis = mtime,
                files = filesByPack[packDir]?.toMap().orEmpty(),
            )
            grouped.getOrPut(lang) { ArrayList() }.add(info)
        }
        val selected = LinkedHashMap<String, BaselinePackInfo>()
        for ((lang, candidates) in grouped) {
            // Prefer complete packs, then newest modified timestamp, then highest pack name.
            val best = candidates.sortedWith(
                compareByDescending<BaselinePackInfo> { it.hasRequiredCompileFiles }
                    .thenByDescending { it.modifiedMillis }
                    .thenByDescending { it.packDir }
            ).first()
            selected[lang] = best
        }
        val languages = selected.keys.sortedWith(
            compareBy<String> { if (it == "zh_CN") 0 else 1 }.thenBy { it }
        )
        BaselineInventory(selected, languages)
    }

    /** Copies read-only official baseline files into destDir for offline compilation or lookup. */
    suspend fun stageBaselineFiles(
        pack: BaselinePackInfo,
        destDir: File,
        includeOptional: Boolean = true,
    ): Map<String, File> = withContext(Dispatchers.IO) {
        destDir.mkdirs()
        val target = target(pack.language)
        val requested = buildList {
            addAll(DictionaryCommands.BASELINE_REQUIRED_FILES)
            if (includeOptional) {
                DictionaryCommands.BASELINE_OPTIONAL_FILES.forEach { optional ->
                    if (optional in pack.files) add(optional)
                }
            }
        }
        val staged = LinkedHashMap<String, File>()
        for (fileName in requested) {
            val tmp = File.createTempFile("baseline-", ".tmp", context.cacheDir)
            try {
                execute(DictionaryRequest(
                    action = DictionaryAction.STAGE_BASELINE,
                    target = target,
                    language = pack.language,
                    name = "${pack.packDir}/$fileName",
                    source = tmp.absolutePath,
                ))
                val out = File(destDir, fileName)
                tmp.copyTo(out, overwrite = true)
                staged[fileName] = out
            } finally {
                tmp.delete()
            }
        }
        staged
    }

    /** Explicitly force-stops Gboard via Root/Shizuku when requested by the user. */
    suspend fun restartGboard(): Unit = withContext(Dispatchers.IO) {
        val target = target("zh_CN")
        execute(DictionaryRequest(DictionaryAction.RESTART_GBOARD, target, "zh_CN"))
        Unit
    }

    private data class Document(val name: String, val modifiedMillis: Long?)

    private fun target(language: String): DictionaryTarget {
        if (!DictionaryCommands.validLanguage(language)) throw error(R.string.dictionary_error_language)
        val application = try {
            @Suppress("DEPRECATION")
            context.packageManager.getApplicationInfo(GBOARD_PACKAGE, 0)
        } catch (exception: PackageManager.NameNotFoundException) {
            throw error(R.string.dictionary_error_gboard, exception)
        } catch (exception: SecurityException) {
            throw error(R.string.dictionary_error_gboard, exception)
        }
        val directory = application.dataDir
        if (directory.isNullOrEmpty() || !directory.startsWith('/') || directory.contains('\u0000') ||
            application.uid < 0) {
            throw error(R.string.dictionary_error_gboard)
        }
        return DictionaryTarget(directory.trimEnd('/'), application.uid)
    }

    private fun execute(request: DictionaryRequest): List<String> {
        val result = try {
            executor.execute(request)
        } catch (exception: Exception) {
            if (exception is CancellationException) throw exception
            if (exception is IOException) throw exception
            throw error(R.string.dictionary_error_io, exception)
        }
        if (result.code != 0) {
            val marker = result.err.firstOrNull { it.startsWith("FG_ERROR:") }?.substringAfter(':')
            val resource = when (marker) {
                "DIRECTORY" -> R.string.dictionary_error_directory
                "ACCESS" -> R.string.dictionary_error_access
                "LINK" -> R.string.dictionary_error_link
                "TARGET" -> R.string.dictionary_error_target
                "METADATA" -> R.string.dictionary_error_metadata
                "RESTORECON" -> R.string.dictionary_error_restorecon
                "COPY" -> R.string.dictionary_error_copy
                "RENAME" -> R.string.dictionary_error_rename
                else -> R.string.dictionary_error_io
            }
            val detail = if (resource == R.string.dictionary_error_io) {
                " (exit=${result.code})" + result.err.takeLast(3).joinToString("\n", prefix = "\n")
            } else ""
            throw IOException(context.getString(resource) + detail)
        }
        return result.out
    }

    /** Close on an IO thread: the owned shell or user-service may still be finishing a request. */
    override fun close() = executor.close()

    private fun document(uri: Uri): Document {
        val resolver = context.contentResolver
        fun query(withTime: Boolean): Document {
            val columns = if (withTime) {
                arrayOf(OpenableColumns.DISPLAY_NAME, DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            } else {
                arrayOf(OpenableColumns.DISPLAY_NAME)
            }
            return resolver.query(uri, columns, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) throw error(R.string.dictionary_error_provider)
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex < 0 || cursor.isNull(nameIndex)) throw error(R.string.dictionary_error_provider)
                val name = cursor.getString(nameIndex) ?: throw error(R.string.dictionary_error_provider)
                val timeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                val modified = if (timeIndex >= 0 && !cursor.isNull(timeIndex)) {
                    cursor.getLong(timeIndex).takeIf { it > 0 }
                } else null
                Document(name, modified)
            } ?: throw error(R.string.dictionary_error_provider)
        }
        return try {
            query(withTime = true)
        } catch (exception: Exception) {
            if (exception is CancellationException) throw exception
            // Some providers reject the optional column rather than returning null.
            try {
                query(withTime = false)
            } catch (fallback: Exception) {
                if (fallback is CancellationException) throw fallback
                throw error(R.string.dictionary_error_provider, fallback)
            }
        }
    }

    private fun error(resource: Int, cause: Throwable? = null): IOException =
        IOException(context.getString(resource), cause)

    private companion object {
        const val GBOARD_PACKAGE = "com.google.android.inputmethod.latin"
    }
}
