package dev.narratr.recording

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.accessibility.AccessibilityManager
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import dev.narratr.R
import dev.narratr.audio.RoomToneQuality
import dev.narratr.data.Section
import kotlin.math.roundToInt

internal class RecordingOverlay(
    private val context: Context,
    private val onStart: (String, OverlayStart) -> Unit = { _, _ -> },
    private val onControl: (CaptureCommand, String) -> Unit,
) {
    private val windowContext by lazy {
        if (Build.VERSION.SDK_INT >= 30) {
            val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
            display?.let {
                context.createDisplayContext(it).createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
            } ?: context
        } else context
    }
    private val windows by lazy { requireNotNull(windowContext.getSystemService(WindowManager::class.java)) }
    private val preferences = context.getSharedPreferences("recording_overlay", Context.MODE_PRIVATE)
    private val parameters = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT,
    ).apply {
        // Stored offsets and horizontal drag distances use physical screen coordinates in both layout directions.
        gravity = Gravity.TOP or Gravity.LEFT
        x = preferences.getInt("x", dp(12))
        y = preferences.getInt("y", dp(80))
        title = "Narratr recording controls"
    }
    private var panel: Strip? = null

    fun update(capture: CaptureState) {
        if (capture.phase !in visiblePhases) {
            close()
            return
        }
        show()?.update(capture)
    }

    fun ready(project: OverlayProject, sample: OverlayRoomTone?) {
        show()?.ready(project, sample)
    }

    private fun show(): Strip? {
        if (!Settings.canDrawOverlays(context)) {
            close()
            return null
        }
        return panel ?: Strip().also {
            try {
                windows.addView(it, parameters)
                panel = it
            } catch (_: RuntimeException) {
                // Permission or the display can disappear between the check and addView.
                return null
            }
        }
    }

    fun close() {
        val strip = panel ?: return
        panel = null
        runCatching { windows.removeViewImmediate(strip) }
    }

    fun reposition() {
        panel?.let { move(it, parameters.x, parameters.y) }
    }

    private fun availableArea(strip: Strip): Rect {
        if (Build.VERSION.SDK_INT >= 30) {
            val metrics = windows.currentWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            val bounds = metrics.bounds
            return Rect(bounds.left + insets.left, bounds.top + insets.top,
                bounds.right - insets.right, bounds.bottom - insets.bottom)
        }
        return Rect().also {
            strip.getWindowVisibleDisplayFrame(it)
            if (it.isEmpty) {
                @Suppress("DEPRECATION")
                windows.defaultDisplay.getRectSize(it)
            }
        }
    }

    private fun move(strip: Strip, x: Int, y: Int) {
        if (panel !== strip || strip.width == 0) return
        val area = availableArea(strip)
        val left = x.coerceIn(0, (area.width() - strip.width).coerceAtLeast(0))
        val top = y.coerceIn(0, (area.height() - strip.height).coerceAtLeast(0))
        if (left == parameters.x && top == parameters.y) return
        parameters.x = left
        parameters.y = top
        try {
            windows.updateViewLayout(strip, parameters)
        } catch (_: RuntimeException) {
            close()
        }
    }

    private fun savePosition() {
        preferences.edit().putInt("x", parameters.x).putInt("y", parameters.y).apply()
    }

    private inner class Strip : LinearLayout(windowContext) {
        private val caption = label(11f)
        private val time = label(14f).apply {
            typeface = Typeface.create(typeface, 600, false)
            fontFeatureSettings = "tnum"
        }
        private val status = LinearLayout(windowContext).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            tooltipText = "Drag to move"
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            addView(caption)
            addView(time)
        }
        private val section = button(CaptureCommand.NewSection)
        private val roomTone = button { readyProject?.let { onStart(it.id, OverlayStart.RoomTone) } }
        private val pause = button {
            val project = readyProject
            if (project != null) onStart(project.id, OverlayStart.Take) else send(CaptureCommand.PauseResume)
        }
        private val finish = button(CaptureCommand.Finish)
        private val discard = button {
            val project = readyProject
            if (project != null) onStart(project.id, OverlayStart.DiscardSample) else send(CaptureCommand.Cancel)
        }
        private var latest: CaptureState? = null
        private var readyProject: OverlayProject? = null
        private var confirmation: Section? = null
        private val clearConfirmation = Runnable {
            confirmation = null
            latest?.let(::render)
        }
        private val slop = ViewConfiguration.get(windowContext).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var originX = 0
        private var originY = 0
        private var dragging = false
        private var multiplePointers = false

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
            background = rounded(Color.rgb(26, 37, 32)).apply { setStroke(dp(1), Color.rgb(68, 87, 75)) }
            elevation = dp(4).toFloat()
            addView(ImageView(windowContext).apply {
                setImageResource(R.drawable.overlay_grip)
                setColorFilter(MUTED)
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }, dp(18), dp(20))
            addView(status, LayoutParams(dp(94), LayoutParams.WRAP_CONTENT))
            addView(section, dp(48), dp(48))
            addView(roomTone, dp(48), dp(48))
            addView(pause, dp(48), dp(48))
            addView(finish, dp(48), dp(48))
            addView(discard, dp(48), dp(48))
            minimumHeight = dp(48)
            ViewCompat.addAccessibilityAction(status, "Move to other side") { _, _ ->
                val right = availableArea(this).width() - width
                move(this, if (parameters.x < right / 2) right else 0, parameters.y)
                savePosition()
                true
            }
            ViewCompat.addAccessibilityAction(status, "Move to other end of page") { _, _ ->
                val bottom = availableArea(this).height() - height
                move(this, parameters.x, if (parameters.y < bottom / 2) bottom else 0)
                savePosition()
                true
            }
            addOnLayoutChangeListener { _, _, _, right, bottom, _, _, oldRight, oldBottom ->
                if (right != oldRight || bottom != oldBottom) post { if (panel === this) reposition() }
            }
        }

        fun update(capture: CaptureState) {
            readyProject = null
            val previous = latest
            latest = capture
            val marker = capture.sections.lastOrNull()
            if (previous?.phase != capture.phase || previous.takeId != capture.takeId) {
                removeCallbacks(clearConfirmation)
                confirmation = null
            }
            if (previous != null && previous.takeId == capture.takeId && capture.phase != CapturePhase.Saving &&
                marker != null && marker.id != previous.sections.lastOrNull()?.id
            ) {
                confirmation = marker
                removeCallbacks(clearConfirmation)
                val accessibility = windowContext.getSystemService(AccessibilityManager::class.java)
                val timeout = accessibility?.getRecommendedTimeoutMillis(
                    2500, AccessibilityManager.FLAG_CONTENT_TEXT or AccessibilityManager.FLAG_CONTENT_ICONS,
                ) ?: 2500
                postDelayed(clearConfirmation, timeout.toLong())
                announceForAccessibility("${marker.title} added at ${elapsed(marker.frame)}")
            }
            render(capture)
        }

        fun ready(project: OverlayProject, sample: OverlayRoomTone?) {
            readyProject = project
            latest = null
            removeCallbacks(clearConfirmation)
            confirmation = null
            val label = if (project.selection == null) "Ready to record" else "Record selection"
            val warning = when (sample?.quality) {
                RoomToneQuality.CLIPPED -> "Sample too loud"
                RoomToneQuality.UNSTEADY -> "Unsteady sample"
                else -> null
            }
            caption.text = when {
                warning != null -> warning
                sample?.usable == true -> "Sample ready"
                sample?.error != null -> "Sample unavailable"
                project.promptForRoomTone -> "Room tone"
                else -> label
            }
            caption.setTextColor(if (warning != null || sample?.error != null) CORAL else MUTED)
            time.text = if (warning != null) "Retake or keep" else project.title
            status.contentDescription = listOfNotNull(caption.text.toString(), sample?.error, project.title, "Drag to move")
                .joinToString(". ")
            section.visibility = GONE
            finish.visibility = GONE
            roomTone.visibility = if (project.promptForRoomTone) VISIBLE else GONE
            roomTone.show(R.drawable.ic_noise,
                if (sample == null) "Record background sample" else "Retake background sample")
            discard.visibility = if (sample?.takeId != null) VISIBLE else GONE
            discard.show(R.drawable.ic_delete_project, "Discard sample", CORAL)
            pause.visibility = VISIBLE
            val action = when {
                warning != null -> if (project.selection == null) "Keep sample and record" else "Keep sample and record selection"
                sample?.usable == true -> if (project.selection == null) "Start narration" else "Start replacement"
                project.promptForRoomTone -> if (project.selection == null) "Skip sample and record" else "Skip sample and record selection"
                project.selection == null -> "Start recording"
                else -> "Record take for selection"
            }
            pause.show(R.drawable.overlay_record, action, CORAL)
        }

        private fun render(capture: CaptureState) {
            val starting = capture.phase == CapturePhase.Starting
            val paused = capture.phase == CapturePhase.Paused
            val saving = capture.phase == CapturePhase.Saving
            val recordingControls = !starting && !saving
            val timedSample = capture.mode == CaptureMode.RoomTone()
            val marker = confirmation
            val state = when {
                marker != null -> "${marker.title} added"
                starting -> "Opening mic"
                saving -> "Saving"
                paused -> "Paused"
                timedSample -> "Room sound"
                capture.mode == CaptureMode.Retake -> "Replacement"
                else -> "Recording"
            }
            val timestamp = if (timedSample) "${elapsed(capture.capturedFrames)} / ${elapsed(RecordingService.BACKGROUND_SAMPLE_FRAMES)}"
                else elapsed(marker?.frame ?: capture.capturedFrames)
            if (caption.text != state) caption.text = state
            if (time.text != timestamp) time.text = timestamp
            val tone = when {
                marker != null -> CONFIRMED
                paused || saving -> MUTED
                else -> CORAL
            }
            caption.setTextColor(tone)
            status.contentDescription = "$state, $timestamp. Drag to move"
            section.visibility = if (capture.mode == CaptureMode.Append && recordingControls) VISIBLE else GONE
            roomTone.visibility = GONE
            pause.visibility = if (recordingControls && (!timedSample || paused)) VISIBLE else GONE
            finish.visibility = if (recordingControls && !timedSample) VISIBLE else GONE
            discard.visibility = if (!saving && capture.mode != CaptureMode.Append) VISIBLE else GONE
            discard.show(R.drawable.ic_delete_project, if (timedSample) "Discard sample" else "Discard retake", CORAL)
            section.show(if (marker == null) R.drawable.overlay_section else R.drawable.overlay_check, "New section",
                if (marker == null) PAPER else CONFIRMED)
            if (paused) pause.show(R.drawable.overlay_record, if (timedSample) "Resume sample" else "Resume recording", CORAL)
            else pause.show(R.drawable.overlay_pause, "Pause")
            val finishLabel = when (capture.mode) {
                CaptureMode.Retake -> "Finish retake"
                is CaptureMode.RoomTone -> "Finish sample"
                else -> "Finish session"
            }
            finish.show(R.drawable.overlay_finish, finishLabel, CORAL)
        }

        private fun label(sp: Float) = TextView(windowContext).apply {
            typeface = windowContext.resources.getFont(R.font.dm_sans)
            textSize = sp
            setTextColor(PAPER)
            includeFontPadding = false
            setSingleLine()
            ellipsize = TextUtils.TruncateAt.END
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        private fun send(command: CaptureCommand) {
            latest?.takeId?.let { onControl(command, it) }
        }

        private fun button(command: CaptureCommand) = button { send(command) }

        private fun button(onClick: () -> Unit) = ImageButton(windowContext).apply {
            val inset = dp(13)
            setPadding(inset, inset, inset, inset)
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = RippleDrawable(ColorStateList.valueOf(0x44ffffff), null, rounded(Color.WHITE))
            isSoundEffectsEnabled = false
            setOnClickListener { onClick() }
        }

        private fun ImageButton.show(icon: Int, label: String, color: Int = PAPER) {
            if (tag != icon) {
                setImageResource(icon)
                setColorFilter(color)
                tag = icon
            }
            if (contentDescription != label) {
                contentDescription = label
                tooltipText = label
            }
        }

        // Let the buttons handle a normal tap. Once a drag wins, cancel the pressed button
        // and use raw screen coordinates so moving the window never moves our touch origin.
        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    originX = parameters.x
                    originY = parameters.y
                    dragging = false
                    multiplePointers = false
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (!dragging && !multiplePointers) cancelTap(event)
                    multiplePointers = true
                }
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> if (!multiplePointers) {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!dragging && dx * dx + dy * dy > slop * slop) {
                        dragging = true
                        cancelTap(event)
                    }
                    if (dragging) move(this, originX + dx.roundToInt(), originY + dy.roundToInt())
                }
            }
            if (dragging && (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL)) {
                savePosition()
            }
            if (!dragging && !multiplePointers) super.dispatchTouchEvent(event)
            return true
        }

        private fun cancelTap(event: MotionEvent) {
            val cancel = MotionEvent.obtain(event)
            cancel.action = MotionEvent.ACTION_CANCEL
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
        }

        override fun onDetachedFromWindow() {
            removeCallbacks(clearConfirmation)
            super.onDetachedFromWindow()
        }
    }

    private fun rounded(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(18).toFloat()
    }

    private fun dp(value: Int): Int = (value * windowContext.resources.displayMetrics.density).roundToInt()

    private companion object {
        val PAPER = Color.rgb(240, 244, 236)
        val MUTED = Color.rgb(169, 185, 174)
        val CORAL = Color.rgb(255, 160, 133)
        val CONFIRMED = Color.rgb(173, 231, 197)
        val visiblePhases = setOf(CapturePhase.Starting, CapturePhase.Recording, CapturePhase.Paused, CapturePhase.Saving)
    }
}
