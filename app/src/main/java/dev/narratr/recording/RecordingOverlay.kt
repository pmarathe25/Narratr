package dev.narratr.recording

import android.content.Context
import android.content.res.ColorStateList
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
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import dev.narratr.R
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
        dp(184), WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT,
    ).apply {
        // Drag distances use physical screen coordinates in both layout directions.
        @Suppress("RtlHardcoded")
        val anchor = Gravity.TOP or Gravity.LEFT
        gravity = anchor
        x = preferences.getInt("x", dp(12))
        y = preferences.getInt("y", dp(80))
        title = context.getString(R.string.capture_overlay_title)
    }
    private var panel: ScrollView? = null
    private var header: TextView? = null
    private var pause: Button? = null
    private var mark: Button? = null
    private var finish: Button? = null

    fun update(capture: CaptureState, appVisible: Boolean) {
        val allowed = !appVisible && Settings.canDrawOverlays(context)
        if (!capture.showsFloatingControls(appVisible, allowed)) {
            close()
            return
        }
        if (panel == null) attach()
        header?.let {
            val message = capture.statusAndTime(context)
            if (it.text != message) it.text = message
        }
        val saving = capture.phase == CapturePhase.Saving
        pause?.setText(capture.pauseLabel)
        pause?.visibility = if (saving) View.GONE else View.VISIBLE
        mark?.visibility = if (capture.mode == CaptureMode.Append && !saving) View.VISIBLE else View.GONE
        finish?.setText(capture.mode.finishLabel)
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
        val container = ScrollView(windowContext).apply {
            background = rounded(windowContext.getColor(R.color.narratr_surface_container_high))
            elevation = dp(8).toFloat()
        }
        val rows = LinearLayout(windowContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(8))
        }
        container.addView(rows)
        header = Button(windowContext, null, android.R.attr.borderlessButtonStyle).apply {
            configureRow()
            isAllCaps = false
            setTextColor(windowContext.getColor(R.color.narratr_primary))
            tooltipText = context.getString(R.string.capture_move_tip)
            setOnClickListener { nextCorner(container) }
            ViewCompat.replaceAccessibilityAction(
                this, AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK,
                context.getString(R.string.capture_move_action),
            ) { view, _ -> view.performClick() }
            setOnTouchListener(movePanel(container))
        }
        pause = control(R.string.capture_pause, CaptureCommand.PauseResume)
        mark = control(R.string.capture_new_section, CaptureCommand.NewSection)
        finish = control(R.string.capture_finish, CaptureCommand.Finish)
        rows.addView(header)
        rows.addView(pause)
        rows.addView(finish)
        rows.addView(mark)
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

    private fun TextView.configureRow() {
        minHeight = dp(48)
        minWidth = 0
        setPadding(dp(8), dp(4), dp(8), dp(4))
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        textAlignment = View.TEXT_ALIGNMENT_GRAVITY
        setTextColor(windowContext.getColor(R.color.narratr_on_surface))
        textSize = 14f
        isSoundEffectsEnabled = false
        val ripple = ColorUtils.setAlphaComponent(windowContext.getColor(R.color.narratr_on_surface), 48)
        background = RippleDrawable(ColorStateList.valueOf(ripple), null, rounded(-1))
    }

    private fun control(label: Int, command: CaptureCommand) =
        Button(windowContext, null, android.R.attr.borderlessButtonStyle).apply {
            configureRow()
            isAllCaps = false
            setText(label)
            setOnClickListener { onControl(command) }
        }

    private fun nextCorner(container: View) {
        val (right, bottom) = limits(container)
        val atLeft = parameters.x <= right / 2
        val atTop = parameters.y <= bottom / 2
        parameters.x = if (atTop) right else 0
        parameters.y = if (atLeft) 0 else bottom
        move(container)
        savePosition()
    }

    private fun savePosition() {
        preferences.edit().putInt("x", parameters.x).putInt("y", parameters.y).apply()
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
                    view.parent?.requestDisallowInterceptTouchEvent(true)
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
                    if (dragging) savePosition()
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

    private fun limits(container: View): Pair<Int, Int> {
        val (width, height) = if (Build.VERSION.SDK_INT >= 30) {
            val metrics = windows.currentWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            (metrics.bounds.width() - insets.left - insets.right) to
                (metrics.bounds.height() - insets.top - insets.bottom)
        } else {
            @Suppress("DEPRECATION")
            DisplayMetrics().also { windows.defaultDisplay.getMetrics(it) }.let { it.widthPixels to it.heightPixels }
        }
        return (width - container.width).coerceAtLeast(0) to (height - container.height).coerceAtLeast(0)
    }

    private fun clampPosition(container: View): Boolean {
        val (right, bottom) = limits(container)
        val x = parameters.x.coerceIn(0, right)
        val y = parameters.y.coerceIn(0, bottom)
        val changed = x != parameters.x || y != parameters.y
        parameters.x = x
        parameters.y = y
        return changed
    }

    private fun rounded(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = windowContext.resources.getDimension(R.dimen.narratr_corner_medium)
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).roundToInt()
}
