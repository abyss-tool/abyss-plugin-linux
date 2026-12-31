package com.abyss.plugin.linux.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 终端模拟器的网格语义：换行滚动、擦除、颜色、光标移动、备用屏幕、宽字符与缩放。 */
class TerminalEmulatorTest {

    private fun text(line: TerminalEmulator.Line): String {
        val raw = StringBuilder()
        for (code in line.codes) if (code != TerminalEmulator.WIDE_CONTINUATION) raw.appendCodePoint(code)
        return raw.toString().trimEnd()
    }

    private fun emulator(cols: Int = 10, rows: Int = 3, scrollback: Int = 10) =
        TerminalEmulator(initialCols = cols, initialRows = rows, maxScrollback = scrollback)

    @Test
    fun `写入文本落在第一行并推进光标`() {
        val term = emulator()
        term.feed("hello")
        assertEquals("hello", text(term.screenLines()[0]))
        assertEquals(0 to 5, term.cursorRow to term.cursorCol)
    }

    @Test
    fun `回车换行移到下一行行首`() {
        val term = emulator()
        term.feed("ab\r\ncd")
        assertEquals("ab", text(term.screenLines()[0]))
        assertEquals("cd", text(term.screenLines()[1]))
        assertEquals(1 to 2, term.cursorRow to term.cursorCol)
    }

    @Test
    fun `自动换行 - 写满一行后下一个字符换到下一行`() {
        val term = emulator(cols = 5)
        term.feed("abcde")
        // 刚写满时光标停在最后一列，尚未换行
        assertEquals(0 to 4, term.cursorRow to term.cursorCol)
        term.feed("f")
        assertEquals(1 to 1, term.cursorRow to term.cursorCol)
        assertEquals("abcde", text(term.screenLines()[0]))
        assertEquals("f", text(term.screenLines()[1]))
    }

    @Test
    fun `关闭自动换行时行尾字符原地覆盖`() {
        val term = emulator(cols = 5)
        term.feed("${TerminalInput.ESC}[?7labcdef")
        assertEquals(0, term.cursorRow)
        assertEquals("abcdf", text(term.screenLines()[0]))
    }

    @Test
    fun `超出屏幕行数时顶部行进入回滚历史`() {
        val term = emulator(rows = 3, scrollback = 10)
        term.feed("1\r\n2\r\n3\r\n4\r\n5")
        val screen = term.screenLines().map { text(it) }
        assertEquals(listOf("3", "4", "5"), screen)
        assertEquals(listOf("1", "2"), term.scrollbackLines().map { text(it) })
        assertEquals(2, term.cursorRow)
    }

    @Test
    fun `回滚历史有上限`() {
        val term = emulator(rows = 2, scrollback = 2)
        (1..10).forEach { term.feed("$it\r\n") }
        assertEquals(2, term.scrollbackSize())
    }

    @Test
    fun `CSI K 擦除光标到行尾`() {
        val term = emulator()
        term.feed("abcdef${TerminalInput.ESC}[3D${TerminalInput.ESC}[K")
        assertEquals("abc", text(term.screenLines()[0]))
    }

    @Test
    fun `CSI 2K 擦除整行`() {
        val term = emulator()
        term.feed("abcdef${TerminalInput.ESC}[2K")
        assertEquals("", text(term.screenLines()[0]))
    }

    @Test
    fun `CSI 2J 清屏且光标不动`() {
        val term = emulator()
        term.feed("abc\r\ndef${TerminalInput.ESC}[2J")
        assertEquals("", text(term.screenLines()[0]))
        assertEquals("", text(term.screenLines()[1]))
        assertEquals(1 to 3, term.cursorRow to term.cursorCol)
    }

    @Test
    fun `光标定位与上下左右移动`() {
        val term = emulator(cols = 10, rows = 4)
        term.feed("${TerminalInput.ESC}[2;3H")
        assertEquals(1 to 2, term.cursorRow to term.cursorCol)
        term.feed("${TerminalInput.ESC}[A")
        assertEquals(0 to 2, term.cursorRow to term.cursorCol)
        term.feed("${TerminalInput.ESC}[2C")
        assertEquals(0 to 4, term.cursorRow to term.cursorCol)
        term.feed("${TerminalInput.ESC}[B${TerminalInput.ESC}[D")
        assertEquals(1 to 3, term.cursorRow to term.cursorCol)
    }

