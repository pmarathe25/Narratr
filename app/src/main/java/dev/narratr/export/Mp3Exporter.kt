package dev.narratr.export

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

sealed interface ExportDestination {
    data class WholeBook(val uri: Uri, val createdByPicker: Boolean = false) : ExportDestination
    data class Sections(val treeUri: Uri) : ExportDestination
}

/** Splits a single mastered stream of 48 kHz mono PCM at edited section starts. */
class Mp3Exporter(context: Context) {
    private val appContext = context.applicationContext

    suspend fun export(
        destination: ExportDestination,
        totalFrames: Long,
        sections: List<ExportSection> = emptyList(),
        renderMastered: suspend (emit: (ShortArray, Int) -> Unit) -> Unit,
    ): List<Uri> {
        val resolver = appContext.contentResolver
        val uris = mutableListOf<Uri>()
        try {
            return withContext(Dispatchers.IO) {
                val exportContext = currentCoroutineContext()
                val buffer = ByteArray(64 * 1024)
                require(totalFrames > 0) { "Record narration before exporting." }
                val treeRoot = when (destination) {
                    is ExportDestination.WholeBook -> null
                    is ExportDestination.Sections -> DocumentsContract.buildDocumentUriUsingTree(
                        destination.treeUri,
                        DocumentsContract.getTreeDocumentId(destination.treeUri),
                    )
                }
                val ranges = if (treeRoot == null) listOf(Mp3Range(totalFrames, null)) else sectionMp3Ranges(totalFrames, sections)
                encodeMp3(appContext.cacheDir, totalFrames, ranges, renderMastered) { file, name ->
                    val uri = when (destination) {
                        is ExportDestination.WholeBook -> destination.uri
                        is ExportDestination.Sections -> DocumentsContract.createDocument(
                            resolver, checkNotNull(treeRoot), "audio/mpeg", checkNotNull(name),
                        ) ?: throw IOException("Could not create $name in the selected folder.")
                    }
                    uris.add(uri)
                    val output = resolver.openOutputStream(uri, "wt")
                        ?: throw IOException("Could not open the selected export destination.")
                    output.use {
                        file.inputStream().use { input ->
                            while (true) {
                                exportContext.ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                }
                uris.toList()
            }
        } catch (error: Exception) {
            withContext(NonCancellable + Dispatchers.IO) {
                val incomplete = when (destination) {
                    is ExportDestination.Sections -> uris.asReversed()
                    is ExportDestination.WholeBook -> if (destination.createdByPicker) listOf(destination.uri) else emptyList()
                }
                var deletionFailed = false
                for (uri in incomplete) {
                    try {
                        if (!DocumentsContract.deleteDocument(resolver, uri)) {
                            throw IOException("Could not remove an incomplete export.")
                        }
                    } catch (cleanupError: Exception) {
                        deletionFailed = true
                        error.addSuppressed(cleanupError)
                    }
                }
                if (deletionFailed) {
                    throw IOException("Export did not finish. Check the save location for incomplete MP3 files.", error)
                }
            }
            throw error
        }
    }
}
