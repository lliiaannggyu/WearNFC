package com.gohj99.wearnfc.utils

import android.nfc.Tag
import android.nfc.tech.IsoDep
import android.nfc.tech.MifareClassic
import android.nfc.tech.Ndef
import android.nfc.tech.NfcA
import com.gohj99.wearnfc.data.IcCardType

data class NfcReadResult(
    val dump: ByteArray,
    val type: IcCardType,
    val uid: String,
    val blocksRead: Int,
    val totalBlocks: Int,
)

/** 与手表的 flat dump 格式一致；明确区分只读到 UID 和读到卡片内存。 */
fun readNfcCard(tag: Tag, onProgress: (Int, Int) -> Unit = { _, _ -> }): NfcReadResult {
    val nfcA = NfcA.get(tag) ?: error("暂不支持此卡片，请使用 NFC-A 卡片")
    val uid = tag.id
    require(uid.size == 4 || uid.size == 7 || uid.size == 10) {
        "仅支持 4、7 或 10 字节 UID 的 NFC-A 卡片，此卡的 UID 为 ${uid.size} 字节"
    }
    val uidHex = uid.joinToString("") { "%02X".format(it) }
    // 优先识别带 NDEF 的标签（蓝牙配对、URL、文本等），手表用 HCE 模拟 Type 4 NDEF。
    val ndefBytes = runCatching { readNdefBytes(tag, nfcA) }.getOrNull()
    if (ndefBytes != null && ndefBytes.isNotEmpty()) {
        require(ndefBytes.size <= 1022) { "NDEF 内容过大（${ndefBytes.size} 字节），最多支持 1022 字节" }
        return NfcReadResult(
            dump = ndefBytes,
            type = IcCardType.NDEF_TAG,
            uid = uidHex,
            blocksRead = 0,
            totalBlocks = 0,
        )
    }
    val mfc = MifareClassic.get(tag)
    require(mfc == null || mfc.size == MifareClassic.SIZE_1K || mfc.size == MifareClassic.SIZE_4K) {
        "暂不支持此 MIFARE Classic 容量"
    }
    // 4 字节 UID 的非 MIFARE 标签兼容旧行为（按 MIFARE 1K 占位）；
    // 7/10 字节 UID 只有确实暴露 MifareClassic 时才尝试读内存，否则按 UID 卡处理。
    if (mfc == null && uid.size != 4) {
        return NfcReadResult(
            dump = ByteArray(0),
            type = IcCardType.NFC_A_UID,
            uid = uidHex,
            blocksRead = 0,
            totalBlocks = 0,
        )
    }
    val size = if (mfc?.size == MifareClassic.SIZE_4K) 4096 else 1024
    val dump = minimalDump(size)
    var blocksRead = 0
    if (mfc != null) {
        try {
            mfc.connect()
            mfc.timeout = 1_000
            for (sector in 0 until mfc.sectorCount) {
                if (Thread.currentThread().isInterrupted) break
                if (!tryAuth(mfc, sector)) continue
                val first = mfc.sectorToBlock(sector)
                for (block in first until first + mfc.getBlockCountInSector(sector)) {
                    mfc.readBlock(block).copyInto(dump, block * 16)
                    blocksRead++
                    onProgress(blocksRead, size / 16)
                }
            }
        } catch (error: android.nfc.TagLostException) {
            throw IllegalStateException("卡片已移开，请保持贴近手机后重试", error)
        } catch (error: java.io.IOException) {
            throw IllegalStateException("读取失败，请保持卡片贴近手机后重试", error)
        } finally {
            runCatching { mfc.close() }
        }
    }
    // 4 字节 UID 的 MIFARE：Block 0 使用实际射频参数，避免读到的厂商块覆盖 SAK / ATQA。
    // 7/10 字节 UID 卡片的 Block 0 布局不同，保留实际读到的块，UID 以元数据单独保存。
    if (uid.size == 4) {
        uid.copyInto(dump, 0)
        dump[4] = uid.reduce { a, b -> (a.toInt() xor b.toInt()).toByte() }
        dump[5] = nfcA.sak.toByte()
        nfcA.atqa.copyInto(dump, 6, 0, 2)
    }
    return NfcReadResult(dump,
        if (size == 4096) IcCardType.MIFARE_CLASSIC_4K else IcCardType.MIFARE_CLASSIC_1K,
        uidHex, blocksRead, size / 16)
}