    @Test
    fun `光标移动不会越界`() {
        val term = emulator(cols = 4, rows = 2)
        term.feed("${TerminalInput.ESC}[9A${TerminalInput.ESC}[9D")
        assertEquals(0 to 0, term.cursorRow to term.cursorCol)
        term.feed("${TerminalInput.ESC}[9B${TerminalInput.ESC}[9C")
        assertEquals(1 to 3, term.cursorRow to term.cursorCol)
    }

    @Test
    fun `SGR 设置前景背景与属性并复位`() {
        val term = emulator()
        term.feed("${TerminalInput.ESC}[1;31;44mX${TerminalInput.ESC}[0mY")
        val line = term.screenLines()[0]
        assertEquals(1, line.fg[0])
        assertEquals(4, line.bg[0])
        assertEquals(TerminalEmulator.ATTR_BOLD, line.attrs[0])
        assertEquals(TerminalEmulator.DEFAULT_FG, line.fg[1])
        assertEquals(TerminalEmulator.DEFAULT_BG, line.bg[1])
        assertEquals(0, line.attrs[1])
    }

    @Test
    fun `SGR 亮色与 256 色与真彩色`() {
        val term = emulator()
        term.feed("${TerminalInput.ESC}[91mA${TerminalInput.ESC}[38;5;196mB${TerminalInput.ESC}[38;2;10;20;30mC")
        val line = term.screenLines()[0]
        assertEquals(9, line.fg[0])
        assertEquals(196, line.fg[1])
        assertEquals(TerminalEmulator.TRUE_COLOR_FLAG or 0x0A141E, line.fg[2])
    }

    @Test
    fun `OSC 标题被吞掉不进屏幕`() {
        val term = emulator()
        term.feed("a${TerminalInput.ESC}]0;my title\u0007b")
        assertEquals("ab", text(term.screenLines()[0]))
        assertEquals("my title", term.title)
    }

    @Test
    fun `备用屏幕切换后主屏内容恢复`() {
        val term = emulator()
        term.feed("main")
        term.feed("${TerminalInput.ESC}[?1049h")
        assertTrue(term.alternateScreen)
        assertEquals("", text(term.screenLines()[0]))
        term.feed("alt")
        term.feed("${TerminalInput.ESC}[?1049l")
        assertFalse(term.alternateScreen)
        assertEquals("main", text(term.screenLines()[0]))
        assertEquals(0 to 4, term.cursorRow to term.cursorCol)
    }

    @Test
    fun `光标可见性与括号粘贴模式`() {
        val term = emulator()
        term.feed("${TerminalInput.ESC}[?25l")
        assertNull(term.visibleCursor())
        term.feed("${TerminalInput.ESC}[?25h")
        assertEquals(0 to 0, term.visibleCursor())
        term.feed("${TerminalInput.ESC}[?2004h")
        assertTrue(term.bracketedPaste)
        assertEquals("${TerminalInput.ESC}[200~hi${TerminalInput.ESC}[201~", TerminalInput.paste(term, "hi"))
        term.feed("${TerminalInput.ESC}[?2004l")
        assertEquals("hi", TerminalInput.paste(term, "hi"))
    }

    @Test
    fun `应用方向键模式改变方向键序列`() {
        val term = emulator()
        assertEquals("${TerminalInput.ESC}[A", TerminalInput.arrow(term, 'A'))
        term.feed("${TerminalInput.ESC}[?1h")
        assertEquals("${TerminalInput.ESC}OA", TerminalInput.arrow(term, 'A'))
        assertEquals("${TerminalInput.ESC}OH", TerminalInput.home(term))
    }

    @Test
    fun `宽字符占两格`() {
        val term = emulator(cols = 6)
        term.feed("中文a")
        val line = term.screenLines()[0]
        assertEquals('中'.code, line.codes[0])
        assertEquals(TerminalEmulator.WIDE_CONTINUATION, line.codes[1])
        assertEquals('文'.code, line.codes[2])
        assertEquals('a'.code, line.codes[4])
        assertEquals(0 to 5, term.cursorRow to term.cursorCol)
    }

    @Test
    fun `宽字符在行尾放不下时换行`() {
        val term = emulator(cols = 5)
        term.feed("abcd中")
        assertEquals("abcd", text(term.screenLines()[0]))
        assertEquals("中", text(term.screenLines()[1]))
    }

    @Test
    fun `退格与制表位`() {
        val term = emulator(cols = 20)
        term.feed("ab\tX")
        assertEquals(9, term.cursorCol)
        assertEquals('X'.code, term.screenLines()[0].codes[8])
        term.feed("\b")
        assertEquals(8, term.cursorCol)
        term.feed("\b\b")
        assertEquals(6, term.cursorCol)
    }

