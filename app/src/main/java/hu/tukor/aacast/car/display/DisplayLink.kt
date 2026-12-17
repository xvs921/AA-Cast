package hu.tukor.aacast.car.display

import android.content.Context
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Surface
import hu.tukor.aacast.EventLog
import hu.tukor.aacast.Prefs
import hu.tukor.aacast.R
import hu.tukor.aacast.background.CarEvents
import hu.tukor.aacast.car.CarApps
import hu.tukor.aacast.connection.ShellClient
import hu.tukor.aacast.connection.ShellGate
import hu.tukor.aacast.media.SharedVideo
import hu.tukor.aacast.shell.DisplaySlot
import hu.tukor.aacast.shell.ShellProtocol

class DisplayLink(
    private val context: Context,
    private val requestSurface: () -> Unit,
    private val showMessage: (String) -> Unit,
    private val onMovedChanged: () -> Unit,
) {

    private val handler = Handler(Looper.getMainLooper())
    private val pm = context.packageManager

    private val video = Pane(DisplaySlot.VIDEO)
    private val map = Pane(DisplaySlot.MAP)
    private val panes = listOf(video, map)

    private var surface: Surface? = null
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var dpi = 0
    private var frame: Rect? = null
    private var visible: Rect? = null
    private var areaTimedOut = false

    private var overlay: SurfaceOverlay? = null
    private var renderer: SecondRenderer? = null
    private var rendererTarget: Surface? = null
    private var displayClient: ShellClient? = null
    private var inputPermissionWarningShown = false

    private var stopped = false
    private var released = false
    private var mapOn = Prefs.mapEnabled(context)
    private var mapPausedForHeat = false

    private val watchdog = AppWatchdog(context, handler, WatchdogHost())
    private val recovery = OutputRecovery(
        handler,
        retry = {
            detachRenderer()
            requestSurface()
            attach()
        },
        framesDelivered = { renderer?.framesDelivered == true },
        showStuckMessage = { showMessage(context.getString(R.string.picture_stuck)) },
    )

    private val areaTimeout = Runnable {
        if (frame != null || released) return@Runnable
        EventLog.log("The picture area did not arrive, using the whole surface")
        areaTimedOut = true
        attach()
    }
    private val sharedListener: () -> Boolean = { onVideoShared() }
    private val phoneLockedListener: () -> Unit = { watchdog.onPhoneLocked() }
    private val warmingListener: () -> Unit = { pauseMapForHeat() }
    private val thermalOkListener: () -> Unit = { restoreMapAfterHeat() }

    var currentApp: String? = Prefs.lastApp(context)?.takeIf { CarApps.isLaunchable(pm, it) }
        private set

    var videoStarted = false
        private set

    var focusSlot = DisplaySlot.VIDEO
        private set

    var mapEnabled: Boolean
        get() = mapOn
        set(value) {
            mapPausedForHeat = false
            if (value == mapOn) {
                Prefs.setMapEnabled(context, value)
                return
            }
            setMapOn(value, persist = true)
        }

    val appMoved: Boolean get() = watchdog.anyMoved()

    val videoMoved: Boolean get() = watchdog.isMoved(DisplaySlot.VIDEO)

    val movedMessage: String?
        get() {
            val names = panes.filter { watchdog.isMoved(it.slot) }.mapNotNull(::watchedPackage).map(::appLabel)
            if (names.isEmpty()) return null
            return context.getString(R.string.moved_to_phone, names.joinToString(context.getString(R.string.list_and)))
        }

    init {
        CarEvents.onVideoShared.add(sharedListener)
        CarEvents.onPhoneLocked.add(phoneLockedListener)
        CarEvents.onWarming.add(warmingListener)
        CarEvents.onThermalOk.add(thermalOkListener)
    }

    fun setSurface(surface: Surface, width: Int, height: Int, dpi: Int) {
        this.surface = surface
        surfaceWidth = width
        surfaceHeight = height
        this.dpi = dpi
        attach()
    }

    fun surfaceDestroyed() {
        surface = null
        detachRenderer()
    }

    fun setArea(frame: Rect, visible: Rect = frame) {
        handler.removeCallbacks(areaTimeout)
        if (frame == this.frame && visible == this.visible) return
        if (frame != this.frame) EventLog.log("Picture area: $frame")
        this.frame = Rect(frame)
        this.visible = Rect(visible)
        attach()
    }

    fun resetRecovery() = recovery.reset()

    fun showOverlay(newOverlay: SurfaceOverlay) {
        overlay?.release()
        overlay = newOverlay
        attach()
    }

    fun hideOverlay() {
        val current = overlay ?: return
        overlay = null
        current.release()
        renderer?.setArea(OVERLAY_LAYER, null, 0, 0)
    }

    fun stop() {
        stopped = true
        panes.forEach(::resetPane)
    }

    fun resume() {
        stopped = false
        attach()
    }

    fun release() {
        released = true
        CarEvents.onVideoShared.remove(sharedListener)
        CarEvents.onPhoneLocked.remove(phoneLockedListener)
        CarEvents.onWarming.remove(warmingListener)
        CarEvents.onThermalOk.remove(thermalOkListener)
        watchdog.release()
        handler.removeCallbacksAndMessages(null)
        overlay?.release()
        overlay = null
        detachRenderer()
        send { release() }
        panes.forEach(::resetPane)
    }

    fun attach() {
        if (stopped) return
        val surface = surface ?: return
        val client = ShellGate.client ?: return
        // The exact area arrives about half a second after the surface; waiting avoids a resize.
        if (frame == null && !areaTimedOut) {
            handler.removeCallbacks(areaTimeout)
            handler.postDelayed(areaTimeout, AREA_WAIT_MS)
            return
        }
        val frame = frame ?: Rect(0, 0, surfaceWidth, surfaceHeight)
        if (displayClient !== client) {
            panes.forEach(::resetPane)
            displayClient = client
            inputPermissionWarningShown = false
        }
        val renderer = rendererFor(surface) ?: return
        val mapComponent = CarApps.launcherComponent(pm, CarApps.MAPS)
        val layout = PaneLayout.compute(frame, visible ?: frame, withMap = mapEnabled && mapComponent != null)
        val videoComponent = currentApp?.takeIf { it != CarApps.SAMSUNG_VIDEO }?.let { CarApps.launcherComponent(pm, it) }
        show(client, renderer, video, layout.videoDisplay, layout.videoDrawn, videoComponent)
        show(client, renderer, map, layout.map, layout.map, mapComponent)
        drawOverlay(renderer, frame)
        watchdog.schedule()
    }

    fun toDisplay(x: Float, y: Float): DisplayPoint? {
        val pane = panes.firstOrNull { it.drawn?.contains(x.toInt(), y.toInt()) == true && it.size != null }
            ?: return null
        focusSlot = pane.slot
        return pane.toDisplay(x, y)
    }

    fun toDisplayIn(slot: Int, x: Float, y: Float): DisplayPoint? = pane(slot).toDisplay(x, y)

    fun displaySize(slot: Int): Rect? = pane(slot).size

    fun launch(pkg: String) {
        if (pkg == currentApp && videoMoved) return bringBack()
        select(pkg)
        if (pkg == CarApps.SAMSUNG_VIDEO) return
        val component = CarApps.launcherComponent(pm, pkg) ?: return EventLog.log("No launcher activity: $pkg")
        sendToVideoDisplay { launch(component) }
    }

    fun play(uri: Uri) {
        EventLog.log("Playing video: $uri")
        videoStarted = true
        sendToVideoDisplay { play(uri.toString(), CarApps.SAMSUNG_PLAYER) }
    }

    fun bringBack() {
        for (moved in watchdog.takeMovedApps()) {
            val pane = pane(moved.slot)
            val pkg = watchedPackage(pane) ?: continue
            EventLog.log("Back to the car: $pkg (${pane.name})")
            val client = ShellGate.client ?: continue
            val taskMoved = moved.taskId != null && moved.movable && try {
                client.moveTask(pane.slot, moved.taskId)
                true
            } catch (e: Exception) {
                EventLog.log("Move failed, relaunching: ${e.message}")
                false
            }
            if (!taskMoved) relaunch(pane.slot, pkg)
        }
        onMovedChanged()
    }

    fun send(block: ShellClient.() -> Unit) {
        val client = ShellGate.client ?: return
        try {
            client.block()
        } catch (e: Exception) {
            EventLog.log("Shell call error: $e")
            if (!inputPermissionWarningShown && e.message?.contains("INJECT_EVENTS") == true) {
                inputPermissionWarningShown = true
                showMessage(context.getString(R.string.car_input_permission_denied))
            }
        }
    }

    private fun show(client: ShellClient, renderer: SecondRenderer, pane: Pane, size: Rect?, area: Rect?, component: String?) {
        pane.drawn = area
        if (size == null || area == null) return renderer.setArea(pane.slot, null, 0, 0)
        val width = size.width()
        val height = size.height()
        renderer.setArea(pane.slot, area, width, height)
        val input = renderer.inputSurface(pane.slot)
        try {
            if (pane.displayId == null) {
                createDisplay(client, pane, input, width, height, component)
            } else {
                resizeDisplay(client, pane, width, height)
                client.setSurface(pane.slot, input)
            }
        } catch (e: Exception) {
            EventLog.log("Second display error (${pane.name}): $e")
        }
    }

    private fun drawOverlay(renderer: SecondRenderer, area: Rect) {
        val overlay = overlay ?: return renderer.setArea(OVERLAY_LAYER, null, 0, 0)
        renderer.setArea(OVERLAY_LAYER, area, area.width(), area.height())
        try {
            overlay.attach(renderer.inputSurface(OVERLAY_LAYER), area, dpi)
        } catch (e: Exception) {
            EventLog.log("List display error: $e")
        }
    }

    private fun createDisplay(client: ShellClient, pane: Pane, input: Surface, width: Int, height: Int, component: String?) {
        pane.displayId = client.create(pane.slot, input, width, height, dpi)
        pane.size = Rect(0, 0, width, height)
        EventLog.log("Second display created (${pane.name}, #${pane.displayId}): ${width}×$height, $dpi dpi")
        if (pane === video && playSharedVideo()) return
        val pkg = component?.substringBefore('/') ?: watchedPackage(pane)
        val unparked = pkg != null && runCatching { client.unpark(pane.slot, pkg) }.getOrDefault(false)
        if (unparked) {
            EventLog.log("Parked app restored (${pane.name}): $pkg")
            watchdog.reset(pane.slot)
        } else {
            component?.let { client.launch(it, pane.slot) }
        }
    }

    private fun resizeDisplay(client: ShellClient, pane: Pane, width: Int, height: Int) {
        if (pane.size?.width() == width && pane.size?.height() == height) return
        client.resize(pane.slot, width, height, dpi)
        pane.size = Rect(0, 0, width, height)
        EventLog.log("Second display resized (${pane.name}): ${width}×$height")
    }

    private fun rendererFor(surface: Surface): SecondRenderer? {
        if (rendererTarget !== surface) {
            detachRenderer()
            renderer = try {
                SecondRenderer(surface, surfaceWidth, surfaceHeight, panes.size + 1) { handler.post(::onOutputLost) }
            } catch (e: IllegalStateException) {
                EventLog.log("Renderer error: ${e.cause ?: e}")
                return null
            }
            rendererTarget = surface
        }
        return renderer
    }

    private fun detachRenderer() {
        if (renderer != null) panes.filter { it.displayId != null }.forEach { pane -> send { setSurface(pane.slot, null) } }
        overlay?.detach()
        renderer?.release()
        renderer = null
        rendererTarget = null
    }

    private fun onOutputLost() {
        if (surface != null) recovery.onOutputLost()
    }

    private fun select(pkg: String) {
        if (watchdog.forget(DisplaySlot.VIDEO)) onMovedChanged()
        currentApp = pkg
        videoStarted = false
        Prefs.setLastApp(context, pkg)
    }

    private fun onVideoShared(): Boolean {
        if (released) return false
        if (!stopped && surface != null && video.displayId != null && ShellGate.client != null) playSharedVideo()
        return true
    }

    private fun playSharedVideo(): Boolean {
        val shared = SharedVideo.take(context) ?: return false
        EventLog.log("Starting video sent from the phone: $shared")
        showMessage(context.getString(R.string.video_from_phone))
        when (shared) {
            is SharedVideo.YouTube -> {
                select(CarApps.YOUTUBE)
                sendToVideoDisplay { openUrl(shared.url, CarApps.YOUTUBE) }
            }
            is SharedVideo.File -> {
                select(CarApps.SAMSUNG_VIDEO)
                play(shared.uri)
            }
        }
        return true
    }

    private fun setMapOn(value: Boolean, persist: Boolean) {
        if (value == mapOn) return
        mapOn = value
        if (persist) Prefs.setMapEnabled(context, value)
        EventLog.log("Maps on the left: ${if (value) "on" else "off"}")
        if (!value && map.displayId != null) {
            send { release(DisplaySlot.MAP) }
            resetPane(map)
        }
        attach()
    }

    private fun pauseMapForHeat() {
        if (released || !mapOn) return
        mapPausedForHeat = true
        EventLog.log("Warming up: Maps turned off (saving battery)")
        setMapOn(false, persist = false)
        showMessage(context.getString(R.string.map_off_warm, appLabel(CarApps.MAPS)))
    }

    private fun restoreMapAfterHeat() {
        if (released || !mapPausedForHeat) return
        mapPausedForHeat = false
        if (!Prefs.mapEnabled(context)) return
        EventLog.log("Cooled down: Maps turned back on")
        setMapOn(true, persist = false)
    }

    private fun sendToVideoDisplay(block: ShellClient.() -> Unit) {
        val client = ShellGate.client ?: return
        try {
            client.block()
        } catch (e: Exception) {
            if (e.message?.contains(ShellProtocol.NO_DISPLAY) != true) return EventLog.log("Launch failed: ${e.message}")
            EventLog.log("The second display is gone, creating a new one")
            resetPane(video)
            attach()
            try {
                ShellGate.client?.block()
            } catch (retry: Exception) {
                EventLog.log("Launch failed: ${retry.message}")
            }
        }
    }

    private fun watchedPackage(pane: Pane): String? = when {
        pane === video -> currentApp
        pane.drawn != null -> CarApps.MAPS
        else -> null
    }

    private fun relaunch(slot: Int, pkg: String) {
        if (pkg == CarApps.SAMSUNG_VIDEO) return
        val component = CarApps.launcherComponent(pm, pkg) ?: return
        if (slot == DisplaySlot.VIDEO) sendToVideoDisplay { launch(component) } else send { launch(component, slot) }
    }

    private fun appLabel(pkg: String) = CarApps.label(pm, pkg)

    private fun resetPane(pane: Pane) {
        pane.forgetDisplay()
        watchdog.reset(pane.slot)
    }

    private fun pane(slot: Int) = panes.first { it.slot == slot }

    private inner class WatchdogHost : AppWatchdog.Host {
        override fun isShowing() = !stopped && !released && surface != null

        override fun watchTargets(): List<AppWatchdog.Target> = panes.mapNotNull { pane ->
            val displayId = pane.displayId ?: return@mapNotNull null
            val pkg = watchedPackage(pane) ?: return@mapNotNull null
            AppWatchdog.Target(pane, displayId, pkg)
        }

        override fun appLabel(pkg: String) = this@DisplayLink.appLabel(pkg)

        override fun relaunch(slot: Int, pkg: String) = this@DisplayLink.relaunch(slot, pkg)

        override fun bringBack() = this@DisplayLink.bringBack()

        override fun onMovedChanged() = this@DisplayLink.onMovedChanged()

        override fun showMessage(text: String) = this@DisplayLink.showMessage(text)
    }

    private companion object {
        const val AREA_WAIT_MS = 1500L
        const val OVERLAY_LAYER = DisplaySlot.COUNT
    }
}
