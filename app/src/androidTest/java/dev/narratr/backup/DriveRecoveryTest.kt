package dev.narratr.backup

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.narratr.data.CleanupSettings
import dev.narratr.data.PcmChunk
import dev.narratr.data.ProjectRepository
import dev.narratr.data.TakeKind
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class DriveRecoveryTest {
    @Test
    fun verificationFailureCanReuploadAudioAndMovedSnapshotsCannotBeRestored() = runBlocking<Unit> {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val preferencesKey = "drive-test-${UUID.randomUUID()}"
        val context = object : ContextWrapper(target) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                super.getSharedPreferences(if (name == "drive-backup") preferencesKey else name, mode)
        }
        val repository = ProjectRepository.open(target)
        val project = repository.createProject("Verified audio")
        val directory = File(context.filesDir, "takes/test-${project.id}").apply { mkdirs() }
        val path = "takes/${directory.name}/clip.pcm"
        File(context.filesDir, path).writeBytes(ByteArray(32))
        val fake = FakeDrive()
        val store = DriveBackupStore(context, fake::connection) { "token" }
        try {
            repository.beginTake(project.id, "take", TakeKind.RETAKE)
            repository.commitTake(project.id, "take", listOf(PcmChunk(path, 16)), emptyList())
            val folder = store.choose(FakeDrive.FOLDER, "token")
            fake.corruptNextUpload = true
            try {
                store.publish(folder, project.id, network = null) { _, _ -> }
                throw AssertionError("Drive's checksum differs")
            } catch (expected: DriveBackupDataException) {
                assertTrue(expected.message.orEmpty().contains("verify"))
            }
            assertTrue(store.list(folder).isEmpty())
            store.publish(folder, project.id, network = null) { _, _ -> }
            val published = store.list(folder).single()
            fake.move(published.id)
            try {
                store.restore(folder, published.id)
                throw AssertionError("The manifest moved out of the selected folder")
            } catch (expected: DriveBackupDataException) {
                assertTrue(expected.message.orEmpty().contains("folder"))
            }
        } finally {
            repository.discardTake(project.id, "take")
            directory.deleteRecursively()
            target.getSharedPreferences(preferencesKey, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test
    fun fragmentedRateLimitResponseRemainsRetryable() = runBlocking<Unit> {
        val client = DriveClient("token", openConnection = { endpoint -> object : HttpURLConnection(endpoint) {
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy() = false
            override fun getResponseCode() = 403
            override fun getErrorStream() = object : ByteArrayInputStream(
                """{"error":{"errors":[{"reason":"userRateLimitExceeded"}]}}""".encodeToByteArray(),
            ) {
                override fun read(bytes: ByteArray, offset: Int, count: Int): Int =
                    super.read(bytes, offset, minOf(4, count))
            }
        } })
        try {
            client.account()
            throw AssertionError("Drive returned a rate limit")
        } catch (expected: DriveHttpException) {
            assertTrue(expected.retryable)
        }
    }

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
        // Drive can omit an earlier upload from a listing. Replacing that small file must
        // preserve the later file's session and the first block Drive already accepted.
        fake.omitFirstAudioInNextListing = true
        restartedStore.publish(folder, original.id, network = null) { _, _ -> }
        val backups = restartedStore.list(folder)
        assertEquals(2, backups.size)
        assertTrue(backups.any { it.id == oldBackup.id })
        val newBackup = backups.single { it.id != oldBackup.id }
        assertEquals(listOf(0L, FakeDrive.BLOCK.toLong()), fake.largeFileUploadOffsets)
        assertEquals(1, fake.largeFileSessionCount)

        target.getSharedPreferences(preferencesKey, Context.MODE_PRIVATE).edit().clear().commit()
        val freshStore = DriveBackupStore(context, fake::connection) { "token" }
        val reselected = freshStore.choose(FakeDrive.FOLDER, "token")
        val restoredId = freshStore.restore(reselected, newBackup.id)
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
        target.getSharedPreferences(preferencesKey, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private class FakeDrive {
        private val files = linkedMapOf<String, Published>()
        private val sessions = mutableMapOf<String, Upload>()
        private var nextId = 1
        var interruptNextAudioBlock = false
        var corruptNextUpload = false
        var omitFirstAudioInNextListing = false
        var largeFileSessionCount = 0
        val largeFileUploadOffsets = mutableListOf<Long>()

        fun move(id: String) {
            files.getValue(id).metadata.put("parents", JSONArray().put("elsewhere"))
        }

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
            if (uri.path == "/drive/v3/files/$FOLDER") return json(JSONObject().put("id", FOLDER)
                .put("name", "Fixture backups").put("mimeType", DRIVE_FOLDER_MIME)
                .put("capabilities", JSONObject().put("canAddChildren", true)))
            if (uri.path == "/drive/v3/files") {
                val query = uri.getQueryParameter("q").orEmpty()
                val filters = Regex("key='([^']+)' and value='([^']+)'").findAll(query)
                    .map { it.groupValues[1] to it.groupValues[2] }.toList()
                val matches = files.values.filter { file -> filters.all { (key, value) ->
                    file.metadata.getJSONObject("appProperties").optString(key) == value
                } }
                val listed = if (omitFirstAudioInNextListing && ("narratrKind" to "audio-v1") in filters) {
                    omitFirstAudioInNextListing = false
                    matches.drop(1)
                } else matches
                return json(JSONObject().put("files", JSONArray(listed.map { it.metadata })))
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
                }
                session.bytes.write(body)
                if (interruptNextAudioBlock) {
                    interruptNextAudioBlock = false
                    throw IOException("Interrupted after Drive accepted a block")
                }
                if (session.bytes.size() < total) return partial(session)
                val bytes = session.bytes.toByteArray()
                if (corruptNextUpload) {
                    corruptNextUpload = false
                    bytes[0] = bytes[0].inc()
                }
                val metadata = session.metadata.put("size", bytes.size.toString())
                    .put("sha256Checksum", sha256().digest(bytes).hexDigest())
                    .put("modifiedTime", "2026-11-27T18:00:00.000Z")
                files[id] = Published(metadata, bytes)
                return json(metadata)
            }
            val found = files[uri.lastPathSegment] ?: return Response(404)
            return if (uri.getQueryParameter("alt") == "media") Response(200, found.bytes) else json(found.metadata)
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
            const val BLOCK = 1024 * 1024
        }
    }
}
