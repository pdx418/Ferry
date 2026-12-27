package com.lsdlite.bt

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

/**
 * 蓝牙帧协议的回归测试。
 *
 * 这层一旦错，表现是「文件传过去了但内容是坏的」或者「传一半断掉」，
 * 是那种不看日志根本查不出来的 bug，所以必须钉死。
 */
class BtProtocolTest {

    // ---------- frame：编码 ----------

    @Test
    fun frame_layout_is_magic_type_length_payload() {
        val payload = "hi".toByteArray()
        val f = BtProtocol.frame(BtProtocol.Type.HELLO, payload)

        assertEquals("总长度 = 7 字节头 + payload", 7 + 2, f.size)
        assertEquals(0x46, f[0].toInt() and 0xFF)   // 'F'
        assertEquals(0x42, f[1].toInt() and 0xFF)   // 'B'
        assertEquals(BtProtocol.Type.HELLO, f[2])
        // 大端 4 字节长度
        assertEquals(0, f[3].toInt())
        assertEquals(0, f[4].toInt())
        assertEquals(0, f[5].toInt())
        assertEquals(2, f[6].toInt())
        assertEquals('h'.code.toByte(), f[7])
        assertEquals('i'.code.toByte(), f[8])
    }

    @Test
    fun frame_empty_payload_is_header_only() {
        val f = BtProtocol.frame(BtProtocol.Type.CANCEL, ByteArray(0))
        assertEquals(BtProtocol.HEADER_SIZE, f.size)
    }

    @Test
    fun frame_encodes_large_length_big_endian() {
        // 256 = 0x00000100，验证高字节没写错位置
        val payload = ByteArray(256)
        val f = BtProtocol.frame(BtProtocol.Type.DATA, payload)
        assertEquals(0, f[3].toInt())
        assertEquals(0, f[4].toInt())
        assertEquals(1, f[5].toInt() and 0xFF)
        assertEquals(0, f[6].toInt())
    }

    @Test
    fun frame_rejects_oversized_payload() {
        try {
            BtProtocol.frame(BtProtocol.Type.DATA, ByteArray(BtProtocol.MAX_PAYLOAD + 1))
            fail("超长 payload 应该抛 IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("太大"))
        }
    }

    // ---------- parseHeader：解头 ----------

    @Test
    fun parseHeader_roundtrip() {
        val f = BtProtocol.frame(BtProtocol.Type.OFFER, ByteArray(1234))
        val h = BtProtocol.parseHeader(f, f.size)
        assertEquals(BtProtocol.Type.OFFER, h!!.type)
        assertEquals(1234, h.payloadLength)
    }

    @Test
    fun parseHeader_rejects_bad_magic() {
        val bad = byteArrayOf(0x00, 0x00, 0x01, 0, 0, 0, 0)
        assertNull("magic 不对必须返回 null", BtProtocol.parseHeader(bad, bad.size))
    }

    @Test
    fun parseHeader_rejects_short_header() {
        val short = byteArrayOf(0x46, 0x42, 0x01)
        assertNull("不足 7 字节必须返回 null", BtProtocol.parseHeader(short, short.size))
    }

    @Test
    fun parseHeader_rejects_negative_length() {
        // 最高位置 1 → 解析成负数，说明流已错位
        val bad = byteArrayOf(0x46, 0x42, 0x04, 0xFF.toByte(), 0, 0, 0)
        assertNull("长度为负说明流已错位", BtProtocol.parseHeader(bad, bad.size))
    }

    @Test
    fun parseHeader_rejects_oversized_length() {
        // 超过 MAX_PAYLOAD，不能照着这个长度去分配数组（会 OOM）
        val n = BtProtocol.MAX_PAYLOAD + 1
        val bad = byteArrayOf(
            0x46, 0x42, 0x04,
            ((n ushr 24) and 0xFF).toByte(),
            ((n ushr 16) and 0xFF).toByte(),
            ((n ushr 8) and 0xFF).toByte(),
            (n and 0xFF).toByte(),
        )
        assertNull(BtProtocol.parseHeader(bad, bad.size))
    }

    // ---------- 通过流收发 ----------

    @Test
    fun channel_roundtrips_single_frame() {
        val buf = java.io.ByteArrayOutputStream()
        val out = BtChannel(java.io.ByteArrayInputStream(ByteArray(0)), buf)
        out.sendText(BtProtocol.Type.HELLO, """{"alias":"TST"}""")

        val ch = BtChannel(ByteArrayInputStream(buf.toByteArray()), java.io.ByteArrayOutputStream())
        val frame = ch.receive()!!
        assertEquals(BtProtocol.Type.HELLO, frame.type)
        assertEquals("""{"alias":"TST"}""", frame.text())
    }

    @Test
    fun channel_roundtrips_multiple_frames_in_order() {
        val buf = java.io.ByteArrayOutputStream()
        val writer = BtChannel(ByteArrayInputStream(ByteArray(0)), buf)
        writer.send(BtProtocol.Type.HELLO, "a".toByteArray())
        writer.send(BtProtocol.Type.OFFER, "b".toByteArray())
        writer.send(BtProtocol.Type.DATA, ByteArray(8192) { 7 })
        writer.send(BtProtocol.Type.DONE, "d".toByteArray())

        val ch = BtChannel(ByteArrayInputStream(buf.toByteArray()), java.io.ByteArrayOutputStream())
        assertEquals("a", ch.receive()!!.text())
        assertEquals("b", ch.receive()!!.text())
        val data = ch.receive()!!
        assertEquals(BtProtocol.Type.DATA, data.type)
        assertEquals(8192, data.payload.size)
        assertTrue(data.payload.all { it == 7.toByte() })
        assertEquals("d", ch.receive()!!.text())
        assertNull("读到流末尾应该返回 null", ch.receive())
    }

    @Test
    fun channel_survives_short_reads() {
        // 关键用例：蓝牙一次 read 常常只回来很少字节。
        // 用一个「每次最多只给 3 字节」的流模拟这种碎片化。
        val payload = ByteArray(500) { (it % 251).toByte() }
        val wire = BtProtocol.frame(BtProtocol.Type.DATA, payload)

        val choppy = object : java.io.InputStream() {
            private var pos = 0
            override fun read(): Int = if (pos < wire.size) wire[pos++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= wire.size) return -1
                val n = minOf(3, len, wire.size - pos)
                System.arraycopy(wire, pos, b, off, n)
                pos += n
                return n
            }
        }

        val frame = BtChannel(choppy, java.io.ByteArrayOutputStream()).receive()!!
        assertEquals(BtProtocol.Type.DATA, frame.type)
        assertArrayEquals("碎片化读取下内容必须完整", payload, frame.payload)
    }

