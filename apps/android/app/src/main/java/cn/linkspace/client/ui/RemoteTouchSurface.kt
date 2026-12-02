package cn.linkspace.client.ui

import android.view.MotionEvent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.unit.dp
import cn.linkspace.client.service.InputController

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun Modifier.remoteTouchSurface(
    controller: InputController,
    screen: InputController.Screen,
    mode: RemoteControlMode,
    sensitivity: Float,
    video: Rect? = null,
    leftLocked: Boolean = false,
    reportedCursor: () -> Offset? = { null },
    showCursor: (Offset) -> Unit = {}
): Modifier {
    val config = LocalViewConfiguration.current
    val step = with(LocalDensity.current) { 24.dp.toPx() }
    val speed by rememberUpdatedState(sensitivity)
    val locked by rememberUpdatedState(leftLocked)
    val readCursor by rememberUpdatedState(reportedCursor)
    val drawCursor by rememberUpdatedState(showCursor)
    val gesture = remember(controller, screen, mode, video, step, config) {
        RemotePointerGesture(mode, screen, video, config.touchSlop, step, config.longPressTimeoutMillis,
            { speed }, { readCursor() }, { drawCursor(it) }, controller::sendEvents)
    }
    DisposableEffect(gesture) { onDispose { gesture.cancel() } }
    val handle = remember(gesture) {
        var remaining: Offset? = null
        fun position(e: MotionEvent, i: Int) = Offset(e.getX(i), e.getY(i))
        fun move(e: MotionEvent) {
            val anchor = remaining
            when {
                e.pointerCount == 2 -> gesture.twoFingerMove(position(e, 0), position(e, 1))
                e.pointerCount == 1 && anchor != null -> gesture.remainingFingerMoved(position(e, 0), anchor)
                e.pointerCount == 1 -> gesture.singleMove(position(e, 0), e.eventTime)
            }
        }
        val listener: (MotionEvent) -> Boolean = { e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    remaining = null
                    gesture.begin(position(e, 0), e.eventTime, locked)
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    gesture.addFinger(position(e, 0), position(e, 1), e.pointerCount)
                    true
                }
                MotionEvent.ACTION_MOVE -> { move(e); true }
                MotionEvent.ACTION_POINTER_UP -> {
                    move(e)
                    if (e.pointerCount == 2) remaining = position(e, 1 - e.actionIndex)
                    true
                }
                MotionEvent.ACTION_UP -> { move(e); gesture.end(e.eventTime); true }
                MotionEvent.ACTION_CANCEL -> { gesture.cancel(); true }
                else -> false
            }
        }
        listener
    }
    return pointerInteropFilter(onTouchEvent = handle)
}
