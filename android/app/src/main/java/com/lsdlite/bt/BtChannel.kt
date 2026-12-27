package com.lsdlite.bt

import kotlinx.serialization.Serializable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * 在一对输入/输出流上收发 [BtProtocol] 帧。
 *
 * 这个类只管「按帧读写字节」，不认识任何业务语义 —— 业务在 [BtSession] 里。
 * 同样不依赖 Android 类，可以用 ByteArray 流直接单测。
 */
class BtChannel(private val input: InputStream, private val output: OutputStream) {

    /** 写出一个帧并 flush。SPP 不 flush 的话数据会滞留在缓冲区。 */
    /**
     * 写一个帧并立刻 flush。
     *
     * ★ 必须显式 flush：RFCOMM 的 OutputStream 有缓冲，不 flush 的话
     * 小帧（HELLO / ACCEPT）会一直滞留在用户态缓冲区里，对端什么都收不到。
     * 这在真机上表现为「连上但对方没有任何反应」，非常难查。
     */
    /**
     * 写一个帧。
     *
     * ★ 默认**不 flush**。这是在真机上把速度从 ~100 KB/s 提到正常水平的关键。
     *
     * 原因：`BluetoothSocket.outputStream` 不是 BufferedOutputStream，每次
     * flush() 都是一次底层 write 系统调用。原来每 8 KB 就 flush 一次，
     * 传 1 GB 要 12.5 万次系统调用，而蓝牙单次 write 的额外开销（JNI +
     * RFCOMM 帧封装）远大于 8 KB 数据本身，结果就是速度卡在 100 KB/s 左右。
     *
     * 现在改成：小帧（控制帧）仍然 flush 保证对方立刻看到；
     * DATA 帧由调用方按块累积，传完一个文件再 flush。
     *
     * @param flush true 表示写完立刻刷出去（控制帧必须 true，否则对方
     *              的 accept 会一直等不到答复）
     */
    @Synchronized
    fun send(type: Byte, payload: ByteArray, flush: Boolean = true) {
        val wire = BtProtocol.frame(type, payload)
        output.write(wire)
        if (flush) output.flush()
    }

    /** 便利方法：文本帧。控制帧一律 flush。 */
    fun sendText(type: Byte, text: String) {
        send(type, text.toByteArray(Charsets.UTF_8), flush = true)
    }

    /**
     * 数据帧：不 flush，交给调用方批量刷。
     *
     * 单独开这个方法而不是给 send 加默认参数，是为了让「控制帧必须 flush、
     * 数据帧不要 flush」这个区别在调用处一眼可见 —— 漏了 flush 会导致
     * 协议卡死，多 flush 只是慢一点，两者后果差别很大。
     */
    fun sendData(payload: ByteArray) {
        send(BtProtocol.Type.DATA, payload, flush = false)
    }

    /** 把累积的数据真正推出去。一个文件传完、或进度更新时调用。 */
    @Synchronized
    fun flush() {
        output.flush()
    }

    /**
     * 读下一个帧。
     *
     * 返回 null 表示对端正常关闭（流结束）；magic 不匹配或长度非法时抛
     * [IOException] —— 那是流错位，继续读下去只会把垃圾当正文写进文件。
     */
    fun receive(): Frame? {
        val header = ByteArray(BtProtocol.HEADER_SIZE)
        val got = readFully(input, header, header.size)
        if (got == 0) return null          // 干净的对端关闭
        if (got < header.size) throw EOFException("帧头不完整：只读到 $got 字节")

        val parsed = BtProtocol.parseHeader(header, header.size)
            ?: throw IOException("帧头非法（magic 或长度不对），流可能已错位")

        if (parsed.payloadLength == 0) return Frame(parsed.type, ByteArray(0))

        val payload = ByteArray(parsed.payloadLength)
        val n = readFully(input, payload, parsed.payloadLength)
        if (n < parsed.payloadLength) {
            throw EOFException("payload 不完整：想要 ${parsed.payloadLength}，只读到 $n")
        }
        return Frame(parsed.type, payload)
    }

    data class Frame(val type: Byte, val payload: ByteArray) {
        fun text(): String = payload.toString(Charsets.UTF_8)

        // data class 带 ByteArray 必须重写这两个，否则用引用比较
        override fun equals(other: Any?): Boolean =
            other is Frame && type == other.type && payload.contentEquals(other.payload)

        override fun hashCode(): Int = 31 * type + payload.contentHashCode()
    }

    companion object {
        /**
         * 尽量读满 [len] 字节，返回实际读到的字节数。
         *
         * 蓝牙一次 read 可能只回来几十字节，必须循环；这是最容易写错的地方
         * （单次 read 就当读完，会让大文件在传输中途被截断）。
         */
        fun readFully(input: InputStream, buf: ByteArray, len: Int): Int {
            var off = 0
            while (off < len) {
                val n = input.read(buf, off, len - off)
                if (n < 0) break
                off += n
            }
            return off
        }
    }
}

/**
 * OFFER 帧里带的文件条目。和 LocalSend 的 FileDto 长得像，但是**另一套**：
 * 蓝牙这条通道和 LocalSend 协议完全独立，不要混用。
 */
@Serializable
data class BtFileEntry(
    val id: String,
    val name: String,
    val size: Long,
)

/** OFFER 帧的 payload。 */
@Serializable
data class BtOffer(
    val alias: String,
    val files: List<BtFileEntry>,
) {
    val totalBytes: Long get() = files.sumOf { it.size }
}

/** HELLO 帧的 payload。 */
@Serializable
data class BtHello(
    val alias: String,
    /** 协议版本，以后改帧格式时靠它拒绝不兼容的对端。 */
    val version: Int = PROTOCOL_VERSION,
) {
    companion object {
        const val PROTOCOL_VERSION = 1
    }
}

/** ACCEPT 帧的 payload：接受哪些文件。 */
@Serializable
data class BtAccept(
    val accepted: Boolean,
    /** 接受时列出要传哪些 id；空表示全部。 */
    val ids: List<String> = emptyList(),
    /** 拒绝时给的理由，显示给用户。 */
    val reason: String = "",
)

/** DONE 帧的 payload：一个文件传完了。 */
@Serializable
data class BtDoneFile(
    val id: String,
    val bytes: Long,
)
