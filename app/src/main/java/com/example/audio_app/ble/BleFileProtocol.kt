package com.example.audio_app.ble

import com.example.audio_app.data.OpenMicProtocol
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

data class BleRemoteFile(val name: String, val size: Long, val directoryIndex: Long? = null)
data class BleFilePacket(val status: Int, val offset: Long, val total: Long, val data: ByteArray)
class RecorderBusyException : IOException("录音优先，停止并保存完成后继续蓝牙同步")

object BleFileProtocol {
    fun request(op: Int, id: Int, offset: Long, name: String): ByteArray {
        require(op in 1..2 && offset in 0..0xffffffffL)
        require((op == 1 && name.isEmpty()) || OpenMicProtocol.isValidFileName(name))
        val bytes = name.toByteArray(Charsets.US_ASCII)
        require(bytes.size <= 80)
        return ByteBuffer.allocate(7 + bytes.size).order(ByteOrder.LITTLE_ENDIAN)
            .put(op.toByte()).putShort(id.toShort()).putInt(offset.toInt()).put(bytes).array()
    }

    fun parse(bytes: ByteArray, id: Int): BleFilePacket {
        if (bytes.size < 3) throw IOException("蓝牙文件响应不完整")
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val status = buffer.get().toInt() and 255
        if ((buffer.short.toInt() and 65535) != id) throw IOException("蓝牙文件响应序号不匹配")
        if (status == 6) return BleFilePacket(6, 0, 0, byteArrayOf())
        when (status) {
            2 -> throw RecorderBusyException()
            3 -> throw IOException("SD 卡尚未挂载")
            4 -> throw IOException("无法读取 SD 卡录音，请重试")
            5 -> throw IOException("录音文件或读取位置无效")
        }
        if (status !in 0..1 || bytes.size !in 15..495) throw IOException("蓝牙文件响应无效")
        val offset = buffer.int.toLong() and 0xffffffffL
        val total = buffer.int.toLong() and 0xffffffffL
        val crc = buffer.int.toLong() and 0xffffffffL
        val data = bytes.copyOfRange(15, bytes.size)
        if (CRC32().apply { update(data) }.value != crc) throw IOException("蓝牙数据校验失败，请重试")
        return BleFilePacket(status, offset, total, data)
    }
}

/** FFF5 protocol used by Recorder firmware with index-selected files. */
internal object RecorderFileProtocol {
    fun request(op: Int, argument: Long): ByteArray {
        require(op in 1..2 && argument in 0..0xffffffffL)
        return ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN)
            .put(op.toByte()).putInt(argument.toInt()).array()
    }

    fun parseSelection(bytes: ByteArray, index: Long): IndexedFileSelection {
        val status = responseStatus(bytes)
        if (status == 1) return IndexedFileSelection.End
        if (status == 4) return IndexedFileSelection.Skip
        if (status != 0 || bytes.size !in 11..85) throw IOException("蓝牙文件列表无效")
        val size = ByteBuffer.wrap(bytes, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
        val name = bytes.copyOfRange(5, bytes.size).toString(Charsets.US_ASCII)
        if (size < 44 || !OpenMicProtocol.isValidFileName(name)) throw IOException("蓝牙文件列表无效")
        return IndexedFileSelection.File(BleRemoteFile(name, size, index))
    }

    fun parseChunk(bytes: ByteArray): ByteArray {
        if (responseStatus(bytes) != 0 || bytes.size !in 2..480) {
            throw IOException("蓝牙录音数据无效，请重新同步")
        }
        return bytes.copyOfRange(1, bytes.size)
    }

    private fun responseStatus(bytes: ByteArray): Int {
        val status = bytes.firstOrNull()?.toInt() ?: throw IOException("蓝牙文件响应不完整")
        if (status != 0 && bytes.size != 1) throw IOException("蓝牙文件响应无效")
        when (status) {
            2 -> throw RecorderBusyException()
            3 -> throw IOException("无法读取 SD 卡录音，请重试")
        }
        return status
    }
}

internal sealed interface IndexedFileSelection {
    data class File(val recording: BleRemoteFile) : IndexedFileSelection
    data object End : IndexedFileSelection
    data object Skip : IndexedFileSelection
}
