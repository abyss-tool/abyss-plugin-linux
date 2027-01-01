package com.abyss.plugin.linux.session

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 终端启动画面（纯 JVM，不依赖 Android）：「深渊龙卷」逐帧动画 + 落幕后的静态标志
 * （Tux 企鹅 + ABYSS 字标）。
 *
 * 画面全部用 ASCII 可打印字符拼成 —— 不用方块 / 制表符：等宽字体缺字时系统会用
 * 回退字体顶替，字宽不一致会让整幅图错位；ASCII 在任何等宽字体下都是一格一字符。
 * 颜色只用 256 色调色板（`ESC[38;5;Nm`），由 [TerminalEmulator] 负责还原。
 *
 * 绘制约定：动画区共「字幕行 + 龙卷若干行」，占屏幕底部、上方留一行给随后的输出；
 * 调用方先把光标移到动画区左上角并保存（[begin]），之后每帧以「恢复光标 → 逐行擦除
 * 重画」的方式原地刷新（[frame]），结束时从同一位置写入 [banner]（比动画区高时自然
 * 上滚）。全程不产生滚动，所以已有的终端内容不会被动画推走。
 */
object TerminalSplash {

    const val ESC: String = TerminalInput.ESC
    private const val CR: String = "\r"

    /** 帧间隔：龙卷旋转的速度感来自它，太快会闪、太慢像卡顿。 */
    const val FRAME_INTERVAL_MS: Long = 70L

    /** 龙卷旋转帧数 + 收束帧数（收束：漏斗向中线坍缩，最后一帧是一道闪光）。 */
    const val VORTEX_FRAMES: Int = 34
    const val COLLAPSE_FRAMES: Int = 6
    val FRAME_COUNT: Int get() = VORTEX_FRAMES + COLLAPSE_FRAMES

    /** 整段动画的标称时长（毫秒）。 */
    val DURATION_MS: Long get() = FRAME_COUNT * FRAME_INTERVAL_MS

    /** 屏幕太小（不足以画出可辨认的龙卷）时不播动画，只落一行字标。 */
    const val MIN_COLS: Int = 16
    const val MIN_ROWS: Int = 8

    fun fits(cols: Int, rows: Int): Boolean = cols >= MIN_COLS && rows >= MIN_ROWS

    /** 动画区尺寸：由终端当前行列数推出，旋转 / 缩放中途变了也只需按新尺寸重画。 */
    class Layout(val cols: Int, val rows: Int) {
        /** 龙卷宽度（奇数，便于中轴对齐）。 */
        val width: Int = (cols - 2).let { if (it % 2 == 0) it - 1 else it }.coerceIn(7, 35)

        /** 龙卷高度：底部留一行给随后的输出。 */
        val height: Int = (rows - 3).coerceIn(4, 13)

        /** 动画区总行数（字幕 + 龙卷）。 */
        val blockRows: Int get() = height + 1
    }

    /**
     * 播放前：把光标下移到动画区左上角（不滚动），隐藏光标并保存位置。
     * [cursorRow] 为当前光标行。
     */
    fun begin(layout: Layout, cursorRow: Int, rows: Int): String {
        val origin = (rows - 1 - layout.blockRows).coerceAtLeast(0)
        val down = (origin - cursorRow).coerceAtLeast(0)
        return buildString {
            append(hideCursor())
            if (down > 0) append(ESC).append('[').append(down).append('B')
            append(ESC).append('7')
        }
    }

    /** 每帧开头：恢复到动画区左上角（属性一并恢复为保存时的默认值）。 */
    fun restore(): String = ESC + "8"

    /**
     * 第 [index] 帧的画面（不含 [restore] 前缀）：字幕行 + 龙卷各行，
     * 每行先整行擦除再写，行间用「下移一行 + 回车」而不是换行 —— 换行在屏幕底行会触发滚动。
     */
    fun frame(layout: Layout, index: Int): String {
        val k = index.coerceIn(0, FRAME_COUNT - 1)
        val collapse = if (k < VORTEX_FRAMES) 0f else (k - VORTEX_FRAMES + 1).toFloat() / COLLAPSE_FRAMES
        val sb = StringBuilder()
        line(sb) { caption(layout, k, collapse) }
        for (row in 0 until layout.height) line(sb) { vortexRow(layout, row, k, collapse) }
        return sb.toString()
    }

