package com.gohj99.wearnfc.nfc

import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import java.io.File

/**
 * 前台首选 HCE 服务 / Type 4 NDEF 标签模拟。
 *
 * - 普通 UID / MIFARE 卡模拟仍由 root 模块的 NXP 配置在 RF 层完成；
 * - 当激活的是 NDEF 卡片（如蓝牙配对标签）时，[CardManager] 会把原始 NDEF 消息写入
 *   `files/hce/ndef.bin`，本服务按 NFC Forum Type 4 Tag 协议响应读卡器的 APDU，
 *   让对端手机读到原始的 NDEF 消息。
 * - 没有激活 NDEF 卡片时保持旧行为，返回 6F00。
 */
class WearNfcHostApduService : HostApduService() {

    private var appSelected = false
    private var selectedFile = 0
    private var loadedNdef: ByteArray? = null

    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray {
        val apdu = commandApdu ?: return SW_WRONG_LENGTH
        if (apdu.size < 4) return SW_WRONG_LENGTH
        return when (apdu[1].toInt() and 0xFF) {
            INS_SELECT -> handleSelect(apdu)
            INS_READ_BINARY -> handleReadBinary(apdu)
            else -> SW_INS_NOT_SUPPORTED
        }
    }

    private fun handleSelect(apdu: ByteArray): ByteArray {
        if (apdu.size < 5) return SW_WRONG_LENGTH
        val p1 = apdu[2].toInt() and 0xFF
        val p2 = apdu[3].toInt() and 0xFF
        val lc = apdu[4].toInt() and 0xFF
        if (apdu.size != lc + 5 && apdu.size != lc + 6) return SW_WRONG_LENGTH
        val data = apdu.copyOfRange(5, 5 + lc)

        // SELECT by DF name：选择 NDEF Tag Application AID D2760000850101
        if (p1 == 0x04 && (p2 == 0x00 || p2 == 0x0C)) {
            if (!data.contentEquals(NDEF_AID)) return SW_FILE_NOT_FOUND
            val ndef = readActiveNdef() ?: return SW_FUNCTION_NOT_SUPPORTED
            loadedNdef = ndef
            appSelected = true
            selectedFile = 0
            return SW_OK
        }

        // SELECT file：CC (E103) 或 NDEF (E104)
        if (!appSelected) return SW_CONDITIONS_NOT_SATISFIED
        if (p1 != 0x00 || (p2 != 0x00 && p2 != 0x0C) || lc != 2) return SW_INCORRECT_P1P2
        val fid = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
        if (fid != FILE_CC && fid != FILE_NDEF) {
            selectedFile = 0
            return SW_FILE_NOT_FOUND
        }
        selectedFile = fid
        return SW_OK
    }

    private fun handleReadBinary(apdu: ByteArray): ByteArray {
        if (apdu.size != 5) return SW_WRONG_LENGTH
        if (!appSelected || selectedFile == 0) return SW_CONDITIONS_NOT_SATISFIED
        val ndef = loadedNdef ?: return SW_CONDITIONS_NOT_SATISFIED
        val p1 = apdu[2].toInt() and 0xFF
        val p2 = apdu[3].toInt() and 0xFF
        if ((p1 and 0x80) != 0) return SW_INCORRECT_P1P2
        val offset = (p1 shl 8) or p2
        var le = apdu[4].toInt() and 0xFF
        if (le == 0) le = 256

        val file = if (selectedFile == FILE_CC) CC else {
            ByteArray(ndef.size + 2).also { out ->
                out[0] = ((ndef.size ushr 8) and 0xFF).toByte()
                out[1] = (ndef.size and 0xFF).toByte()
                System.arraycopy(ndef, 0, out, 2, ndef.size)
            }
        }
        if (offset >= file.size) return SW_WRONG_OFFSET
        val n = minOf(le, file.size - offset)
        return ByteArray(n + 2).also { out ->
            System.arraycopy(file, offset, out, 0, n)
            out[n] = 0x90.toByte()
            out[n + 1] = 0x00
        }
    }

    /** 读取当前激活 NDEF 卡片的数据；不存在（非 NDEF 卡片）时返回 null。 */
    private fun readActiveNdef(): ByteArray? {
        return try {
            val file = File(File(filesDir, HCE_DIR), HCE_NDEF_FILE)
            if (!file.isFile) return null
            val bytes = file.readBytes()
            bytes.takeIf { it.isNotEmpty() && it.size <= MAX_NDEF_BYTES }
        } catch (_: Exception) {
            null
        }
    }

    override fun onDeactivated(reason: Int) {
        appSelected = false
        selectedFile = 0
        loadedNdef = null
    }

    companion object {
        private const val HCE_DIR = "hce"
        private const val HCE_NDEF_FILE = "ndef.bin"
        private const val MAX_NDEF_BYTES = 1022
        private const val INS_SELECT = 0xA4
        private const val INS_READ_BINARY = 0xB0
        private const val FILE_CC = 0xE103
        private const val FILE_NDEF = 0xE104

        private val NDEF_AID = byteArrayOf(
            0xD2.toByte(), 0x76, 0x00, 0x00,
            0x85.toByte(), 0x01, 0x01,
        )
        /** NFC Forum Type 4 Tag 能力容器（CC）：支持读取 1024 字节 NDEF 文件 E104。 */
        private val CC = byteArrayOf(
            0x00, 0x0F, 0x20, 0x00, 0xFF.toByte(), 0x00, 0xFF.toByte(),
            0x04, 0x06, 0xE1.toByte(), 0x04, 0x04, 0x00, 0x00, 0xFF.toByte(),
        )
        private val SW_OK = byteArrayOf(0x90.toByte(), 0x00)
        private val SW_WRONG_LENGTH = byteArrayOf(0x67, 0x00)
        private val SW_CONDITIONS_NOT_SATISFIED = byteArrayOf(0x69, 0x85.toByte())
        private val SW_WRONG_OFFSET = byteArrayOf(0x6B.toByte(), 0x00)
        private val SW_FILE_NOT_FOUND = byteArrayOf(0x6A.toByte(), 0x82.toByte())
        private val SW_INCORRECT_P1P2 = byteArrayOf(0x6A.toByte(), 0x86.toByte())
        private val SW_INS_NOT_SUPPORTED = byteArrayOf(0x6D, 0x00)
        private val SW_FUNCTION_NOT_SUPPORTED = byteArrayOf(0x6F, 0x00)
    }
}
