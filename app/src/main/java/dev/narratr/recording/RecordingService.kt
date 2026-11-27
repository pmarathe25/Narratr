package dev.narratr.recording

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import dev.narratr.R
import dev.narratr.data.ProjectRepository
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.TakeKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executor

class RecordingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val controlUpdates = Channel<CaptureState>(Channel.CONFLATED)
    private var latestStartId = 0
    private var captureJob: Job? = null
    private var commands: Channel<Signal>? = null
    private var overlay: RecordingOverlay? = null
    private val appLifecycle get() = ProcessLifecycleOwner.get().lifecycle
    private val visibilityObserver = LifecycleEventObserver { _, event ->
        if (captureJob != null && (event == Lifecycle.Event.ON_START || event == Lifecycle.Event.ON_STOP)) {
            // Refresh even while paused when permission or channel settings have changed outside Narratr.
            lastNotificationStatus = null
            renderControls(state.value)
        }
    }
    private var projectTitle: String? = null
    private var lastNotificationStatus: Pair<CapturePhase, Long>? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        appLifecycle.addObserver(visibilityObserver)
        scope.launch(Dispatchers.Main.immediate) {
            for (capture in controlUpdates) renderControls(capture)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val active = state.value
        val matchesTake = active.isActive && intent?.getStringExtra(EXTRA_TAKE) == active.takeId
        val starting = intent?.action == ACTION_START
        if (starting) {
            // Android requires foreground promotion even if process-local state disappeared before delivery.
            if (captureJob == null) {
                projectTitle = null
                lastNotificationStatus = null
            }
            val status = if (matchesTake || captureJob != null) active else CaptureState(phase = CapturePhase.Starting)
            try {
                createChannel()
                val notification = notification(status)
                if (Build.VERSION.SDK_INT >= 30) {
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
            } catch (failure: RuntimeException) {
                Log.w(TAG, "Foreground recording could not start", failure)
                if (captureJob == null) {
                    stopSelf(startId)
                    if (matchesTake) mutableState.compareAndSet(active,
                        active.copy(takeId = null, phase = CapturePhase.Failed, message = startError(failure)))
                }
                return START_NOT_STICKY
            }
        }
        if (!matchesTake) {
            // A notification action from an earlier take can arrive ahead of a newer start request.
            if (captureJob == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (starting) {
            if (captureJob != null) return START_NOT_STICKY
            try {
                notificationManager.cancel(INTERRUPTED_NOTIFICATION_ID)
            } catch (failure: RuntimeException) {
                Log.w(TAG, "Could not dismiss the previous recording notification", failure)
            }
            val incoming = Channel<Signal>(Channel.UNLIMITED)
            commands = incoming
            overlay = RecordingOverlay(this) { incoming.trySend(Signal.Control(it)) }
            captureJob = scope.launch { capture(active, incoming) }
        } else if (intent != null) {
            val command = CaptureCommand.entries.firstOrNull { it.name == intent.action }
            if (command != null) commands?.trySend(Signal.Control(command))
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        appLifecycle.removeObserver(visibilityObserver)
        overlay?.close()
        commands?.close()
        controlUpdates.close()
        scope.cancel()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        runCatching { overlay?.reposition() }
    }

    private suspend fun capture(initial: CaptureState, incoming: Channel<Signal>) {
        val repository = try {
            ProjectRepository.open(applicationContext)
        } catch (failure: Exception) {
            Log.e(TAG, "Could not open the recording project", failure)
            complete(initial.copy(takeId = null, phase = CapturePhase.Failed, message = "Could not open the recording project."))
            return
        }
        var current = initial
        var journal: CaptureJournal? = null
        var microphone: Microphone? = null
        var stopReason: String? = null
        var cancelled = false
        try {
            storageLock.withLock {
                recoverPending(applicationContext, repository, initial.takeId)
                val project = repository.getProject(requireNotNull(initial.projectId))
                    ?: throw IOException("Project was removed.")
                projectTitle = project.title
                val mode = requireNotNull(initial.mode)
                if (mode == CaptureMode.Append) current = initial.copy(startFrame = project.durationFrames)
                if (mode is CaptureMode.RoomTone && project.takes.none {
                        it.id == mode.recordingTakeId && it.finished && it.kind != TakeKind.ROOM_TONE
                    }) {
                    throw IOException("Select a finished recording to attach room tone.")
                }
                val pending = CaptureJournal.create(filesDir, current, project.timeline.sections.size + 1)
                journal = pending
                val claimed = repository.beginTake(project.id, requireNotNull(initial.takeId), mode.takeKind,
                    (mode as? CaptureMode.Retake)?.passage, mode.pendingRoomSampleFor)
                if (mode == CaptureMode.Append) current = current.copy(startFrame = claimed.durationFrames)
                pending.updateBoundary(current.startFrame, claimed.timeline.sections.size + 1)
            }
            val pending = requireNotNull(journal)
            var firstSignal = incoming.tryReceive().getOrNull()
            val cancelBeforeOpening = firstSignal == Signal.Control(CaptureCommand.Cancel) && current.mode != CaptureMode.Append
            if (!cancelBeforeOpening) {
                microphone = openMicrophone(incoming)
                updateControls(current.copy(phase = CapturePhase.Recording))
            }
            val samples = ShortArray(SAMPLE_RATE / 50)
            val bytes = ByteArray(samples.size * 2)
            val limit = if (initial.mode is CaptureMode.RoomTone) ROOM_TONE_SECONDS * SAMPLE_RATE.toLong() else Long.MAX_VALUE
            var publishedFrames = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val activeMic = microphone
                val signal = firstSignal ?: if (activeMic == null) incoming.receive() else incoming.tryReceive().getOrNull()
                firstSignal = null
                when (signal) {
                    is Signal.Silenced -> {
                        if (activeMic?.record === signal.record) {
                            stopReason = "Another app or a call took the microphone."
                            break
                        }
                    }
                    is Signal.Control -> when (signal.command) {
                        CaptureCommand.PauseResume -> {
                            if (activeMic == null) {
                                microphone = openMicrophone(incoming)
                                updateControls(current.copy(phase = CapturePhase.Recording, capturedFrames = pending.capturedFrames))
                            } else {
                                activeMic.close()
                                microphone = null
                                pending.sealChunk()
                                updateControls(current.copy(phase = CapturePhase.Paused, capturedFrames = pending.capturedFrames))
                            }
                        }
                        CaptureCommand.NewSection -> if (current.mode == CaptureMode.Append) pending.addSection()
                        CaptureCommand.Finish -> break
                        CaptureCommand.Cancel -> if (current.mode != CaptureMode.Append) {
                            cancelled = true
                            break
                        }
                    }
                    null -> if (activeMic != null) {
                        val requested = minOf(samples.size.toLong(), limit - pending.capturedFrames).toInt()
                        val count = activeMic.record.read(samples, 0, requested, AudioRecord.READ_BLOCKING)
                        if (count <= 0) throw IOException("The microphone stopped delivering audio.")
                        pending.write(samples, count, bytes)
                        if (pending.capturedFrames >= limit) break
                        if (pending.capturedFrames - publishedFrames >= SAMPLE_RATE / 4) {
                            publishedFrames = pending.capturedFrames
                            updateControls(current.copy(phase = CapturePhase.Recording, capturedFrames = publishedFrames))
                        }
                    }
                }
            }
        } catch (failure: CancellationException) {
            journal?.closeOutput()
            throw failure
        } catch (failure: Exception) {
            Log.w(TAG, "Capture stopped", failure)
            stopReason = if (failure is SecurityException) startError(failure) else failure.localizedMessage
                ?: "Recording stopped unexpectedly."
        } finally {
            microphone?.close()
        }

        val pending = journal
        val result = if (pending == null) {
            current.copy(takeId = null, phase = CapturePhase.Failed, message = stopReason ?: "Recording could not start.")
        } else {
            updateControls(current.copy(phase = CapturePhase.Saving, capturedFrames = pending.capturedFrames))
            try {
                storageLock.withLock {
                    try {
                        pending.finish(stopReason, cancelled)
                    } catch (failure: Exception) {
                        if (cancelled) throw failure
                        // Buffered audio and the active journal can still be recovered when metadata writes fail.
                        Log.w(TAG, "Could not save recording status", failure)
                    }
                    CaptureJournal.read(pending.directory).publish(repository)
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                Log.e(TAG, "Recording journal could not be committed", failure)
                current.copy(
                    phase = CapturePhase.Failed,
                    capturedFrames = pending.capturedFrames,
                    message = "Could not save the session. Narratr will retry recovery.",
                )
            } finally {
                pending.closeOutput()
            }
        }
        complete(result, notify = pending != null)
    }

    private suspend fun complete(result: CaptureState, notify: Boolean = false) = withContext(Dispatchers.Main.immediate) {
        overlay?.close()
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (notify && (result.phase == CapturePhase.Interrupted || result.phase == CapturePhase.Failed)) {
            runCatching { showInterruption(result) }
        }
        captureJob = null
        commands?.close()
        commands = null
        // Commands increment the start ID too. Stop through the last delivered intent and leave a
        // newer, queued start alone. Only then make a new take available to callers.
        stopSelf(latestStartId)
        mutableState.value = result
    }

    private fun openMicrophone(incoming: Channel<Signal>): Microphone {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Microphone permission is required to record.")
        }
        val minimumBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minimumBuffer <= 0) throw IOException("This device could not open its microphone at 48 kHz.")
        val audioManager = requireNotNull(getSystemService(AudioManager::class.java))
        val source = if (audioManager.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true") {
            MediaRecorder.AudioSource.UNPROCESSED
        } else {
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        }
        val record = AudioRecord.Builder()
            .setAudioSource(source)
            .setAudioFormat(AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build())
            .setBufferSizeInBytes(maxOf(minimumBuffer * 2, SAMPLE_RATE * 2))
            .build()
        val callback = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
                if (configs.any { it.isClientSilenced }) incoming.trySend(Signal.Silenced(record))
            }
        }
        val wakeLock = requireNotNull(getSystemService(PowerManager::class.java))
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:microphone")
        val microphone = Microphone(record, callback, wakeLock)
        try {
            if (record.state != AudioRecord.STATE_INITIALIZED) throw IOException("The microphone is unavailable.")
            record.registerAudioRecordingCallback(DIRECT_EXECUTOR, callback)
            wakeLock.acquire()
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IOException("The microphone could not start.")
            if (record.activeRecordingConfiguration?.isClientSilenced == true) incoming.trySend(Signal.Silenced(record))
            return microphone
        } catch (failure: Exception) {
            microphone.close()
            throw failure
        }
    }

    private fun updateControls(capture: CaptureState) {
        mutableState.value = capture
        controlUpdates.trySend(capture)
    }

    private fun updateOverlay(capture: CaptureState) {
        val appVisible = appLifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        runCatching { overlay?.update(capture, appVisible) }
    }

    private fun renderControls(capture: CaptureState) {
        val active = state.value
        if (!active.isActive || capture.takeId != active.takeId) return
        updateOverlay(capture)
        val status = capture.phase to capture.capturedFrames / SAMPLE_RATE
        if (lastNotificationStatus != status) {
            lastNotificationStatus = status
            runCatching { postNotification(NOTIFICATION_ID, notification(capture)) }
        }
    }

    private fun postNotification(id: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        notificationManager.notify(id, notification)
    }

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.capture_notification_public), NotificationManager.IMPORTANCE_LOW)
        notificationManager.createNotificationChannel(channel)
    }

    private val notificationManager: NotificationManager get() = requireNotNull(getSystemService(NotificationManager::class.java))

    private fun openAppIntent(projectId: String?): PendingIntent? = packageManager.getLaunchIntentForPackage(packageName)?.let { intent ->
        if (projectId != null) {
            intent.putExtra("dev.narratr.OPEN_PROJECT", projectId)
                .setData(Uri.Builder().scheme("narratr").authority("project").appendPath(projectId).build())
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    private fun showInterruption(capture: CaptureState) {
        val detail = capture.message ?: "The microphone session ended."
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.studio_mic)
            .setContentTitle(getString(R.string.capture_stopped_at, elapsed(capture.positionFrames)))
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotification(R.string.capture_notification_interrupted))
            .setContentText(detail)
            .setStyle(Notification.BigTextStyle().bigText(detail))
            .setContentIntent(openAppIntent(capture.projectId))
            .setAutoCancel(true)
            .build()
        postNotification(INTERRUPTED_NOTIFICATION_ID, notification)
    }

    private fun publicNotification(title: Int): Notification =
        Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.studio_mic)
            .setContentTitle(getString(title))
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .build()

    private fun notification(capture: CaptureState): Notification {
        val publicTitle = when (capture.phase) {
            CapturePhase.Starting -> R.string.capture_notification_starting
            CapturePhase.Paused -> R.string.capture_notification_paused
            CapturePhase.Saving -> R.string.capture_notification_saving
            else -> R.string.capture_notification_recording
        }
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.studio_mic)
            .setContentTitle(projectTitle ?: getString(R.string.app_name))
            .setContentText(capture.statusAndTime(this))
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotification(publicTitle))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
        if (Build.VERSION.SDK_INT >= 31) notification.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        notification.setContentIntent(openAppIntent(capture.projectId))
        if (capture.phase == CapturePhase.Recording || capture.phase == CapturePhase.Paused) {
            notification.addAction(notificationAction(
                capture, CaptureCommand.PauseResume,
                getString(capture.pauseLabel),
                if (capture.phase == CapturePhase.Paused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause,
            ))
            notification.addAction(notificationAction(capture, CaptureCommand.Finish, getString(capture.mode.finishLabel), android.R.drawable.ic_menu_save))
            if (capture.mode == CaptureMode.Append) {
                notification.addAction(notificationAction(capture, CaptureCommand.NewSection, getString(R.string.capture_new_section), android.R.drawable.ic_input_add))
            }
        }
        return notification.build()
    }

    private fun notificationAction(capture: CaptureState, command: CaptureCommand, label: String, icon: Int): Notification.Action {
        val intent = commandIntent(this, requireNotNull(capture.takeId), command)
        val pending = PendingIntent.getService(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        return Notification.Action.Builder(Icon.createWithResource(this, icon), label, pending).build()
    }

    private class Microphone(
        val record: AudioRecord,
        private val callback: AudioManager.AudioRecordingCallback,
        private val wakeLock: PowerManager.WakeLock,
    ) {
        fun close() {
            runCatching { record.unregisterAudioRecordingCallback(callback) }
            runCatching { record.stop() }
            runCatching { record.release() }
            if (wakeLock.isHeld) wakeLock.release()
        }
    }

    private sealed interface Signal {
        data class Control(val command: CaptureCommand) : Signal
        data class Silenced(val record: AudioRecord) : Signal
    }

    companion object {
        private const val TAG = "NarratrRecording"
        internal const val CHANNEL_ID = "narration_recording"
        private const val NOTIFICATION_ID = 2001
        private const val INTERRUPTED_NOTIFICATION_ID = 2002
        private const val EXTRA_TAKE = "take_id"
        private const val ACTION_START = "dev.narratr.recording.START"
        private val DIRECT_EXECUTOR = Executor(Runnable::run)
        private val mutableState = MutableStateFlow(CaptureState())
        private val storageLock = Mutex()
        val state: StateFlow<CaptureState> = mutableState.asStateFlow()

        /** Start from a visible activity after the user has granted microphone access. */
        fun start(context: Context, projectId: String, mode: CaptureMode = CaptureMode.Append) {
            val next = CaptureState(projectId, UUID.randomUUID().toString(), mode, CapturePhase.Starting)
            val previous = mutableState.getAndUpdate { if (it.isActive) it else next }
            if (previous.isActive) return
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                mutableState.compareAndSet(next, next.copy(takeId = null, phase = CapturePhase.Failed,
                    message = "Open Narratr and grant microphone access to start recording."))
                return
            }
            try {
                context.startForegroundService(startIntent(context, requireNotNull(next.takeId)))
            } catch (failure: RuntimeException) {
                mutableState.compareAndSet(next, next.copy(takeId = null, phase = CapturePhase.Failed, message = startError(failure)))
            }
        }

        fun command(context: Context, command: CaptureCommand) {
            val current = state.value
            val takeId = current.takeId ?: return
            if (current.phase == CapturePhase.Recording || current.phase == CapturePhase.Paused ||
                (current.phase == CapturePhase.Starting && command == CaptureCommand.Cancel)
            ) {
                context.startService(commandIntent(context, takeId, command))
            }
        }

        /** Remove draft audio only when Room confirms that no edit or sample assignment uses it. */
        suspend fun discardDraft(context: Context, projectId: String, takeId: String) = withContext(Dispatchers.IO) {
            storageLock.withLock {
                val active = state.value
                check(!active.isActive || active.takeId != takeId) { "Wait for recording to finish." }
                val repository = ProjectRepository.open(context)
                val draft = repository.getProject(projectId)?.takes?.firstOrNull { it.id == takeId } ?: return@withLock
                require(draft.finished && draft.kind != TakeKind.RECORDING) { "Select a finished draft to discard." }
                repository.discardTake(projectId, takeId)

                try {
                    val paths = draft.chunks.map { it.relativePath }.toSet()
                    val directory = CaptureJournal.ownedFinishedDirectory(context.filesDir, takeId, paths) ?: return@withLock
                    val shared = repository.listProjects().any { project ->
                        project.takes.any { take -> take.chunks.any { it.relativePath in paths } }
                    }
                    if (!shared) {
                        for (path in paths) File(directory, path.substringAfterLast('/')).delete()
                        if (!directory.delete()) Log.w(TAG, "Could not remove discarded draft $takeId")
                    }
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    Log.w(TAG, "Could not clean up discarded draft $takeId", failure)
                }
            }
        }

        /** Recover stalled journals without allowing recovery to race a new recording. */
        suspend fun recover(context: Context) = withContext(Dispatchers.IO) {
            storageLock.withLock {
                val previous = state.value
                val activeId = previous.takeId.takeIf { previous.isActive }
                val recovered = recoverPending(context, ProjectRepository.open(context), activeId)
                if (recovered != null && !previous.isActive) mutableState.compareAndSet(previous, recovered)
            }
        }

        private suspend fun recoverPending(context: Context, repository: ProjectRepository, activeId: String?): CaptureState? {
            var result: CaptureState? = null
            for (directory in CaptureJournal.pendingDirectories(context.filesDir)) {
                if (directory.name == activeId) continue
                try {
                    result = CaptureJournal.read(directory).publish(repository)
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    Log.w(TAG, "Could not recover take from ${directory.name}", failure)
                }
            }
            return result
        }

        internal fun startIntent(context: Context, takeId: String) = Intent(context, RecordingService::class.java)
            .setAction(ACTION_START)
            .putExtra(EXTRA_TAKE, takeId)

        private fun commandIntent(context: Context, takeId: String, command: CaptureCommand) = Intent(context, RecordingService::class.java)
            .setAction(command.name)
            .setData(Uri.parse("narratr://recording/$takeId/${command.name}"))
            .putExtra(EXTRA_TAKE, takeId)

        private fun startError(failure: RuntimeException): String = if (failure is SecurityException) {
            "Open Narratr and grant microphone access to start recording."
        } else {
            "Open Narratr to start a microphone session."
        }
    }
}

internal fun elapsed(frames: Long): String {
    val seconds = frames / SAMPLE_RATE
    val hours = seconds / 3600
    val minutes = seconds / 60 % 60
    val rest = (seconds % 60).toString().padStart(2, '0')
    return if (hours > 0) "$hours:${minutes.toString().padStart(2, '0')}:$rest" else "$minutes:$rest"
}
