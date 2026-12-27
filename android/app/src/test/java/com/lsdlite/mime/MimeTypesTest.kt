package com.lsdlite.mime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * MimeTypes 的回归测试。
 *
 * 背景 bug：中转站的文件是 `file://` URI，`ContentResolver.getType()` 对它
 * 一律返回 null，导致所有经中转站转发的文件都以 `application/octet-stream`
 * 发出去——对方存下来的照片在相册里扫不到，在桌面上是个白纸图标。
 */
class MimeTypesTest {

    // ---------- resolve：声明值优先，缺失或兜底值才按扩展名猜 ----------

    @Test
    fun resolve_keeps_valid_declared_type() {
        // 对方明确声明了一个不是兜底值的类型，不该被扩展名覆盖。
        assertEquals(
            "text/x-markdown",
            MimeTypes.resolve("text/x-markdown", "notes.md"),
        )
    }

    @Test
    fun resolve_replaces_fallback_with_guess() {
        // 关键用例：中转站的 file:// URI 拿不到类型，传进来的就是 null。
        assertEquals("image/jpeg", MimeTypes.resolve(null, "IMG_0001.jpg"))
        assertEquals("image/png", MimeTypes.resolve(null, "screenshot.png"))
        assertEquals("video/mp4", MimeTypes.resolve(null, "clip.mp4"))
        assertEquals("application/pdf", MimeTypes.resolve(null, "论文.pdf"))
    }

    @Test
    fun resolve_replaces_explicit_octet_stream_with_guess() {
        // 就算上游硬塞了 octet-stream，只要扩展名认得出，也该纠正过来。
        assertEquals(
            "image/heic",
            MimeTypes.resolve("application/octet-stream", "photo.HEIC"),
        )
    }

    @Test
    fun resolve_falls_back_when_extension_unknown() {
        assertEquals(
            MimeTypes.FALLBACK,
            MimeTypes.resolve(null, "some.unknownext"),
        )
        assertEquals(MimeTypes.FALLBACK, MimeTypes.resolve(null, "noextension"))
        assertEquals(MimeTypes.FALLBACK, MimeTypes.resolve("", ""))
    }

    @Test
    fun resolve_keeps_blank_declared_as_fallback() {
        assertEquals("application/pdf", MimeTypes.resolve("   ", "a.pdf"))
    }

    // ---------- extensionOf：路径与隐藏文件 ----------

    @Test
    fun extension_is_case_insensitive() {
        assertEquals("jpg", MimeTypes.extensionOf("A.JPG"))
        assertEquals("jpg", MimeTypes.extensionOf("a.JpG"))
    }

    @Test
    fun extension_ignores_directory_part() {
        // 对端用 fileName 表达目录层级（"照片/2026/a.jpg"），扩展名必须只看最后一段。
        assertEquals("jpg", MimeTypes.extensionOf("照片/2026/a.jpg"))
        assertEquals("txt", MimeTypes.extensionOf("dir.v2/sub/readme.txt"))
    }

    @Test
    fun extension_handles_backslashes_and_trailing_dot() {
        assertEquals("png", MimeTypes.extensionOf("dir\\nested\\x.png"))
        assertEquals("", MimeTypes.extensionOf("trailing."))
    }

    @Test
    fun dotfiles_have_no_extension() {
        // ".gitignore" 不是一个叫 gitignore 的扩展名。
        assertNull(MimeTypes.guess(".gitignore"))
        assertNull(MimeTypes.guess("/sdcard/.hidden"))
        assertEquals("", MimeTypes.extensionOf(".gitignore"))
    }

    @Test
    fun guess_is_null_for_unknown() {
        assertNull(MimeTypes.guess("package.unknownext"))
    }

    // ---------- 覆盖面：常见的手机分享场景 ----------

    @Test
    fun covers_common_shared_types() {
        val cases = mapOf(
            "a.jpg" to "image/jpeg",
            "a.jpeg" to "image/jpeg",
            "a.png" to "image/png",
            "a.gif" to "image/gif",
            "a.webp" to "image/webp",
            "a.mp4" to "video/mp4",
            "a.mov" to "video/quicktime",
            "a.mp3" to "audio/mpeg",
            "a.m4a" to "audio/mp4",
            "a.pdf" to "application/pdf",
            "a.docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "a.xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "a.pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "a.zip" to "application/zip",
            "a.7z" to "application/x-7z-compressed",
            "a.rar" to "application/vnd.rar",
            "a.apk" to "application/vnd.android.package-archive",
            "a.txt" to "text/plain",
            "a.md" to "text/markdown",
            "a.json" to "application/json",
        )
        cases.forEach { (name, expected) ->
            assertEquals("扩展名 $name 的类型不对", expected, MimeTypes.guess(name))
        }
    }
}
