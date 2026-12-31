package com.abyss.plugin.linux.ui

import androidx.compose.ui.input.key.Key
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 实体键盘 → PTY 序列映射（方向键随「应用方向键」模式切换形态）。 */
class HardwareKeysTest {

    @Test
    fun `方向键 普通模式发 CSI 应用模式发 SS3`() {
        assertEquals("\u001b[A", HardwareKeys.sequenceFor(Key.DirectionUp, false, false, false, applicationCursorKeys = false))
        assertEquals("\u001bOB", HardwareKeys.sequenceFor(Key.DirectionDown, false, false, false, applicationCursorKeys = true))
        assertEquals("\u001b[D", HardwareKeys.sequenceFor(Key.DirectionLeft, false, false, false, applicationCursorKeys = false))
        assertEquals("\u001bOC", HardwareKeys.sequenceFor(Key.DirectionRight, false, false, false, applicationCursorKeys = true))
    }

    @Test
    fun `Home End Tab Esc 回车 退格 功能键`() {
        assertEquals("\u001b[H", HardwareKeys.sequenceFor(Key.Home, false, false, false, false))
        assertEquals("\u001bOF", HardwareKeys.sequenceFor(Key.MoveEnd, false, false, false, true))
        assertEquals("\t", HardwareKeys.sequenceFor(Key.Tab, false, false, false, false))
        assertEquals("\u001b[Z", HardwareKeys.sequenceFor(Key.Tab, false, false, shift = true, applicationCursorKeys = false))
        assertEquals("\u001b", HardwareKeys.sequenceFor(Key.Escape, false, false, false, false))
        assertEquals("\r", HardwareKeys.sequenceFor(Key.Enter, false, false, false, false))
        assertEquals("\u007f", HardwareKeys.sequenceFor(Key.Backspace, false, false, false, false))
        assertEquals("\u001bOP", HardwareKeys.sequenceFor(Key.F1, false, false, false, false))
        assertEquals("\u001b[15~", HardwareKeys.sequenceFor(Key.F5, false, false, false, false))
    }

    @Test
    fun `Ctrl 与 Alt 组合`() {
        assertEquals("\u0003", HardwareKeys.sequenceFor(Key.C, ctrl = true, alt = false, shift = false, applicationCursorKeys = false))
        assertEquals("\u0004", HardwareKeys.sequenceFor(Key.D, ctrl = true, alt = false, shift = false, applicationCursorKeys = false))
        assertEquals("\u001b1", HardwareKeys.sequenceFor(Key.One, ctrl = false, alt = true, shift = false, applicationCursorKeys = false))
        assertEquals("\u001bb", HardwareKeys.sequenceFor(Key.B, ctrl = false, alt = true, shift = false, applicationCursorKeys = false))
        // Alt+Shift+字母才发大写
        assertEquals("\u001bB", HardwareKeys.sequenceFor(Key.B, ctrl = false, alt = true, shift = true, applicationCursorKeys = false))
    }

    @Test
    fun `普通可打印字符交给文本框`() {
        assertNull(HardwareKeys.sequenceFor(Key.A, false, false, false, false))
        assertNull(HardwareKeys.sequenceFor(Key.Spacebar, false, false, false, false))
        // Ctrl + 非字母（如 Ctrl+1）没有约定序列，也交给文本框而不是吞掉
        assertNull(HardwareKeys.sequenceFor(Key.One, ctrl = true, alt = false, shift = false, applicationCursorKeys = false))
    }
}
