package dev.narratr.backup

import android.app.PendingIntent
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import dev.narratr.data.CleanupSettings
import dev.narratr.data.PcmChunk
import dev.narratr.data.ProjectRepository
import dev.narratr.data.TakeKind
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    fun accountRoutingOnlyOpensTheChooserForAnAmbiguityOrExplicitSwitch() {
        val primary = FakeDrive.ACCOUNT
        val another = "other@example.test"
        assertEquals(DriveAccountRoute.Authorize(primary), driveAccountRoute(null, listOf(primary), false))
        assertEquals(DriveAccountRoute.Choose, driveAccountRoute(null, listOf(primary, another), false))
        assertEquals(DriveAccountRoute.Authorize(primary), driveAccountRoute(primary, listOf(primary, another), false))
        assertEquals(DriveAccountRoute.Authorize(null), driveAccountRoute(null, emptyList(), false))
        assertEquals(DriveAccountRoute.Choose, driveAccountRoute(primary, listOf(primary), true))
        assertNull(driveRequest(null, pickFolder = false).account)
        assertEquals(AuthorizationRequest.Prompt.NOT_SET, driveRequest(null, pickFolder = false).prompt)
    }

    @Test
    fun folderConsentAndBackgroundAuthorizationUseTheSameAccount() {
        val picker = driveRequest(FakeDrive.ACCOUNT, pickFolder = true)
        val worker = driveRequest(FakeDrive.ACCOUNT, pickFolder = false)
        assertEquals(FakeDrive.ACCOUNT, picker.account?.name)
        assertEquals(GOOGLE_ACCOUNT_TYPE, picker.account?.type)
        assertEquals(picker.account, worker.account)
        assertEquals(AuthorizationRequest.Prompt.CONSENT, picker.prompt)
        assertEquals(AuthorizationRequest.Prompt.NOT_SET, worker.prompt)
        assertEquals("true", picker.getResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_ALLOW_FOLDER_SELECTION))
        assertNull(worker.getResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_OAUTH_TRIGGER))
        assertEquals(picker.requestedScopes, worker.requestedScopes)
    }

    @Test
    fun authorizationRetryPromptsForAnAccountAndKeepsTheRequestedDestination() {
        val defaultFolder = driveRequest(FakeDrive.ACCOUNT, pickFolder = false, selectAccount = true)
        val customFolder = driveRequest(FakeDrive.ACCOUNT, pickFolder = true, selectAccount = true)
        assertNull(defaultFolder.account)
        assertNull(customFolder.account)
        assertEquals(AuthorizationRequest.Prompt.SELECT_ACCOUNT, defaultFolder.prompt)
        assertEquals(AuthorizationRequest.Prompt.CONSENT or AuthorizationRequest.Prompt.SELECT_ACCOUNT, customFolder.prompt)
        assertNull(defaultFolder.getResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_OAUTH_TRIGGER))
        assertEquals("true", customFolder.getResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_OAUTH_TRIGGER))
        assertEquals(defaultFolder.requestedScopes, customFolder.requestedScopes)
    }

    @Test
    fun backgroundAuthorizationRetriesInternalErrorWithoutPinningTheAccount() = runBlocking<Unit> {
        val requests = mutableListOf<String?>()
        val token = driveToken(FakeDrive.ACCOUNT) { account ->
            requests += account
            if (account != null) throw ApiException(Status(CommonStatusCodes.INTERNAL_ERROR))
            AuthorizationResult(null, "token", null, emptyList(), null, null, null)
        }
        assertEquals(listOf(FakeDrive.ACCOUNT, null), requests)
        assertEquals("token", token)
    }

    @Test
    fun backgroundAuthorizationStopsAfterOneRetryAndRespectsCancellation() = runBlocking<Unit> {
        for ((status, attempts) in listOf(CommonStatusCodes.INTERNAL_ERROR to 2, CommonStatusCodes.CANCELED to 1)) {
            var calls = 0
            try {
                driveToken(FakeDrive.ACCOUNT) {
                    calls++
                    throw ApiException(Status(status))
                }
                throw AssertionError("Authorization should fail with status $status")
            } catch (failure: ApiException) {
                assertEquals(status, failure.statusCode)
                assertEquals(attempts, calls)
            }
        }
    }

    @Test
    fun backgroundAuthorizationRequiresReconnectWhenRetryNeedsConsent() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val resolution = PendingIntent.getActivity(context, 0, Intent("dev.narratr.test.DRIVE_AUTH").setPackage(context.packageName),
            PendingIntent.FLAG_IMMUTABLE)
        val requests = mutableListOf<String?>()
        try {
            driveToken(FakeDrive.ACCOUNT) { account ->
                requests += account
                if (account != null) throw ApiException(Status(CommonStatusCodes.INTERNAL_ERROR))
                AuthorizationResult(null, null, null, emptyList(), null, resolution, null)
            }
            throw AssertionError("Background authorization cannot show a consent prompt")
        } catch (_: DriveAuthorizationRequired) {
            assertEquals(listOf(FakeDrive.ACCOUNT, null), requests)
        } finally {
            resolution.cancel()
        }
    }

    @Test
    fun authorizationRetryCannotUseAnotherAccountForTheDestination() = runBlocking<Unit> {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val key = "drive-test-${UUID.randomUUID()}"
        val context = object : ContextWrapper(target) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                super.getSharedPreferences(if (name == "drive-backup") key else name, mode)
        }
        val fake = FakeDrive()
        val store = DriveBackupStore(context, fake::connection) { "token" }
        try {
            for ((email, expectedAccount) in listOf(null to null, "other@example.test" to null, null to fake.accountId)) {
                fake.email = email
                try {
                    store.choose(null, "token", FakeDrive.ACCOUNT, expectedAccount = expectedAccount, accountWasUnpinned = true)
                    throw AssertionError("An unverified account must not be used to create a folder")
                } catch (expected: DriveBackupDataException) {
                    assertNull(store.selection())
                    assertEquals(0, fake.folderCreations)
                }
            }
            fake.email = FakeDrive.ACCOUNT
            val folder = store.choose(null, "token", FakeDrive.ACCOUNT,
                expectedAccount = fake.accountId, accountWasUnpinned = true)
            fake.email = null
            assertEquals(folder, store.choose(folder.id, "token", FakeDrive.ACCOUNT,
                reconnect = folder, accountWasUnpinned = true))
            assertEquals(1, fake.folderCreations)
        } finally {
            target.getSharedPreferences(key, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test
    fun folderAndAccountSurviveRestartAndFailedSwitchWithoutDriveReturningAnEmail() = runBlocking<Unit> {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val key = "drive-test-${UUID.randomUUID()}"
        val context = object : ContextWrapper(target) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                super.getSharedPreferences(if (name == "drive-backup") key else name, mode)
        }
        val fake = FakeDrive()
        val accounts = mutableListOf<String>()
        fun open() = DriveBackupStore(context, fake::connection) { accounts += it; "token" }
        try {
            open().rememberPickerAccount(FakeDrive.ACCOUNT)
            assertEquals(FakeDrive.ACCOUNT, open().pickerAccount())
            assertNull(open().selection())
            val original = open().choose(FakeDrive.FOLDER, "token", FakeDrive.ACCOUNT)
            open().rememberPickerAccount("another@example.test")
            assertEquals(FakeDrive.ACCOUNT, open().pickerAccount())
            val saved = requireNotNull(open().selection())
            open().list(saved)
            assertEquals(listOf(FakeDrive.ACCOUNT), accounts)
            val expired = mutableListOf<String>()
            val refreshed = DriveBackupStore(context, fake::connection, discardToken = { expired += it }) {
                accounts += it
                if (expired.isEmpty()) "old" else "renewed"
            }
            fake.expireNextListing = true
            refreshed.list(saved)
            assertEquals(listOf("old"), expired)
            assertEquals(List(3) { FakeDrive.ACCOUNT }, accounts)
            val completedListings = fake.listRequests
            fake.accountId = "another-account"
            try {
                open().choose(saved.id, "token", "another@example.test", reconnect = saved)
                throw AssertionError("Reconnecting must verify the same Drive identity")
            } catch (expected: DriveAuthorizationRequired) {
                assertEquals(original, open().selection())
            }
            try {
                open().list(saved)
                throw AssertionError("An unexpected token identity must not access the backup")
            } catch (expected: DriveAuthorizationRequired) {
                assertEquals(completedListings, fake.listRequests)
            }
            fake.accountId = original.account
            assertEquals(original, open().choose(saved.id, "token", FakeDrive.ACCOUNT, reconnect = saved))
        } finally {
            target.getSharedPreferences(key, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test
    fun defaultFolderSurvivesLostCreateResponseAndWorksWithoutThePicker() = runBlocking<Unit> {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val key = "drive-test-${UUID.randomUUID()}"
        val context = object : ContextWrapper(target) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                super.getSharedPreferences(if (name == "drive-backup") key else name, mode)
        }
        val fake = FakeDrive()
        val accounts = mutableListOf<String>()
        fun open() = DriveBackupStore(context, fake::connection) { accounts += it; "token" }
        val repository = ProjectRepository.open(target)
        val book = repository.createProject("My Drive backup")
        var restoredBook: String? = null
        try {
            try {
                open().choose(null, "token", null)
                throw AssertionError("Google must identify the account before a default folder is created")
            } catch (expected: DriveAccountNameRequired) {
                assertEquals(fake.accountId, expected.accountId)
                assertEquals(0, fake.folderCreations)
            }
            fake.email = FakeDrive.ACCOUNT
            fake.loseFolderCreateResponse = true
            try {
                open().choose(null, "token", null)
                throw AssertionError("Simulated connection loss")
            } catch (expected: IOException) {
                assertNull(open().selection())
            }
            val folder = open().choose(null, "token", null)
            assertEquals("Narratr Backups", folder.name)
            assertEquals(FakeDrive.ACCOUNT, folder.email)
            assertEquals(1, fake.folderCreations)
            open().publish(folder, book.id, null) { _, _ -> }
            val backup = open().list(folder).single()
            val restoredId = open().restore(folder, backup.id)
            restoredBook = restoredId
            assertEquals("My Drive backup (restored)", repository.getProject(restoredId)?.title)
            assertTrue(accounts.isNotEmpty() && accounts.all { it == FakeDrive.ACCOUNT })
            context.getSharedPreferences("drive-backup", Context.MODE_PRIVATE).edit().clear().commit()
            assertEquals(folder, open().choose(null, "token", null))
            assertEquals(1, fake.folderCreations)
            fake.trash(folder.id)
            val replacement = open().choose(null, "token", null)
            assertNotEquals(folder.id, replacement.id)
            assertTrue(open().isDefault(replacement))
            assertEquals(2, fake.folderCreations)
        } finally {
            restoredBook?.let { repository.deleteProject(it) }
            repository.deleteProject(book.id)
            target.getSharedPreferences(key, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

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
            val folder = store.choose(FakeDrive.FOLDER, "token", FakeDrive.ACCOUNT)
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
        val folder = store.choose(FakeDrive.FOLDER, "token", FakeDrive.ACCOUNT)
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
        val reselected = freshStore.choose(FakeDrive.FOLDER, "token", FakeDrive.ACCOUNT)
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
        var accountId = "account"
        var email: String? = null
        var folderCreations = 0
        var loseFolderCreateResponse = false
        var listRequests = 0
        var expireNextListing = false
        var interruptNextAudioBlock = false
        var corruptNextUpload = false
        var omitFirstAudioInNextListing = false
        var largeFileSessionCount = 0
        val largeFileUploadOffsets = mutableListOf<Long>()

        fun trash(id: String) {
            files.getValue(id).metadata.put("trashed", true)
        }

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
            if (uri.path == "/drive/v3/about") return json(JSONObject().put("user", JSONObject().put("permissionId", accountId).put("emailAddress", email)))
            if (uri.path == "/drive/v3/files/generateIds") return json(JSONObject().put("ids", JSONArray().put("file-${nextId++}")))
            if (uri.path == "/drive/v3/files/$FOLDER") return json(JSONObject().put("id", FOLDER)
                .put("name", "Fixture backups").put("mimeType", DRIVE_FOLDER_MIME)
                .put("capabilities", JSONObject().put("canAddChildren", true)))
            if (uri.path == "/drive/v3/files" && method == "POST") {
                val metadata = JSONObject(body.decodeToString())
                val id = metadata.getString("id")
                if (files.containsKey(id)) return Response(409)
                metadata.put("capabilities", JSONObject().put("canAddChildren", true))
                files[id] = Published(metadata, byteArrayOf())
                folderCreations++
                if (loseFolderCreateResponse) {
                    loseFolderCreateResponse = false
                    throw IOException("Connection lost after creating folder")
                }
                return json(metadata)
            }
            if (uri.path == "/drive/v3/files") {
                if (expireNextListing) {
                    expireNextListing = false
                    return Response(401)
                }
                listRequests++
                val query = uri.getQueryParameter("q").orEmpty()
                val filters = Regex("key='([^']+)' and value='([^']+)'").findAll(query)
                    .map { it.groupValues[1] to it.groupValues[2] }.toList()
                val matches = files.values.filter { file -> !file.metadata.optBoolean("trashed") && filters.all { (key, value) ->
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
            const val ACCOUNT = "narrator@example.test"
            const val FOLDER = "folder"
            const val BLOCK = 1024 * 1024
        }
    }
}