    /** 结束：恢复到动画区左上角，写入静态标志，恢复属性并重新显示光标（末尾不留换行）。 */
    fun end(layout: Layout, subtitle: String): String {
        val lines = banner(layout, subtitle)
        val sb = StringBuilder()
        sb.append(restore())
        lines.forEachIndexed { index, line ->
            // 每行先回车并整行擦除：标志行通常比动画帧短，不擦会残留上一帧的右侧内容
            sb.append(CR).append(ESC).append("[2K").append(line)
            if (index < lines.lastIndex) sb.append("\r\n")
        }
        val remaining = layout.blockRows - lines.size
        if (remaining > 0) {
            // 标志比动画区矮：下方还留着动画行，逐行擦掉后回到标志末行
            repeat(remaining) { sb.append(ESC).append("[B").append(CR).append(ESC).append("[2K") }
            sb.append(ESC).append('[').append(remaining).append('A').append(CR)
        }
        sb.append(ESC).append("[0m").append(showCursor())
        return sb.toString()
    }

    /** 结束后另起一行（提示符落在标志下方）。 */
    fun newline(): String = "\r\n"

    /**
     * 静态标志：Tux 企鹅 + ABYSS 字标 + 标语（逐行，未带换行）。按宽度选择排版：
     * 很宽时企鹅与字标并排，否则上下堆叠；屏幕矮或窄时字标换成三行高的迷你字型。
     */
    fun banner(layout: Layout, subtitle: String): List<String> {
        val cols = layout.cols
        val out = ArrayList<String>()
        when {
            cols >= TUX_WIDTH + 3 + BIG_WIDTH -> out += centerBlock(sideBySide(), TUX_WIDTH + 3 + BIG_WIDTH, cols)
            cols >= BIG_WIDTH && layout.rows >= 24 -> {
                out += centerBlock(tuxColored(), TUX_WIDTH, cols)
                out += ""
                out += centerBlock(BIG.map { bold(39, it) }, BIG_WIDTH, cols)
            }
            cols >= MINI_WIDTH -> {
                out += centerBlock(tuxColored(), TUX_WIDTH, cols)
                out += ""
                out += centerBlock(MINI.map { bold(39, it) }, MINI_WIDTH, cols)
            }
            else -> out += centerBlock(listOf(wordmark()), WORDMARK_WIDTH, cols)
        }
        if (cols >= 24 && subtitle.isNotBlank()) {
            out += ""
            out += dim(subtitle)
        }
        return out
    }

    /** 整块居中：块内各行共用同一个左边距（按块宽而不是按行宽算，否则图形会错位）。 */
    private fun centerBlock(lines: List<String>, width: Int, cols: Int): List<String> {
        val spaces = " ".repeat(((cols - width) / 2).coerceAtLeast(0))
        return lines.map { spaces + it.trimEnd() }
    }

    // ── 画面元素 ───────────────────────────────────────────────────────

    private fun line(sb: StringBuilder, body: () -> String) {
        sb.append(ESC).append("[2K").append(body()).append(ESC).append("[B").append('\r')
    }

    private fun hideCursor(): String = ESC + "[?25l"
    private fun showCursor(): String = ESC + "[?25h"

    /** 字幕：龙卷阶段显示进度条；收束阶段显示「接入」。 */
    private const val CAPTION_SPIN = "正在唤醒深渊"
    private const val CAPTION_JOIN = "深渊接入中"

    private fun caption(layout: Layout, k: Int, collapse: Float): String {
        val label = if (collapse > 0f) CAPTION_JOIN else CAPTION_SPIN
        // 进度条占满字幕行剩余宽度，但至少留 4 格给条本身，绝不把字幕挤到换行
        val room = layout.cols - cells(label) - 1 - 2
        val width = layout.width.coerceAtMost(room)
        if (width < 4) return bold(15, label)
        val done = if (collapse > 0f) (collapse * width).toInt() else k * width / VORTEX_FRAMES
        return bold(15, label) + " " + bar(width, done)
    }

    /** 文本在终端里占的格数（宽字符算两格）。 */
    fun cells(text: String): Int = text.replace(ANSI, "").sumOf { if (TerminalEmulator.isWide(it.code)) 2 else 1 }

    private fun bar(width: Int, done: Int): String {
        val filled = done.coerceIn(0, width)
        return color(39, "[" + "#".repeat(filled) + ".".repeat(width - filled) + "]")
    }

