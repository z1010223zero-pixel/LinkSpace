package cn.linkspace.client.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.text.input.KeyboardType
import cn.linkspace.client.service.DiscoveredService
import cn.linkspace.client.service.LinkSpaceService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun AndroidPairingDialog(peer: DiscoveredService, service: LinkSpaceService, board: NoticeBoard, onDismiss: () -> Unit) {
    var code by remember(peer) { mutableStateOf("") }
    var enterCode by remember(peer) { mutableStateOf(false) }
    val response = remember(peer) { CompletableDeferred<String>() }
    LaunchedEffect(peer) {
        try {
            service.pairAndroidDevice(peer) {
                withContext(Dispatchers.Main.immediate) { enterCode = true }
                response.await()
            }
            board.success("已与 ${peer.displayName} 配对，可以发送文件")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            board.danger(e.message ?: "配对失败")
        }
        onDismiss()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("与 ${peer.displayName} 配对") },
        text = {
            if (enterCode) {
                Column {
                    Text("请输入对方「概览」页上显示的六位数字。")
                    OutlinedTextField(value = code, onValueChange = { code = it.filter { ch -> ch in '0'..'9' }.take(6) },
                        label = { Text("配对码") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                }
            } else Text(if (response.isCompleted) "正在确认配对…" else "正在连接对方设备…")
        },
        confirmButton = {
            if (enterCode) TextButton(enabled = code.length == 6, onClick = {
                enterCode = false
                response.complete(code)
            }) { Text("确认配对") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
