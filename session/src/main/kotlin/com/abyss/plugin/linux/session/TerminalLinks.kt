package com.abyss.plugin.linux.session

/**
 * 终端里的网址定位（长按网址 → 打开 / 复制）。
 *
 * 终端按可视行存字，一条长网址会被自动换行拆到下一行；这里把触点所在行与它上下
 * 「写满了」的行拼回一条逻辑行再找网址，所以网址跨行也能整条选中。
 *
 * 输入是按格的文本：`cells[row][col]` 是该格显示的文本（宽字符的续格与空格格都是
 * 一个元素），同一批行的列数必须相同。
 */
object TerminalLinks {

    /** 一条网址及其在逻辑行里占用的格区间（首格 / 末格，含）。 */
    class Link(val url: String, val startCell: Int, val endCell: Int)

    /** 网址最长只认这么多字符，防止把整屏误当一个链接。 */
    const val MAX_URL_LENGTH = 2048

    private val SCHEME = Regex("(?i)(?:^|[^A-Za-z0-9+.-])((?:https?|ssh|ftp|file)://[^\\s\"'<>]+)")

    /** 网址末尾这些标点多半是句子的（“……:3080。”），不属于网址。 */
    private const val TRAILING_PUNCTUATION = ".,;:!?"

    /**
     * 在触点 ([row], [col]) 所在的逻辑行里找网址：
     *  - 触点落在某条网址上 → 返回它；
     *  - 否则若这条逻辑行里**只有一条**网址 → 返回它（整行就一个链接时不必按得很准）；
     *  - 其余情况 → null。
     *
     * [row] / [col] 越界 → null。
     */
    fun findIn(cells: List<List<String>>, row: Int, col: Int): Link? {
        if (cells.isEmpty()) return null
        val cols = cells[0].size
        if (cols == 0 || row !in cells.indices || col !in 0 until cols) return null
        if (cells.any { it.size != cols }) return null

        val start = wrappedStart(cells, row)
        val end = wrappedEnd(cells, row)
        val text = StringBuilder()
        // 每个字符所在的全局格号（逻辑行内，从 0 起）
        val cellOfChar = ArrayList<Int>()
        for (r in start..end) {
            for (c in 0 until cols) {
                for (ch in cells[r][c]) {
                    text.append(ch)
                    cellOfChar.add((r - start) * cols + c)
                }
            }
        }
        if (text.isEmpty()) return null

        val links = SCHEME.findAll(text).mapNotNull { match ->
            val group = match.groups[1] ?: return@mapNotNull null
            val from = group.range.first
            val to = trimmedEnd(text, from, group.range.last)
            val url = text.subSequence(from, to).toString()
            if (url.length > MAX_URL_LENGTH) null else Link(url, cellOfChar[from], cellOfChar[to - 1])
        }.toList()
        if (links.isEmpty()) return null

        val touched = (row - start) * cols + col
        return links.firstOrNull { touched in it.startCell..it.endCell } ?: links.singleOrNull()
    }

    /** 去掉网址末尾属于句子的字符：标点，以及落单的右括号 / 右引号（成对的括号属于网址）。 */
    private fun trimmedEnd(text: CharSequence, from: Int, last: Int): Int {
        var to = last + 1
        while (to > from) {
            val char = text[to - 1]
            val danglingCloser = char in ")]}" && !contains(text, openingOf(char), from, to)
            if (char in TRAILING_PUNCTUATION || danglingCloser) to-- else break
        }
        return to
    }

    private fun contains(text: CharSequence, ch: Char, from: Int, to: Int): Boolean {
        for (i in from until to) if (text[i] == ch) return true
        return false
    }

    /** 自动换行的判断：一行写到最后一格还有字，说明内容延续到了下一行。 */
    private fun isFull(line: List<String>): Boolean = line.lastOrNull()?.any { !it.isWhitespace() } == true

    private fun wrappedStart(cells: List<List<String>>, row: Int): Int {
        var start = row
        while (start > 0 && isFull(cells[start - 1])) start--
        return start
    }

    private fun wrappedEnd(cells: List<List<String>>, row: Int): Int {
        var end = row
        while (end < cells.lastIndex && isFull(cells[end])) end++
        return end
    }

    private fun openingOf(closing: Char): Char = when (closing) {
        ')' -> '('
        ']' -> '['
        else -> '{'
    }
}
