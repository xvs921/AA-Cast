package hu.tukor.aacast.car.input

import android.view.MotionEvent
import hu.tukor.aacast.EventLog
import hu.tukor.aacast.car.display.DisplayLink

class ActivityTouches(private val link: DisplayLink) {

    private var secondFingerDown = false
    private var activeSlot: Int? = null

    fun onTouch(event: MotionEvent) {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            secondFingerDown = false
            activeSlot = link.toDisplay(event.x, event.y)?.slot
        }
        if (isExtraFinger(event)) return
        val slot = activeSlot ?: return
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) activeSlot = null
        val first = link.toDisplayIn(slot, event.x, event.y) ?: return
        val second = if (event.pointerCount > 1) link.toDisplayIn(slot, event.getX(1), event.getY(1)) else null
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                EventLog.log("Touch: %.0f, %.0f".format(first.x, first.y))
                link.send { touch(MotionEvent.ACTION_DOWN, first.x, first.y, slot) }
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (second != null && !secondFingerDown) {
                secondFingerDown = true
                link.send { twoFingers(MotionEvent.ACTION_POINTER_DOWN, first.x, first.y, second.x, second.y, slot) }
            }
            MotionEvent.ACTION_MOVE -> if (secondFingerDown && second != null) {
                link.send { twoFingers(MotionEvent.ACTION_MOVE, first.x, first.y, second.x, second.y, slot) }
            } else {
                link.send { touch(MotionEvent.ACTION_MOVE, first.x, first.y, slot) }
            }
            MotionEvent.ACTION_POINTER_UP -> if (secondFingerDown && second != null) {
                secondFingerDown = false
                link.send { twoFingers(MotionEvent.ACTION_POINTER_UP, first.x, first.y, second.x, second.y, slot) }
                if (event.actionIndex == 0) link.send { touch(MotionEvent.ACTION_MOVE, second.x, second.y, slot) }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (action == MotionEvent.ACTION_CANCEL && secondFingerDown && second != null) {
                    link.send { twoFingers(action, first.x, first.y, second.x, second.y, slot) }
                } else {
                    link.send { touch(action, first.x, first.y, slot) }
                }
                secondFingerDown = false
            }
        }
    }

    private fun isExtraFinger(event: MotionEvent): Boolean {
        val pointerChange = event.actionMasked == MotionEvent.ACTION_POINTER_DOWN ||
            event.actionMasked == MotionEvent.ACTION_POINTER_UP
        return pointerChange && event.actionIndex > 1
    }
}
