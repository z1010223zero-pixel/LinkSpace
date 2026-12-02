package cn.linkspace.client.service

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** First contact binds the discovered Android ID, the displayed code and the
 * approval to the same TLS connection. Future transfers pin the full digest. */
internal suspend fun LinkSpaceClient.pairAndroid(
    peer: DiscoveredService,
    selfName: String,
    selfFingerprint: String,
    requestCode: suspend () -> String,
): TrustStore.Entry = withContext(Dispatchers.IO) {
    val peerId = peer.idPrefix
    require(peer.deviceType.startsWith("android") && peerId.matches(Regex("[0-9a-f]{12}"))) {
        "该设备没有有效的 Android 设备标识"
    }
    val selfId = LinkSpaceService.normalizeFingerprint(selfFingerprint).take(12)
    require(peerId != selfId) { "无法与本机配对" }
    val conn = connectControl(peer.host, peer.port, Protocol.CONTROL_PATH)
    try {
        val cert = conn.socket.session.peerCertificates.first()
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
            .joinToString("") { "%02x".format(it) }
        check(fingerprint.startsWith(peerId)) { "连接的设备与所选设备不一致，请重新发现" }
        val identify: JSONObject.() -> Unit = {
            put("displayName", selfName)
            put("deviceType", LinkSpaceService.deviceType)
            put("fingerprint", selfFingerprint)
        }
        withTimeoutOrNull(60_000L) {
            coroutineScope {
                // Closing the socket also wakes the blocking read on dismiss or expiry.
                val closer = launch(start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { conn.close() }
                }
                var input: Job? = null
                val submitted = AtomicBoolean(false)
                val seen = SeenMessageIds()
                var entry: TrustStore.Entry? = null
                try {
                    conn.sendText(envelope(Protocol.TYPE_ANNOUNCE, peerId, identify).toString())
                    conn.sendText(envelope(Protocol.TYPE_PAIR_REQUEST, peerId, identify).toString())
                    while (entry == null) {
                        val msg = JSONObject(conn.readText() ?: error("对方已断开配对连接"))
                        if (msg.optString("type") == Protocol.TYPE_HEARTBEAT) continue
                        val id = msg.optString("id")
                        check(msg.optInt("v") == Protocol.VERSION && msg.optString("from") == peerId &&
                            msg.optString("to") == selfId && id.isNotBlank() &&
                            msg.optLong("ts") in (System.currentTimeMillis() - 60_000)..(System.currentTimeMillis() + 60_000)
                        ) { "配对回执的设备或时间不匹配" }
                        if (seen.isDuplicate(id)) continue
                        val payload = msg.getJSONObject("payload")
                        when (msg.optString("type")) {
                            Protocol.TYPE_PAIR_CHALLENGE -> if (input == null) {
                                input = launch {
                                    val code = requestCode()
                                    require(code.matches(Regex("[0-9]{6}"))) { "请输入六位数字配对码" }
                                    submitted.set(true)
                                    conn.sendText(envelope(Protocol.TYPE_PAIR_SUBMIT, peerId) { put("code", code) }.toString())
                                }
                            }
                            Protocol.TYPE_PAIR_APPROVE -> {
                                check(submitted.get()) { "请在对方设备撤销旧配对后重试" }
                                check(payload.optString("deviceId") == peerId &&
                                    LinkSpaceService.normalizeFingerprint(payload.optString("fingerprint")) == fingerprint
                                ) { "配对回执与 TLS 证书不一致" }
                                val scopes = payload.getJSONArray("scope")
                                val granted = (0 until scopes.length()).map { scopes.getString(it) }
                                check("file" in granted) { "对方未授予文件传输权限" }
                                entry = TrustStore.Entry(peerId, payload.optString("displayName", peer.displayName),
                                    peer.deviceType, fingerprint, Protocol.DEFAULT_GRANT_SCOPE.filter { it in granted },
                                    System.currentTimeMillis())
                            }
                            Protocol.TYPE_PAIR_ERROR, Protocol.TYPE_PAIR_REJECT ->
                                error(payload.optString("message").ifBlank { "对方已拒绝配对" })
                        }
                    }
                    entry
                } finally {
                    input?.cancel()
                    closer.cancel()
                }
            }
        } ?: error("配对已超时，请重新发起")
    } finally {
        conn.close()
    }
}
