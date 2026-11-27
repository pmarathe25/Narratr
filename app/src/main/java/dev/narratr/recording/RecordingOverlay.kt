package dev.narratr.recording

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

internal class RecordingOverlay(
    private val context: Context,
    private val onControl: (CaptureCommand) -> Unit,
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
        dp(172), WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        x = preferences.getInt("x", dp(12))
        y = preferences.getInt("y", dp(80))
        title = "Narratr recording controls"
    }
    private var panel: LinearLayout? = null
    private var header: TextView? = null
    private var pause: TextView? = null
    private var mark: TextView? = null
    private var finish: TextView? = null

    fun update(capture: CaptureState) {
        if (!Settings.canDrawOverlays(context) || capture.phase !in visiblePhases) {
            close()
            return
        }
        if (panel == null) attach()
        header?.let {
            val message = when (capture.phase) {
                CapturePhase.Paused -> "Paused · ${elapsed(capture.capturedFrames)}"
                CapturePhase.Recording -> "Recording · ${elapsed(capture.capturedFrames)}"
                else -> "Saving recording…"
            }
            if (it.text != message) it.text = message
        }
        val saving = capture.phase == CapturePhase.Saving
        pause?.text = if (capture.phase == CapturePhase.Paused) "Resume" else "Pause"
        pause?.visibility = if (saving) View.GONE else View.VISIBLE
        mark?.visibility = if (capture.mode == CaptureMode.Append && !saving) View.VISIBLE else View.GONE
        finish?.text = when (capture.mode) {
            CaptureMode.Retake -> "Finish retake"
            is CaptureMode.RoomTone -> "Finish sample"
            else -> "Finish session"
        }
        finish?.visibility = if (saving) View.GONE else View.VISIBLE
    }

    fun close() {
        panel?.let { runCatching { windows.removeViewImmediate(it) } }
        panel = null
        header = null
        pause = null
        mark = null
        finish = null
    }

    fun reposition() {
        panel?.let { if (clampPosition(it)) move(it) }
    }

    private fun attach() {
        val container = LinearLayout(windowContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(8))
            background = rounded(Color.rgb(29, 32, 37))
            elevation = dp(8).toFloat()
        }
        header = row().apply {
            setTextColor(Color.rgb(198, 226, 255))
            tooltipText = "Drag to move the recording controls"
            setOnTouchListener(movePanel(container))
        }
        pause = control("Pause", CaptureCommand.PauseResume)
        mark = control("New section", CaptureCommand.NewSection)
        finish = control("Finish session", CaptureCommand.Finish)
        container.addView(header)
        container.addView(pause)
        container.addView(mark)
        container.addView(finish)
        try {
            windows.addView(container, parameters)
            panel = container
            container.addOnLayoutChangeListener { _, _, _, right, bottom, _, _, oldRight, oldBottom ->
                if ((right != oldRight || bottom != oldBottom) && clampPosition(container)) {
                    container.post { if (panel === container) move(container) }
                }
            }
        } catch (_: RuntimeException) {
            // The user or system may revoke display-over-apps access while recording.
            close()
        }
    }

    private fun row() = TextView(windowContext).apply {
        minHeight = dp(48)
        setPadding(dp(8), 0, dp(8), 0)
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        setTextColor(Color.WHITE)
        textSize = 14f
    }

    private fun control(label: String, command: CaptureCommand) = row().apply {
        text = label
        isSoundEffectsEnabled = false
        background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, rounded(Color.WHITE))
        setOnClickListener { onControl(command) }
    }

    private fun movePanel(container: View) = object : View.OnTouchListener {
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private var startX = 0
        private var startY = 0
        private var downX = 0f
        private var downY = 0f
        private var dragging = false

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = parameters.x
                    startY = parameters.y
                    downX = event.rawX
                    downY = event.rawY
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    dragging = dragging || abs(dx) > touchSlop || abs(dy) > touchSlop
                    if (dragging) {
                        parameters.x = startX + dx.roundToInt()
                        parameters.y = startY + dy.roundToInt()
                        clampPosition(container)
                        move(container)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (dragging) preferences.edit().putInt("x", parameters.x).putInt("y", parameters.y).apply()
                    else view.performClick()
                }
                MotionEvent.ACTION_CANCEL -> Unit
                else -> return false
            }
            return true
        }
    }

    private fun move(container: View) {
        try {
            windows.updateViewLayout(container, parameters)
        } catch (_: RuntimeException) {
            close()
        }
    }

    private fun clampPosition(container: View): Boolean {
        val (width, height) = if (Build.VERSION.SDK_INT >= 30) {
            windows.currentWindowMetrics.bounds.let { it.width() to it.height() }
        } else {
            @Suppress("DEPRECATION")
            DisplayMetrics().also { windows.defaultDisplay.getMetrics(it) }.let { it.widthPixels to it.heightPixels }
        }
        val x = parameters.x.coerceIn(0, (width - container.width).coerceAtLeast(0))
        // Leave room for the system navigation and status bars.
        val y = parameters.y.coerceIn(0, (height - container.height - dp(64)).coerceAtLeast(0))
        val changed = x != parameters.x || y != parameters.y
        parameters.x = x
        parameters.y = y
        return changed
    }

    private fun rounded(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(12).toFloat()
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).roundToInt()

    private companion object {
        val visiblePhases = setOf(CapturePhase.Recording, CapturePhase.Paused, CapturePhase.Saving)
    }
}
