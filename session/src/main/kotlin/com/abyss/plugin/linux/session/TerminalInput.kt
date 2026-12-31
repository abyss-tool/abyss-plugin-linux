package com.abyss.plugin.linux.session

/**
 * 终端按键 → 发送给 PTY 的字节序列（纯 JVM）。
 *
 * 方向键 / Home / End 在「应用方向键」模式（ESC [ ? 1 h，vim / less 等全屏程序会开启）
 * 下发送 `ESC O A` 形态，否则发送 `ESC [ A`；粘贴在「括号粘贴」模式下用
 * `ESC [ 200 ~ … ESC [ 201 ~` 包裹，避免编辑器把粘贴内容当作击键执行。
 */
object TerminalInput {

    const val ESC: String = "\u001b"
    const val ENTER: String = "\r"
    const val TAB: String = "\t"
    const val BACKSPACE: String = "\u007f"

    /** Ctrl-L（form feed）：让 shell 重绘屏幕，用于「清屏」。 */
    const val CTRL_L: String = "\u000c"

    /**
     * Ctrl 组合键：字母 → 0x01..0x1A（Ctrl-C → 0x03、Ctrl-D → 0x04 …）；`@ [ \ ] ^ _` →
     * 0x00..0x1F；`?` → DEL。数字 / 空白 / 非 ASCII 字符没有 Ctrl 形态，返回 null ——
     * 调用方按普通字符处理。此前对不支持的字符直接 require 抛异常，Ctrl 锁存后误触数字键
     * 会让输入回调崩溃。
     */
    fun ctrl(letter: Char): String? {
        val upper = letter.uppercaseChar()
        return when {
            upper in '@'..'_' -> (upper.code and 0x1F).toChar().toString()
            upper == '?' -> "\u007f"
            else -> null
        }
    }

    fun arrow(emulator: TerminalEmulator, direction: Char): String {
        require(direction in 'A'..'D') { "方向键取值非法 → $direction" }
        val prefix = if (emulator.applicationCursorKeys) "${ESC}O" else "$ESC["
        return "$prefix$direction"
    }

    /** 普通模式方向键 / Home / End（附加按键栏用；全屏程序若开启应用方向键模式仍可识别）。 */
    fun arrowKey(direction: Char): String {
        require(direction in 'A'..'D') { "方向键取值非法 → $direction" }
        return "$ESC[$direction"
    }

    const val HOME_KEY: String = "$ESC[H"
    const val END_KEY: String = "$ESC[F"

    fun home(emulator: TerminalEmulator): String =
        if (emulator.applicationCursorKeys) "${ESC}OH" else "$ESC[H"

    fun end(emulator: TerminalEmulator): String =
        if (emulator.applicationCursorKeys) "${ESC}OF" else "$ESC[F"

    const val PAGE_UP: String = "$ESC[5~"
    const val PAGE_DOWN: String = "$ESC[6~"
    const val INSERT: String = "$ESC[2~"
    const val DELETE: String = "$ESC[3~"
    const val F1: String = "${ESC}OP"
    const val F2: String = "${ESC}OQ"
    const val F3: String = "${ESC}OR"
    const val F4: String = "${ESC}OS"

    /** 粘贴文本：换行统一成回车；括号粘贴模式下整段包裹。 */
    fun paste(emulator: TerminalEmulator, text: String): String {
        val normalized = text.replace("\r\n", "\r").replace('\n', '\r')
        return if (emulator.bracketedPaste) "$ESC[200~$normalized$ESC[201~" else normalized
    }

    /** 可发送的文本（去掉会让 PTY 误判为控制序列的 ESC）。 */
    fun sanitized(text: String): String = text.replace(ESC, "")
}