    @Test
    fun `插入行与删除行`() {
        val term = emulator(rows = 4)
        term.feed("1\r\n2\r\n3")
        term.feed("${TerminalInput.ESC}[1;1H${TerminalInput.ESC}[L")
        assertEquals(listOf("", "1", "2", "3"), term.screenLines().map { text(it) })
        term.feed("${TerminalInput.ESC}[M${TerminalInput.ESC}[M")
        assertEquals(listOf("2", "3", "", ""), term.screenLines().map { text(it) })
    }

    @Test
    fun `反向索引在滚动区域顶部下推一行`() {
        val term = emulator(rows = 3)
        term.feed("1\r\n2\r\n3${TerminalInput.ESC}[H${TerminalInput.ESC}M")
        assertEquals(listOf("", "1", "2"), term.screenLines().map { text(it) })
    }

    @Test
    fun `滚动区域内滚动不影响区域外`() {
        val term = emulator(rows = 4)
        term.feed("top\r\n1\r\n2\r\nbottom")
        term.feed("${TerminalInput.ESC}[2;3r${TerminalInput.ESC}[3;1H\n")
        assertEquals(listOf("top", "2", "", "bottom"), term.screenLines().map { text(it) })
    }

    @Test
    fun `缩放 - 增列补空白减列截断`() {
        val term = emulator(cols = 5)
        term.feed("abcde")
        term.resize(8, 3)
        assertEquals(8, term.cols)
        assertEquals("abcde", text(term.screenLines()[0]))
        term.resize(3, 3)
        assertEquals("abc", text(term.screenLines()[0]))
        assertEquals(2, term.cursorCol)
    }

    @Test
    fun `缩放 - 减行时顶部进入回滚历史`() {
        val term = emulator(rows = 3)
        term.feed("1\r\n2\r\n3")
        term.resize(10, 2)
        assertEquals(listOf("1"), term.scrollbackLines().map { text(it) })
        assertEquals(listOf("2", "3"), term.screenLines().map { text(it) })
        term.resize(10, 4)
        assertEquals(listOf("2", "3", "", ""), term.screenLines().map { text(it) })
    }

    @Test
    fun `清屏清空回滚历史`() {
        val term = emulator(rows = 2)
        term.feed("1\r\n2\r\n3")
        assertEquals(1, term.scrollbackSize())
        term.clearAll()
        assertEquals(0, term.scrollbackSize())
        assertEquals(listOf("", ""), term.screenLines().map { text(it) })
        assertEquals(0 to 0, term.cursorRow to term.cursorCol)
    }

    @Test
    fun `ESC c 复位恢复默认状态`() {
        val term = emulator()
        term.feed("${TerminalInput.ESC}[31m${TerminalInput.ESC}[?25lred")
        term.feed("${TerminalInput.ESC}c")
        assertEquals(TerminalEmulator.DEFAULT_FG, term.currentFg)
        assertTrue(term.cursorVisible)
        assertEquals("", text(term.screenLines()[0]))
    }

    @Test
    fun `调色板 256 色`() {
        assertEquals(0x1B1B1B, TerminalEmulator.paletteColor(0))
        assertEquals(0xFFFFFF, TerminalEmulator.paletteColor(15))
        assertEquals(0x000000, TerminalEmulator.paletteColor(16))
        assertEquals(0x00FF00, TerminalEmulator.paletteColor(46))
        assertEquals(0xFF0000, TerminalEmulator.paletteColor(196))
        assertEquals(0xFFFFFF, TerminalEmulator.paletteColor(231))
        assertEquals(0x080808, TerminalEmulator.paletteColor(232))
        assertEquals(0xEEEEEE, TerminalEmulator.paletteColor(255))
    }

    @Test
    fun `Ctrl 组合键映射到控制字符`() {
        assertEquals("\u0003", TerminalInput.ctrl('c'))
        assertEquals("\u0004", TerminalInput.ctrl('D'))
        assertEquals("\u001a", TerminalInput.ctrl('z'))
        assertEquals("\u0000", TerminalInput.ctrl('@'))
        assertEquals("\u001f", TerminalInput.ctrl('_'))
        assertEquals("\u007f", TerminalInput.ctrl('?'))
    }

    @Test
    fun `Ctrl 锁存后误触数字 空白或中文不再抛异常`() {
        // 此前 require 抛 IllegalArgumentException，输入回调在 Ctrl 锁存 + 数字键时直接崩溃
        assertNull(TerminalInput.ctrl('1'))
        assertNull(TerminalInput.ctrl(' '))
        assertNull(TerminalInput.ctrl('中'))
    }
}
