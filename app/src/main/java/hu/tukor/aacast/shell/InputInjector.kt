package hu.tukor.aacast.shell

import android.os.SystemClock
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import java.lang.reflect.InvocationTargetException

class InputInjector(private val displays: VirtualDisplays) {

    private var downTime = 0L

    private val inputManager: Any by lazy {
        val type = try {
            Class.forName("android.hardware.input.InputManagerGlobal")
        } catch (_: ClassNotFoundException) {
            Class.forName("android.hardware.input.InputManager")
        }
        type.getDeclaredMethod("getInstance").invoke(null)!!
    }
    private val injectMethod by lazy {
        inputManager.javaClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
    }
    private val setDisplayIdMethod by lazy {
        InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
    }

    fun touch(slot: Int, action: Int, x: Float, y: Float) {
        val displayId = displays.displayId(slot) ?: return
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) downTime = now
        injectFingers(displayId, now, action, floatArrayOf(x, y))
    }

    fun twoFingers(slot: Int, action: Int, x0: Float, y0: Float, x1: Float, y1: Float) {
        val displayId = displays.displayId(slot) ?: return
        val secondFingerAction = when (action) {
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP ->
                action or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            MotionEvent.ACTION_CANCEL -> action
            else -> MotionEvent.ACTION_MOVE
        }
        injectFingers(displayId, SystemClock.uptimeMillis(), secondFingerAction, floatArrayOf(x0, y0, x1, y1))
    }

    fun key(slot: Int, keyCode: Int) {
        val displayId = displays.displayId(slot) ?: return
        pressKey(displayId, keyCode)
    }

    fun wakePhone() {
        runCatching { pressKey(Display.DEFAULT_DISPLAY, KeyEvent.KEYCODE_WAKEUP) }
            .onFailure { SystemAccess.exec("input", "keyevent", "KEYCODE_WAKEUP") }
    }

    private fun pressKey(displayId: Int, keyCode: Int) {
        val now = SystemClock.uptimeMillis()
        for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            val event = KeyEvent(now, now, action, keyCode, 0, 0, -1, 0, 0, InputDevice.SOURCE_KEYBOARD)
            inject(event, displayId)
        }
    }

    private fun injectFingers(displayId: Int, now: Long, action: Int, points: FloatArray) {
        val count = points.size / 2
        val properties = Array(count) { i ->
            MotionEvent.PointerProperties().apply {
                id = i
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(count) { i ->
            MotionEvent.PointerCoords().apply {
                x = points[2 * i]
                y = points[2 * i + 1]
                pressure = 1f
                size = 1f
            }
        }
        val event = MotionEvent.obtain(
            downTime, now, action, count, properties, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        try {
            inject(event, displayId)
        } finally {
            event.recycle()
        }
    }

    private fun inject(event: InputEvent, displayId: Int) {
        try {
            setDisplayIdMethod.invoke(event, displayId)
            check(injectMethod.invoke(inputManager, event, INJECT_ASYNC) == true) {
                "Android rejected the input event for display #$displayId"
            }
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private companion object {
        const val INJECT_ASYNC = 0
    }
}
