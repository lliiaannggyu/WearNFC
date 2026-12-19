package com.gohj99.wearnfc.sync

import android.content.Context
import android.util.Base64
import com.gohj99.wearnfc.data.IcCardType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Collections

data class ConnectedWatch(
    val id: String,
    val name: String,
    val transport: String = TRANSPORT_LAN,
) {
    companion object {
        const val TRANSPORT_LAN = "lan"
        const val TRANSPORT_BT = "bt"
    }
}
data class PhoneConnectionState(
    val watch: ConnectedWatch? = null,
    val watches: List<ConnectedWatch> = emptyList(),
    val snapshot: WatchSnapshot? = null,
    val connecting: Boolean = true,
    val busy: Boolean = false,
    val status: String = "正在连接手表…",
) {
    val connected: Boolean get() = watch != null && snapshot != null
}

/**
 * 手机端唯一通信入口（局域网版）。
 * 通过 UDP 广播自动发现同一 Wi-Fi 下的手表，再用 HTTP 请求手表端的 LanSyncService。
 * 卡片仅存在于本次已确认的会话，不保存离线列表。
 */
object PhoneCommunication {
    private val _state = MutableStateFlow(PhoneConnectionState())
    val state = _state.asStateFlow()
    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val events = _events.asSharedFlow()
    private val operationMutex = Mutex()
    private val manualWatches = linkedMapOf<String, ConnectedWatch>()
    private var sessionScope: CoroutineScope? = null
    private var generation = 0
    private var preferredWatchId: String? = null
    private lateinit var appContext: Context

    fun start(context: Context) {
        if (sessionScope != null) return
        appContext = context.applicationContext
        BluetoothTransport.init(context)
        val currentScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        sessionScope = currentScope
        _state.value = PhoneConnectionState(status = "正在查找手表（蓝牙 / 局域网）…")
        currentScope.launch {
            while (isActive) {
                if (operationMutex.tryLock()) {
                    try {
                        syncLocked()
                    } finally {
                        operationMutex.unlock()
                    }
                }
                delay(3_000)
            }
        }
    }

    fun stop() {
        generation++
        sessionScope?.cancel()
        sessionScope = null
        BluetoothTransport.close()
        _state.value = PhoneConnectionState(connecting = false, status = "等待连接手表（蓝牙 / 局域网）")
    }

    fun refresh() {
        val activeScope = sessionScope
        if (activeScope == null) {
            if (::appContext.isInitialized) start(appContext)
            return
        }
        activeScope.launch { operationMutex.withLock { syncLocked() } }
    }

    fun chooseWatch(id: String) {
        if (_state.value.busy || id == _state.value.watch?.id) return
        preferredWatchId = id
        generation++
        _state.update { it.copy(watch = null, snapshot = null, status = "正在连接 $id…") }
        refresh()
    }

    /** 手动指定手表地址（自动发现失败时使用），格式 IP 或 IP:端口。 */
    fun connectManual(address: String) {
        val cleaned = address.trim().removePrefix("http://").removePrefix("https://").trim().trimEnd('/')
        if (cleaned.isEmpty()) {
            report("请输入手表的 IP:端口，例如 192.168.1.50:8765")
            return
        }
        val id = if (cleaned.contains(':')) cleaned else "$cleaned:${LanProtocol.PORT}"
        manualWatches[id] = ConnectedWatch(id, "手动手表 $id")
        preferredWatchId = id
        generation++
        _state.update { it.copy(watch = null, snapshot = null, status = "正在连接 $id…") }
        if (sessionScope == null) {
            if (::appContext.isInitialized) start(appContext)
        } else {
            refresh()
        }
    }

    private suspend fun syncLocked() {
        val session = generation
        try {
            val existing = _state.value.watches
            val watches = if (_state.value.connected && existing.isNotEmpty()) existing else {
                val btWatch = withContext(Dispatchers.IO) { BluetoothTransport.findAndVerifyWatch() }
                val discovered = withContext(Dispatchers.IO) { discoverWatches() }
                val manual = manualWatches.values.filter { manual ->
                    manual.id != btWatch?.id && discovered.none { it.id == manual.id }
                }
                listOfNotNull(btWatch) + discovered + manual
            }
            if (session != generation) return
            _state.update { it.copy(watches = watches) }
            val node = watches.firstOrNull { it.id == preferredWatchId }
                ?: watches.firstOrNull { it.id == _state.value.watch?.id }
                ?: watches.firstOrNull()
            if (node == null) {
                disconnect("未发现手表：请先在系统蓝牙中配对手表并打开手表 WearNFC，或让手机和手表连接同一个 Wi‑Fi")
                return
            }
            val via = if (node.transport == ConnectedWatch.TRANSPORT_BT) "蓝牙" else "局域网"
            if (_state.value.watch?.id != node.id) {
                _state.update {
                    it.copy(watch = node, snapshot = null, connecting = true, status = "正在通过${via}连接 ${node.name}…")
                }
            }
            val response = exchange(node, WearProtocol.request(WearProtocol.SYNC), 8_000)
            if (session != generation) return
            check(response.success) { response.error }
            _state.update {
                it.copy(watch = node, snapshot = response.snapshot, connecting = false, busy = false,
                    status = "已通过${via}连接 ${node.name}")
            }
        } catch (error: Exception) {
            if (session != generation) return
            if (error is CancellationException) throw error
            disconnect("与手表通信失败，正在重试：${error.message ?: "请检查蓝牙配对或是否在同一 Wi‑Fi"}")
        }
    }