    /**
     * 龙卷的一行：漏斗轮廓上宽下窄，粒子沿螺旋分布；越靠下转得越快、粒子越细、颜色越深。
     * [collapse] 大于 0 时漏斗向中轴坍缩并整体提亮，最后一帧收成一道横贯的闪光。
     */
    private fun vortexRow(layout: Layout, row: Int, k: Int, collapse: Float): String {
        val w = layout.width
        val h = layout.height
        val center = w / 2
        val t = if (h == 1) 0f else row.toFloat() / (h - 1) // 0 = 顶（宽），1 = 底（窄）
        val last = collapse >= 1f
        if (last) return if (row == h / 2) bold(15, "=".repeat(w)) else ""

        val profile = 1f + (center - 1f) * Math.pow(1.0 - t.toDouble(), 1.7).toFloat()
        val half = (profile * (1f - collapse * 0.9f)).coerceAtLeast(0.6f)
        val cells = CharArray(w) { ' ' }
        val colors = IntArray(w)
        val dims = BooleanArray(w)

        fun put(col: Int, ch: Char, color: Int, dim: Boolean) {
            if (col < 0 || col >= w) return
            // 前景粒子优先于背景粒子：同一格被前后粒子同时命中时保留更亮的那个
            if (!dim && dims[col]) dims[col] = false
            if (cells[col] == ' ' || (!dim && dims[col])) {
                cells[col] = ch
                colors[col] = color
                dims[col] = dim
            }
        }

        // 顶部云盖：一条随帧起伏的环带
        if (row == 0 && collapse == 0f) {
            val cover = "~-~=-".toCharArray()
            for (col in 0 until w) {
                val phase = ((col + k) % cover.size + cover.size) % cover.size
                put(col, cover[phase], if (col % 3 == 0) 51 else 33, false)
            }
        }

        // 漏斗壁：左右各一格并随帧轻微摆动，每一帧都有稳定的轮廓；收束时提亮
        val sway = sin(k * 0.35f + row * 0.6f) * (1f - t) * 1.2f
        val left = (center - half + sway).roundToInt()
        val right = (center + half + sway).roundToInt()
        val wallColor = when {
            collapse > 0f -> 15
            t < 0.4f -> 51
            t < 0.8f -> 33
            else -> 99
        }
        val walls = if (half > 3f) '(' to ')' else '|' to '|'
        put(left, walls.first, wallColor, false)
        put(right, walls.second, wallColor, false)
        // 内壁：再靠里一层的暗色轮廓，让漏斗看起来有厚度
        if (half > 4f && collapse == 0f) {
            put(left + 2, '/', 17, true)
            put(right - 2, '\\', 17, true)
        }

        // 旋转粒子：沿行内圆周分布，朝向观察者的一半亮、背向的一半暗；越靠下转得越快
        val count = (half * 1.1f).toInt().coerceAtLeast(2)
        val spin = k * (0.42f + 1.9f * t)
        for (p in 0 until count) {
            val angle = spin + p * (2.0 * PI / count).toFloat() + row * 0.9f
            val col = (center + half * cos(angle) * 0.86f).roundToInt()
            val depth = sin(angle)
            val front = depth > 0f
            val ch = when {
                front && half > center * 0.6f -> if (depth > 0.6f) '@' else 'O'
                front && t < 0.55f -> 'o'
                front -> if (depth > 0.5f) '*' else '+'
                else -> '.'
            }
            val color = when {
                collapse > 0f -> 15
                !front -> 17
                t < 0.3f -> 39
                t < 0.7f -> 33
                else -> 99
            }
            put(col, ch, color, dim = !front && collapse == 0f)
        }

        // 漏斗尖端的漩涡眼：随帧闪烁的亮点
        if (row == h - 1) put(center, "@Oo*O"[k % 5], 15, false)

        // 被吸入的碎屑：沿漏斗从上往下坠
        if (collapse == 0f) {
            val debris = if (h >= 8) 4 else 2
            for (d in 0 until debris) {
                val phase = (k * 0.09f + d * (1f / debris)) % 1f
                if ((phase * (h - 1)).roundToInt() != row) continue
                val angle = spin * 1.4f + d * 2.1f
                put((center + half * cos(angle)).roundToInt(), if (d % 2 == 0) 'x' else '>', 213, false)
            }
        }
        return runs(cells, colors, dims)
    }

