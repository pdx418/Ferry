package com.lsdlite.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextShareHelperTest {

    @Test
    fun suggestMarkdownFileName_uses_first_heading_line() {
        val name = TextShareHelper.suggestMarkdownFileName("# 会议纪要\n- 内容", "1218-210000")
        assertEquals("会议纪要.md", name)
    }

    @Test
    fun suggestMarkdownFileName_strips_illegal_chars_and_truncates() {
        val name = TextShareHelper.suggestMarkdownFileName("## a/b:c*d?e\"f<g>h|1234567890", "1218-210000")
        assertEquals("abcdefgh1234567890.md", name)
    }

    @Test
    fun suggestMarkdownFileName_falls_back_for_short_or_reserved_names() {
        assertEquals("笔记-1218-210000.md", TextShareHelper.suggestMarkdownFileName("a", "1218-210000"))
        assertEquals("笔记-1218-210000.md", TextShareHelper.suggestMarkdownFileName("CON", "1218-210000"))
        assertEquals("笔记-1218-210000.md", TextShareHelper.suggestMarkdownFileName("  \n  ", "1218-210000"))
    }

    @Test
    fun isHttpUrl_detects_single_links_only() {
        assertTrue(TextShareHelper.isHttpUrl("https://github.com/localsend/localsend"))
        assertTrue(TextShareHelper.isHttpUrl("  http://192.168.1.1:8080/a  "))
        assertFalse(TextShareHelper.isHttpUrl("https://a.com 看这个"))
        assertFalse(TextShareHelper.isHttpUrl("普通文字"))
    }
}
