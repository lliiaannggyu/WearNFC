package com.gohj99.wearnfc.sync

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.gohj99.wearnfc.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections

/**
 * 手表端局域网同步服务：
 * - HTTP POST /wearnfc/v1/request 处理手机发来的同步/加卡/切卡请求
 * - UDP 8766 应答手机的自动发现广播
 * 由 MainActivity 启动，前台服务保持 Wi-Fi 下可被手机访问。
 */
class LanSyncService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var httpSocket: ServerSocket? = null
    private var udpSocket: DatagramSocket? = null
    @Volatile private var btServer: BluetoothServerSocket? = null
    private val btClients = Collections.synchronizedSet(mutableSetOf<BluetoothSocket>())

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val ip = findLocalIpv4()
        val address = if (ip != null) "局域网 http://$ip:${LanProtocol.PORT} / 蓝牙" else "端口 ${LanProtocol.PORT} / 蓝牙"
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, buildNotification(address),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
        startHttpServer()
        startDiscoveryResponder()
        startBluetoothServer()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        runCatching { httpSocket?.close() }
        runCatching { udpSocket?.close() }
        runCatching { btServer?.close() }
        synchronized(btClients) {
            btClients.forEach { runCatching { it.close() } }
            btClients.clear()
        }
        scope.cancel()
        super.onDestroy()
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL_ID, "手机同步（局域网/蓝牙）", NotificationManager.IMPORTANCE_LOW)
        channel.description = "允许已配对的手机通过局域网或蓝牙访问 WearNFC"
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("WearNFC 同步服务")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(pending)
            .build()
    }

    private fun startHttpServer() = scope.launch {
        try {
            val server = ServerSocket()
            server.reuseAddress = true
            server.bind(InetSocketAddress(LanProtocol.PORT))
            httpSocket = server
            while (isActive) {
                val client = try {
                    server.accept()
                } catch (error: Exception) {
                    if (!isActive) break
                    continue
                }
                launch { handleClient(client) }
            }
        } catch (error: Exception) {
            Log.e(TAG, "LAN HTTP server stopped", error)
        }
    }

    private suspend fun handleClient(socket: Socket) {
        try {
            socket.use { client ->
                client.soTimeout = 20_000
                val input = BufferedInputStream(client.getInputStream())
                val output = client.getOutputStream()
                val header = readHeader(input)
                if (header == null) {
                    respond(output, 400, "text/plain; charset=utf-8", "Bad Request".toByteArray())
                    return@use
                }
                val lines = header.split("\r\n")
                val requestLine = lines.firstOrNull().orEmpty()
                val contentLength = lines.firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                    ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
                val isRequest = requestLine.startsWith("POST ") && requestLine.contains(LanProtocol.REQUEST_PATH)
                if (!isRequest) {
                    respond(output, 404, "text/plain; charset=utf-8", "WearNFC LAN server".toByteArray())
                    return@use
                }
                if (contentLength !in 1..MAX_BODY_BYTES) {
                    respond(output, 400, "text/plain; charset=utf-8", "Bad Request".toByteArray())
                    return@use
                }
                val body = readExactly(input, contentLength)
                val response = try {
                    val request = WearProtocol.decodeRequest(body)
                    WatchCommunication.handle(request)
                } catch (error: Exception) {
                    Log.w(TAG, "Invalid LAN request", error)
                    null
                }
                if (response == null) {
                    respond(output, 400, "text/plain; charset=utf-8", "Bad Request".toByteArray())
                } else {
                    respond(output, 200, "application/json; charset=utf-8", response)
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "LAN client error", error)
        }
    }

    private fun startDiscoveryResponder() = scope.launch {
        try {
            val socket = DatagramSocket(null)
            socket.reuseAddress = true
            socket.broadcast = true
            socket.bind(InetSocketAddress(LanProtocol.DISCOVERY_PORT))
            udpSocket = socket
            val buffer = ByteArray(512)
            while (isActive) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (error: Exception) {
                    if (!isActive) break
                    continue
                }
                val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8).trim()
                if (text.startsWith(LanProtocol.DISCOVERY_PROBE)) {
                    val reply = JSONObject()
                        .put("name", "Galaxy Watch (${Build.MODEL})")
                        .put("port", LanProtocol.PORT)
                        .toString().toByteArray(Charsets.UTF_8)
                    runCatching { socket.send(DatagramPacket(reply, reply.size, packet.address, packet.port)) }
                }
            }
        } catch (error: Exception) {
            Log.e(TAG, "LAN discovery responder stopped", error)
        }
    }

    /** 启动蓝牙 RFCOMM 同步服务：等待已配对的手机连接并复用同一套协议处理。 */
    private fun startBluetoothServer() = scope.launch {
        while (isActive) {
            val adapter = runCatching { BluetoothAdapter.getDefaultAdapter() }.getOrNull()
            if (adapter == null || !adapter.isEnabled) {
                delay(3_000)
                continue
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(this@LanSyncService, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
            ) {
                Log.w(TAG, "缺少蓝牙连接权限，蓝牙同步暂不可用")
                delay(5_000)
                continue
            }
            val server = try {
                adapter.listenUsingRfcommWithServiceRecord(
                    BluetoothProtocol.SERVICE_NAME, BluetoothProtocol.SERVICE_UUID,
                )
            } catch (error: Exception) {
                Log.w(TAG, "蓝牙监听启动失败: ${error.message}")
                delay(3_000)
                continue
            }
            btServer = server
            Log.i(TAG, "蓝牙同步服务已启动: ${BluetoothProtocol.SERVICE_NAME}")
            try {
                while (isActive) {
                    val socket = server.accept() ?: break
                    btClients.add(socket)
                    launch {
                        try {
                            handleBluetoothClient(socket)
                        } finally {
                            btClients.remove(socket)
                            runCatching { socket.close() }
                        }
                    }
                }
            } catch (error: Exception) {
                if (isActive) Log.w(TAG, "蓝牙连接接收失败: ${error.message}")
            } finally {
                runCatching { server.close() }
                btServer = null
            }
            delay(1_000)
        }
    }

    private suspend fun handleBluetoothClient(socket: BluetoothSocket) {
        try {
            val input = BufferedInputStream(socket.inputStream)
            val output = socket.outputStream
            while (currentCoroutineContext().isActive) {
                val frame = BluetoothProtocol.readFrame(input) ?: break
                val response = try {
                    val request = WearProtocol.decodeRequest(frame)
                    WatchCommunication.handle(request)
                } catch (error: Exception) {
                    Log.w(TAG, "无效的蓝牙请求: ${error.message}")
                    null
                }
                if (response == null) break
                BluetoothProtocol.writeFrame(output, response)
            }
        } catch (error: Exception) {
            Log.w(TAG, "蓝牙客户端连接中断: ${error.message}")
        }
    }

    private fun findLocalIpv4(): String? {
        val wifi = mutableListOf<String>()
        val other = mutableListOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (iface in Collections.list(interfaces)) {
                if (!iface.isUp || iface.isLoopback) continue
                for (address in Collections.list(iface.inetAddresses)) {
                    if (address !is Inet4Address || address.isLoopbackAddress || !address.isSiteLocalAddress) continue
                    val host = address.hostAddress ?: continue
                    val name = iface.name.lowercase()
                    if (name.startsWith("wlan") || name.contains("wifi")) wifi.add(host) else other.add(host)
                }
            }
        } catch (_: Exception) {
        }
        return (wifi + other).firstOrNull()
    }

    private fun readHeader(input: InputStream): String? {
        val builder = StringBuilder()
        while (builder.length < MAX_HEADER_CHARS) {
            val value = input.read()
            if (value < 0) return null
            builder.append(value.toChar())
            if (builder.endsWith("\r\n\r\n")) return builder.substring(0, builder.length - 4)
        }
        return null
    }

    private fun readExactly(input: InputStream, length: Int): ByteArray {
        val data = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(data, offset, length - offset)
            if (count < 0) throw IllegalStateException("请求体不完整")
            offset += count
        }
        return data
    }

    private fun respond(output: OutputStream, status: Int, contentType: String, body: ByteArray) {
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            404 -> "Not Found"
            else -> "Error"
        }
        val head = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    companion object {
        private const val TAG = "WearNfcLan"
        private const val CHANNEL_ID = "wearnfc_lan_sync"
        private const val NOTIFICATION_ID = 0x574e
        private const val MAX_HEADER_CHARS = 16 * 1024
        private const val MAX_BODY_BYTES = 2 * 1024 * 1024
    }
}
