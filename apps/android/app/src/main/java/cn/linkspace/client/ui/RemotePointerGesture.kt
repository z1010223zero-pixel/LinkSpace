package cn.linkspace.client.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import cn.linkspace.client.service.InputController
import org.json.JSONObject

internal enum class RemoteControlMode(val label: String, val hint: String) {
    Direct("屏幕触控", "点画面中的目标，鼠标直接移到那里"),
    Pointer("鼠标指针", "滑动移动光标，抬手换位置后可以接着滑"),
    Watch("仅观看", "查看电脑画面，触摸不会操作电脑")
}

/** One gesture owns the buttons it presses. Coordinates on the wire use the
 * screen declared at session start, even if the video or phone has rotated. */
internal class RemotePointerGesture(
    private val mode: RemoteControlMode,
    private val screen: InputController.Screen,
    private val video: Rect?,
    private val slop: Float,
    private val wheelStep: Float,
    private val holdMillis: Long,
    private val sensitivity: () -> Float,
    private val reportedCursor: () -> Offset?,
    private val showCursor: (Offset) -> Unit,
    private val send: (List<JSONObject>) -> Unit
) {
    private var cursor = Offset((screen.w - 1) / 2f, (screen.h - 1) / 2f)
    private var lastReport: Offset? = null
    private var start = Offset.Zero
    private var previous = Offset.Zero
    private var startedAt = 0L
    private var moving = false
    private var dragging = false
    private var locked = false
    private var multi = false
    private var canRightClick = false
    private var ignoreMultiMotion = false
    private var secondStart = Offset.Zero
    private var scrollY = 0f
    private var lastCenterY = 0f
    private var pendingMove: JSONObject? = null
    private var lastMoveAt = 0L
    private var active = false

    fun begin(position: Offset, time: Long, leftLocked: Boolean): Boolean {
        cancel()
        if (mode == RemoteControlMode.Watch || video?.isEmpty == true || (mode == RemoteControlMode.Direct &&
                (video == null || !video.contains(position)))) return false
        active = true
        start = position
        previous = position
        startedAt = time
        locked = leftLocked
        moving = false
        multi = false
        ignoreMultiMotion = false
        if (mode == RemoteControlMode.Direct) {
            positionCursor(position, Offset.Zero, time, immediate = true)
        } else {
            val report = reportedCursor()
            if (report != null && report != lastReport) {
                cursor = Offset(report.x * (screen.w - 1), report.y * (screen.h - 1))
                lastReport = report
            }
        }
        return true
    }

    fun singleMove(position: Offset, time: Long) {
        if (!active || multi) return
        if (!moving) {
            if ((position - start).getDistance() <= slop) return
            moving = true
            if (!locked && time - startedAt >= holdMillis) {
                dragging = true
                emit(InputController.down("left"))
            }
        }
        positionCursor(position, position - previous, time)
        previous = position
    }

    fun addFinger(first: Offset, second: Offset, count: Int) {
        if (!active) return
        ignoreMultiMotion = multi || count != 2
        canRightClick = !multi && !moving && !locked && count == 2 &&
            (first - start).getDistance() <= slop
        multi = true
        releaseDrag()
        emit()
        secondStart = second
        lastCenterY = (first.y + second.y) / 2
        scrollY = 0f
    }

    fun twoFingerMove(first: Offset, second: Offset) {
        if (!active || !multi || ignoreMultiMotion) return
        if ((first - start).getDistance() > slop || (second - secondStart).getDistance() > slop) {
            canRightClick = false
        }
        val center = (first.y + second.y) / 2
        scrollY += center - lastCenterY
        lastCenterY = center
        val ticks = (scrollY / wheelStep).toInt()
        if (ticks != 0) {
            canRightClick = false
            scrollY -= ticks * wheelStep
            emit(InputController.wheel(0, -ticks))
        }
    }

    fun remainingFingerMoved(position: Offset, originalPosition: Offset) {
        if ((position - originalPosition).getDistance() > slop) canRightClick = false
    }

    fun end(time: Long) {
        if (!active) return
        val button = when {
            dragging || locked || time - startedAt >= holdMillis -> null
            multi && canRightClick -> "right"
            !multi && !moving -> "left"
            else -> null
        }
        if (button != null) emit(InputController.down(button), InputController.up(button))
        cancel()
    }

    fun cancel() {
        if (!active) return
        releaseDrag()
        emit()
        active = false
    }

    private fun releaseDrag() {
        if (dragging) {
            emit(InputController.up("left"))
            dragging = false
        }
    }

    private fun positionCursor(position: Offset, delta: Offset, time: Long, immediate: Boolean = false) {
        val maxX = (screen.w - 1).toFloat()
        val maxY = (screen.h - 1).toFloat()
        cursor = if (mode == RemoteControlMode.Direct && video != null) {
            Offset((position.x - video.left) / video.width * maxX, (position.y - video.top) / video.height * maxY)
        } else {
            val scaled = delta * sensitivity()
            if (video == null) cursor + scaled else cursor +
                Offset(scaled.x * maxX / video.width, scaled.y * maxY / video.height)
        }
        cursor = Offset(cursor.x.coerceIn(0f, maxX), cursor.y.coerceIn(0f, maxY))
        showCursor(Offset(cursor.x / maxX.coerceAtLeast(1f), cursor.y / maxY.coerceAtLeast(1f)))
        pendingMove = InputController.move(cursor.x.toInt(), cursor.y.toInt())
        if (immediate || time - lastMoveAt >= 8) {
            emit()
            lastMoveAt = time
        }
    }

    private fun emit(vararg events: JSONObject) {
        if (pendingMove == null && events.isEmpty()) return
        send(listOfNotNull(pendingMove) + events)
        pendingMove = null
    }
}
