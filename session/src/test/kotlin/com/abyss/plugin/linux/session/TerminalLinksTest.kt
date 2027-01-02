package com.abyss.plugin.linux.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 终端网址定位：单行、跨自动换行、句尾标点、多链接、越界。 */
class TerminalLinksTest {

    private fun row(text: String, cols: Int = 40): List<String> {
        val cells = text.map { it.toString() }.toMutableList()
        require(cells.size <= cols) { "测试行超过列数" }
        while (cells.size < cols) cells.add(" ")
        return cells
    }

    @Test
    fun `单行网址 按在行内任意位置都能取到整条`() {
        val cells = listOf(row("dsh web: http://127.0.0.1:3080/?token=abc123", cols = 60))
        assertEquals("http://127.0.0.1:3080/?token=abc123", TerminalLinks.findIn(cells, 0, 9)?.url)
        assertEquals("http://127.0.0.1:3080/?token=abc123", TerminalLinks.findIn(cells, 0, 59)?.url)
        assertEquals(9, TerminalLinks.findIn(cells, 0, 9)!!.startCell)
    }

    @Test
    fun `跨自动换行的网址拼回一条`() {
        val cols = 20
        val url = "http://127.0.0.1:3080/?token=T0u_paswMsvMX3GcZihsainWaWcee5PRH0z465863Kg"
        // 75 个字符的网址占 4 行（20 + 20 + 20 + 15）：前三行写满 → 延续
        val cells = url.chunked(cols).map { row(it, cols) }
        assertEquals(4, cells.size)
        // 按在最后一行中段
        assertEquals(url, TerminalLinks.findIn(cells, 3, 6)?.url)
        // 按在第一行
        assertEquals(url, TerminalLinks.findIn(cells, 0, 4)?.url)
        // 链接占用的格区间覆盖四行
        val link = TerminalLinks.findIn(cells, 3, 6)!!
        assertEquals(0, link.startCell)
        assertEquals(url.length - 1, link.endCell)
    }

    @Test
    fun `上一行没写满时不与下一行拼接`() {
        val cells = listOf(row("done http://a.example/x"), row("see http://b.example/y"))
        assertEquals("http://b.example/y", TerminalLinks.findIn(cells, 1, 2)?.url)
        assertEquals("http://a.example/x", TerminalLinks.findIn(cells, 0, 2)?.url)
    }

    @Test
    fun `句尾标点与落单的右括号不属于网址 成对括号属于网址`() {
        fun url(text: String) = TerminalLinks.findIn(listOf(row(text)), 0, 4)?.url
        assertEquals("http://a.example/c", url("see http://a.example/c."))
        assertEquals("http://a.example/c", url("see (http://a.example/c)"))
        assertEquals("http://a.example/(x)", url("see http://a.example/(x)"))
        assertEquals("http://a.example/c", url("see http://a.example/c, next"))
    }

    @Test
    fun `一行里两条网址 只取按到的那条`() {
        val text = "http://a.example/1 http://b.example/2"
        val cells = listOf(row(text))
        assertEquals("http://a.example/1", TerminalLinks.findIn(cells, 0, 3)?.url)
        assertEquals("http://b.example/2", TerminalLinks.findIn(cells, 0, 19)?.url)
        assertEquals("http://b.example/2", TerminalLinks.findIn(cells, 0, 36)?.url)
        // 按在两条之间的空格上（第 18 格）：不猜
        assertNull(TerminalLinks.findIn(cells, 0, 18))
    }

    @Test
    fun `越界 空行 没有网址 都返回空`() {
        val cells = listOf(row("plain text here"))
        assertNull(TerminalLinks.findIn(cells, 0, 2))
        assertNull(TerminalLinks.findIn(cells, 3, 2))
        assertNull(TerminalLinks.findIn(cells, 0, 77))
        assertNull(TerminalLinks.findIn(emptyList(), 0, 0))
    }

    @Test
    fun `ftp 与 ssh 等带协议头的地址同样识别`() {
        assertEquals("ftp://files.example/a", TerminalLinks.findIn(listOf(row("see ftp://files.example/a")), 0, 2)?.url)
        assertEquals("ssh://user@10.0.0.2:2222", TerminalLinks.findIn(listOf(row("ssh://user@10.0.0.2:2222 ok")), 0, 10)?.url)
    }

    @Test
    fun `宽字符续格不占字符 网址后的中文标点不混入`() {
        // 第二格是宽字符的续格（文本为空），不应让字符与格号的对应错位
        val cells = listOf(listOf("h", "", "i", " ") + row("http://c.example/z", 36))
        assertEquals("http://c.example/z", TerminalLinks.findIn(cells, 0, 6)?.url)
    }
}
