package com.lsdlite.bt

/**
 * 蓝牙（RFCOMM/SPP）通道上的极简帧协议。
 *
 * 为什么需要它：SPP 是**裸字节流**，没有任何消息边界。连续发两个文件时，
 * 接收方无法知道第一个文件的字节在哪里结束、第二个从哪里开始。所以必须
 * 自己定一层定长头的分帧。
 *
 * 帧格式（大端）：
 * ```
 * +--------+--------+----------+------------------+
 * | magic  | type   | length   | payload          |
 * | 2 byte | 1 byte | 4 byte   | length byte      |
 * | "FB"   |        |          |                  |
 * +--------+--------+----------+------------------+
 * ```
 * magic 用来在做错位之后尽早发现，别把半截数据当正文写进文件。
 *
 * 这个对象**不依赖任何 Android 类**，纯字节运算，因此能在 JVM 上直接单测。
 */
object BtProtocol {

    /** 帧头魔数：'F' 'B'（Ferry Bluetooth）。 */
    const val MAGIC_0: Byte = 0x46
    const val MAGIC_1: Byte = 0x42

    /** 帧头长度：2 magic + 1 type + 4 length。 */
    const val HEADER_SIZE = 7

    /**
     * 单个 DATA 帧的数据块大小。
     *
     * ★ 这个值受 RFCOMM MTU 硬约束：本机实测 mtu = 990 字节。
     *
     * 取 990 的整数倍（4 倍）而不是 4096，是为了让每次 write 恰好落在
     * MTU 边界上，避免「最后一个不完整的 MTU」这种浪费。
     *
     * 实测记录（25 MB 文件，同一台手机同一台电脑）：
     *   32 KB 块 + 每 256 KB flush       -> 57.0 KB/s
     *   4 KB 块  + 每 64 KB flush        -> 61.6 KB/s
     *
     * ★ 但真正的瓶颈不在块大小，而是 ACL 包类型退化了。
     *   手机日志（logcat）：
     *     btm_acl: change_connection_packet_types:
     *       Unable to include remote supported packet types as read feature incomplete
     *
     *   意思是 Android 蓝牙栈在「读取对端特性完成」之前就协商了包类型，
     *   结果 EDR 的 2-DH / 3-DH 高速包被排除，只能用基础 DH1 包。
     *
     *   DH1 每次只能带 27 字节，62 KB/s 折合约 2350 包/秒 —— 已经接近
     *   1.25ms 时隙的理论上限。这不是调参能解决的，是蓝牙包协商的问题。
     */
    const val CHUNK_SIZE = 3960   // = RFCOMM MTU(990) * 4，见下方说明

    /** 单帧 payload 上限。OFFER 里的清单可能较长，但 4 MB 已经远超合理范围。 */
    const val MAX_PAYLOAD = 4 * 1024 * 1024

    /** 帧类型。 */
    object Type {
        /** 建连后第一帧，交换设备名，让对方知道对端是谁。 */
        const val HELLO: Byte = 0x01

        /** 发起传输：带文件清单（JSON）。 */
        const val OFFER: Byte = 0x02

        /** 回应 OFFER：接受或拒绝。 */
        const val ACCEPT: Byte = 0x03

        /** 文件字节块。 */
        const val DATA: Byte = 0x04

        /** 单个文件传输结束。 */
        const val DONE: Byte = 0x05

        /** 出错说明（UTF-8 文本）。 */
        const val ERROR: Byte = 0x06

        /** 取消整个传输。 */
        const val CANCEL: Byte = 0x07

        /**
         * 接收方确认「整个文件收全了」。
         *
         * ★ 为什么必须有这个帧：
         *
         * 蓝牙没有 TCP 那种优雅关闭（FIN/ACK）。发送方 `write()` 返回成功
         * 只代表数据进了**本地** RFCOMM 缓冲，不代表对端收到了。
         * 这时候如果直接 `closesocket`，缓冲里没发完的数据会被就地丢弃。
         *
         * 实测：电脑端发完 1100000 字节、日志显示"传完"，
         * 手机端只收到 638096 字节，差 46% —— 剩下的都还在缓冲里被丢了。
         * 之前试过「发完 DONE 后等 1 秒」，根本不够：460 KB 按 78 KB/s
         * 要 6 秒，而且这个时间还随文件大小变化。
         *
         * 现在改成：接收方校验通过后回一个 DONE_ACK，发送方**等到它才关连接**。
         * 等待有超时（30 秒），避免对端崩了把发送方永久卡住。
         */
        const val DONE_ACK: Byte = 0x08
    }

    /**
     * 把一个 payload 编码成完整帧。
     *
     * @throws IllegalArgumentException payload 超过 [MAX_PAYLOAD]
     */
    fun frame(type: Byte, payload: ByteArray): ByteArray {
        require(payload.size <= MAX_PAYLOAD) {
            "payload 太大：${payload.size} > $MAX_PAYLOAD"
        }
        val out = ByteArray(HEADER_SIZE + payload.size)
        out[0] = MAGIC_0
        out[1] = MAGIC_1
        out[2] = type
        // 大端 4 字节长度
        val n = payload.size
        out[3] = ((n ushr 24) and 0xFF).toByte()
        out[4] = ((n ushr 16) and 0xFF).toByte()
        out[5] = ((n ushr 8) and 0xFF).toByte()
        out[6] = (n and 0xFF).toByte()
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, out, HEADER_SIZE, payload.size)
        }
        return out
    }

    /** 便利方法：文本 payload。 */
    fun frameText(type: Byte, text: String): ByteArray =
        frame(type, text.toByteArray(Charsets.UTF_8))

    /**
     * 解析一个帧头，返回 (type, payloadLength)；magic 不对返回 null。
     *
     * 只解析 7 字节头，payload 由调用方按长度再读。
     */
    fun parseHeader(header: ByteArray, length: Int): Header? {
        if (length < HEADER_SIZE) return null
        if (header[0] != MAGIC_0 || header[1] != MAGIC_1) return null
        val type = header[2]
        val n = ((header[3].toInt() and 0xFF) shl 24) or
            ((header[4].toInt() and 0xFF) shl 16) or
            ((header[5].toInt() and 0xFF) shl 8) or
            (header[6].toInt() and 0xFF)
        // 负数或超大长度都说明流已经错位，不能继续按它读取。
        if (n < 0 || n > MAX_PAYLOAD) return null
        return Header(type, n)
    }

    data class Header(val type: Byte, val payloadLength: Int)

    /** 类型名，只用于日志。 */
    fun typeName(type: Byte): String = when (type) {
        Type.HELLO -> "HELLO"
        Type.OFFER -> "OFFER"
        Type.ACCEPT -> "ACCEPT"
        Type.DATA -> "DATA"
        Type.DONE -> "DONE"
        Type.ERROR -> "ERROR"
        Type.CANCEL -> "CANCEL"
        Type.DONE_ACK -> "DONE_ACK"
        else -> "0x%02X".format(type)
    }
}
