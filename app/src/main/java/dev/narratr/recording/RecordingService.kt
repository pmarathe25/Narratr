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
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import dev.narratr.MainActivity
import dev.narratr.audio.RoomToneQuality
import dev.narratr.audio.inspectRoomTone
import dev.narratr.data.ProjectRepository
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.TakeKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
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
    private var captureJob: Job? = null
    private var commands: Channel<Signal>? = null
    private var projectTitle = "Narratr"
    private var lastNotificationStatus: Pair<CapturePhase, Long>? = null
    private var foreground = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        scope.launch(Dispatchers.Main.immediate) {
            controlUpdates.receiveAsFlow().collect(::renderNotification)
        }
        scope.launch(Dispatchers.Main.immediate) { overlayRequests.collect(::handleOverlayRequest) }
        scope.launch(Dispatchers.Main.immediate) {
            RecordingOverlayController.project.collect { project ->
                val sample = sampledRoomTone.value
                if (sample != null && sample.project != project) {
                    sampledRoomTone.value = null
                    discardOverlayRoomTone(sample.project.id, sample.takeId)
                }
                if (preparedOverlay.value != null && preparedOverlay.value != project?.id) {
                    preparedOverlay.value = null
                    if (project == null && !state.value.isActive) stopRecordingService()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_ARM -> {
                prepareOverlay(intent.getStringExtra(EXTRA_PROJECT))
                return START_NOT_STICKY
            }
            ACTION_DISARM -> {
                RecordingOverlayController.arm(null)
                if (!state.value.isActive) stopRecordingService()
                return START_NOT_STICKY
            }
        }
        val active = state.value
        if (intent?.getStringExtra(EXTRA_TAKE) != active.takeId || !active.isActive) {
            if (captureJob == null && preparedOverlay.value == null) stopRecordingService()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_START) {
            beginCapture(active)
        } else if (intent != null) {
            val command = CaptureCommand.entries.firstOrNull { it.name == intent.action }
            if (command != null) commands?.trySend(Signal.Control(command))
        }
        return START_NOT_STICKY
    }

    private fun beginCapture(active: CaptureState, overlay: OverlayProject? = null) {
        if (captureJob != null) return
        try {
            requireMicrophonePermission()
            putInForeground(notification(active))
            notificationManager.cancel(INTERRUPTED_NOTIFICATION_ID)
            lastNotificationStatus = null
        } catch (failure: RuntimeException) {
            mutableState.value = active.copy(takeId = null, phase = CapturePhase.Failed, message = startError(failure))
            if (overlay != null) discardOverlayRoomTone(overlay.id, active.roomToneTakeId)
            RecordingOverlayController.arm(null)
            stopRecordingService()
            return
        }
        val incoming = Channel<Signal>(Channel.UNLIMITED)
        commands = incoming
        captureJob = scope.launch { capture(active, incoming, overlay) }.also { job ->
            job.invokeOnCompletion { failure ->
                if (failure != null) mutableState.update { current ->
                    if (current.takeId == active.takeId && current.isActive) {
                        current.copy(phase = CapturePhase.Interrupted, message = "Recording stopped unexpectedly.")
                    } else current
                }
            }
        }
    }

    private fun handleOverlayRequest(request: OverlayRequest) {
        when (request) {
            is OverlayRequest.Start -> {
                val id = request.projectId
                val target = RecordingOverlayController.project.value?.takeIf { it.id == id } ?: return
                if (!foreground || preparedOverlay.value != id || state.value.isActive) return
                val sample = sampledRoomTone.value?.takeIf { it.project == target }
                if (request.action == OverlayStart.DiscardSample) {
                    sampledRoomTone.value = null
                    discardOverlayRoomTone(id, sample?.takeId)
                    return
                }
                val sampling = request.action == OverlayStart.RoomTone
                if (sampling && !target.promptForRoomTone) return
                val mode = when {
                    sampling -> CaptureMode.RoomTone()
                    target.selection != null -> CaptureMode.Retake
                    else -> CaptureMode.Append
                }
                val toneId = if (sampling) null else sample?.takeIf { it.usable }?.takeId
                val next = CaptureState(id, UUID.randomUUID().toString(), mode, CapturePhase.Starting,
                    roomToneTakeId = toneId, overlayRetakeRange = target.selection.takeIf { !sampling })
                if (claimCapture(next, showOverlay = true)) {
                    sampledRoomTone.value = null
                    if (sample?.takeId != toneId) discardOverlayRoomTone(id, sample?.takeId)
                    beginCapture(next, target)
                }
            }
            is OverlayRequest.Control -> {
                val active = state.value
                if (active.takeId == request.takeId && active.isActive) commands?.trySend(Signal.Control(request.command))
            }
        }
    }

    override fun onDestroy() {
        preparedOverlay.value = null
        val sample = sampledRoomTone.value
        sampledRoomTone.value = null
        if (sample != null) discardOverlayRoomTone(sample.project.id, sample.takeId)
        commands?.close()
        controlUpdates.close()
        scope.cancel()
        super.onDestroy()
    }

    private fun prepareOverlay(projectId: String?) {
        val project = RecordingOverlayController.project.value
        if (project == null || project.id != projectId) {
            if (project == null && !state.value.isActive) stopRecordingService()
            return
        }
        try {
            requireMicrophonePermission()
            val capture = state.value
            if (!foreground || !capture.isActive) {
                putInForeground(if (capture.isActive) notification(capture) else readyNotification(project))
            }
            preparedOverlay.value = project.id
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Could not prepare recording from the overlay", failure)
            RecordingOverlayController.arm(null)
            Toast.makeText(this, startError(failure), Toast.LENGTH_LONG).show()
            if (!state.value.isActive) stopRecordingService()
        }
    }

    private fun requireMicrophonePermission() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Microphone permission is needed to record.")
        }
    }

    private fun putInForeground(status: Notification) {
        if (foreground) {
            postNotification(NOTIFICATION_ID, status)
            return
        }
        createChannel()
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(NOTIFICATION_ID, status, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIFICATION_ID, status)
        }
        foreground = true
    }

    private fun stopRecordingService() {
        if (foreground) stopForeground(STOP_FOREGROUND_REMOVE)
        foreground = false
        stopSelf()
    }

    private suspend fun capture(initial: CaptureState, incoming: Channel<Signal>, overlay: OverlayProject?) {
        val repository = try {
            ProjectRepository.open(applicationContext)
        } catch (failure: Exception) {
            Log.e(TAG, "Could not open the recording project", failure)
            val message = "Could not open the recording project."
            if (overlay != null) discardOverlayRoomTone(overlay.id, initial.roomToneTakeId)
            complete(initial.copy(takeId = null, phase = CapturePhase.Failed, message = message),
                sample = overlay?.takeIf { initial.mode == CaptureMode.RoomTone() }
                    ?.let { OverlayRoomTone(it, null, error = message) })
            return
        }
        var current = initial
        var journal: CaptureJournal? = null
        var microphone: Microphone? = null
        var stopReason: String? = null
        var cancelled = false
        val peaks = CapturePeaks()
        fun publish(phase: CapturePhase) {
            current = current.copy(phase = phase, capturedFrames = journal?.capturedFrames ?: 0L, peaks = peaks.snapshot())
            updateControls(current)
        }
        try {
            storageLock.withLock {
                recoverPending(applicationContext, repository, initial.takeId)
                val project = repository.getProject(requireNotNull(initial.projectId))
                    ?: throw IOException("Project was removed.")
                val takeId = requireNotNull(initial.takeId)
                initial.overlayRetakeRange?.let { repository.prepareRetake(project.id, takeId, it.start, it.end, it.regionId) }
                projectTitle = project.title
                val mode = requireNotNull(initial.mode)
                if (mode == CaptureMode.Append) current = initial.copy(startFrame = project.durationFrames)
                if (mode is CaptureMode.RoomTone && mode.recordingTakeId != null && project.takes.none {
                        it.id == mode.recordingTakeId && it.finished && it.kind != TakeKind.ROOM_TONE
                    }) {
                    throw IOException("Select a finished recording to attach room tone.")
                }
                val pending = CaptureJournal.create(filesDir, current, project.timeline.sections.size + 1)
                journal = pending
                val claimed = repository.beginTake(project.id, takeId, mode.takeKind, initial.roomToneTakeId)
                if (mode == CaptureMode.Append) current = current.copy(startFrame = claimed.durationFrames)
                pending.updateBoundary(current.startFrame, claimed.timeline.sections.size + 1)
            }
            val pending = requireNotNull(journal)
            var firstSignal = incoming.tryReceive().getOrNull()
            val cancelBeforeOpening = firstSignal == Signal.Control(CaptureCommand.Cancel) && current.mode != CaptureMode.Append
            if (!cancelBeforeOpening) {
                microphone = openMicrophone(incoming)
                publish(CapturePhase.Recording)
            }
            val samples = ShortArray(SAMPLE_RATE / 50)
            val bytes = ByteArray(samples.size * 2)
            val sampleLimit = if (current.mode == CaptureMode.RoomTone()) BACKGROUND_SAMPLE_FRAMES else Long.MAX_VALUE
            var publishedFrames = 0L
            var lastAudioAt = SystemClock.elapsedRealtime()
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
                                lastAudioAt = SystemClock.elapsedRealtime()
                                publish(CapturePhase.Recording)
                            } else {
                                activeMic.close()
                                microphone = null
                                pending.sealChunk()
                                publish(CapturePhase.Paused)
                            }
                        }
                        CaptureCommand.NewSection -> if (current.mode == CaptureMode.Append) {
                            current = current.copy(sections = current.sections + pending.addSection())
                            publish(current.phase)
                        }
                        CaptureCommand.Finish -> break
                        CaptureCommand.Cancel -> if (current.mode != CaptureMode.Append) {
                            cancelled = true
                            break
                        }
                    }
                    null -> if (activeMic != null) {
                        val count = activeMic.record.read(samples, 0, samples.size, AudioRecord.READ_NON_BLOCKING)
                        val now = SystemClock.elapsedRealtime()
                        if (count < 0 || (count == 0 && now - lastAudioAt >= MICROPHONE_STALL_MS)) {
                            throw IOException("The microphone stopped delivering audio.")
                        }
                        if (count == 0) {
                            delay(10)
                            continue
                        }
                        lastAudioAt = now
                        val frames = minOf(count.toLong(), sampleLimit - pending.capturedFrames).toInt()
                        pending.write(samples, frames, bytes)
                        peaks.append(samples, frames)
                        if (pending.capturedFrames == sampleLimit) break
                        if (pending.capturedFrames - publishedFrames >= SAMPLE_RATE / 10) {
                            publishedFrames = pending.capturedFrames
                            publish(CapturePhase.Recording)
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
            publish(CapturePhase.Saving)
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
        val sample = if (overlay != null && initial.mode == CaptureMode.RoomTone()) {
            val quality = try {
                val take = if (result.phase == CapturePhase.Finished && result.capturedFrames >= BACKGROUND_SAMPLE_FRAMES)
                    repository.getProject(overlay.id)?.takes?.find { it.id == result.takeId } else null
                take?.let { inspectRoomTone(filesDir, it, BACKGROUND_SAMPLE_FRAMES) } ?: RoomToneQuality.UNAVAILABLE
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                Log.w(TAG, "Could not check the overlay room tone sample", failure)
                RoomToneQuality.UNAVAILABLE
            }
            val error = when {
                quality != RoomToneQuality.UNAVAILABLE -> null
                cancelled -> "Background sample discarded."
                else -> result.message ?: "Background sample unavailable."
            }
            OverlayRoomTone(overlay, result.takeId, quality, error)
        } else null
        complete(result.copy(overlayRetakeRange = initial.overlayRetakeRange), notify = pending != null, sample = sample)
        if (overlay != null) discardOverlayRoomTone(overlay.id, initial.roomToneTakeId)
    }

    private suspend fun complete(result: CaptureState, notify: Boolean = false, sample: OverlayRoomTone? = null) =
        withContext(Dispatchers.Main.immediate) {
            if (notify && (result.phase == CapturePhase.Interrupted || result.phase == CapturePhase.Failed)) {
                runCatching { showInterruption(result) }
            }
            captureJob = null
            commands?.close()
            commands = null
            val keepSample = sample != null && sample.project == RecordingOverlayController.project.value &&
                sample.project.id == preparedOverlay.value
            if (keepSample) sampledRoomTone.value = sample
            mutableState.value = result
            if (sample != null && !keepSample) discardOverlayRoomTone(sample.project.id, sample.takeId)
            val project = RecordingOverlayController.project.value?.takeIf { it.id == preparedOverlay.value }
            if (project == null) stopRecordingService()
            else runCatching { postNotification(NOTIFICATION_ID, readyNotification(project)) }
        }

    private fun discardOverlayRoomTone(projectId: String, takeId: String?) {
        if (takeId == null) return
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable + Dispatchers.IO) {
                try {
                    val project = ProjectRepository.open(applicationContext).getProject(projectId) ?: return@withContext
                    val draft = project.takes.find { it.id == takeId && it.kind == TakeKind.ROOM_TONE && it.finished }
                    if (draft != null && project.takes.none { it.roomToneTakeId == takeId }) {
                        discardDraft(applicationContext, projectId, takeId)
                    }
                } catch (failure: Exception) {
                    Log.w(TAG, "Could not discard the unused overlay room tone", failure)
                }
            }
        }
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
        val previous = mutableState.value
        mutableState.value = capture
        if (capture.phase != previous.phase ||
            capture.capturedFrames / SAMPLE_RATE != previous.capturedFrames / SAMPLE_RATE ||
            capture.sections.lastOrNull()?.id != previous.sections.lastOrNull()?.id
        ) {
            controlUpdates.trySend(capture)
        }
    }

    private fun renderNotification(capture: CaptureState) {
        val active = state.value
        if (!active.isActive || capture.takeId != active.takeId) return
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
        val channel = NotificationChannel(CHANNEL_ID, "Recording controls", NotificationManager.IMPORTANCE_LOW)
        notificationManager.createNotificationChannel(channel)
    }

    private val notificationManager: NotificationManager get() = requireNotNull(getSystemService(NotificationManager::class.java))

    private fun openAppIntent(projectId: String?): PendingIntent =
        PendingIntent.getActivity(this, 0, MainActivity.projectIntent(this, projectId), PendingIntent.FLAG_IMMUTABLE)


    private fun showInterruption(capture: CaptureState) {
        val subject = when (capture.mode) {
            is CaptureMode.RoomTone -> "Background sample"
            CaptureMode.Retake -> "Replacement"
            else -> "Recording"
        }
        val detail = listOfNotNull("$subject stopped at ${elapsed(capture.positionFrames)}.", capture.message).joinToString(" ")
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(projectTitle)
            .setContentText(detail)
            .setStyle(Notification.BigTextStyle().bigText(detail))
            .setContentIntent(openAppIntent(capture.projectId))
            .setAutoCancel(true)
            .build()
        postNotification(INTERRUPTED_NOTIFICATION_ID, notification)
    }

    private fun notification(capture: CaptureState): Notification {
        val timedSample = capture.mode == CaptureMode.RoomTone()
        val status = when (capture.phase) {
            CapturePhase.Starting -> "Opening microphone…"
            CapturePhase.Paused -> if (timedSample) "Background sample paused" else "Paused · ${elapsed(capture.capturedFrames)}"
            CapturePhase.Saving -> if (timedSample) "Saving background sample…" else "Saving recording…"
            else -> if (timedSample) "Sampling room sound · ${elapsed(capture.capturedFrames)} / ${elapsed(BACKGROUND_SAMPLE_FRAMES)}"
                else "Recording · ${elapsed(capture.capturedFrames)}"
        }
        val notification = foregroundNotification(projectTitle, status, capture.projectId)
        if (timedSample && capture.phase in setOf(CapturePhase.Starting, CapturePhase.Recording, CapturePhase.Paused)) {
            if (capture.phase == CapturePhase.Paused) {
                notification.addAction(notificationAction(capture, CaptureCommand.PauseResume, "Resume sample", android.R.drawable.ic_media_play))
            }
            notification.addAction(notificationAction(capture, CaptureCommand.Cancel, "Discard sample", android.R.drawable.ic_menu_close_clear_cancel))
        } else if (capture.phase == CapturePhase.Recording || capture.phase == CapturePhase.Paused) {
            notification.addAction(notificationAction(
                capture, CaptureCommand.PauseResume,
                if (capture.phase == CapturePhase.Paused) "Resume" else "Pause",
                if (capture.phase == CapturePhase.Paused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause,
            ))
            if (capture.mode == CaptureMode.Append) {
                notification.addAction(notificationAction(capture, CaptureCommand.NewSection, "New section", android.R.drawable.ic_input_add))
            }
            val finish = when (capture.mode) {
                CaptureMode.Retake -> "Finish retake"
                is CaptureMode.RoomTone -> "Finish sample"
                else -> "Finish session"
            }
            notification.addAction(notificationAction(capture, CaptureCommand.Finish, finish, android.R.drawable.ic_menu_save))
        }
        return notification.build()
    }

    private fun readyNotification(project: OverlayProject): Notification {
        val disable = Intent(this, RecordingService::class.java).setAction(ACTION_DISARM)
        val pending = PendingIntent.getService(this, 0, disable, PendingIntent.FLAG_IMMUTABLE)
        return foregroundNotification(project.title, "Ready to record", project.id)
            .addAction(Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                "Turn off floating controls", pending,
            ).build())
            .build()
    }

    private fun foregroundNotification(title: String, status: String, projectId: String?) =
        Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(status)
            .setContentIntent(openAppIntent(projectId))
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .apply {
                if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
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

    private sealed interface OverlayRequest {
        data class Start(val projectId: String, val action: OverlayStart) : OverlayRequest
        data class Control(val command: CaptureCommand, val takeId: String) : OverlayRequest
    }

    companion object {
        internal const val BACKGROUND_SAMPLE_FRAMES = 3L * SAMPLE_RATE
        private const val TAG = "NarratrRecording"
        private const val CHANNEL_ID = "narration_recording"
        private const val NOTIFICATION_ID = 2001
        private const val INTERRUPTED_NOTIFICATION_ID = 2002
        private const val EXTRA_TAKE = "take_id"
        private const val EXTRA_PROJECT = "project_id"
        private const val ACTION_START = "dev.narratr.recording.START"
        private const val ACTION_ARM = "dev.narratr.recording.ARM_OVERLAY"
        private const val ACTION_DISARM = "dev.narratr.recording.DISARM_OVERLAY"
        private const val MICROPHONE_STALL_MS = 3_000L
        private val DIRECT_EXECUTOR = Executor(Runnable::run)
        private val mutableState = MutableStateFlow(CaptureState())
        private val floatingTake = MutableStateFlow<String?>(null)
        internal val overlayTake = floatingTake.asStateFlow()
        private val preparedOverlay = MutableStateFlow<String?>(null)
        internal val readyOverlay = preparedOverlay.asStateFlow()
        private val sampledRoomTone = MutableStateFlow<OverlayRoomTone?>(null)
        internal val overlayRoomTone = sampledRoomTone.asStateFlow()
        private val overlayRequests = MutableSharedFlow<OverlayRequest>(extraBufferCapacity = 4)
        private val storageLock = Mutex()
        val state: StateFlow<CaptureState> = mutableState.asStateFlow()

        /** Start from a visible activity after the user has granted microphone access. */
        fun start(
            context: Context, projectId: String, mode: CaptureMode = CaptureMode.Append,
            roomToneTakeId: String? = null, takeId: String = UUID.randomUUID().toString(),
            showOverlay: Boolean = false,
        ) {
            val next = CaptureState(projectId, takeId, mode, CapturePhase.Starting, roomToneTakeId = roomToneTakeId)
            if (!claimCapture(next, showOverlay)) return
            try {
                context.startForegroundService(Intent(context, RecordingService::class.java)
                    .setAction(ACTION_START).putExtra(EXTRA_TAKE, next.takeId))
            } catch (failure: RuntimeException) {
                mutableState.compareAndSet(next, next.copy(takeId = null, phase = CapturePhase.Failed, message = startError(failure)))
            }
        }

        internal fun armOverlay(context: Context, project: OverlayProject) {
            RecordingOverlayController.arm(project)
            try {
                // The studio stays visible until prepareOverlay has promoted the service.
                context.startService(Intent(context, RecordingService::class.java)
                    .setAction(ACTION_ARM).putExtra(EXTRA_PROJECT, project.id))
            } catch (failure: RuntimeException) {
                RecordingOverlayController.arm(null)
                Toast.makeText(context, startError(failure), Toast.LENGTH_LONG).show()
            }
        }

        internal fun startFromOverlay(projectId: String, action: OverlayStart) {
            overlayRequests.tryEmit(OverlayRequest.Start(projectId, action))
        }

        internal fun controlFromOverlay(command: CaptureCommand, takeId: String) {
            overlayRequests.tryEmit(OverlayRequest.Control(command, takeId))
        }

        private fun claimCapture(next: CaptureState, showOverlay: Boolean): Boolean {
            val previous = mutableState.getAndUpdate { if (it.isActive) it else next }
            if (previous.isActive) return false
            floatingTake.value = next.takeId.takeIf { showOverlay }
            return true
        }

        internal fun enableOverlay(takeId: String) {
            val capture = state.value
            if (capture.isActive && capture.takeId == takeId) floatingTake.value = takeId
        }

        fun command(context: Context, command: CaptureCommand, takeId: String? = state.value.takeId) {
            val current = state.value
            if (takeId == null || current.takeId != takeId) return
            if (current.phase == CapturePhase.Recording || current.phase == CapturePhase.Paused ||
                (current.phase == CapturePhase.Starting && command == CaptureCommand.Cancel)
            ) {
                context.startService(commandIntent(context, takeId, command))
            }
        }

        /** Discard an unused sample or replacement only after Room confirms it has no timeline or history references. */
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
                    val shared = repository.referencesAudio(paths)
                    if (!shared) {
                        for (path in paths) File(directory, path.substringAfterLast('/')).delete()
                        if (!directory.delete()) Log.w(TAG, "Could not remove discarded replacement $takeId")
                    }
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    Log.w(TAG, "Could not clean up discarded replacement $takeId", failure)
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