/** 保留手表端现有调用入口。 */
fun readCardDump(tag: Tag): ByteArray? = runCatching { readNfcCard(tag).dump }.getOrNull()

/** 读取标签中的原始 NDEF 消息；兼容系统 Ndef 与手写 Type 2（NTAG/Ultralight）读取。 */
private fun readNdefBytes(tag: Tag, nfcA: NfcA): ByteArray? {
    if (tag.techList.any { it == "android.nfc.tech.Ndef" }) {
        val ndef = Ndef.get(tag)
        if (ndef != null) {
            try {
                ndef.connect()
                val message = ndef.ndefMessage
                if (message != null) return message.toByteArray()
            } catch (_: Exception) {
                // 某些标签的 Ndef 读取会失败，继续尝试 Type 2 直接读取。
            } finally {
                runCatching { ndef.close() }
            }
        }
    }
    if (tag.techList.any { it == "android.nfc.tech.IsoDep" }) {
        val type4 = runCatching { readType4Ndef(tag) }.getOrNull()
        if (type4 != null) return type4
    }
    if (tag.techList.any { it == "android.nfc.tech.NfcA" }) {
        return readType2Ndef(nfcA)
    }
    return null
}

/** 通过 ISO-DEP APDU 读取 NFC Forum Type 4 标签中的 NDEF（也用于读回手表 HCE 模拟）。 */
private fun readType4Ndef(tag: Tag): ByteArray? {
    val iso = IsoDep.get(tag) ?: return null
    iso.connect()
    try {
        iso.timeout = 1_500
        val aid = byteArrayOf(
            0xD2.toByte(), 0x76, 0x00, 0x00, 0x85.toByte(), 0x01, 0x01,
        )
        var resp = iso.transceive(byteArrayOf(0x00, 0xA4.toByte(), 0x04, 0x00, 0x07) + aid + byteArrayOf(0x00))
        if (!swOk(resp)) {
            resp = iso.transceive(byteArrayOf(0x00, 0xA4.toByte(), 0x04, 0x00, 0x07) + aid)
            if (!swOk(resp)) return null
        }
        // 读 CC 文件 E103
        resp = iso.transceive(byteArrayOf(0x00, 0xA4.toByte(), 0x00, 0x0C, 0x02, 0xE1.toByte(), 0x03))
        if (!swOk(resp)) return null
        val cc = readBinary(iso, 0, 15) ?: return null
        // 解析 CC 中 NDEF File Control TLV（T=04, L=06）：文件 ID 2 字节 + 最大长度 2 字节 + 权限 2 字节
        var fileId = 0xE104
        var i = 7
        while (i + 2 <= cc.size) {
            val t = cc[i].toInt() and 0xFF
            val len = cc[i + 1].toInt() and 0xFF
            if (i + 2 + len > cc.size) break
            if (t == 0x04 && len >= 2) {
                fileId = ((cc[i + 2].toInt() and 0xFF) shl 8) or (cc[i + 3].toInt() and 0xFF)
                break
            }
            i += 2 + len
        }
        resp = iso.transceive(byteArrayOf(0x00, 0xA4.toByte(), 0x00, 0x0C, 0x02,
            ((fileId ushr 8) and 0xFF).toByte(), (fileId and 0xFF).toByte()))
        if (!swOk(resp)) return null
        val nlen = readBinary(iso, 0, 2) ?: return null
        if (nlen.size < 2) return null
        val length = ((nlen[0].toInt() and 0xFF) shl 8) or (nlen[1].toInt() and 0xFF)
        if (length <= 0 || length > 1022) return null
        val ndef = readBinary(iso, 2, length) ?: return null
        return ndef.takeIf { it.size == length }
    } finally {
        runCatching { iso.close() }
    }
}

