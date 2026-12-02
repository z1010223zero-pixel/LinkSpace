package cn.linkspace.client

import androidx.compose.foundation.background
import android.view.MotionEvent
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.foundation.border
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.linkspace.client.ui.LinkSpaceShapes
import cn.linkspace.client.ui.LinkSpaceSpacing
import cn.linkspace.client.ui.LinkSpaceStatusColors
import cn.linkspace.client.ui.STREAM_MODE_OPTIONS
import kotlin.math.roundToInt

/** 小球直径 52dp（用户 2026-10-31“右上角按钮点不到”重做方案的尺寸，不动）。 */
private val PillSize = 52.dp

/** 菜单宽 210dp（容纳分辨率、串流引擎与剪贴板选项）。 */
private val PillMenuWidth = 210.dp

/**
 * 投屏悬浮控制球（ToDesk 式交互，用户 2026-10-31 提出「右上角按钮经常
 * 点不到」后重做）：
 * - 小球可拖动到屏幕任意位置，松手自动吸附到最近左右边缘——永远不会
 *   被系统状态栏遮挡，也不挡常看区域
 * - 点按小球展开控制菜单（触控模式 / 分辨率 / 串流引擎 / 剪贴板 / 退出投屏），
 *   项为大号 Surface，hit 区充裕。
 * - 球面显示当前操作模式
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun FloatingControlPill(
    modeLabel: String,
    onSelectMode: () -> Unit,
    scaleWidth: Int,
    onSelectScaleWidth: (Int) -> Unit,
    onExit: () -> Unit,
    streamMode: String = "auto",
    onSelectStreamMode: (String) -> Unit = {},
    clipboardEnabled: Boolean = false,
    onToggleClipboard: () -> Unit = {},
    latencyText: String? = null,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val pillPx = with(density) { PillSize.toPx().roundToInt() }
    val marginPx = with(density) { LinkSpaceSpacing.sm.toPx().roundToInt() }

    var offset by remember { mutableStateOf(IntOffset(-1, -1)) } // x=-1 未初始化
    var menuExpanded by remember { mutableStateOf(false) }
    var dockLeft by remember { mutableStateOf(false) }
    var containerSize by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }

    fun clampTo(pos: IntOffset): IntOffset {
        if (containerSize.width <= 0) return pos
        return IntOffset(
            pos.x.coerceIn(marginPx, (containerSize.width - pillPx - marginPx).coerceAtLeast(marginPx)),
            pos.y.coerceIn(marginPx, (containerSize.height - pillPx - marginPx).coerceAtLeast(marginPx))
        )
    }

    val slop = LocalViewConfiguration.current.touchSlop
    val dragPill = remember(containerSize, slop) {
        var down = Offset.Zero
        var origin = IntOffset.Zero
        var moved = false
        val handle: (MotionEvent) -> Boolean = { event ->
            // Raw screen coordinates stay stable as the pill moves under the finger.
            val delta = Offset(event.rawX, event.rawY) - down
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    down = Offset(event.rawX, event.rawY)
                    origin = offset
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (delta.getDistance() > slop) moved = true
                    if (moved) {
                        menuExpanded = false
                        offset = clampTo(origin + IntOffset(delta.x.roundToInt(), delta.y.roundToInt()))
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (moved) {
                        dockLeft = offset.x < (containerSize.width - pillPx) / 2
                        offset = clampTo(IntOffset(if (dockLeft) marginPx else containerSize.width - pillPx - marginPx, offset.y))
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                        menuExpanded = !menuExpanded
                    }
                }
            }
            true
        }
        handle
    }

    Box(
        modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .onSizeChanged { containerSize = it }
    ) {
        LaunchedEffect(containerSize) {
            if (containerSize.width > 0) {
                val y = if (offset.y < 0) with(density) { 64.dp.roundToPx() } else offset.y
                offset = clampTo(IntOffset(if (dockLeft) marginPx else containerSize.width - pillPx - marginPx, y))
            }
        }

        // Open toward the center so a docked pill cannot cover the menu options.
        if (menuExpanded && offset.x >= 0) {
            val scrollState = rememberScrollState()
            Surface(
                shape = LinkSpaceShapes.large,
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                shadowElevation = 8.dp,
                modifier = Modifier
                    .offset {
                        IntOffset(
                            (if (dockLeft) offset.x + pillPx else offset.x - with(density) { PillMenuWidth.roundToPx() })
                                .coerceIn(marginPx, (containerSize.width - with(density) { PillMenuWidth.roundToPx() } - marginPx).coerceAtLeast(marginPx)),
                            offset.y.coerceIn(
                                marginPx,
                                (containerSize.height - with(density) { 440.dp.toPx().roundToInt() })
                                    .coerceAtLeast(marginPx)
                            )
                        )
                    }
                    .size(width = PillMenuWidth, height = androidx.compose.ui.unit.Dp.Unspecified)
            ) {
                Column(
                    modifier = Modifier
                        .padding(6.dp)
                        .heightIn(max = minOf(440.dp, with(density) { (containerSize.height - 2 * marginPx).coerceAtLeast(1).toDp() }))
                        .verticalScroll(scrollState)
                ) {
                    if (latencyText != null) {
                        Text(
                            latencyText,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                        )
                    }
                    MenuAction(
                        label = "操作模式 · $modeLabel",
                        onClick = {
                            onSelectMode()
                            menuExpanded = false
                        }
                    )
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f),
                        modifier = Modifier.padding(vertical = 4.dp)
                    )
                    StreamEngineMenu(
                        currentMode = streamMode,
                        onSelect = { mode ->
                            onSelectStreamMode(mode)
                            menuExpanded = false
                        }
                    )
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f),
                        modifier = Modifier.padding(vertical = 4.dp)
                    )
                    ResolutionMenu(
                        currentWidth = scaleWidth,
                        onSelect = { width ->
                            onSelectScaleWidth(width)
                            menuExpanded = false
                        }
                    )
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f),
                        modifier = Modifier.padding(vertical = 4.dp)
                    )
                    MenuAction(
                        label = if (clipboardEnabled) "剪贴板同步：开启 ✓" else "剪贴板同步：关闭",
                        onClick = {
                            onToggleClipboard()
                            menuExpanded = false
                        }
                    )
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f),
                        modifier = Modifier.padding(vertical = 4.dp)
                    )
                    MenuAction(
                        label = "退出投屏",
                        labelColor = LinkSpaceStatusColors.Danger,
                        onClick = {
                            onExit()
                            menuExpanded = false
                        }
                    )
                }
            }
        }

        // 小球本体
        Box(
            Modifier
                .offset { IntOffset(offset.x.coerceAtLeast(marginPx), offset.y.coerceAtLeast(marginPx)) }
                .size(PillSize)
                .systemGestureExclusion()
                .semantics {
                    role = Role.Button
                    contentDescription = "投屏操作菜单，当前$modeLabel"
                    onClick("投屏操作菜单") {
                        menuExpanded = !menuExpanded
                        true
                    }
                }
                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.55f), CircleShape)
                .border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f), CircleShape)
                .pointerInteropFilter(onTouchEvent = dragPill),
            contentAlignment = Alignment.Center
        ) {
            Text(
                modeLabel.takeLast(2),
                color = MaterialTheme.colorScheme.onSurface,
                fontSize = 16.sp,
                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
            )
        }
    }
}

private val RESOLUTION_OPTIONS = listOf(
    "720p" to 1280,
    "1080p" to 1920,
    "1440p" to 2560,
    "2160p" to 3840
)

@Composable
private fun StreamEngineMenu(
    currentMode: String,
    onSelect: (String) -> Unit
) {
    Column {
        Text(
            "串流引擎",
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
            fontSize = 12.sp,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp)
        )
        STREAM_MODE_OPTIONS.forEach { (label, modeValue) ->
            MenuAction(
                label = if (modeValue == currentMode) "$label ✓" else label,
                onClick = { onSelect(modeValue) }
            )
        }
    }
}

@Composable
private fun ResolutionMenu(
    currentWidth: Int,
    onSelect: (Int) -> Unit
) {
    Column {
        Text(
            "分辨率",
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
            fontSize = 12.sp,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp)
        )
        RESOLUTION_OPTIONS.forEach { (label, width) ->
            MenuAction(
                label = if (width == currentWidth) "$label ✓" else label,
                onClick = { onSelect(width) }
            )
        }
    }
}

@Composable
private fun MenuAction(
    label: String,
    labelColor: Color = Color.Unspecified,
    onClick: () -> Unit
) {
    Surface(
        color = Color.Transparent,
        onClick = onClick,
        shape = LinkSpaceShapes.medium,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            label,
            color = if (labelColor != Color.Unspecified) labelColor else MaterialTheme.colorScheme.onSurface,
            fontSize = 13.sp,
            modifier = Modifier
                .padding(horizontal = 14.dp, vertical = 10.dp)
                .fillMaxWidth()
        )
    }
}