    @Test
    fun channel_returns_null_on_clean_eof() {
        val ch = BtChannel(ByteArrayInputStream(ByteArray(0)), java.io.ByteArrayOutputStream())
        assertNull(ch.receive())
    }

    @Test
    fun channel_throws_on_truncated_header() {
        val ch = BtChannel(ByteArrayInputStream(byteArrayOf(0x46, 0x42)), java.io.ByteArrayOutputStream())
        try {
            ch.receive()
            fail("半个帧头应该抛 EOFException")
        } catch (e: java.io.EOFException) {
            assertTrue(e.message!!.contains("帧头不完整"))
        }
    }

    @Test
    fun channel_throws_on_truncated_payload() {
        val full = BtProtocol.frame(BtProtocol.Type.DATA, ByteArray(1000))
        val truncated = full.copyOfRange(0, 500)   // 头完整，payload 只有一半
        val ch = BtChannel(ByteArrayInputStream(truncated), java.io.ByteArrayOutputStream())
        try {
            ch.receive()
            fail("payload 不完整应该抛 EOFException —— 绝不能把截断的数据当完整文件")
        } catch (e: java.io.EOFException) {
            assertTrue(e.message!!.contains("payload 不完整"))
        }
    }

    @Test
    fun channel_throws_on_desync() {
        // 前 7 字节 magic 不对，说明流已错位，必须立刻炸掉而不是继续读
        val garbage = ByteArray(20) { 0x11 }
        val ch = BtChannel(ByteArrayInputStream(garbage), java.io.ByteArrayOutputStream())
        try {
            ch.receive()
            fail("magic 错位应该抛 IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("错位") || e.message!!.contains("非法"))
        }
    }

    @Test
    fun readFully_handles_partial_and_eof() {
        val src = ByteArrayInputStream(byteArrayOf(1, 2, 3))
        val buf = ByteArray(10)
        // 只给了 3 字节，要的却是 10 字节：返回实际读到的 3，不算错
        assertEquals(3, BtChannel.readFully(src, buf, 10))
        // 注意：buf[i] 是 Byte，必须显式 toInt() 比较。
        // 直接 assertEquals(1, buf[0]) 会走 Object 重载，Integer != Byte 而失败。
        assertEquals(1, buf[0].toInt())
        assertEquals(3, buf[2].toInt())
        assertEquals("没读到的位置应保持 0", 0, buf[5].toInt())

        val empty = ByteArrayInputStream(ByteArray(0))
        assertEquals(0, BtChannel.readFully(empty, ByteArray(5), 5))
    }

    // ---------- 类型名 ----------

    @Test
    fun typeName_covers_all_known_types() {
        assertEquals("HELLO", BtProtocol.typeName(BtProtocol.Type.HELLO))
        assertEquals("OFFER", BtProtocol.typeName(BtProtocol.Type.OFFER))
        assertEquals("ACCEPT", BtProtocol.typeName(BtProtocol.Type.ACCEPT))
        assertEquals("DATA", BtProtocol.typeName(BtProtocol.Type.DATA))
        assertEquals("DONE", BtProtocol.typeName(BtProtocol.Type.DONE))
        assertEquals("ERROR", BtProtocol.typeName(BtProtocol.Type.ERROR))
        assertEquals("CANCEL", BtProtocol.typeName(BtProtocol.Type.CANCEL))
        assertEquals("0x7F", BtProtocol.typeName(0x7F))
    }
}
