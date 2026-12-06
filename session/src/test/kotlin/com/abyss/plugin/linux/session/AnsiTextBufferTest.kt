package com.abyss.plugin.linux.session

import org.junit.Assert.assertEquals
import org.junit.Test

class AnsiTextBufferTest {

    @Test
    fun `纯文本与换行原样保留`() {
        val buffer = AnsiTextBuffer()
        assertEquals("hello\nworld\n", buffer.append("hello\nworld\n"))
    }

    @Test
    fun `CSI 颜色与光标序列被剥离`() {
        val buffer = AnsiTextBuffer()
        assertEquals("ok\n", buffer.append("\u001b[32mok\u001b[0m\u001b[2K\n"))
        assertEquals("a b", buffer.clear().then { buffer.append("a\u001b[1;31mb\u001b[0m b") })
    }

    @Test
    fun `OSC 标题与超链接序列被剥离`() {
        val buffer = AnsiTextBuffer()
        assertEquals("title", buffer.append("\u001b]0;title\u0007"))
        assertEquals("link", buffer.clear().then { buffer.append("\u001b]8;;https://example.com\u001b\\link\u001b]8;;\u001b\\") })
    }

    @Test
    fun `回车换行不吞行而单独回车覆盖当前行`() {
        val buffer = AnsiTextBuffer()
        assertEquals("line1\nline2\n", buffer.append("line1\r\nline2\r\n"))
        assertEquals("100%\n", buffer.clear().then { buffer.append("10%\r100%\n") })
    }

    @Test
    fun `退格删除当前行前一个字符`() {
        val buffer = AnsiTextBuffer()
        assertEquals("aX\n", buffer.append("abc\b\bX\n"))
        assertEquals("\n", buffer.clear().then { buffer.append("\b\n") })
    }

    @Test
    fun `超过上限时只保留尾部`() {
        val buffer = AnsiTextBuffer(maxChars = 10)
        val result = buffer.append("0123456789abcdefghij")
        assertEquals("abcdefghij", result)
        assertEquals(10, buffer.text().length)
    }
}
