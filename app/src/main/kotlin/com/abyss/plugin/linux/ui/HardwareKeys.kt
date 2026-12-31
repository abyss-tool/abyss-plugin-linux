package com.abyss.plugin.linux.ui

import androidx.compose.ui.input.key.Key
import com.abyss.plugin.linux.session.TerminalInput

/**
 * 实体键盘按键 → PTY 字节序列（纯函数，可单测）。
 *
 * 面板终端此前完全不处理实体键盘：方向键 / Tab / Esc / Ctrl 组合统统落进透明的文本框，
 * 要么被吞掉要么变成可打印字符，接键盘等于没法用。这里只映射「文本框处理不了」的键
 * （控制键、方向键、功能键、Ctrl / Alt 组合）；普通可打印字符仍交给文本框经输入法上屏。
 */
internal object HardwareKeys {

    /** 返回应写入 PTY 的序列；null 表示该键交给文本框按普通输入处理。 */
    fun sequenceFor(key: Key, ctrl: Boolean, alt: Boolean, shift: Boolean, applicationCursorKeys: Boolean): String? {
        val esc = TerminalInput.ESC
        val cursorPrefix = if (applicationCursorKeys) "${esc}O" else "$esc["
        if (ctrl) {
            val letter = letterOf(key) ?: return null
            return TerminalInput.ctrl(letter)
        }
        if (alt) {
            // Alt+字母按 xterm 惯例发「ESC + 小写字母」；按住 Shift 才发大写。
            val letter = letterOf(key)?.let { if (shift) it else it.lowercaseChar() }
                ?: digitOf(key) ?: return null
            return "$esc$letter"
        }
        return when (key) {
            Key.DirectionUp -> "${cursorPrefix}A"
            Key.DirectionDown -> "${cursorPrefix}B"
            Key.DirectionRight -> "${cursorPrefix}C"
            Key.DirectionLeft -> "${cursorPrefix}D"
            Key.Home -> if (applicationCursorKeys) "${esc}OH" else "${esc}[H"
            Key.MoveEnd -> if (applicationCursorKeys) "${esc}OF" else "${esc}[F"
            Key.PageUp -> TerminalInput.PAGE_UP
            Key.PageDown -> TerminalInput.PAGE_DOWN
            Key.Insert -> TerminalInput.INSERT
            Key.Delete -> TerminalInput.DELETE
            Key.Escape -> esc
            Key.Tab -> if (shift) "${esc}[Z" else TerminalInput.TAB
            Key.Enter, Key.NumPadEnter -> TerminalInput.ENTER
            Key.Backspace -> TerminalInput.BACKSPACE
            Key.F1 -> TerminalInput.F1
            Key.F2 -> TerminalInput.F2
            Key.F3 -> TerminalInput.F3
            Key.F4 -> TerminalInput.F4
            Key.F5 -> "${esc}[15~"
            Key.F6 -> "${esc}[17~"
            Key.F7 -> "${esc}[18~"
            Key.F8 -> "${esc}[19~"
            Key.F9 -> "${esc}[20~"
            Key.F10 -> "${esc}[21~"
            Key.F11 -> "${esc}[23~"
            Key.F12 -> "${esc}[24~"
            else -> null
        }
    }

    /**
     * 字母键 → 字母（Ctrl / Alt 组合只对字母与数字有意义）。
     * 按键常量逐个列出而不用键码区间运算：键码的具体数值属于 Compose 内部约定，
     * 纯 JVM 单测里拿不到 Android 键码，按常量匹配与上面方向键的写法一致、两种环境都成立。
     */
    private fun letterOf(key: Key): Char? = when (key) {
        Key.A -> 'A'
        Key.B -> 'B'
        Key.C -> 'C'
        Key.D -> 'D'
        Key.E -> 'E'
        Key.F -> 'F'
        Key.G -> 'G'
        Key.H -> 'H'
        Key.I -> 'I'
        Key.J -> 'J'
        Key.K -> 'K'
        Key.L -> 'L'
        Key.M -> 'M'
        Key.N -> 'N'
        Key.O -> 'O'
        Key.P -> 'P'
        Key.Q -> 'Q'
        Key.R -> 'R'
        Key.S -> 'S'
        Key.T -> 'T'
        Key.U -> 'U'
        Key.V -> 'V'
        Key.W -> 'W'
        Key.X -> 'X'
        Key.Y -> 'Y'
        Key.Z -> 'Z'
        else -> null
    }

    private fun digitOf(key: Key): Char? = when (key) {
        Key.Zero, Key.NumPad0 -> '0'
        Key.One, Key.NumPad1 -> '1'
        Key.Two, Key.NumPad2 -> '2'
        Key.Three, Key.NumPad3 -> '3'
        Key.Four, Key.NumPad4 -> '4'
        Key.Five, Key.NumPad5 -> '5'
        Key.Six, Key.NumPad6 -> '6'
        Key.Seven, Key.NumPad7 -> '7'
        Key.Eight, Key.NumPad8 -> '8'
        Key.Nine, Key.NumPad9 -> '9'
        else -> null
    }
}
