package cn.linkspace.client.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import cn.linkspace.client.service.InputController
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RemotePointerGestureTest {
    private val events = mutableListOf<JSONObject>()
    private val center = Offset(150f, 100f)
    private val second = Offset(200f, 100f)
    private fun gesture(mode: RemoteControlMode = RemoteControlMode.Direct) = RemotePointerGesture(
        mode, InputController.Screen(1001, 501), Rect(50f, 50f, 250f, 150f),
        slop = 8f, wheelStep = 24f, holdMillis = 500L, sensitivity = { 1f },
        reportedCursor = { Offset(.25f, .5f) }, showCursor = {}, send = { events.addAll(it) }
    )
    private val kinds get() = events.map { it.getString("t") }

    @Test fun directTapMapsThroughLetterboxBeforeClick() {
        val g = gesture()
        assertFalse(g.begin(Offset(20f, 100f), 0, false))
        g.end(20)
        assertTrue(events.isEmpty())
        assertTrue(g.begin(center, 30, false))
        g.singleMove(center + Offset(1f, 3f), 45)
        g.end(70)
        assertEquals(listOf("move", "down", "up"), kinds)
        assertEquals(500, events[0].getInt("x"))
        assertEquals(250, events[0].getInt("y"))
        assertEquals("left", events[1].getString("b"))
    }

    @Test fun pointerStartsAtReportedCursorAndContinuesAfterLifting() {
        val g = gesture(RemoteControlMode.Pointer)
        for ((index, start) in listOf(center, Offset(70f, 70f)).withIndex()) {
            val time = 100L * index
            g.begin(start, time, false)
            g.singleMove(start + Offset(10f, 0f), time + 15)
            g.end(time + 40)
        }
        assertEquals(listOf(300, 350), events.map { it.getInt("x") })
    }

    @Test fun twoFingerTapProducesOnlyRightClick() {
        val g = gesture(RemoteControlMode.Pointer)
        g.begin(center, 0, false)
        g.addFinger(center, second, 2)
        g.singleMove(center, 80)
        g.end(100)
        assertEquals(listOf("down", "up"), kinds)
        assertTrue(events.all { it.getString("b") == "right" })
    }

    @Test fun wheelConsumesSignedDistanceAndRetainsOnlyRemainder() {
        val g = gesture(RemoteControlMode.Pointer)
        g.begin(center, 0, false)
        g.addFinger(center, second, 2)
        for (y in listOf(50f, 72f, 24f, 24f)) {
            g.twoFingerMove(center + Offset(0f, y), second + Offset(0f, y))
        }
        g.end(100)
        assertEquals(listOf(-2, -1, 2), events.map { it.getInt("dy") })
    }

    @Test fun canceledDragFlushesLastMoveBeforeReleasingExactlyOnce() {
        val g = gesture()
        g.begin(center, 0, false)
        g.singleMove(center + Offset(14f, 0f), 510)
        g.singleMove(center + Offset(16f, 0f), 512)
        g.cancel()
        g.cancel()
        assertEquals(listOf("move", "down", "move", "move", "up"), kinds)
        assertEquals(580, events[3].getInt("x"))
    }

    @Test fun addingFingerDuringDragReleasesWithoutFollowUpClick() {
        val g = gesture()
        g.begin(center, 0, false)
        g.singleMove(center + Offset(14f, 0f), 510)
        g.addFinger(center + Offset(14f, 0f), second, 2)
        g.end(570)
        assertEquals(listOf("move", "down", "move", "up"), kinds)
    }

    @Test fun multipleSmallMovesSuppressTapAndDoNotBecomeALateDrag() {
        val g = gesture()
        g.begin(center, 0, false)
        for (i in 1..12) g.singleMove(center + Offset(i.toFloat(), 0f), i * 10L)
        g.singleMove(center + Offset(16f, 0f), 700)
        g.end(720)
        assertTrue(kinds.all { it == "move" })
    }

    @Test fun watchModeSendsNothing() {
        val g = gesture(RemoteControlMode.Watch)
        assertFalse(g.begin(center, 0, false))
        g.singleMove(second, 600)
        g.addFinger(center, second, 2)
        g.twoFingerMove(second, center)
        g.end(650)
        assertTrue(events.isEmpty())
    }

    @Test fun lockedLeftButtonBelongsToTouchpadToggle() {
        val g = gesture(RemoteControlMode.Pointer)
        g.begin(center, 0, true)
        g.end(100)
        g.begin(center, 200, true)
        g.singleMove(second, 800)
        g.cancel()
        assertEquals(listOf("move"), kinds)
    }

    @Test fun thirdFingerOrTrailingMotionSuppressesRightClick() {
        val g = gesture(RemoteControlMode.Pointer)
        g.begin(center, 0, false)
        g.addFinger(center, second, 2)
        g.addFinger(center, second, 3)
        g.end(100)
        g.begin(center, 150, false)
        g.addFinger(center, second, 2)
        g.remainingFingerMoved(second + Offset(15f, 0f), second)
        g.end(250)
        assertTrue(events.isEmpty())
    }
}
