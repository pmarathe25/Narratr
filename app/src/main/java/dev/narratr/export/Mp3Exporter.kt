package dev.narratr.export

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

sealed interface ExportDestination {
    data class WholeBook(val uri: Uri) : ExportDestination
    data class Sections(val treeUri: Uri) : ExportDestination
}

/** Splits a single mastered stream of 48 kHz mono PCM at edited section starts. */
class Mp3Exporter(context: Context, private val onSavingWholeBook: suspend () -> Unit = {}) {
    private val appContext = context.applicationContext

    suspend fun export(
        destination: ExportDestination,
        totalFrames: Long,
        sections: List<ExportSection> = emptyList(),
        renderMastered: suspend (emit: (ShortArray, Int) -> Unit) -> Unit,
    ): List<Uri> = withContext(Dispatchers.IO) {
        require(totalFrames > 0) { "Record narration before exporting." }
        val treeRoot = when (destination) {
            is ExportDestination.WholeBook -> null
            is ExportDestination.Sections -> DocumentsContract.buildDocumentUriUsingTree(
                destination.treeUri,
                DocumentsContract.getTreeDocumentId(destination.treeUri),
            )
        }
        val ranges = if (treeRoot == null) {
            listOf(Mp3Range(totalFrames, null))
        } else {
            sectionMp3Ranges(totalFrames, sections)
        }
        val resolver = appContext.contentResolver
        val uris = mutableListOf<Uri>()
        val exportContext = currentCoroutineContext()

        try {
            encodeMp3(appContext.cacheDir, totalFrames, ranges, renderMastered, beforeFinalPublish = {
                if (destination is ExportDestination.WholeBook) onSavingWholeBook()
            }) { file, name ->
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
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            // A SAF provider may expose the selected document as soon as it is opened.
                            // Finish copying a single MP3 once that write has started.
                            if (destination is ExportDestination.Sections) exportContext.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                        }
                    }
                }
            }
            uris.toList()
        } catch (error: Exception) {
            if (destination is ExportDestination.Sections) {
                for (uri in uris.asReversed()) {
                    try {
                        if (!DocumentsContract.deleteDocument(resolver, uri)) {
                            error.addSuppressed(IOException("Could not remove an incomplete export."))
                        }
                    } catch (cleanupError: Exception) {
                        error.addSuppressed(cleanupError)
                    }
                }
            }
            throw error
        }
    }
}
