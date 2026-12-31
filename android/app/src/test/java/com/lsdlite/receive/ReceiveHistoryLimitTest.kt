package com.lsdlite.receive

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.lsdlite.protocol.LsJson
import kotlinx.serialization.decodeFromString
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReceiveHistoryLimitTest {
    @Test fun trimKeepsTheFilesAndPersistsOnlyTheNewestRows() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val original = File.createTempFile("history-", ".jpg", File("build"))
        val bytes = ByteArray(128) { it.toByte() }
        try {
            original.writeBytes(bytes)
            fun add(n: Int) {
                val uri = if (n == 1) Uri.fromFile(original).toString() else "content://test/$n"
                ReceiveHistory.add(context, ReceivedFile(uri, "$n.jpg", "测试", 128, "设备", "LAN", n.toLong()), defer = true)
            }
            add(1)
            add(2)
            add(3)
            ReceiveHistory.setLimit(context, 2)
            assertEquals(listOf("3.jpg", "2.jpg"), ReceiveHistory.items.value.map { it.name })
            add(4)
            ReceiveHistory.flush(context)
            val stored = context.getSharedPreferences("received_files", Context.MODE_PRIVATE)
            val data = LsJson.decodeFromString<List<ReceivedFile>>(stored.getString("files", null)!!)
            assertEquals(listOf("4.jpg", "3.jpg"), data.map { it.name })
            assertEquals(2, ReceiveHistory.limit(context))
            assertThrows(IllegalArgumentException::class.java) { ReceiveHistory.setLimit(context, 0) }
            assertThrows(IllegalArgumentException::class.java) { ReceiveHistory.setLimit(context, ReceiveHistory.MAX_LIMIT + 1) }
            assertEquals(2, ReceiveHistory.limit(context))
            assertArrayEquals(bytes, original.readBytes())
        } finally {
            original.delete()
        }
    }
}