    /** 把一行「字符 + 颜色 + 是否变暗」压成尽量少的 SGR 段。 */
    private fun runs(cells: CharArray, colors: IntArray, dims: BooleanArray): String {
        val sb = StringBuilder()
        var index = 0
        var key = -1
        while (index < cells.size) {
            val style = colors[index] * 2 + (if (dims[index]) 1 else 0)
            var end = index
            while (end < cells.size && colors[end] * 2 + (if (dims[end]) 1 else 0) == style) end++
            val text = String(cells, index, end - index)
            if (text.isNotBlank()) {
                if (style != key) {
                    sb.append(ESC).append("[0m")
                    if (dims[index]) sb.append(ESC).append("[2m")
                    sb.append(ESC).append("[38;5;").append(colors[index]).append('m')
                    key = style
                }
                sb.append(text)
            }
            index = end
        }
        return sb.toString()
    }

    private fun color(index: Int, text: String): String = "$ESC[38;5;${index}m$text"
    private fun bold(index: Int, text: String): String = "$ESC[0m$ESC[1m$ESC[38;5;${index}m$text"
    private fun dim(text: String): String = "$ESC[2m$text"

    private val ANSI = Regex("\\u001b\\[[0-9;?]*[A-Za-z]")

    // ── 素材 ───────────────────────────────────────────────────────────

    private const val BODY = 33
    private const val BELLY = 15
    private const val BEAK = 214

    /** Tux（13 列 × 7 行），每个字符配一种颜色。 */
    private class Art(val rows: List<String>, val color: (Char) -> Int)

    private val TUX = Art(
        listOf(
            "   .--.      ",
            "  |o_o |     ",
            "  |:_/ |     ",
            " //   \\ \\    ",
            "(|     | )   ",
            "/'\\_   _/`\\  ",
            "\\___)=(___/  ",
        ),
    ) { ch ->
        when (ch) {
            'o', '_' -> BELLY
            '=', '(', ')', '/', '\\', '`', '\'' -> BEAK
            ' ' -> -1
            else -> BODY
        }
    }

    /** ABYSS 字标（figlet Big 字型，6 行 × 40 列）：由单字字形拼接，避免手工对齐出错。 */
    private val BIG: List<String> = joinGlyphs(
        glyph("    _    ", "   / \\   ", "  / _ \\  ", " / ___ \\ ", "/_/   \\_\\", "        "),
        glyph(" ____  ", "| __ ) ", "|  _ \\ ", "| |_) |", "|____/ ", "       "),
        glyph(" _   _ ", "| | | |", "| |_| |", " \\__, |", "  __/ |", " |___/ "),
        glyph(" ____  ", "/ ___| ", "\\___ \\ ", " ___) |", "|____/ ", "       "),
        glyph(" ____  ", "/ ___| ", "\\___ \\ ", " ___) |", "|____/ ", "       "),
    )

    private fun glyph(vararg rows: String): List<String> = rows.toList()

    private fun joinGlyphs(vararg glyphs: List<String>): List<String> {
        val height = glyphs.maxOf { it.size }
        return (0 until height).map { row -> glyphs.joinToString(" ") { it.getOrElse(row) { "" } } }
    }

    /** 迷你字标（3 行 × 19 列）。 */
    private val MINI: List<String> = listOf(
        "###  ###   ###  ###  ###",
        "# #  # #  #   #    #     ",
        "###  ###   ###  ###  ###",
    )

    private fun wordmark(): String = bold(39, "ABYSS")

    private val TUX_WIDTH: Int get() = TUX.rows.maxOf { it.length }
    private val BIG_WIDTH: Int get() = BIG[0].length
    private val MINI_WIDTH: Int get() = MINI[0].length
    private const val WORDMARK_WIDTH = 5

    private fun stacked(big: Boolean): List<String> {
        val out = ArrayList<String>()
        out += tuxColored()
        out += ""
        out += if (big) BIG.map { bold(39, it) } else MINI.map { bold(39, it) }
        return out
    }

    private fun sideBySide(): List<String> {
        val tux = TUX.rows
        val gap = "   "
        return BIG.indices.map { row ->
            val left = tux.getOrElse(row) { "" }
            colorizeTux(left) + color(39, gap) + bold(39, BIG[row])
        }
    }

    private fun tuxColored(): List<String> = TUX.rows.map { colorizeTux(it) }

    /** 按字符着色 Tux；连续同色的字符合并成一个 SGR 段。 */
    private fun colorizeTux(line: String): String {
        val sb = StringBuilder()
        var current = -2
        for (ch in line) {
            val c = TUX.color(ch)
            if (c != current) {
                sb.append(ESC).append("[0m")
                if (c >= 0) sb.append(ESC).append("[38;5;").append(c).append('m')
                current = c
            }
            sb.append(ch)
        }
        return sb.toString()
    }
}