private fun readBinary(iso: IsoDep, offset: Int, length: Int): ByteArray? {
    val out = ByteArray(length)
    var pos = 0
    while (pos < length) {
        val chunk = minOf(length - pos, 255)
        val off = offset + pos
        val resp = iso.transceive(byteArrayOf(
            0x00, 0xB0.toByte(), ((off ushr 8) and 0xFF).toByte(), (off and 0xFF).toByte(),
            if (chunk == 256) 0x00 else chunk.toByte(),
        ))
        if (!swOk(resp)) return null
        val dataLen = resp.size - 2
        if (dataLen <= 0) return null
        val n = minOf(dataLen, length - pos)
        System.arraycopy(resp, 0, out, pos, n)
        pos += n
    }
    return out
}

private fun swOk(response: ByteArray?): Boolean =
    response != null && response.size >= 2 &&
        (response[response.size - 2].toInt() and 0xFF) == 0x90 &&
        (response[response.size - 1].toInt() and 0xFF) == 0x00

/** 直接通过 NfcA 读取 NFC Forum Type 2 标签（NTAG 21x / MIFARE Ultralight）。 */
private fun readType2Ndef(nfcA: NfcA): ByteArray? {
    nfcA.connect()
    try {
        nfcA.timeout = 1_000
        // 页 3 是能力容器（Capability Container），首字节 0xE1 表示 NDEF 已格式化。
        val cc = nfcA.transceive(byteArrayOf(0x30, 0x03)) ?: return null
        if (cc.size < 16 || (cc[0].toInt() and 0xFF) != 0xE1) return null
        val ccSize = cc[2].toInt() and 0xFF
        if (ccSize == 0) return null
        val total = ccSize * 8
        if (total > 4096) return null
        val data = ByteArray(total)
        var page = 4
        var pos = 0
        while (pos < total) {
            val resp = nfcA.transceive(byteArrayOf(0x30, page.toByte())) ?: return null
            if (resp.isEmpty()) return null
            val n = minOf(resp.size, total - pos)
            System.arraycopy(resp, 0, data, pos, n)
            pos += n
            page += 4
        }
        // 解析 NDEF TLV：0x03 为 NDEF Message TLV，0xFE 为结束符，0x00 为填充。
        var i = 0
        while (i < data.size) {
            val type = data[i].toInt() and 0xFF
            if (type == 0x00) { i++; continue }
            if (type == 0xFE) break
            if (i + 1 >= data.size) break
            var len = data[i + 1].toInt() and 0xFF
            i += 2
            if (len == 0xFF) {
                if (i + 2 > data.size) break
                len = ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
                i += 2
            }
            if (i + len > data.size) break
            if (type == 0x03) return data.copyOfRange(i, i + len)
            i += len
        }
        return null
    } finally {
        runCatching { nfcA.close() }
    }
}

private fun tryAuth(mfc: MifareClassic, sector: Int): Boolean {
    val keys = listOf(MifareClassic.KEY_DEFAULT, ByteArray(6),
        byteArrayOf(0xA0.toByte(), 0xA1.toByte(), 0xA2.toByte(), 0xA3.toByte(), 0xA4.toByte(), 0xA5.toByte()))
    return keys.any { key -> mfc.authenticateSectorWithKeyA(sector, key) }
}

private fun minimalDump(size: Int): ByteArray = ByteArray(size).also { dump ->
    val sectors = if (size == 4096) 40 else 16
    for (sector in 0 until sectors) {
        val trailer = if (sector < 32) sector * 4 + 3 else 128 + (sector - 32) * 16 + 15
        val offset = trailer * 16
        for (i in 0..5) dump[offset + i] = 0xFF.toByte()
        dump[offset + 6] = 0xFF.toByte()
        dump[offset + 7] = 0x07
        dump[offset + 8] = 0x80.toByte()
        dump[offset + 9] = 0x69
        for (i in 10..15) dump[offset + i] = 0xFF.toByte()
    }
}
