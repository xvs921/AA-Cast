package hu.tukor.aacast.car

import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import hu.tukor.aacast.EventLog
import hu.tukor.aacast.R
import hu.tukor.aacast.car.input.ActivityTouches
import hu.tukor.aacast.car.views.CarViews
import hu.tukor.aacast.car.views.CarViews.Companion.PADDING_PX
import hu.tukor.aacast.car.views.ListOverlay
import hu.tukor.aacast.connection.ShellGate
import hu.tukor.aacast.media.VideoStore
import kotlin.concurrent.thread

class CarActivity : ComponentActivity(), CarController.Ui {

    private val handler = Handler(Looper.getMainLooper())
    private val controller by lazy { CarController(this, this) }
    private val link get() = controller.link
    private val views by lazy { CarViews(this) }
    private val touches by lazy { ActivityTouches(link) }

    private lateinit var surfaceView: SurfaceView
    private lateinit var buttons: LinearLayout
    private lateinit var panel: LinearLayout
    private lateinit var panelText: TextView
    private lateinit var panelActions: LinearLayout
    private lateinit var list: ListOverlay
    private lateinit var messageView: TextView
    private lateinit var movedBar: LinearLayout
    private lateinit var movedText: TextView

    private var surfaceSize: Rect? = null
    private var applySurface = Runnable {}
    private val hideMessage = Runnable { messageView.visibility = View.GONE }
    private val hideButtons = Runnable {
        buttons.visibility = View.GONE
        updateArea()
    }

    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) = Unit

        // At startup the surface quickly changes size twice; the second display is created only for the final one.
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            EventLog.log("Car display (activity, #${display?.displayId}): $width×$height")
            handler.removeCallbacks(applySurface)
            applySurface = Runnable {
                surfaceSize = Rect(0, 0, width, height)
                updateArea()
                // At the ~209 dpi of the car activity YouTube would not show its fullscreen player.
                link.setSurface(holder.surface, width, height, DisplayMetrics.DENSITY_DEFAULT)
            }
            handler.postDelayed(applySurface, SURFACE_SETTLE_MS)
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            handler.removeCallbacks(applySurface)
            EventLog.log("Car display gone (activity)")
            link.surfaceDestroyed()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        EventLog.log("Car activity started (display #${display?.displayId})")
        setContentView(buildLayout())
        controller.start()
        refresh()
        showButtons()
    }

    override fun onResume() {
        super.onResume()
        link.resetRecovery()
        refresh()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        controller.release()
        EventLog.log("Car activity finished")
        super.onDestroy()
    }

    override fun requestSurface() {
        surfaceView.visibility = View.GONE
        surfaceView.post { surfaceView.visibility = View.VISIBLE }
    }

    override fun showMessage(text: String) {
        messageView.text = text
        messageView.visibility = View.VISIBLE
        handler.removeCallbacks(hideMessage)
        handler.postDelayed(hideMessage, MESSAGE_MS)
    }

    override fun announce(text: String) = showMessage(text)

    override fun refresh() {
        val state = ShellGate.state()
        if (state != ShellGate.State.READY) return showSetup(state)
        if (controller.overheated) return showOverheat()
        panel.visibility = View.GONE
        controller.openStartupLists(pickerOpen = list.isOpen)
    }

    override fun onShellStateChanged() = refresh()

    override fun onMovedChanged() {
        val message = link.movedMessage
        movedText.text = message
        movedBar.visibility = if (message != null) View.VISIBLE else View.GONE
    }

    override fun openPicker() = list.showAppPicker(controller)

    override fun openVideoList() {
        list.open(getString(R.string.videos_title))
        if (!VideoStore.hasPermission(this)) {
            list.addText(getString(R.string.videos_permission))
            return
        }
        thread {
            val videos = VideoStore.load(this, VIDEO_LIMIT)
            runOnUiThread {
                if (!list.isOpen) return@runOnUiThread
                if (videos.isEmpty()) list.addText(getString(R.string.videos_none))
                videos.forEach(::addVideoRow)
            }
        }
    }

    private fun buildLayout(): View {
        surfaceView = SurfaceView(this).apply {
            holder.addCallback(surfaceCallback)
            setOnTouchListener { _, event ->
                // Keep the picture in place while the user is touching it.
                if (event.actionMasked == MotionEvent.ACTION_DOWN) handler.removeCallbacks(hideButtons)
                touches.onTouch(event)
                if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    showButtons()
                }
                true
            }
        }
        buttons = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            background = views.roundedBackground(alpha = 150, gray = 0, radius = views.buttonPx / 2f)
            addView(button(R.drawable.ic_back) { controller.back() })
            addView(button(R.drawable.ic_rewind) { controller.seekBack() })
            addView(button(R.drawable.ic_play_pause) { controller.playPause() })
            addView(button(R.drawable.ic_forward) { controller.seekForward() })
            addView(button(R.drawable.ic_home) { controller.home() })
        }
        buildPanel()
        list = ListOverlay(this, views, backButton = { onClick -> button(R.drawable.ic_back, onClick) })
        messageView = views.text(20f).apply {
            setBackgroundColor(Color.argb(200, 40, 40, 40))
            setPadding(PADDING_PX, PADDING_PX / 2, PADDING_PX, PADDING_PX / 2)
            visibility = View.GONE
        }
        buildMovedBar()
        return FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                WindowInsets.CONSUMED
            }
            addView(surfaceView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(buttons, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                topMargin = PADDING_PX / 2
                rightMargin = PADDING_PX / 2
            })
            addView(list.view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(panel, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(movedBar, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER).apply {
                leftMargin = PADDING_PX
                rightMargin = PADDING_PX
            })
            addView(messageView, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = PADDING_PX
            })
        }
    }

    private fun buildPanel() {
        panelText = views.text(22f).apply { gravity = Gravity.CENTER }
        panelActions = LinearLayout(this).apply { gravity = Gravity.CENTER }
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            setPadding(PADDING_PX, PADDING_PX, PADDING_PX, PADDING_PX)
            addView(views.text(30f, "AA Cast").apply { gravity = Gravity.CENTER })
            addView(panelText, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = PADDING_PX })
            addView(panelActions, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = PADDING_PX })
        }
    }

    private fun buildMovedBar() {
        movedText = views.text(20f)
        movedBar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = views.roundedBackground(alpha = 200, gray = 40, radius = PADDING_PX / 2f)
            setPadding(PADDING_PX / 2, PADDING_PX / 4, PADDING_PX / 4, PADDING_PX / 4)
            visibility = View.GONE
            addView(movedText)
            addView(
                views.actionButton(getString(R.string.bring_back)) { controller.bringBack() },
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = PADDING_PX / 2 },
            )
        }
    }

    private fun showSetup(state: ShellGate.State) {
        showPanel(ShellGate.carMessage(state))
        if (state == ShellGate.State.FAILED) {
            panelActions.addView(views.actionButton(getString(R.string.retry)) { ShellGate.ensureRunning() })
        }
    }

    private fun showOverheat() {
        showPanel(getString(R.string.car_overheated))
        panelActions.addView(views.actionButton(getString(R.string.restart)) { controller.restartAfterOverheat() })
    }

    private fun showPanel(text: String) {
        panelText.text = text
        panelActions.removeAllViews()
        panel.visibility = View.VISIBLE
    }

    private fun addVideoRow(video: VideoStore.Video) {
        val thumbnail = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        list.addRow(video.name, video.details, thumbnail) {
            list.close()
            link.play(video.uri)
        }
        thread {
            val bitmap = VideoStore.thumbnail(this, video.uri, THUMBNAIL_PX) ?: return@thread
            runOnUiThread { thumbnail.setImageBitmap(bitmap) }
        }
    }

    private fun showButtons() {
        val wasHidden = buttons.visibility != View.VISIBLE
        buttons.visibility = View.VISIBLE
        handler.removeCallbacks(hideButtons)
        handler.postDelayed(hideButtons, BUTTONS_HIDE_MS)
        if (wasHidden) updateArea()
    }

    private fun updateArea() {
        val frame = surfaceSize ?: return
        if (buttons.visibility != View.VISIBLE) return link.setArea(frame)
        val visible = Rect(frame).apply { top = minOf(bottom, PADDING_PX + views.buttonPx) }
        link.setArea(frame, visible)
    }

    private fun button(res: Int, onClick: () -> Unit) = views.iconButton(res) {
        showButtons()
        onClick()
    }

    private companion object {
        const val BUTTONS_HIDE_MS = 10_000L
        const val THUMBNAIL_PX = 160
        const val VIDEO_LIMIT = 50
        const val MESSAGE_MS = 4000L
        const val SURFACE_SETTLE_MS = 300L
    }
}
