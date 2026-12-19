package com.gohj99.wearnfc.sync

import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/**
 * 手机 ↔ 手表蓝牙 RFCOMM 传输帧格式：
 *   4 字节大端长度 + 负载（WearProtocol 请求/响应 JSON 字节）
 * 一个连接上可以连续收发多组请求/响应。
 */
object BluetoothProtocol {
    const val SERVICE_NAME = "WearNFC Sync"
    val SERVICE_UUID: UUID = UUID.fromString("6f8f9a1e-5b4c-4d3e-9a2b-7c1d8e0f3a4b")
    const val MAX_FRAME_BYTES = 256 * 1024

    fun writeFrame(output: OutputStream, payload: ByteArray) {
        require(payload.size in 1..MAX_FRAME_BYTES) { "蓝牙消息长度无效：${payload.size}" }
        val header = byteArrayOf(
            ((payload.size ushr 24) and 0xFF).toByte(),
            ((payload.size ushr 16) and 0xFF).toByte(),
            ((payload.size ushr 8) and 0xFF).toByte(),
            (payload.size and 0xFF).toByte(),
        )
        output.write(header)
        output.write(payload)
        output.flush()
    }

    /** 读取一帧；对端正常关闭/EOF 返回 null；帧长度非法抛异常。 */
    fun readFrame(input: InputStream): ByteArray? {
        val data = input as? DataInputStream ?: DataInputStream(input)
        val length = try {
            data.readInt()
        } catch (_: EOFException) {
            return null
        }
        if (length !in 1..MAX_FRAME_BYTES) throw IllegalArgumentException("蓝牙消息长度无效：$length")
        val payload = ByteArray(length)
        try {
            data.readFully(payload)
        } catch (_: EOFException) {
            return null
        }
        return payload
    }
}
