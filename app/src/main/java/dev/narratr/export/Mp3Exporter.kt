package dev.narratr.export

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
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
        val disposable = mutableListOf<Uri>()
        val pickerUri = (destination as? ExportDestination.WholeBook)?.takeIf { it.createdByPicker }?.uri
        var pickerOpened = false
        fun isEmpty(uri: Uri): Boolean = try {
            resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
                val size = it.getColumnIndex(OpenableColumns.SIZE)
                size >= 0 && it.moveToFirst() && !it.isNull(size) && it.getLong(size) == 0L
            } == true
        } catch (_: RuntimeException) {
            false
        }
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
                    if (destination is ExportDestination.Sections) disposable += uri
                    uris.add(uri)
                    exportContext.ensureActive()
                    val removePartial = uri == pickerUri && isEmpty(uri)
                    val descriptor = resolver.openFileDescriptor(uri, "wt")
                        ?: throw IOException("Could not open the selected export destination.")
                    if (uri == pickerUri) {
                        pickerOpened = true
                        if (removePartial) disposable += uri
                    }
                    ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output ->
                        try {
                            file.inputStream().use { input ->
                                while (true) {
                                    exportContext.ensureActive()
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    output.write(buffer, 0, count)
                                }
                            }
                        } catch (failure: Exception) {
                            // Providers using a reliable pipe can abandon the incomplete replacement.
                            runCatching { descriptor.closeWithError("MP3 export interrupted") }
                            throw failure
                        }
                    }
                }
                uris.toList()
            }
        } catch (error: Exception) {
            withContext(NonCancellable + Dispatchers.IO) {
                // Rendering may have failed before the picker-created document was ever opened.
                if (!pickerOpened && pickerUri != null && isEmpty(pickerUri)) disposable += pickerUri
                var deletionFailed = false
                for (uri in disposable.asReversed()) {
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
