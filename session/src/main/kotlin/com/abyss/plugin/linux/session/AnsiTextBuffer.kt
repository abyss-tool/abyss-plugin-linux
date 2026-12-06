package com.abyss.plugin.linux.session

/**
 * 终端文本缓冲（纯 JVM）。把 PTY 字节流解码后的文本去掉 CSI / OSC 转义序列，
 * 按"回车覆盖当前行、退格删除前一个字符"的常见语义整理成可展示的纯文本，
 * 并限制总长度避免长会话把内存吃光。
 */
class AnsiTextBuffer(private val maxChars: Int = DEFAULT_MAX_CHARS) {

    private val text = StringBuilder()
    private var state = State.TEXT

    /** 追加一段文本并返回当前完整内容；可从读线程调用。 */
    @Synchronized
    fun append(chunk: String): String {
        for (ch in chunk) {
            when (state) {
                State.TEXT -> onText(ch)
                State.CR -> {
                    if (ch != '\n') eraseCurrentLine()
                    state = State.TEXT
                    onText(ch)
                }
                State.ESC -> when (ch) {
                    '[' -> state = State.CSI
                    ']' -> state = State.OSC
                    else -> state = State.TEXT
                }
                State.CSI -> if (ch == ESC) state = State.ESC else if (ch in '@'..'~') state = State.TEXT
                State.OSC -> when (ch) {
                    BEL -> state = State.TEXT
                    ESC -> state = State.OSC_END
                    else -> Unit
                }
                State.OSC_END -> state = State.TEXT
            }
        }
        if (text.length > maxChars) text.delete(0, text.length - maxChars)
        return text.toString()
    }

    @Synchronized
    fun text(): String = text.toString()

    @Synchronized
    fun clear() {
        text.setLength(0)
        state = State.TEXT
    }

    private fun onText(ch: Char) {
        when {
            ch == ESC -> state = State.ESC
            ch == '\n' -> text.append('\n')
            ch == '\r' -> state = State.CR
            ch == '\b' -> eraseLastChar()
            ch < ' ' -> Unit
            else -> text.append(ch)
        }
    }

    private fun eraseCurrentLine() {
        text.setLength(text.lastIndexOf('\n') + 1)
    }

    private fun eraseLastChar() {
        if (text.isNotEmpty() && text.last() != '\n') text.setLength(text.length - 1)
    }

    private enum class State { TEXT, CR, ESC, CSI, OSC, OSC_END }

    companion object {
        const val DEFAULT_MAX_CHARS = 60_000
        private const val ESC = '\u001b'
        private const val BEL = '\u0007'
    }
}
