package com.lsdlite.receive

import com.lsdlite.mime.MimeTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Saver 里那几段纯逻辑的回归测试。
 *
 * 这些都是「收到对端给的名字 → 决定落到磁盘上叫什么、带什么类型」的关键环节，
 * 出错的表现很隐蔽：文件存下来了，但名字被改坏、或者类型丢了导致相册扫不到。
 * 它们不碰 Android 框架，可以在 JVM 上直接跑。
 */
class SaverTest {

    // ---------- split：相对路径拆成 (目录, 文件名) ----------

    @Test
    fun split_keeps_nested_directories() {
        // 对端用 fileName 表达层级（"照片/2026/a.jpg"），目录结构必须原样还原。
        assertEquals("照片/2026" to "a.jpg", Saver.split("照片/2026/a.jpg"))
    }

    @Test
    fun split_plain_name_has_empty_dir() {
        assertEquals("" to "a.jpg", Saver.split("a.jpg"))
    }

    @Test
    fun split_normalises_backslashes_and_edges() {
        assertEquals("dir/sub" to "a.txt", Saver.split("\\dir\\sub\\a.txt"))
        assertEquals("dir" to "a.txt", Saver.split("/dir/a.txt/"))
        assertEquals("" to "a.txt", Saver.split("a.txt///"))
    }

    @Test
    fun split_blank_becomes_received_bin() {
        // 极端情况：对端给的名字清洗完是空的，不能拿空名字去建文件。
        assertEquals("" to "received.bin", Saver.split(""))
        assertEquals("" to "received.bin", Saver.split("///"))
    }

    @Test
    fun split_filters_dot_segments_as_defence_in_depth() {
        // ★ 行为变了（2026-12-03）。
        //
        // 原来这一层只拆不算，`"../x"` 会得到 `".." to "x"`，靠上游
        // `ReceiveServer.sanitize` 兜底。但 Saver 是落盘的最后一环，
        // 不该假设上游一定干净 —— 万一以后加了一条新路径忘了调 sanitize，
        // `../../etc/passwd` 就直接写到保存目录外面了。
        //
        // 现在这里也过滤 `.` / `..` / 空段，双保险。
        assertEquals("" to "x", Saver.split("../x"))
        assertEquals("" to "x", Saver.split("./x"))
        assertEquals("a" to "x", Saver.split("a/../x"))
        assertEquals("a/b" to "x", Saver.split("a/./b/x"))
        // 任意深度都不该残留 ".."
        val (dir, name) = Saver.split("../../../../etc/passwd")
        assertFalse("目录里不该有 ..：$dir", dir.contains(".."))
        assertEquals("etc" to "passwd", dir to name)
    }

    @Test
    fun split_never_returns_traversal_components() {
        // 穷举几个典型穿越写法，任何一段都不能是 "." 或 ".."
        val samples = listOf(
            "../a", "a/..", "../../a/b", "..\\..\\a", "/../a", "./../a",
            "a/../..", "..", ".", "....//a",
        )
        for (s in samples) {
            val (dir, name) = Saver.split(s)
            for (seg in dir.split('/').filter { it.isNotEmpty() }) {
                assertFalse("输入 $s 产生非法段 $seg", seg == "." || seg == "..")
            }
            assertFalse("输入 $s 的文件名非法：$name", name == "." || name == "..")
        }
    }

    // ---------- dedupe：同名文件自动改名，不覆盖 ----------

    @Test
    fun dedupe_returns_name_when_free() {
        assertEquals("a.txt", Saver.dedupe("a.txt") { false })
    }

    @Test
    fun dedupe_appends_counter_before_extension() {
        val taken = setOf("a.txt", "a(1).txt")
        assertEquals("a(2).txt", Saver.dedupe("a.txt") { it in taken })
    }

    @Test
    fun dedupe_handles_files_without_extension() {
        assertEquals("notes(1)", Saver.dedupe("notes") { it == "notes" })
    }

    @Test
    fun dedupe_handles_dotfiles() {
        // ".gitignore" 的点是文件名的第一个字符（dot = 0），不能被当成扩展名
        // 分隔符。否则会拆成 stem="" + ext=".gitignore"，生成 "(1).gitignore"
        // 这种把文件变成隐藏文件的鬼东西。正确结果是原样加后缀。
        val taken = setOf(".gitignore")
        assertEquals(".gitignore(1)", Saver.dedupe(".gitignore") { it in taken })
    }

    @Test
    fun dedupe_handles_multiple_dots() {
        val taken = setOf("photo.v2.jpg")
        assertEquals("photo.v2(1).jpg", Saver.dedupe("photo.v2.jpg") { it in taken })
    }

    @Test
    fun dedupe_gives_up_with_timestamp_after_1000_tries() {
        // 极端情况：同名文件已经堆了 1000 个，用一个带时间戳的名字兜底，
        // 不能死循环。
        val got = Saver.dedupe("a.txt") { true }
        assertTrue("应该带时间戳兜底，实际是 $got", got.startsWith("a(") && got.endsWith(").txt"))
        assertFalse(got == "a(1000).txt")
    }

    // ---------- resolveMime：落盘时该带什么类型 ----------

    @Test
    fun resolveMime_uses_extension_over_declared() {
        // 关键点：不能用声明的类型去建文档，否则 Windows 上 `a.md` 会变成 `a.md.txt`。
        assertEquals("text/markdown", Saver.resolveMime("text/plain", "a.md"))
    }

    @Test
    fun resolveMime_falls_back_to_declared_for_unknown_extension() {
        // 扩展名认不出来时，信的声明值。
        assertEquals("application/x-custom", Saver.resolveMime("application/x-custom", "a.unknownext"))
    }

    @Test
    fun resolveMime_returns_blank_when_nothing_known() {
        // 空串不是错误：调用方据此**不写** MIME 列，交给系统按扩展名判断。
        // 这比强行写 octet-stream 好——后者会让照片在相册里彻底消失。
        assertEquals("", Saver.resolveMime("application/octet-stream", "a.unknownext"))
        assertEquals("", Saver.resolveMime("", "noextension"))
        assertEquals("", Saver.resolveMime("  ", "noextension"))
    }

    @Test
    fun resolveMime_detects_common_photos_received_from_staging() {
        // 复现原始 bug 的场景：经中转站转发，声明值只有 octet-stream。
        assertEquals("image/jpeg", Saver.resolveMime(MimeTypes.FALLBACK, "照片/IMG_0001.jpg"))
        assertEquals("video/mp4", Saver.resolveMime(MimeTypes.FALLBACK, "clip.mp4"))
        assertEquals("image/png", Saver.resolveMime(MimeTypes.FALLBACK, "share_abc.png"))
    }
}
