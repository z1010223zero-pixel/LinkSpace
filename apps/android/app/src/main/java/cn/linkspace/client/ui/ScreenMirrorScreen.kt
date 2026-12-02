package cn.linkspace.client.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.linkspace.client.FloatingControlPill
import cn.linkspace.client.StreamView
import cn.linkspace.client.service.InputController
import cn.linkspace.client.service.LinkSpaceService
import kotlin.math.roundToInt

/** Desktop stream with a local cursor overlay and selectable touch controls. */
@Composable
fun ScreenMirrorScreen(
    service: LinkSpaceService,
    info: LinkSpaceService.ScreenStreamInfo,
    clipboardEnabled: Boolean,
    onClipboardToggle: (Boolean) -> Unit,
    controller: InputController = service.input
) {
    // 会话声明的本机屏幕（触控坐标空间基准，来自 session.accept）
    val inputState by service.inputState.collectAsStateWithLifecycle()
    // 标题栏设备名：已信任列表里按 peerId 查显示名，查不到就显示原始 peerId
    //（与首页反向推流卡同一口径）；peerId 为空时退回“电脑”。
    val trusted by service.trusted.collectAsStateWithLifecycle()
    val peerName = inputState.peerId?.let { peerId ->
        trusted.firstOrNull { it.deviceId == peerId }?.displayName ?: peerId
    } ?: "电脑"
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("linkspace", android.content.Context.MODE_PRIVATE) }
    var mode by remember {
        mutableStateOf(RemoteControlMode.entries.find { it.name == prefs.getString("streamControlMode", null) }
            ?: RemoteControlMode.Direct)
    }
    var choosingMode by remember { mutableStateOf(false) }
    val sensitivity = remember { prefs.getFloat("touchpadSensitivity", 2f) }
    val streamScaleWidth by service.streamScaleWidth.collectAsStateWithLifecycle()
    val streamMode by service.streamMode.collectAsStateWithLifecycle()
    val streamStats by service.streamStats.collectAsStateWithLifecycle()
    val density = LocalDensity.current

    // letterbox：容器尺寸 + 视频显示矩形（等比缩放置中，黑边留白）
    var containerPx by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    val videoRect = remember(info.w, info.h, containerPx) {
        letterboxRect(containerPx.width, containerPx.height, info.w, info.h)
    }

    // 投屏观看期间保持亮屏：熄屏会销毁渲染面（SurfaceView 随窗口失效）
    // 并让解码线程断流退出——看一半黑掉是最差的失败形态
    val activity = LocalContext.current as? android.app.Activity
    // 触控映射基准 = 本端在 session.start 里申报的屏幕（与桌面 mapPoint
    // 的 from 严格一致）；会话未建时退回当前 metrics
    val ownScreen = inputState.ownScreen ?: run {
        val m = LocalContext.current.resources.displayMetrics
        InputController.Screen(m.widthPixels.coerceAtLeast(1), m.heightPixels.coerceAtLeast(1))
    }
    DisposableEffect(activity) {
        val window = activity?.window
        window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    MaterialTheme(colorScheme = DarkStreamScheme) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .onSizeChanged { containerPx = it }
        ) {
            var streamViewRef by remember { mutableStateOf<StreamView?>(null) }
            var lastCursor by remember(inputState.peerId) { mutableStateOf<Offset?>(null) }
            val cursorFraction by service.cursorFraction.collectAsStateWithLifecycle()
            LaunchedEffect(cursorFraction, streamViewRef) {
                cursorFraction?.let { lastCursor = Offset(it.first, it.second) }
                lastCursor?.let { streamViewRef?.setCursor(it.x, it.y) }
            }
            if (videoRect.width > 0 && videoRect.height > 0) {
                // 自绘 StreamView：解码器（ByteBuffer 模式）产出 Bitmap 直投，
                // 无 surface 生命周期——本 ROM surface 模式解码活锁，见
                // StreamDecoder 类注释（2026-10-31 绿块排障定论）
                AndroidView(
                    factory = { ctx ->
                        StreamView(ctx).also {
                            streamViewRef = it
                            service.attachStreamView(it)
                        }
                    },
                    onRelease = {
                        streamViewRef = null
                        service.attachStreamView(null)
                    },
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(
                            with(density) { videoRect.width.toDp() },
                            with(density) { videoRect.height.toDp() }
                        )
                )
            }
            Box(
                Modifier.fillMaxSize().remoteTouchSurface(
                    controller, ownScreen, mode, sensitivity, videoRect,
                    reportedCursor = { lastCursor },
                    showCursor = {
                        lastCursor = it
                        streamViewRef?.setCursor(it.x, it.y)
                    }
                )
            )
            StreamTopBar(
                deviceName = peerName,
                scaleWidth = streamScaleWidth,
                latencyText = streamStats,
                modeLabel = mode.label,
                onSelectMode = { choosingMode = true },
                clipboardEnabled = clipboardEnabled,
                onClipboardToggle = onClipboardToggle,
                onSelectScaleWidth = { width ->
                    service.requestScreenStream(displayIndex = -1, scaleWidth = width)
                },
                onClose = { service.stopScreenStream() },
                streamMode = streamMode,
                onSelectStreamMode = { mode -> service.setStreamMode(mode) },
                modifier = Modifier.align(Alignment.TopCenter)
            )
            if (choosingMode) {
                ControlModeDialog(mode, onSelect = {
                    mode = it
                    prefs.edit().putString("streamControlMode", it.name).apply()
                    choosingMode = false
                }, onDismiss = { choosingMode = false })
            }
            // 悬浮控制球（ToDesk 式）：拖动可停靠任意位置，点按展开菜单。
            // 独立 hit 区 + 可拖离屏幕边缘，不受系统状态栏/触控层遮挡
            FloatingControlPill(
                modeLabel = mode.label,
                onSelectMode = { choosingMode = true },
                scaleWidth = streamScaleWidth,
                onSelectScaleWidth = { width -> service.requestScreenStream(displayIndex = -1, scaleWidth = width) },
                onExit = { service.stopScreenStream() },
                streamMode = streamMode,
                onSelectStreamMode = { mode -> service.setStreamMode(mode) },
                clipboardEnabled = clipboardEnabled,
                onToggleClipboard = { onClipboardToggle(!clipboardEnabled) },
                latencyText = streamStats,
                modifier = Modifier.align(Alignment.TopEnd)
            )
        }
    }
}

/**
 * letterbox 等比缩放置中：视频按宽高比适配容器，返回其在容器内的
 * 显示矩形（居中，黑边留白）。任一维度非法时返回 Rect.Zero（UI 据此
 * 暂不渲染 Surface）。
 */
internal fun letterboxRect(cw: Int, ch: Int, vw: Int, vh: Int): androidx.compose.ui.geometry.Rect {
    if (cw <= 0 || ch <= 0 || vw <= 0 || vh <= 0) return androidx.compose.ui.geometry.Rect.Zero
    val scale = minOf(cw.toFloat() / vw, ch.toFloat() / vh)
    // round 而非截断：浮点误差会把整尺寸算成 N-1（2000/1920×1920 → 1999.9999），
    // 截断丢一行像素且触控映射的除数随之偏移
    val w = (vw * scale).roundToInt().coerceAtLeast(1)
    val h = (vh * scale).roundToInt().coerceAtLeast(1)
    val left = (cw - w) / 2
    val top = (ch - h) / 2
    return androidx.compose.ui.geometry.Rect(
        left.toFloat(), top.toFloat(), (left + w).toFloat(), (top + h).toFloat()
    )
}
