package dev.narratr.backup

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.app.Application
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.narratr.data.CleanupSettings
import dev.narratr.data.PcmChunk
import dev.narratr.data.ProjectRepository
import dev.narratr.data.TakeKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class DriveRecoveryTest {
    @Test
    fun interruptedUploadPreservesOldSnapshotAndResumesBeforeEditableRestore() = runBlocking<Unit> {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val preferencesKey = "drive-test-${UUID.randomUUID()}"
        val context = object : ContextWrapper(target) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                super.getSharedPreferences(if (name == "drive-backup") preferencesKey else name, mode)
        }
        val repository = ProjectRepository.open(target)
        val original = repository.createProject("Drive recovery fixture")
        val fake = FakeDrive()
        val store = DriveBackupStore(context, fake::connection) { "token" }
        val preferences = target.getSharedPreferences(preferencesKey, Context.MODE_PRIVATE)
        val legacy = DriveFolder(FakeDrive.FOLDER, "Legacy backups", "account", "narrator@example.test")
        preferences.edit().putString("folder", """{"id":"folder","name":"Legacy backups","account":"account","email":"narrator@example.test"}""").commit()
        assertEquals(legacy, store.selection())
        assertEquals(legacy, store.restoreSource())
        store.disableAutomatic()
        assertNull(store.selection())
        assertEquals(legacy, store.restoreSource())
        preferences.edit().clear().commit()
        val folder = store.choose(FakeDrive.FOLDER, "token")
        val firstBytes = ByteArray(4_096) { (it * 11).toByte() }
        val secondBytes = ByteArray(2 * FakeDrive.BLOCK) { (it * 7).toByte() }
        val directory = File(context.filesDir, "takes/test-${original.id}").apply { mkdirs() }
        suspend fun record(bytes: ByteArray, filename: String, kind: TakeKind = TakeKind.RECORDING): String {
            val take = UUID.randomUUID().toString()
            repository.beginTake(original.id, take, kind)
            File(directory, filename).writeBytes(bytes)
            repository.commitTake(original.id, take, listOf(
                PcmChunk("takes/${directory.name}/$filename", bytes.size.toLong() / 2),
            ), emptyList())
            return take
        }
        suspend fun interruptUpload(publisher: DriveBackupStore) {
            fake.interruptNextAudioBlock = true
            try {
                publisher.publish(folder, original.id, network = null) { _, _ -> }
                throw AssertionError("Audio upload should have been interrupted")
            } catch (expected: IOException) {
                assertEquals("Interrupted after Drive accepted a block", expected.message)
            }
        }
        record(firstBytes, "first.pcm")
        store.publish(folder, original.id, network = null) { _, _ -> }
        val oldBackup = store.list(folder).single()

        record(secondBytes, "second.pcm")
        repository.applyTempo(original.id, 0, 2_048, 0.8)
        val replacementBytes = ByteArray(3_000) { (it * 3).toByte() }
        val replacement = record(replacementBytes, "replacement.pcm", TakeKind.RETAKE)
        repository.applyRetake(original.id, 3_000, 5_000, replacement)
        repository.addSection(original.id, "Second chapter", 1_400)
        repository.addFlag(original.id, "Check this line", 5_200)
        repository.setListeningPosition(original.id, 6_001)
        repository.setCleanup(original.id, CleanupSettings(rumbleHz = 70.0, noiseReduction = 0.35))
        interruptUpload(store)
        assertEquals(listOf(oldBackup.id), store.list(folder).map { it.id })

        val restartedStore = DriveBackupStore(context, fake::connection) { "token" }
        assertEquals(folder, restartedStore.selection())
        restartedStore.publish(folder, original.id, network = null) { _, _ -> }
        val backups = restartedStore.list(folder)
        assertEquals(2, backups.size)
        assertTrue(backups.any { it.id == oldBackup.id })
        val newBackup = backups.single { it.id != oldBackup.id }
        assertEquals(listOf(0L, FakeDrive.BLOCK.toLong()), fake.largeFileUploadOffsets)
        assertEquals(1, fake.largeFileSessionCount)

        preferences.edit().clear().commit()
        val freshStore = DriveBackupStore(context, fake::connection) { "token" }
        // Picking a read-only folder from Restore grants no destination or upload consent.
        fake.originalWritable = false
        val sourceFolder = freshStore.choose(FakeDrive.FOLDER, "token", forRestore = true)
        assertNull(freshStore.selection())
        assertEquals(sourceFolder, freshStore.restoreSource())
        assertEquals(backups.map { it.id }, freshStore.list(sourceFolder).map { it.id })
        try {
            freshStore.publish(sourceFolder, original.id, network = null) { _, _ -> }
            throw AssertionError("Selecting a source must never enable uploads")
        } catch (_: DriveSelectionChanged) {
            assertNull(freshStore.selection())
        }

        val model = BackupsModel(target.applicationContext as Application, freshStore)
        val projectCount = repository.listProjects().size
        val reading = CompletableDeferred<Unit>()
        val resumeRead = CountDownLatch(1)
        fake.beforeDownload = {
            reading.complete(Unit)
            check(resumeRead.await(10, TimeUnit.SECONDS))
        }
        withTimeout(15_000) {
            withContext(Dispatchers.Main) { model.restore(newBackup) }
            try {
                reading.await()
                withContext(Dispatchers.Main) { model.cancelRestore() }
            } finally {
                resumeRead.countDown()
            }
            model.transfer.filterIsInstance<RestoreTransfer.Canceled>().first()
        }
        assertEquals(projectCount, repository.listProjects().size)
        fake.beforeDownload = null

        // A cancel initiated as Saving becomes visible must leave the committed copy visibly finished.
        withContext(Dispatchers.Main.immediate) {
            withTimeout(15_000) {
                val lateCancel = async(start = CoroutineStart.UNDISPATCHED) {
                    model.transfer.filterIsInstance<RestoreTransfer.Saving>().first()
                    model.cancelRestore()
                }
                model.restore(newBackup)
                val finished = model.transfer.filterIsInstance<RestoreTransfer.Finished>().first()
                lateCancel.await()
                assertTrue(repository.getProject(finished.projectId) != null)
            }
        }
        assertEquals(projectCount + 1, repository.listProjects().size)

        val progress = mutableListOf<Float>()
        val restoredId = freshStore.restore(sourceFolder, newBackup.id, onProgress = { progress += it })
        assertEquals(0f, progress.first(), 0f)
        assertEquals(1f, progress.last(), 0f)
        assertTrue(progress.zipWithNext().all { (previous, next) -> previous <= next })
        assertNull(freshStore.selection())
        val otherDestination = freshStore.choose(FakeDrive.OTHER_FOLDER, "token")
        assertEquals(otherDestination, freshStore.selection())
        assertEquals(sourceFolder, freshStore.restoreSource())
        assertTrue(freshStore.list(otherDestination).isEmpty())
        try {
            freshStore.choose(FakeDrive.FOLDER, "token")
            throw AssertionError("Automatic backups require a writable folder")
        } catch (_: DriveBackupDataException) {
            assertEquals(otherDestination, freshStore.selection())
        }
        fake.originalWritable = true
        val reselected = freshStore.choose(FakeDrive.FOLDER, "token")
        assertNotEquals(original.id, restoredId)
        val restored = checkNotNull(repository.getProject(restoredId))
        val source = checkNotNull(repository.getProject(original.id))
        assertEquals("${source.title} (restored)", restored.title)
        assertEquals(source.timeline, restored.timeline)
        assertEquals(source.undo, restored.undo)
        assertArrayEquals(firstBytes, File(context.filesDir, restored.takes[0].chunks.single().relativePath).readBytes())
        assertArrayEquals(secondBytes, File(context.filesDir, restored.takes[1].chunks.single().relativePath).readBytes())
        assertArrayEquals(replacementBytes, File(context.filesDir, restored.takes[2].chunks.single().relativePath).readBytes())
        val reset = repository.applyTempo(restoredId, 0, 2_560, 1.0)
        assertEquals(1.0, reset.timeline.spans.first().rate, 0.0)
        assertEquals(0.8, repository.getProject(original.id)!!.timeline.spans.first().rate, 0.0)
        val nextTake = UUID.randomUUID().toString()
        repository.beginTake(restoredId, nextTake, TakeKind.RECORDING)
        val nextChunkPath = restored.takes.first().chunks.first().relativePath.substringBeforeLast('/') + "/continued.pcm"
        File(context.filesDir, nextChunkPath).writeBytes(firstBytes)
        val continued = repository.commitTake(restoredId, nextTake, listOf(
            PcmChunk(nextChunkPath, firstBytes.size.toLong() / 2),
        ), emptyList())
        assertEquals(reset.durationFrames + firstBytes.size / 2, continued.durationFrames)
        assertEquals(nextTake, continued.timeline.spans.last().takeId)

        val cancelledTake = record(secondBytes, "cancelled.pcm", TakeKind.RETAKE)
        interruptUpload(freshStore)
        repository.discardTake(original.id, cancelledTake)
        assertTrue(File(directory, "cancelled.pcm").delete())
        repository.setCleanup(original.id, CleanupSettings(rumbleHz = 100.0, noiseReduction = 0.35))
        freshStore.publish(reselected, original.id, network = null) { _, _ -> }
        val afterDiscard = freshStore.list(reselected)
        assertEquals(3, afterDiscard.size)
        assertTrue(afterDiscard.any { it.id == oldBackup.id })
        assertTrue(afterDiscard.any { it.id == newBackup.id })
        record(secondBytes, "disconnect.pcm")
        val offsetsBeforeDisconnect = fake.largeFileUploadOffsets.size
        fake.afterLargeBlock = { preferences.edit().remove("folder").commit() }
        try {
            freshStore.publish(reselected, original.id, network = null) { _, _ -> }
            throw AssertionError("Disconnecting a destination must stop a multi-block upload")
        } catch (_: DriveSelectionChanged) {
            assertEquals(offsetsBeforeDisconnect + 1, fake.largeFileUploadOffsets.size)
            assertEquals(afterDiscard, freshStore.list(sourceFolder))
        }
        freshStore.disableAutomatic()
        assertNull(freshStore.selection())
        assertEquals(sourceFolder, freshStore.restoreSource())
        preferences.edit().clear().commit()
    }

    private class FakeDrive {
        private val files = linkedMapOf<String, Published>()
        private val sessions = mutableMapOf<String, Upload>()
        private var nextId = 1
        var originalWritable = true
        var beforeDownload: (() -> Unit)? = null
        var afterLargeBlock: (() -> Unit)? = null
        var interruptNextAudioBlock = false
        var largeFileSessionCount = 0
        val largeFileUploadOffsets = mutableListOf<Long>()

        fun connection(endpoint: URL): HttpURLConnection = object : HttpURLConnection(endpoint) {
            private val body = ByteArrayOutputStream()
            private val response by lazy { respond(url, requestMethod, getRequestProperty("Content-Range"), body.toByteArray()) }

            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy() = false
            override fun getOutputStream() = body
            override fun getInputStream() = response.bytes.inputStream()
            override fun getResponseCode() = response.code
            override fun getHeaderField(name: String?) = response.headers[name]
        }

        private fun respond(url: URL, method: String, range: String?, body: ByteArray): Response {
            val uri = Uri.parse(url.toString())
            if (uri.path == "/drive/v3/about") return json(JSONObject("""{"user":{"permissionId":"account","emailAddress":"narrator@example.test"}}"""))
            if (uri.path == "/drive/v3/files/generateIds") return json(JSONObject().put("ids", JSONArray().put("file-${nextId++}")))
            if (uri.path == "/drive/v3/files/$OTHER_FOLDER") return json(JSONObject().put("id", OTHER_FOLDER)
                .put("name", "Other backups").put("mimeType", DRIVE_FOLDER_MIME)
                .put("capabilities", JSONObject().put("canAddChildren", true)))
            if (uri.path == "/drive/v3/files/$FOLDER") return json(JSONObject().put("id", FOLDER)
                .put("name", "Fixture backups").put("mimeType", DRIVE_FOLDER_MIME)
                .put("capabilities", JSONObject().put("canAddChildren", originalWritable)))
            if (uri.path == "/drive/v3/files") {
                val query = uri.getQueryParameter("q").orEmpty()
                val parent = query.substringBefore("' in parents").removePrefix("'")
                val filters = Regex("key='([^']+)' and value='([^']+)'").findAll(query)
                    .map { it.groupValues[1] to it.groupValues[2] }.toList()
                val matches = files.values.filter { file ->
                    file.metadata.getJSONArray("parents").getString(0) == parent && filters.all { (key, value) ->
                        file.metadata.getJSONObject("appProperties").optString(key) == value
                    }
                }
                return json(JSONObject().put("files", JSONArray(matches.map { it.metadata })))
            }
            if (uri.path == "/upload/drive/v3/files" && method == "POST") {
                val metadata = JSONObject(body.decodeToString())
                val id = metadata.getString("id")
                if (files.containsKey(id)) return Response(409)
                val session = "session-$id"
                sessions[session] = Upload(metadata, ByteArrayOutputStream())
                return Response(200, headers = mapOf("Location" to "https://www.googleapis.com/upload/drive/v3/files?upload_id=$session"))
            }
            if (uri.path == "/upload/drive/v3/files" && method == "PUT") {
                val session = sessions[uri.getQueryParameter("upload_id")] ?: return Response(404)
                val id = session.metadata.getString("id")
                files[id]?.let { return json(it.metadata) }
                if (range?.startsWith("bytes */") == true) return partial(session)
                val parts = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)").matchEntire(range.orEmpty())!!.groupValues
                val offset = parts[1].toLong()
                val total = parts[3].toLong()
                assertEquals(session.bytes.size().toLong(), offset)
                if (total > BLOCK) {
                    largeFileUploadOffsets += offset
                    if (offset == 0L) largeFileSessionCount++
                    afterLargeBlock?.invoke()
                }
                session.bytes.write(body)
                if (interruptNextAudioBlock) {
                    interruptNextAudioBlock = false
                    throw IOException("Interrupted after Drive accepted a block")
                }
                if (session.bytes.size() < total) return partial(session)
                val bytes = session.bytes.toByteArray()
                val metadata = session.metadata.put("size", bytes.size.toString())
                    .put("sha256Checksum", sha256().digest(bytes).hexDigest())
                    .put("modifiedTime", "2026-11-27T18:00:00.000Z")
                files[id] = Published(metadata, bytes)
                return json(metadata)
            }
            val found = files[uri.lastPathSegment] ?: return Response(404)
            if (uri.getQueryParameter("alt") == "media") {
                beforeDownload?.invoke()
                return Response(200, found.bytes)
            }
            return json(found.metadata)
        }

        private fun partial(session: Upload): Response = Response(308, headers = if (session.bytes.size() == 0) {
            emptyMap()
        } else {
            mapOf("Range" to "bytes=0-${session.bytes.size() - 1}")
        })

        private fun json(body: JSONObject): Response = Response(200, body.toString().encodeToByteArray())
        private class Upload(val metadata: JSONObject, val bytes: ByteArrayOutputStream)
        private class Published(val metadata: JSONObject, val bytes: ByteArray)
        private class Response(val code: Int, val bytes: ByteArray = byteArrayOf(), val headers: Map<String, String> = emptyMap())

        companion object {
            const val FOLDER = "folder"
            const val OTHER_FOLDER = "other-folder"
            const val BLOCK = 1024 * 1024
        }
    }
}
