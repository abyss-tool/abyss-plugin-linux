package com.abyss.plugin.linux.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 启动画面：龙卷逐帧原地刷新、不滚动、可跳过；落幕后静态标志完整且不残留动画内容。 */
class TerminalSplashTest {

    private fun plain(line: TerminalEmulator.Line): String {
        val builder = StringBuilder()
        for (code in line.codes) if (code != TerminalEmulator.WIDE_CONTINUATION) builder.appendCodePoint(if (code < 0) ' '.code else code)
        return builder.toString().trimEnd()
    }

    private fun screen(emu: TerminalEmulator): List<String> = emu.screenLines().map { plain(it) }

    /** 去掉转义序列后的可见文本。 */
    private fun plainText(text: String): String = text.replace(Regex("${TerminalSplash.ESC}\\[[0-9;?]*[A-Za-z]"), "")

    @Test
    fun `每帧都落在动画区内 - 播放全程不产生滚动也不改动上方内容`() {
        val emu = TerminalEmulator(44, 22)
        emu.feed("before\r\n")
        val historyBefore = emu.scrollbackSize()
        val layout = TerminalSplash.Layout(44, 22)
        emu.feed(TerminalSplash.begin(layout, emu.cursorRow, emu.rows))
        repeat(TerminalSplash.FRAME_COUNT) { index ->
            emu.feed(TerminalSplash.restore() + TerminalSplash.frame(layout, index))
            assertEquals("frame $index", historyBefore, emu.scrollbackSize())
            assertEquals("frame $index", emu.rows - 1, emu.cursorRow)
        }
        assertEquals(0, emu.cursorCol)
    }

    @Test
    fun `播放期间光标隐藏 - 落幕后恢复显示并停在新行行首`() {
        val emu = TerminalEmulator(44, 22)
        val layout = TerminalSplash.Layout(44, 22)
        emu.feed(TerminalSplash.begin(layout, emu.cursorRow, emu.rows))
        emu.feed(TerminalSplash.restore() + TerminalSplash.frame(layout, 3))
        assertFalse(emu.cursorVisible)

        emu.feed(TerminalSplash.end(layout, "就绪") + TerminalSplash.newline())
        assertTrue(emu.cursorVisible)
        assertEquals(0, emu.cursorCol)
        assertEquals(0, emu.currentAttrs)
        assertEquals(TerminalEmulator.DEFAULT_FG, emu.currentFg)
    }

    @Test
    fun `落幕后有企鹅与字标 - 不残留进度条与闪光行`() {
        val emu = TerminalEmulator(44, 26)
        val layout = TerminalSplash.Layout(44, 26)
        emu.feed(TerminalSplash.begin(layout, emu.cursorRow, emu.rows))
        emu.feed(TerminalSplash.restore() + TerminalSplash.frame(layout, TerminalSplash.FRAME_COUNT - 1))
        emu.feed(TerminalSplash.end(layout, "Alpine 容器 · 终端已就绪") + TerminalSplash.newline())

        val text = screen(emu).joinToString("\n")
        assertTrue(text, text.contains("|o_o |"))
        assertTrue(text, text.contains("\\___)=(___/"))
        // 26 行高的屏幕放得下完整字标
        assertTrue(text, text.contains("| __ )"))
        assertTrue(text, text.contains("Alpine 容器 · 终端已就绪"))
        // 最后一帧的闪光与字幕进度条必须被落幕清掉
        assertFalse(text, text.contains("===="))
        assertFalse(text, text.contains("####"))
        assertFalse(text, text.contains("正在唤醒深渊"))
        // 标志下方紧跟一个空行给提示符
        val lines = screen(emu)
        assertEquals("", lines[lines.indexOfLast { it.contains("终端已就绪") } + 1])
    }

    @Test
    fun `窄屏用迷你字标 宽屏企鹅与字标并排`() {
        val narrow = TerminalSplash.banner(TerminalSplash.Layout(36, 20), "x")
        assertTrue(narrow.any { it.contains("###  ###") })
        assertFalse(narrow.any { TerminalSplash.cells(it) > 36 })

        val wide = TerminalSplash.banner(TerminalSplash.Layout(64, 28), "x")
        val joined = wide.joinToString("\n") { plainText(it) }
        assertTrue(joined.contains("|o_o |"))
        assertTrue(joined.contains("| __ )"))
        assertTrue(wide.none { TerminalSplash.cells(it) > 64 })
    }

    @Test
    fun `字幕行任何尺寸都不换行 - 进度条随帧推进`() {
        for ((cols, rows) in listOf(16 to 8, 20 to 12, 36 to 20, 44 to 22, 80 to 24)) {
            val layout = TerminalSplash.Layout(cols, rows)
            for (index in 0 until TerminalSplash.FRAME_COUNT) {
                val frame = TerminalSplash.frame(layout, index)
                val caption = frame.substringAfter("${TerminalSplash.ESC}[2K").substringBefore("${TerminalSplash.ESC}[B")
                val width = TerminalSplash.cells(caption)
                assertTrue("$cols x $rows frame $index -> $width", width <= cols)
            }
            // 至少 24 列才画进度条；条从空开始、到龙卷阶段结束前接近填满
            if (cols >= 24) {
                assertTrue(TerminalSplash.frame(layout, 0).contains("[...."))
                assertTrue(TerminalSplash.frame(layout, TerminalSplash.VORTEX_FRAMES - 1).contains("################"))
            }
        }
    }

    @Test
    fun `跳过后直接落幕 - 之后的帧不会再画出`() {
        val emu = TerminalEmulator(44, 22)
        val layout = TerminalSplash.Layout(44, 22)
        emu.feed(TerminalSplash.begin(layout, emu.cursorRow, emu.rows))
        emu.feed(TerminalSplash.restore() + TerminalSplash.frame(layout, 5))
        emu.feed(TerminalSplash.end(layout, "就绪") + TerminalSplash.newline())
        val afterEnd = screen(emu)

        // 控制器保证跳过后不再写帧；这里钉住「落幕后屏幕上没有任何龙卷行」
        assertTrue(afterEnd.none { it.contains("(") && it.contains(")") && it.contains("@") })
        assertTrue(afterEnd.any { it.contains("###") })
    }

    @Test
    fun `太小的终端不播动画`() {
        assertFalse(TerminalSplash.fits(12, 30))
        assertFalse(TerminalSplash.fits(40, 5))
        assertTrue(TerminalSplash.fits(16, 8))
    }

    @Test
    fun `同一帧内容确定 - 颜色只用 256 色索引`() {
        val layout = TerminalSplash.Layout(50, 24)
        for (index in 0 until TerminalSplash.FRAME_COUNT step 7) {
            assertEquals(TerminalSplash.frame(layout, index), TerminalSplash.frame(layout, index))
        }
        val all = (0 until TerminalSplash.FRAME_COUNT).joinToString("") { TerminalSplash.frame(layout, it) } +
            TerminalSplash.banner(layout, "x").joinToString("")
        Regex("${TerminalSplash.ESC}\\[38;5;(\\d+)m").findAll(all).forEach { match ->
            val index = match.groupValues[1].toInt()
            assertTrue("palette index $index", index in 0..255)
        }
        // 只用 ASCII 可打印字符作图（宽字符只允许出现在中文文案里）
        // 首行是中文文案，其余（龙卷）必须是纯 ASCII
        val rows = TerminalSplash.frame(TerminalSplash.Layout(50, 24), 4).split("${TerminalSplash.ESC}[B\r")
        val art = rows.drop(1).joinToString("") { plainText(it) }
        assertTrue(art, art.all { it.code < 0x80 })
    }
}