    suspend fun addCard(id: String, name: String, detail: String, color: Long,
                        type: IcCardType, dump: ByteArray, uid: String, watchId: String): Boolean = command(
        WearProtocol.ADD, fields(name, detail, color).put("cardId", id)
            .put("type", type.name).put("uid", uid)
            .put("dump", Base64.encodeToString(dump, Base64.NO_WRAP)),
        "卡片已添加到手表", watchId, waitForOperation = true,
    )

    suspend fun updateCard(id: String, name: String, detail: String, color: Long): Boolean = command(
        WearProtocol.UPDATE, fields(name, detail, color).put("cardId", id), "卡片已更新",
    )

    suspend fun deleteCard(id: String): Boolean = command(
        WearProtocol.DELETE, JSONObject().put("cardId", id), "卡片已删除",
    )

    suspend fun selectCard(id: String): Boolean = command(
        WearProtocol.SELECT, JSONObject().put("cardId", id),
        if (id == WearProtocol.ORIGINAL_ID) "手表已还原原始配置" else "已切换手表当前卡片",
    )

    private suspend fun command(
        action: String,
        payload: JSONObject,
        successMessage: String,
        watchId: String? = null,
        waitForOperation: Boolean = false,
    ): Boolean {
        if (waitForOperation) operationMutex.lock()
        else if (!operationMutex.tryLock()) {
            report("正在与手表通信，请稍后重试")
            return false
        }
        val session = generation
        try {
            val connection = _state.value
            val watch = connection.watch
            if (!connection.connected || watch == null || (watchId != null && watchId != watch.id)) {
                report("请先连接读取卡片时使用的手表")
                return false
            }
            _state.update { it.copy(busy = true) }
            val response = exchange(watch, WearProtocol.request(action, payload), 30_000)
            if (session != generation || sessionScope == null || _state.value.watch?.id != watch.id) return false
            _state.update { it.copy(snapshot = response.snapshot) }
            report(if (response.success) successMessage else response.error)
            return response.success
        } catch (error: Exception) {
            if (session != generation || sessionScope == null) return false
            disconnect("与手表的局域网连接已中断，正在重连…")
            report("未收到手表确认，请重连后检查操作结果")
            return false
        } finally {
            if (session == generation) _state.update { it.copy(busy = false) }
            operationMutex.unlock()
        }
    }

    private suspend fun exchange(watch: ConnectedWatch, request: WatchRequest, timeout: Long): WatchResponse {
        return if (watch.transport == ConnectedWatch.TRANSPORT_BT) {
            withTimeout(timeout + 2_000) {
                withContext(Dispatchers.IO) { BluetoothTransport.exchange(request, timeout) }
            }
        } else {
            withTimeout(timeout + 1_000) {
                withContext(Dispatchers.IO) { exchangeHttp(watch.id, request, timeout) }
            }
        }
    }

    private fun exchangeHttp(watchId: String, request: WatchRequest, timeout: Long): WatchResponse {
        val body = WearProtocol.encodeRequest(request)
        val connection = URL("http://$watchId${LanProtocol.REQUEST_PATH}").openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 4_000
            connection.readTimeout = timeout.toInt()
            connection.doOutput = true
            connection.useCaches = false
            connection.setRequestProperty("Content-Type", "application/octet-stream")
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
            val code = connection.responseCode
            if (code != 200) {
                val detail = connection.errorStream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
                error("手表返回 HTTP $code${if (detail.isNotBlank()) "：$detail" else ""}")
            }
            val response = connection.inputStream.use { it.readBytes() }
            return WearProtocol.decodeResponse(response)
        } finally {
            connection.disconnect()
        }
    }

    private fun discoverWatches(): List<ConnectedWatch> {
        val found = linkedMapOf<String, ConnectedWatch>()
        val socket = try {
            DatagramSocket()
        } catch (_: Exception) {
            return emptyList()
        }
        try {
            socket.broadcast = true
            socket.soTimeout = 500
            val targets = linkedSetOf<InetAddress>()
            runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }
            runCatching {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                if (interfaces != null) {
                    for (iface in Collections.list(interfaces)) {
                        if (!iface.isUp || iface.isLoopback) continue
                        for (address in iface.interfaceAddresses) {
                            address.broadcast?.let { targets.add(it) }
                        }
                    }
                }
            }
            val probe = LanProtocol.DISCOVERY_PROBE.toByteArray(Charsets.UTF_8)
            repeat(2) {
                for (target in targets) {
                    runCatching {
                        socket.send(DatagramPacket(probe, probe.size, target, LanProtocol.DISCOVERY_PORT))
                    }
                }
                val deadline = System.currentTimeMillis() + 600
                while (System.currentTimeMillis() < deadline) {
                    val buffer = ByteArray(512)
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        break
                    } catch (_: Exception) {
                        break
                    }
                    val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                    val json = runCatching { JSONObject(text) }.getOrNull() ?: continue
                    val port = json.optInt("port", LanProtocol.PORT)
                    val host = packet.address.hostAddress ?: continue
                    val id = "$host:$port"
                    val name = json.optString("name", "Wear OS 手表")
                    found[id] = ConnectedWatch(id, name)
                }
            }
        } catch (_: Exception) {
        } finally {
            runCatching { socket.close() }
        }
        return found.values.toList()
    }

    private fun disconnect(status: String) {
        _state.update { it.copy(watch = null, snapshot = null, connecting = false, busy = false, status = status) }
    }

    fun report(message: String) { _events.tryEmit(message) }

    private fun fields(name: String, detail: String, color: Long) = JSONObject()
        .put("name", name.trim()).put("detail", detail).put("color", color)
}
