package cn.linkspace.client.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.linkspace.client.service.InputController
import cn.linkspace.client.service.LinkSpaceService

/** Android touchpad and keyboard for the current desktop input session. */
@Composable
fun TouchpadScreen(service: LinkSpaceService, controller: InputController = service.input) {
    val context = LocalContext.current

    val session by service.inputState.collectAsStateWithLifecycle()
    val metrics = context.resources.displayMetrics
    val screen = session.ownScreen ?: InputController.Screen(
        metrics.widthPixels.coerceAtLeast(1), metrics.heightPixels.coerceAtLeast(1)
    )

    var dragLeft by remember { mutableStateOf(false) }
    var ctrlSticky by remember { mutableStateOf(false) }
    var altSticky by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    DisposableEffect(controller) {
        onDispose {
            if (dragLeft) controller.sendEvents(listOf(InputController.up("left")))
        }
    }
    val prefs = remember { context.getSharedPreferences("linkspace", Context.MODE_PRIVATE) }
    var sensitivity by remember {
        mutableStateOf(prefs.getFloat("touchpadSensitivity", 2.0f))
    }
    // 自绘键盘面板（可选展开）：系统 IME 的 composition 不可控
    var keyboardOpen by remember { mutableStateOf(false) }
    var shiftSticky by remember { mutableStateOf(false) }
    var numericLayer by remember { mutableStateOf(false) }

    fun send(events: List<org.json.JSONObject>) {
        // 每条消息上限 64 条（协议 4.6），分段发送
        events.chunked(PROTO_MAX_EVENTS).forEach { controller.sendEvents(it) }
    }

    fun typeChar(c: Char): List<org.json.JSONObject> {
        val pair = Vk.forChar(c)
        val vk = pair.first
        val needShift = pair.second
        if (vk == 0) return emptyList()
        val events = mutableListOf<org.json.JSONObject>()
        if (ctrlSticky) events += InputController.key(0x11, true)
        if (altSticky) events += InputController.key(0x12, true)
        if (needShift) events += InputController.key(0x10, true)
        events += InputController.key(vk, true)
        events += InputController.key(vk, false)
        if (needShift) events += InputController.key(0x10, false)
        if (altSticky) events += InputController.key(0x12, false)
        if (ctrlSticky) events += InputController.key(0x11, false)
        return events
    }

    // 多显示器选择器（B-2）：被控端回报清单即弹，选中后按该屏区域推流。
    // 原先嵌在下方标题行的 Row 作用域里，位置隐蔽；现挂到屏根部，行为不变。
    val displayChoices by service.streamDisplays.collectAsStateWithLifecycle()

    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(LinkSpaceSpacing.md)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // 在线状态点（概览页同款）：控制会话进行中 = 绿
            Box(
                Modifier
                    .size(8.dp)
                    .background(LinkSpaceStatusColors.Online, CircleShape)
            )
            Spacer(Modifier.width(LinkSpaceSpacing.sm))
            Column(Modifier.weight(1f)) {
                Text("正在控制电脑", style = MaterialTheme.typography.titleLarge)
                Text(
                    "单指移动 · 双指轻点右键 · 双指滑动滚动",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            // 结束控制是危险操作：红字描边按钮（ui-redesign-android.md §2.1）
            OutlinedButton(
                onClick = {
                    if (dragLeft) {
                        send(listOf(InputController.up("left")))
                        dragLeft = false
                    }
                    controller.stop()
                },
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = LinkSpaceStatusColors.Danger
                )
            ) { Text("结束控制") }

            // 屏幕投屏：桌面画面流到本机全屏显示，触点按画面比例直接
            // 映射成绝对坐标事件（寄生在当前键鼠会话内）
            OutlinedButton(onClick = { service.requestScreenStream() }) { Text("投屏") }
        }

        // ---------- 特殊按键行 ----------
        Row(horizontalArrangement = Arrangement.spacedBy(LinkSpaceSpacing.sm),
            modifier = Modifier.horizontalScroll(rememberScrollState()).padding(vertical = LinkSpaceSpacing.sm)) {
            FilledTonalButton(onClick = { send(listOf(InputController.key(0x1B, true), InputController.key(0x1B, false))) }) { Text("Esc") }
            FilledTonalButton(onClick = { send(InputController.tap(0x09)) }) { Text("Tab") }
            FilledTonalButton(onClick = { send(InputController.tap(0x0D)) }) { Text("Enter") }
            FilledTonalButton(onClick = { send(InputController.tap(0x08)) }) { Text("退格") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(LinkSpaceSpacing.sm),
            modifier = Modifier.horizontalScroll(rememberScrollState())) {
            FilledTonalButton(onClick = { send(InputController.tap(0x25)) }) { Text("←") }
            FilledTonalButton(onClick = { send(InputController.tap(0x26)) }) { Text("↑") }
            FilledTonalButton(onClick = { send(InputController.tap(0x28)) }) { Text("↓") }
            FilledTonalButton(onClick = { send(InputController.tap(0x27)) }) { Text("→") }
            FilledTonalButton(
                onClick = { keyboardOpen = !keyboardOpen },
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = if (keyboardOpen) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.secondaryContainer
                )
            ) { Text("键盘") }
            // 投屏粘贴（B-7）：文本框内容整段经 screen.paste 上屏——
            // vk 通道表达不了的中文从这里走
            FilledTonalButton(
                onClick = {
                    if (text.isNotEmpty()) {
                        service.sendScreenPaste(text)
                        text = ""
                    }
                }
            ) { Text("粘贴") }
            FilledTonalButton(
                onClick = { ctrlSticky = !ctrlSticky },
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = if (ctrlSticky) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.secondaryContainer
                )
            ) { Text("Ctrl") }
            FilledTonalButton(
                onClick = { altSticky = !altSticky },
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = if (altSticky) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.secondaryContainer
                )
            ) { Text("Alt") }
        }

        // ---------- 自绘键盘（可选展开）----------
        // 为什么不用上方文本框吃所有输入：系统输入法（豆包/搜狗）的
        // composition 在 String 重载的文本框上行为不可控——拼音逐字母
        // 下发到电脑、选字后整段退格重输还发不出中文；自绘键盘点击
        // 直接发键码，零 IME 依赖。文本框保留给英文 IME 用户
        if (keyboardOpen) {
            val rows = if (numericLayer) {
                listOf("1234567890", "@/#$&_+-()/", "*'\":;!?=")
            } else {
                listOf("qwertyuiop", "asdfghjkl", "zxcvbnm,.")
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(vertical = 4.dp)) {
                rows.forEachIndexed { ri, row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        when {
                            ri == 0 -> KeyCap(if (numericLayer) "ABC" else "123", Modifier.weight(1.2f), numericLayer) {
                                numericLayer = !numericLayer
                            }
                            ri == 1 -> KeyCap("⇧", Modifier.weight(1.2f), shiftSticky) { shiftSticky = !shiftSticky }
                            ri == 2 -> Spacer(Modifier.weight(1f))
                        }
                        row.forEach { ch ->
                            KeyCap(ch.uppercaseChar().toString(), Modifier.weight(1f)) {
                                val c = if (shiftSticky && ch in 'a'..'z') ch.uppercaseChar() else ch
                                send(typeChar(c))
                                // 单字符即释放粘滞键（与文本框路径同一语义）
                                shiftSticky = false
                                ctrlSticky = false
                                altSticky = false
                            }
                        }
                        when (ri) {
                            1 -> KeyCap("⌫", Modifier.weight(1.2f)) { send(listOf(InputController.key(0x08, true), InputController.key(0x08, false))) }
                            2 -> Spacer(Modifier.weight(1f))
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    KeyCap("空格", Modifier.weight(5f)) { send(typeChar(' ')) }
                    KeyCap("↵", Modifier.weight(1.5f)) { send(InputController.tap(0x0D)) }
                }
            }
        }

        // ---------- 文本输入（美式布局映射；中文等 IME 内容跳过） ----------
        BasicTextField(
            value = text,
            onValueChange = { new ->
                val events = diffToKeyEvents(text, new, ::typeChar)
                text = new
                // 输入即用掉粘滞修饰键
                ctrlSticky = false
                altSticky = false
                send(events)
            },
            modifier = Modifier.fillMaxWidth().height(44.dp).padding(vertical = LinkSpaceSpacing.xs),
            textStyle = TextStyle(fontSize = MaterialTheme.typography.bodyLarge.fontSize),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
            decorationBox = { inner ->
                Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceVariant) {
                    Box(Modifier.padding(horizontal = 10.dp, vertical = 10.dp)) {
                        if (text.isEmpty()) {
                            Text(
                                "在此输入文字（英文），将键入到电脑",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        inner()
                    }
                }
            }
        )

        // ---------- 灵敏度调节（相对移动倍率，持久化） ----------
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("灵敏度", style = MaterialTheme.typography.bodySmall)
            Slider(
                value = sensitivity,
                onValueChange = {
                    sensitivity = it
                    prefs.edit().putFloat("touchpadSensitivity", it).apply()
                },
                valueRange = 0.5f..5f,
                modifier = Modifier.weight(1f).padding(horizontal = 10.dp)
            )
            Text("%.1fx".format(sensitivity), style = MaterialTheme.typography.bodySmall, modifier = Modifier.width(44.dp))
        }

        // ---------- 触控板 ----------
        // 横屏下纵向堆叠会把触控板压小：weight(1f) 占剩余高度之外，
        // 再保一个 240dp 最小高度（docs/ui-redesign-android.md §4.3 建议值）。
        // 目标机横屏高约 800dp 级时，自绘键盘展开也仍有约 300dp 触控区。
        // 视觉：大面积触控区保留深色（投屏画面同款 DarkStreamScheme），
        // 与浅色主调的按键/顶栏/底栏形成区分；手势逻辑一字不动。
        MaterialTheme(colorScheme = DarkStreamScheme) {
        Surface(
            shape = MaterialTheme.shapes.large,
            color = DarkStreamScheme.surfaceVariant,
            modifier = Modifier
                .weight(1f)
                .defaultMinSize(minHeight = 240.dp)
                .fillMaxWidth()
                .padding(vertical = 8.dp)
                .remoteTouchSurface(controller, screen, RemoteControlMode.Pointer, sensitivity, leftLocked = dragLeft)
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(if (dragLeft) "左键已按住 · 滑动拖拽" else "轻点左键 · 长按后滑动拖拽", color = DarkStreamScheme.onSurfaceVariant)
            }
        }
        } // MaterialTheme(DarkStreamScheme) — 触控区深色包围结束

        // ---------- 鼠标键 ----------
        Row(horizontalArrangement = Arrangement.spacedBy(LinkSpaceSpacing.sm)) {
            Button(
                modifier = Modifier.weight(1f),
                enabled = !dragLeft,
                onClick = { send(listOf(InputController.down("left"), InputController.up("left"))) }
            ) { Text("左键") }
            Button(
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (dragLeft) LinkSpaceColors.BrandPressed
                    else MaterialTheme.colorScheme.primary
                ),
                onClick = {
                    if (dragLeft) {
                        send(listOf(InputController.up("left")))
                    } else {
                        send(listOf(InputController.down("left")))
                    }
                    dragLeft = !dragLeft
                }
            ) { Text(if (dragLeft) "松开拖拽" else "按住拖拽") }
            Button(
                modifier = Modifier.weight(1f),
                onClick = { send(listOf(InputController.down("right"), InputController.up("right"))) }
            ) { Text("右键") }
        }
    }

    // ---------- 多显示器选择 ----------
    // 原先嵌在标题行 Row 里（审计问题 16）；现挂到屏根部，行为不变。
    if (displayChoices.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { service.clearStreamDisplays() },
            title = { Text("选择要投屏的显示器") },
            text = {
                Column {
                    displayChoices.forEachIndexed { index, d ->
                        TextButton(
                            onClick = {
                                service.clearStreamDisplays()
                                service.requestScreenStream(index)
                            }
                        ) { Text("显示器 ${index + 1}（${d.w}x${d.h}）") }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                OutlinedButton(onClick = { service.clearStreamDisplays() }) { Text("取消") }
            }
        )
    }
}
