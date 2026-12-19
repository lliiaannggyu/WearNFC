package com.gohj99.wearnfc.sync

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 手机端蓝牙 RFCOMM 传输。
 *
 * 手表端（LanSyncService）在固定 UUID 上监听；手机在系统蓝牙中与手表配对后，
 * 这里按已知/名称匹配的已配对设备尝试连接并用一次 SYNC 请求验证身份，成功则保持长连接。
 */
object BluetoothTransport {
    private const val PREFS = "wearnfc_bt"
    private const val KEY_MAC = "watch_mac"
    private const val CONNECT_TIMEOUT_MS = 4_500L
    private const val RETRY_COOLDOWN_MS = 8_000L

    private var appContext: Context? = null
    private var socket: BluetoothSocket? = null
    private var input: DataInputStream? = null
    private var output: OutputStream? = null
    private var watch: ConnectedWatch? = null
    private var nextAttemptAt = 0L

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    @Synchronized
    fun currentWatch(): ConnectedWatch? = watch

    @Synchronized
    fun close() {
        runCatching { socket?.close() }
        socket = null
        input = null
        output = null
        watch = null
    }

    private fun hasPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }

    private fun looksLikeWatch(name: String?): Boolean {
        val text = name?.lowercase() ?: return false
        return "watch" in text || "galaxy" in text || text.startsWith("sm-l") || "wear" in text
    }

    /**
     * 返回可用的蓝牙手表；未连接时会尝试已配对设备（带超时与失败冷却）。
     * 必须从 IO 线程调用（内部可能阻塞数秒）。
     */
    @Synchronized
    fun findAndVerifyWatch(): ConnectedWatch? {
        socket?.let { if (it.isConnected && watch != null) return watch }
        val ctx = appContext ?: return null
        if (!hasPermission(ctx)) return null
        val now = System.currentTimeMillis()
        if (now < nextAttemptAt) return null
        val adapter = runCatching { BluetoothAdapter.getDefaultAdapter() }.getOrNull()
        if (adapter == null || !adapter.isEnabled) return null
        val bonded = runCatching { adapter.bondedDevices }.getOrNull().orEmpty()
        if (bonded.isEmpty()) return null

        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val knownMac = prefs.getString(KEY_MAC, null)
        val candidates = bonded.sortedByDescending { device ->
            when {
                device.address.equals(knownMac, true) -> 3
                looksLikeWatch(runCatching { device.name }.getOrNull()) -> 2
                knownMac == null -> 1
                else -> 0
            }
        }.filter { device ->
            device.address.equals(knownMac, true) || looksLikeWatch(runCatching { device.name }.getOrNull()) || knownMac == null
        }

        for (device in candidates) {
            val sock = connectDevice(device) ?: continue
            try {
                val inStream = DataInputStream(BufferedInputStream(sock.inputStream))
                val outStream = sock.outputStream
                val request = WearProtocol.request(WearProtocol.SYNC)
                BluetoothProtocol.writeFrame(outStream, WearProtocol.encodeRequest(request))
                val bytes = readFrameWithTimeout(inStream, sock, 6_000)
                if (bytes == null) {
                    runCatching { sock.close() }
                    continue
                }
                val response = WearProtocol.decodeResponse(bytes)
                check(response.requestId == request.id) { "蓝牙响应不匹配" }
                socket = sock
                input = inStream
                output = outStream
                val name = runCatching { device.name }.getOrNull()?.takeIf { it.isNotBlank() }
                    ?: "Wear OS 手表"
                val connected = ConnectedWatch("bt:${device.address}", name, ConnectedWatch.TRANSPORT_BT)
                watch = connected
                prefs.edit().putString(KEY_MAC, device.address).apply()
                return connected
            } catch (_: Exception) {
                runCatching { sock.close() }
            }
        }
        nextAttemptAt = System.currentTimeMillis() + RETRY_COOLDOWN_MS
        return null
    }

    /** 发送请求并读取响应；连接断开时自动重连重试一次。同步阻塞，需在 IO 线程调用。 */
    @Synchronized
    fun exchange(request: WatchRequest, timeoutMs: Long): WatchResponse {
        if (findAndVerifyWatch() == null) error("蓝牙未连接（请先在系统蓝牙中配对手表）")
        return try {
            exchangeOnSocket(request, timeoutMs)
        } catch (first: Exception) {
            close()
            if (findAndVerifyWatch() == null) throw first
            exchangeOnSocket(request, timeoutMs)
        }
    }

    private fun exchangeOnSocket(request: WatchRequest, timeoutMs: Long): WatchResponse {
        val sock = socket ?: error("蓝牙连接已断开")
        val out = output ?: error("蓝牙输出流不可用")
        val inp = input ?: error("蓝牙输入流不可用")
        BluetoothProtocol.writeFrame(out, WearProtocol.encodeRequest(request))
        val bytes = readFrameWithTimeout(inp, sock, timeoutMs) ?: error("手表已断开蓝牙连接")
        val response = WearProtocol.decodeResponse(bytes)
        check(response.requestId == request.id) { "蓝牙响应不匹配" }
        return response
    }

    /** 阻塞读取一帧，并在超时后关闭 socket 让 read 解除阻塞。 */
    private fun readFrameWithTimeout(input: DataInputStream, sock: BluetoothSocket, timeoutMs: Long): ByteArray? {
        val finished = CountDownLatch(1)
        Thread {
            try {
                if (!finished.await(timeoutMs.coerceAtLeast(1_000), TimeUnit.MILLISECONDS)) {
                    runCatching { sock.close() }
                }
            } catch (_: InterruptedException) {
            }
        }.apply {
            isDaemon = true
            name = "wearnfc-bt-read-timeout"
            start()
        }
        return try {
            BluetoothProtocol.readFrame(input)
        } finally {
            finished.countDown()
        }
    }

    private fun connectDevice(device: BluetoothDevice): BluetoothSocket? {
        val sock = try {
            device.createRfcommSocketToServiceRecord(BluetoothProtocol.SERVICE_UUID)
        } catch (_: Exception) {
            return null
        }
        val finished = CountDownLatch(1)
        Thread {
            try {
                if (!finished.await(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    runCatching { sock.close() }
                }
            } catch (_: InterruptedException) {
            }
        }.apply {
            isDaemon = true
            name = "wearnfc-bt-timeout"
            start()
        }
        return try {
            sock.connect()
            finished.countDown()
            sock
        } catch (_: Exception) {
            finished.countDown()
            runCatching { sock.close() }
            null
        }
    }
}
