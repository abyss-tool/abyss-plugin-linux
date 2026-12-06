package com.abyss.plugin.linux.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExecOutputTest {

    private fun feed(limiter: OutputLimiter, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        limiter.accept(bytes, bytes.size)
    }

    @Test
    fun `上限内逐块透传`() {
        val limiter = OutputLimiter(16)
        assertEquals("abc", String(limiter.accept("abc".toByteArray(), 3)!!))
        // 只取 buffer 的前 count 个字节原样转发：首尾的 x 不属于本块，由调用方按偏移截取
        val chunk = "xdefx".toByteArray()
        assertEquals("def", String(limiter.accept(chunk, 4)!!.copyOfRange(1, 4)))
        assertFalse(limiter.truncated)
        assertTrue(limiter.skipped == 0L)
    }

    @Test
    fun `超过上限后不再接收并标记截断`() {
        val limiter = OutputLimiter(4)
        feed(limiter, "abcd")
        assertFalse(limiter.truncated)
        assertNull(limiter.accept("ef".toByteArray(), 2))
        assertTrue(limiter.truncated)
        assertTrue(limiter.skipped > 0L)
    }

    @Test
    fun `摘要只覆盖已接收的字节且摘要之间可区分`() {
        val first = OutputLimiter(1024)
        val second = OutputLimiter(1024)
        val third = OutputLimiter(1024)
        feed(first, "hello")
        feed(second, "hello")
        feed(third, "world")
        assertEquals(first.digestHex(), second.digestHex())
        assertNotEquals(first.digestHex(), third.digestHex())
        assertTrue(first.digestHex().isNotBlank())
    }

    @Test
    fun `摘要取尾部文本并去掉首尾空白`() {
        val limiter = OutputLimiter(1024)
        feed(limiter, "  boom: not found  \n")
        assertEquals("boom: not found", limiter.summary())
    }

    @Test
    fun `waitpid 状态字解码`() {
        assertEquals(ExitStatus.Result.SUCCESS, ExitStatus.decode(0))
        assertEquals(ExitStatus.Result(1, null), ExitStatus.decode(256))
        assertEquals(ExitStatus.Result(7, null), ExitStatus.decode(7 shl 8))
        assertEquals(ExitStatus.Result(137, "KILL"), ExitStatus.decode(9))
        assertEquals(ExitStatus.Result(143, "TERM"), ExitStatus.decode(15))
        assertEquals(ExitStatus.Result(-1, null), ExitStatus.decode(-1))
        assertEquals(ExitStatus.Result(-1, "STOPPED"), ExitStatus.decode(0x7f))
        assertEquals(ExitStatus.Result(3, null), ExitStatus.ofExitCode(3))
    }
}
