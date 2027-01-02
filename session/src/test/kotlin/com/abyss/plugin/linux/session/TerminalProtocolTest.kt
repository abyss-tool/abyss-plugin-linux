package com.abyss.plugin.linux.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 终端协议补全：查询应答、焦点事件、鼠标模式、REP / CBT、不可见属性、序列中断。 */
class TerminalProtocolTest {

    private val answers = StringBuilder()

    private fun emulator(cols: Int = 40, rows: Int = 10): TerminalEmulator =
        TerminalEmulator(cols, rows).also { it.onResponse = { text -> answers.append(text) } }

    @Test
    fun `光标位置查询按 1 起算应答 - 状态查询应答正常`() {
        val emu = emulator()
        emu.feed("abc\u001b[2;5H")
        emu.feed("\u001b[6n")
        emu.feed("\u001b[5n")
        assertEquals("\u001b[2;5R\u001b[0n", answers.toString())
    }

    @Test
    fun `设备属性与窗口尺寸查询都有应答`() {
        val emu = emulator(cols = 80, rows = 24)
        emu.cellWidthPx = 10
        emu.cellHeightPx = 20
        emu.feed("\u001b[c\u001b[>c\u001b[18t\u001b[14t")
        assertEquals("\u001b[?1;2c\u001b[>0;95;0c\u001b[8;24;80t\u001b[4;480;800t", answers.toString())
        emu.feed("\u001b[?6n")
        assertEquals("\u001b[?1;1R", answers.toString().substringAfter("800t"))
    }

    @Test
    fun `焦点事件模式开启后才上报焦点变化`() {
        val emu = emulator()
        emu.focusEvent(gained = true)
        assertEquals("", answers.toString())
        emu.feed("\u001b[?1004h")
        emu.focusEvent(gained = true)
        emu.focusEvent(gained = false)
        emu.feed("\u001b[?1004l")
        emu.focusEvent(gained = true)
        assertEquals("\u001b[I\u001b[O", answers.toString())
    }

    @Test
    fun `鼠标模式随私有序列开关`() {
        val emu = emulator()
        assertEquals(0, emu.mouseTrackingMode)
        emu.feed("\u001b[?1002;1006h")
        assertEquals(2, emu.mouseTrackingMode)
        assertEquals(true, emu.sgrMouse)
        emu.feed("\u001b[?1002l\u001b[?1006l")
        assertEquals(0, emu.mouseTrackingMode)
        assertEquals(false, emu.sgrMouse)
    }

    @Test
    fun `REP 重复上一可见字符 - CBT 后退制表位`() {
        val emu = emulator()
        emu.feed("x\u001b[4b")
        assertEquals("xxxxx", row(emu, 0))
        emu.feed("\r\t\t\u001b[1Z")
        assertEquals(8, emu.cursorCol)
    }

    @Test
    fun `不可见与删除线属性可设置与清除 - 21 为下划线`() {
        val emu = emulator()
        emu.feed("\u001b[8ma\u001b[28m\u001b[9mb\u001b[29m\u001b[21mc")
        assertEquals(TerminalEmulator.ATTR_INVISIBLE, emu.screenLines()[0].attrs[0])
        assertEquals(TerminalEmulator.ATTR_STRIKE, emu.screenLines()[0].attrs[1])
        assertEquals(TerminalEmulator.ATTR_UNDERLINE, emu.screenLines()[0].attrs[2])
        emu.feed("\u001b[9md")
        assertEquals(TerminalEmulator.ATTR_UNDERLINE or TerminalEmulator.ATTR_STRIKE, emu.screenLines()[0].attrs[3])
    }

    @Test
    fun `序列中途再遇 ESC 重新开始 - CAN 取消序列`() {
        val emu = emulator()
        emu.feed("\u001b[1\u001b[5n")
        assertEquals("\u001b[0n", answers.toString())
        answers.setLength(0)
        emu.feed("\u001b[6\u0018n")
        assertEquals("", answers.toString())
    }

    @Test
    fun `无应答回调时查询不崩溃`() {
        val emu = TerminalEmulator(20, 5)
        emu.feed("\u001b[6n\u001b[c")
        assertNull(emu.onResponse)
    }

    private fun row(emu: TerminalEmulator, index: Int): String {
        val builder = StringBuilder()
        for (code in emu.screenLines()[index].codes) {
            if (code != TerminalEmulator.WIDE_CONTINUATION) builder.appendCodePoint(if (code < 0) ' '.code else code)
        }
        return builder.toString().trimEnd()
    }
}
