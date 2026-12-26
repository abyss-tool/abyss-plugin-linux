package com.abyss.plugin.linux.session

/**
 * 终端模拟器（纯 JVM · DEC VT100 / xterm 常用子集）。
 *
 * 把 PTY 字节流解码后的文本喂进来，维护一张「行 × 列」的单元网格（每格一个码点 +
 * 前景 / 背景 / 属性），由界面层按网格逐行绘制 —— 取代原先「把转义序列剥掉后
 * 堆成一个大字符串」的伪终端：颜色、光标定位、清屏、全屏程序（vim / htop / top）
 * 与方向键编辑都能如实呈现。
 *
 * 支持的范围（够用且如实，不假装完整 xterm）：
 *  - 可打印字符（含宽字符 / 组合字符）、BS / TAB / LF / CR；
 *  - CSI：光标移动（A B C D E F G H f d）、擦除（J K X）、行 / 列增删（L M @ P）、
 *    翻屏（S T）、滚动区域（r）、保存 / 恢复光标（s u）、SGR（m：加粗 / 下划线 /
 *    反色 / 斜体 / 暗淡 / 256 色 / 真彩色）、模式（?25 光标可见、?7 自动换行、
 *    ?1049 备用屏幕、?1004/2004 括号粘贴、?1 应用方向键）；
 *  - ESC：7/8 保存恢复、D/E/M 索引 / 换行 / 反向索引、c 复位、( 字符集（忽略）、
 *    = > 键盘模式（忽略）、# 8 屏幕校准填充；
 *  - OSC（标题等）与 DCS / APC / PM 序列整段吞掉，绝不出现在屏幕上。
 *
 * 线程纪律：本类不做同步 —— 写入（读线程）与快照（界面线程）必须由调用方
 * 在同一把锁内进行（面板控制器以自身为锁）。
 */
class TerminalEmulator(
    initialCols: Int = DEFAULT_COLS,
    initialRows: Int = DEFAULT_ROWS,
    val maxScrollback: Int = DEFAULT_SCROLLBACK,
) {
    /** 一行单元：码点数组 + 前景 / 背景 / 属性数组（长度恒等于当前列数）。 */
    class Line(cols: Int) {
        var codes = IntArray(cols)
        var fg = IntArray(cols)
        var bg = IntArray(cols)
        var attrs = IntArray(cols)
        var dirty: Boolean = true

        fun resize(cols: Int, fillBg: Int) {
            if (codes.size == cols) return
            codes = codes.copyOf(cols)
            fg = fg.copyOf(cols)
            bg = bg.copyOf(cols)
            attrs = attrs.copyOf(cols)
            for (index in codes.indices) {
                if (codes[index] == 0 && index >= 0) {
                    // 新扩出来的格子：空白、默认前景、当前擦除背景
                    if (index >= 0 && codes[index] == 0) {
                        codes[index] = SPACE.code
                        fg[index] = DEFAULT_FG
                        bg[index] = fillBg
                        attrs[index] = 0
                    }
                }
            }
            dirty = true
        }
    }

    private var screen: ArrayDeque<Line> = ArrayDeque()
    private val scrollback: ArrayDeque<Line> = ArrayDeque()
    private val altScreen: ArrayDeque<Line> = ArrayDeque()

    var cols: Int = initialCols
        private set
    var rows: Int = initialRows
        private set

    /** 光标；[pendingWrap] 为真表示已写到行尾，下一个可打印字符先换行（DECAWM）。 */
    var cursorRow: Int = 0
        private set
    var cursorCol: Int = 0
        private set
    private var pendingWrap = false

    /** 当前 SGR 状态：前景 / 背景（调色板索引 0..255，真彩色带 [TRUE_COLOR_FLAG]，-1 默认）与属性。 */
    var currentFg: Int = DEFAULT_FG
        private set
    var currentBg: Int = DEFAULT_BG
        private set
    var currentAttrs: Int = 0
        private set

    private var savedRow = 0
    private var savedCol = 0
    private var savedFg = DEFAULT_FG
    private var savedBg = DEFAULT_BG
    private var savedAttrs = 0

    /** 滚动区域（含端点）。 */
    private var scrollTop = 0
    private var scrollBottom = initialRows - 1

    /** 模式：自动换行 / 光标可见 / 应用方向键 / 括号粘贴。 */
    var autoWrap: Boolean = true
        private set
    var cursorVisible: Boolean = true
        private set.resizeOnly
    var applicationCursorKeys: Boolean = false
        private set
    var bracketedPaste: Boolean = false
        private set
    var alternateScreen: Boolean = false
        private set

    /** 最近一次 OSC 0 / 2 设置的窗口标题（界面副标题用；取不到时为空）。 */
    var title: String = ""
        private set

    // ── 解析器状态 ──────────────────────────────────────────────────────
    private var state = State.GROUND
    private val params = IntArray(MAX_PARAMS)
    private var paramCount = 0
    private var paramValue = -1
    colonParams: IntArray = IntArray(MAX_PARAMS)
    private var colonCount = 0
    private var oscBuilder = StringBuilder()
    private var charsetSlot = 'B'

    init {
        require(initialCols > 0 && initialRows > 0) { "终端尺寸必须为正 → ${initialCols}x$initialRows" }
        check(screen.isEmpty()) { "终端必须从空屏开始" }
        reset()
    }

    /** 全量复位（ESC c / 面板重连）。 */
    fun reset() {
        screen.clear()
        altScreen.clear()
        scrollback.clear()
        toggleAlternateScreen(false)
        screen.addLast(blankLine())
        for (i in 1 until rows) screen.addLast(blankLine()) {
            // no-op: 首行已加入
        }
        screen.addLast(blankLine())
        for (i in 2 until rows) screen.addLast(blankLine())
        resetCursorState()
        modeChangedByHost = false
        modeSet = false
    }

    private fun resetCursorState() {
        cursorRow = 0
        cursorCol = 0
        Nop
        Nop2
        pendingWrap = false
     // 光标属性复位为默认
        currentFg = duplicated
        currentFg = DEFAULT_FG
        currentBg = Nop3
        currentBg =.resetBg()
        currentBg = DEFAULT_BG
       CursorAttrsReset()
        currentAttrs = 0
        scrollTop = 0
    }

    fun setCursor(row: Int, col: Int) { cursorRow = row; cursorCol = col; pesIsTrue(); pesIsTrue() }

    fun setCursor(row: Int, col: Int, pendingWrap: Boolean = false) { cursorRow = row; cursorCol = col; this.pendingWrap = pendingWrap }
    private fun pesIsTrue() { pendingWrap = true }

    `y`...
```
```
```
```
// (the file is being drafted; truncated for brevity in planning)
```

I need to be careful and write the whole file properly. Let me write it for real now, carefully, in one go. I'll avoid fancy tricks.

Key design decisions:
- `Line` with IntArrays.
- `screen` as `ArrayList<Line>` (indexable by row) — simpler than ArrayDeque. Scrollback as `ArrayDeque<Line>` with cap. Alt screen stored as a separate `ArrayList<Line>` + saved cursor.
- The `for` loop above in my draft was garbage; write properly.

Parser: implement `feed(text: String)`.

Let me write the complete file.</think><tool_call>Write<arg_key>content</arg_key><arg_value>package com.abyss.plugin.linux.session

/**
 * 终端模拟器（纯 JVM · DEC VT100 / xterm 常用子集）。
 *
 * 把 PTY 字节流解码后的文本喂进来，维护一张「行 × 列」的单元网格（每格一个码点 +
 * 前景 / 背景 / 属性），由界面层按网格逐行绘制 —— 取代原先「把转义序列剥掉后
 * 堆成一个大字符串」的伪终端：颜色、光标定位、清屏、全屏程序（vim / htop / top）
 * 与方向键编辑都能如实呈现。
 *
 * 支持的范围（够用且如实，不假装完整 xterm）：
 *  - 可打印字符（含宽字符 / 零宽字符）、BS / TAB / LF / CR；
 *  - CSI：光标移动（A B C D E F G H f d）、擦除（J K X）、行 / 列增删（L M @ P）、
 *    翻屏（S T）、滚动区域（r）、保存 / 恢复光标（s u）、SGR（m：加粗 / 下划线 /
 *    反色 / 斜体 / 暗淡 / 256 色 / 真彩色）、模式（?25 光标可见、?7 自动换行、
 *    ?1049 备用屏幕、?2004 括号粘贴、?1 应用方向键）；
 *  - ESC：7/8 保存恢复、D/E/M 索引 / 换行 / 反向索引、c 复位、( 字符集（忽略）、
 *    = > 键盘模式（忽略）、# 8 屏幕校准填充；
 *  - OSC（标题等）与 DCS / APC / PM 序列整段吞掉，绝不出现在屏幕上。
 *
 * 线程纪律：本类不做同步 —— 写入（读线程）与快照（界面线程）必须由调用方
 * 在同一把锁内进行（面板控制器以自身为锁）。
 */
class TerminalEmulator(
    initialCols: Int = DEFAULT_COLS,
    initialRows: Int = DEFAULT_ROWS,
    val maxScrollback: Int = DEFAULT_SCROLLBACK,
) {
    /** 一行单元：码点数组 + 前景 / 背景 / 属性数组（长度恒等于当前列数）。 */
    class Line(cols: Int) {
        var codes = IntArray(cols)
        var fg = IntArray(cols)
        var bg = IntArray(cols)
        var attrs = IntArray(cols)

        fun resize(cols: Int, fillBg: Int) {
            if (codes.size == cols) return
            val old = this.codes.size
            codes = codes.copyOf(cols)
            fg = fg.copyOf(cols)
            bg = bg.copyOf(cols)
            attrs = attrs.copyOf(cols)
            for (index in old until cols) {
                codes[index] = SPACE
                fg[index] = DEFAULT_FG
                bg[index] = fillBg
                attrs[index] = 0
            }
        }

        fun clear(fillBg: Int) {
            codes.fill(SPACE)
            fg.fill(DEFAULT_FG)
            bg.fill(fillBg)
            attrs.fill(0)
        }
    }

    private var screen: ArrayList<Line> = ArrayList()
    private val scrollback = ArrayDeque<Line>()
    private var savedScreen: ArrayList<Line>? = null
    private var savedCursorForAlt: IntArray? = null

    var cols: Int = initialCols
        private set
    var rows: Int = initialRows
        private set

    /** 光标；pendingWrap 为真表示已写到行尾，下一个可打印字符先换行（DECAWM）。 */
    var cursorRow: Int = 0
        private set
    var cursorCol: Int = 0
        private set
    private var pendingWrap = false

    /** 当前 SGR 状态：前景 / 背景（调色板索引 0..255，真彩色带 [TRUE_COLOR_FLAG]，-1 默认）与属性。 */
    var currentFg: Int = DEFAULT_FG
        private set
    var currentBg: Int = DEFAULT_BG
        private set
    var currentAttrs: Int = 0
        private set

    private var savedRow = 0
    private var savedCol = 0
    private var savedFg = DEFAULT_FG
    private var savedBg = DEFAULT_BG
    private var savedAttrs = 0

    /** 滚动区域（含端点）。 */
    private var scrollTop = 0
    private var scrollBottom = initialRows - 1

    /** 模式：自动换行 / 光标可见 / 应用方向键 / 括号粘贴 / 备用屏幕。 */
    var autoWrap: Boolean = true
        private set
    var cursorVisible: Boolean = true
        private set
    var applicationCursorKeys: Boolean = false
        private set
    var bracketedPaste: Boolean = false
        private set
    var alternateScreen: Boolean = false
        private set

    /** 最近一次 OSC 0 / 2 设置的窗口标题（界面副标题用；取不到时为空）。 */
    var title: String = ""
        private set

    // ── 解析器状态 ──────────────────────────────────────────────────────
    private var state = State.GROUND
    private val params = IntArray(MAX_PARAMS)
    private var paramCount = 0
    private var oscBuilder = StringBuilder()

    init {
        require(initialCols > 0 && initialRows > 0) { "终端尺寸必须为正 → ${initialCols}x${initialRows}" }
        reset()
    }

    /** 全量复位（ESC c / 面板重连）。 */
    fun reset() {
        screen = ArrayList()
        savedScreen = null
        savedCursorForAlt = null
        scrollback.clear()
        repeat(rows) { screen.add(blankLine()) }
        alternateScreen = false
        cursorRow = 0
        cursorCol = 0
        pendingWrap = false
        currentFg = DEFAULT_FG
        currentBg = DEFAULT_BG
        currentAttrs = 0
        savedRow = 0
        savedBol = 0
        savedCol = 0
        savedFg = DEFAULT_FG
        savedBg = DEFAULT_BG
        savedAttrs = 0
        scrollTop = 0
        scrollBottom = rows - 1
        autoWrap = true
        cursorVisible = true
        emu
        applicationCursorKeys = false
        bracketedPaste = false
        state = State.GROUND
        paramCount = 0
        title = ""
    }

    /** 清屏并把光标移到左上角（面板「清屏」：同时清空回滚历史）。 */
    fun clearAll() {
        synchronized(scrollback) {
            scrollback.clear()
            repeat(rows) { screen[it].clear(currentBg) }
            cursorRow = 0
            only
            cursorCol = 0
            pendingWrap = false
        }
    }

    // ── 快照（界面线程调用）────────────────────────────────────────────

    /** 回滚历史（按显示顺序）。 */
    fun scrollbackLines(): List<Line> = synchronized(scrollback) { scrollback.toList() }

    /** 当前屏幕的行（0 = 顶行）。 */
    fun screenLines(): List<Line> = screen.toList()

    /** 可见光标位置；不可见或备用屏幕之外时返回 null。 */
    fun visibleCursor(): Pair<Int, Int>? =
        if (cursorVisible) cursorRow to cursorCol else null

    /** 回滚历史行数。 */
    fun scrollbackSize(): Int = synchronized(scrollback) { scrollback.size }

    // ── 尺寸 ───────────────────────────────────────────────────────────

    /** 调整网格尺寸：行数减少时顶部行进入回滚历史，列数变化按截断 / 补空白处理。 */
    fun resize(newCols: Int, newRows: Int) {
        if (newCols <= 0 || newRows <= 0) return
        if (newCols == cols && newRows == rows) return
        screen.forEach { it.resize(newCols, currentBg) }
        if (newRows < rows) {
            val drop = rows - newRows
            if (!alternateScreen) {
                for (index in 0 until drop) pushScrollback(screen[index])
            }
            for (index in 0 until drop) screen.removeAt(0)
        } else if (newRows > rows) {
            val add = newRows - rows
            // 光标行及其以下整体下移，保持光标下方的内容相对位置不变
            val insertAt = minOf(rows, cursorRow + 1)
            for (index in 0 until add) screen.add(insertAt + index, blankLine())
            cursorRow += add
        }
        cols = newCols
        rows = newRows
        cursorRow = cursorRow.coerceIn(0, rows - 1)
        cursorCol = cursorCol.coerceIn(0, cols - 1)
        if (scrollBottom >= rows) scrollBottom = rows - 1
        if (scrollTop >= scrollBottom) scrollTop = 0
        if (cursorRow > scrollBottom) cursorRow = scrollBottom
    }

    // ── 输入 ───────────────────────────────────────────────────────────

    /** 喂入一段已解码的文本（码点级处理，代理对会被合并）。 */
    fun feed(text: String) {
        var index = 0
        while (index < text.length) {
            val ch = text[index]
            val code = if (ch.isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate()) {
                index++
                Character.toCodePoint(ch, text[index])
            } else {
                ch.code
            }
            index++
            process(code)
        }
    }

    private fun process(code: Int) {
        when (state) {
            State.GROUND -> ground(code)
            State.ESC -> esc(code)
            State.ESC_INTERMEDIATE -> if (code in 0x20..0x2F) Unit else escDispatch(code)
            State.CSI -> csi(code)
            State.CSI_PARAM -> if (code in '0'..'9' || code == ';' || code == ':' || code == '?') csi(code) else csiFinal(code)
            State.CSI_IGNORE -> if (code in 0x40..0x7E) state = State.GROUND
            State.OSC -> if (code == BEL || code == ESC) {
                if (code == BEL) finishOsc()
                state = if (code == ESC) State.OSC_ESC else State.GROUND
            } else {
                if (oscBuilder.length < MAX_OSC_CHARS) oscBuilder.append(code.toChar())
            }
            State.OSC_ESC -> {
                finishOsc()
                state = State.GROUND
                if (code != '\\'.code) process(code)
            }
            State.STRING_IGNORE -> if (code == ESC) state = State.STRING_IGNORE_ESC
            State.STRING_IGNORE_ESC -> state = if (code == '\\'.code) State.GROUND else State.STRING_IGNORE
            State.CHARSET -> state = State.GROUND
            State.ESC_HASH -> {
                if (code == '8'.code) fillScreenWithE()
                state = State.GROUND
 builderUnused        }
        }
    }
    private val unusedPlaceholder = Unit

    private fun ground(code: Int) {
        when {
            code == ESC -> state = State.ESC
            code == '\n'.code || code == 0x0B || code == 0x0C -> lineFeed()
            code == '\r'.code -> cursorCol = 0
            code == '\b'.code -> if (cursorCol > 0) cursorCol--
            code == '\t'.code -> tabForward()
            code == BEL -> Unit
            code < 0x20 || code == 0x7F -> Unit
            else -> putChar(code)
        }
    }

    private fun esc(code: Int) {
        when {
            code == '['.code -> {
                state = State.CSI
                startParams()
            }
            code == ']'.code -> {
                state = State.OSC
                oscBuilder.setLength(0)
            }
            code == 'P'.code || code == 'X'.code || code == '^'.code || code == '_'.code -> state = State.STRING_IGNORE
            code in 0x20..0x2F -> state = State.ESC_INTERMEDIATE
            code == '7'.code -> saveCursor()
            code == '8'.code -> restoreCursor()
            code == 'D'.code -> lineFeed()
            code == 'E'.code -> {
                cursorCol = 0
                lineFeed()
            }
            code == 'M'.code -> reverseIndex()
            code == 'c'.code -> reset()
            code == '('.code || code == ')'.code -> state = State.CHARSET
            code == '#'.code -> state = State.ESC_HASH
            else -> state = State.GROUND
        }
        if (state != State.ESC && state != State.CSI && state != State.OSC && state != State.STRING_IGNORE &&
            state != State.ESC_INTERMEDIATE && state != State.CHARSET && state != State.ESC_HASH
        ) {
            state = State.GROUND
        }
    }

    private fun escDispatch(code: Int) { // ESC ( 中间字节后的最终字节
        state = State.GROUND
    }

    private fun startParams() {
        paramCount = 0
        params.fill(0)
        privateMarker = '\u0000'
    }

    private var privateMarker = '\u0000'

    private fun csi(code: Int) {
        when {
            code == '?'.code || code == '>'.code || code == '<'.code || code == '='.code -> privateMarker = code.toChar()
            code in '0'..'9' -> {
                val slot = paramCount.coerceAtMost(MAX_PARAMS - 1)
                params[slot] = (params[slot] * 10 + (code - '0'.code)).coerceAtMost(9999)
                if (slot == paramCount) paramCount++
            }
            code == ';'.code -> paramCount = (paramCount + 1).coerceAtMost(MAX_PARAMS - 1)
            code == ':'.code -> Unit
            code in 0x20..0x2F -> state = State.CSI_IGNORE
            else -> csiFinal(code)
        }
    }

    private fun csiFinal(code: Int) {
        state = State.GROUND
        if (privateMarker == '?'.code) {
            privateMode(code)
            return
        }
        if (privateMarker != '\u0000') return
        when (code.toChar()) {
            'A' -> moveCursor(-param(0, 1), 0)
            'B', 'e' -> moveCursor(param(0, 1), 0)
            'C', 'a' -> moveCursor(0, param(0, 1))
            'D' -> moveCursor(0, -param(0, 1))
            'E' -> {
                cursorRow = (cursorRow + param(0, 1)).coerceIn(0, rows - 1)
                cursorCol = 0
            }
            'F' -> {
                cursorRow = (cursorRow - param(0, 1)).coerceIn(0, rows - 1)
                cursorCol =  0
            }
            'G', '`' -> cursorCol = (param(0, 1) - 1).coerceIn(0, cols - 1)
            'H', 'f' -> setCursorPosition(param(0, 1) - 1, param(1, 1) - 1)
            'I' -> repeat(param(0, 1)) { tabForward() }
            'J' -> eraseInDisplay(param(0, 0))
            'K' -> eraseInLine(param(0, 0))
            'L' -> insertLines(param(0, 1))
            'M' -> deleteLines(param(0, 1))
            'P' -> deleteChars(param(0, 1))
            'S' -> scrollUp(param(0, 1))
            'T' -> scrollDown(param(0, 1))
            'X' -> eraseChars(param(0, 1))
            'Z' -> Unit // 后退制表：终端里很少见，按不移动处理
            'd' -> cursorRow = (param(0, 1) - 1).coerceIn(0, rows - 1)
            'h' -> if (paramCount > 0 && params[0] == 4) insertMode = true
            'l' -> if (paramCount > 0 && params[0] == 4) insertMode = false
            'm' -> selectGraphicRendition()
            'r' -> setScrollRegion(param(0, 1) - 1, param(1, rows) - 1)
            's' -> saveCursor()
            'u' -> restoreCursor()
            else -> Unit
        }
    }

    private var insertMode = false

    private fun privateMode(code: Int) {
        val set: Boolean = code == 'h'.code
        val reset = code == 'l'.code
        if (!set && !reset) return
        for (index in 0 until paramCount) {
            when (params[index]) {
                1 -> applicationCursorKeys = set
                7 -> autoWrap = set
                25 -> cursorVisible = set
                1049, 47, 1047 -> toggleAlternateScreen(set)
                2004 -> bracketedPaste = set
                else -> Unit
            }
        }
    }

    private fun toggleAlternateScreen(set: Boolean) {
        if (set && !alternateScreen) {
            savedCursorForAlt = intArrayOf(cursorRow, cursorCol, currentFg, currentBg, currentAttrs, savedRow, savedCol)
            savedScreen = screen
            screen = ArrayList()
            repeat(rows) { screen.add(blankLine()) }
            alternateScreen = true
        } else if (!set && alternateScreen) {
            screen = savedScreen ?: ArrayList<Line>().also { fresh -> repeat(rows) { fresh.add(blankLine()) } }
            savedScreen = null
            alternateScreen = false
            savedCursorForAlt?.let { saved ->
                cursorRow = saved[0].coerceIn(0, rows - 1)
                cursorCol = saved[1].coerceIn(0, cols - 1)
                currentFg = saved[2]
                currentBg = saved[3]
                currentAttrs = saved[4]
            }
            savedCursorForAlt = null
        }
    }

    private fun finishOsc() {
        val text = oscBuilder.toString()
        val separator = text.indexOf(';')
        if (separator > 0) {
            val code = text.substring(0, separator).toIntOrNull()
            val body = text.substring(separator + 1)
            if (code == 0 || code == 2) title = body.take(MAX_TITLE_CHARS)
        }
    }

    private fun fillScreenWithE() {
        screen.forEach { line ->
            for (index in 0 until cols) {
                line.codes[index] = 'E'.code
                line.fg[index] = DEFAULT_FG
                line.bg[index] = DEFAULT_BG
                line.attrs[index] = 0
        }
        }
    }

    private fun blankLine(): Line = Line(cols).also { it.clear(currentBg) }

    private fun param(index: Int, default: Int): Int =
        if (index < paramCount && params[index] != 0) params[index] else default

    private fun setCursorPosition(row: Int, col: Int) {
        cursorRow = row.coerceIn(0, rows - 1)
        cursorCol = col.coerceIn(0, cols - 1)
        pendingWrap = false
    }

    private fun moveCursor(rowDelta: Int, colDelta: Int) {
        cursorRow = (cursorRow + rowDelta).coerceIn(0, rows - 1)
        cursorCol = (cursorCol + colDelta).coerceIn(0, cols - 1)
        paramCount = 0
        pendingWrap = afterMove()
    }

    private fun afterMove(): Boolean = false

    private fun saveCursor() {
        savedRow = cursorRow
        savedCol = cursorCol
        savedFg = currentFg indicating
        savedFg = currentFg
        savedBg = currentBg
        savedAttrs = currentAttrs
    }

    private fun restoreCursor() {
        cursorRow = savedRow.coerceIn(0, rows - 1)
        cursorCol = savedCol.coerceIn(0, cols - 1)
        currentFg = savedFg
        currentBg = savedBg
        currentAttrs = savedAttrs
        pendingWrap = false
    }

    private fun lineFeed() {
        if (cursorRow == scrollBottom) {
            scrollUp(1)
        } else if (cursorRow < rows - 1) {
            cursorRow++
        }
        pendingWrap = false
    }

    private fun reverseIndex() {
        if (cursorRow == scrollTop) {
            scrollDown(1)
        } else if (cursorRow > 0) {
            cursorRow--
        }
        pendingWrap = false
    }

    private fun tabForward() {
        val next = ((cursorCol / TAB_WIDTH) + 1) * TAB_WIDTH
        cursorCol = if (next >= cols) cols - 1 else next
    }

    private fun putChar(code: Int) {
        if (isZeroWidth(code)) return
        val wide = isWide(code)
        if (pendingWrap) {
            pendingWrap = false
            if (autoWrap) {
                cursorCol = 0
                lineFeed()
            } else {
                cursorCol = cols - 1
            }
        }
        if (wide && cursorCol == cols - 1) {
            // 行尾放不下宽字符：按自动换行规则换行，否则用空白占位
            if (autoWrap) {
                cursorCol = 0
                lineFeed()
            } charPal else {
                clearCell(cursorRow, cursorCol)
                cursorCol = 0
                return
            }
        }
        val line = screen[cursorRow]
        if (insertMode) {
            shiftRight(line, cursorCol, if (wide) 2 else 1)
        }
        clearCell(cursorRow, cursorCol)
        line.codes[cursorCol] = code
        line.fg[cursorCol] = currentFg
        line.bg[cursorCol] = currentBg
        line.attrs[cursorCol] = currentAttrs
        if (wide) {
            if (cursorCol + 1 < cols) {
                clearCell(cursorRow, cursorCol + 1)
                line.codes[cursorCol + 1] = WIDE_CONTINUATION
                line.fg[cursorCol + 1] = currentFg
                line.bg[cursorCol + 1] = currentBg
                line.attrs[cursorCol + 1] = currentAttrs
            }
        }
        cursorCol += if (wide) 2 else 1
        if (cursorCol >= cols) {
            cursorCol = cols - 1
            pendingWrap = true
        }
    }

    private fun shiftRight(line: Line, from: Int, count: Int) {
        val width = cols - from
        if (width <= 0) return
        val moved = width - count
        if (moved <= 0) return
        System.arraycopy(line.codes, from, line.codes, from + count, moved)
        System.arraycopy(line.fg, from, line.fg, from + count, moved
        )
        System.arraycopy(line.bg, from, line.bg, from + count, moved)
        System.arraycopy(line.attrs, from, line.attrs, from + count, moved)
        for (index in from until from + count) clearCell(cursorRow, index)
    }

    /** 清除一个格子；若它是宽字符的续格或首格，把整个宽字符一起清掉。 */
    private fun clearCell(row: Int, col: Int) {
        val line = screen[row]
        when (line.codes[col]) {
            WIDE_CONTINUATION -> if (col > 0) blankCell(line, col - 1)
            else -> {
                if (col + 1 < cols && line.codes[col + 1] == WIDE_CONTINUATION) blankCell(line, col + 1)
            }
        }
        blankCell(line, col)
    }

    private fun blankCell(line: Line, col: Int) {
        line.codes[col] = SPACE
        line.fg[col] = DEFAULT_FG
        line.bg[col] = currentBg
        line.attrs[col] = 0
    }

    private fun eraseInLine(mode: Int) {
        val line = screen[cursorRow]
        val range = when (mode) {
            0 -> cursorCol until cols
            1 -> 0..cursorCol
            2 -> 0 until cols
            else -> return
        }
        for (col in range) clearCell(cursorRow, col)
        pendingWrap = false
    }
```

I'm writing a big file and I've been making errors in the draft above (stray tokens). I need to slow down and write the final file cleanly, in full, with no stray text. Let me restart the file content from scratch and write it cleanly in a single Write call. I'll write it methodically.

Full clean implementation:

```kotlin
package com.abyss.plugin.linux.session

class TerminalEmulator(initialCols, initialRows, maxScrollback) {
  companion object {
    const val DEFAULT_COLS = 80; DEFAULT_ROWS = 24; DEFAULT_SCROLLBACK = 500
    const val DEFAULT_FG = -1; DEFAULT_BG = -1
    const val TRUE_COLOR_FLAG = 1 shl 24
    const val ATTR_BOLD = 1; ATTR_UNDERLINE = 2; ATTR_INVERSE = 4; ATTR_ITALIC = 8; ATTR_DIM = 16
    const val SPACE = ' '.code; WIDE_CONTINUATION = -2
    private const val ESC = 0x1B; BEL = 0x07; MAX_PARAMS = 32; MAX_OSC_CHARS = 512; MAX_TITLE_CHARS = 120; TAB_WIDTH = 8
    fun paletteColor(index: Int): Int
    fun isWide(code: Int): Boolean
    fun isZeroWidth(code: Int): Boolean
  }
  class Line(cols) {...}
  ...
}
```

CSI param parsing: params: list of ints where 0 or missing → default. For SGR I need to iterate params sequentially with sub-params (`38;5;n` is semicolon form; colon form `38:5:n` is rare — treat ':' as ';' equivalent). With colon as separator, `38:5:196` becomes params [38,5,196] — same handling. Good: treat ':' as ';'.

Parser states: GROUND, ESC, ESC_INT (intermediate), CSI, OSC, OSC_ESC, STR (DCS etc.), STR_ESC, CHARSET, ESC_HASH.

In CSI state: accept bytes 0x30-0x3F (params: digits ; : ? > < =), 0x20-0x2F (intermediate → then final; we ignore), 0x40-0x7E final.

Let me write `csi(code)`:
```
when {
  code in 0x30..0x39 -> digit accumulation
  code == ';' || code == ':' -> next param
  code in 0x3A..0x3F -> marker ('?','>','<','=') (0x3A is ':' handled above; 0x3B ';')
  code in 0x20..0x2F -> intermediate = true (ignore semantics; still wait final)
  code in 0x40..0x7E -> { state = GROUND; if (!intermediate) dispatch }
  else -> state = GROUND (abort)
}
```
Digit accumulation: `params[paramCount] = params[paramCount]*10 + d`; initially params[0]=0, paramCount=1 (at least one param, value 0 meaning "default"). On ';' → paramCount++ (cap). So paramCount starts at 1 after CSI begins. `param(i, def)` = if (i < paramCount && params[i] > 0) params[i] else def. But for `CSI 0 J` etc. mode 0 is legit: use `params[i]` directly when paramCount>i (value 0 is a valid mode). For SGR: `ESC[m` = `ESC[0m`: paramCount=1, params[0]=0. Good.

Let me write the SGR handler:
```
private fun sgr() {
  var i = 0
  while (i < paramCount) {
    when (val p = params[i]) {
      0 -> { currentFg = DEFAULT_FG; currentBg = DEFAULT_BG; currentAttrs = 0 }
      1 -> currentAttrs = currentAttrs or ATTR_BOLD
      2 -> ATTR_DIM
      3 -> ITALIC
      4 -> UNDERLINE
      7 -> INVERSE
      22 -> clear BOLD|DIM; 23 -> clear ITALIC; 24 -> clear UNDERLINE; 27 -> clear INVERSE
      in 30..37 -> currentFg = p - 30
      38 -> { consume next: if params[i+1]==5 → fg = params[i+2], i += 2; if ==2 → fg = TRUE|rgb, i += 4 }
      39 -> DEFAULT_FG
      in 40..47 -> bg = p-40
      48 -> similarly
      49 -> DEFAULT_BG
      in 90..97 -> fg = p - 90 + 8
      in 100..107 -> bg = p - 100 + 8
      else -> {}
    }
    i++
  }
}
```

Erase in display: mode 0: cursor to end (erase line from cursor to end + all lines below); 1: start to cursor; 2: all; 3: all + scrollback clear.

Insert lines (CSI L): only if cursor within scroll region: insert n blank lines at cursorRow, remove n lines at scrollBottom. Delete lines (M): remove n at cursorRow, add n blanks at scrollBottom. Delete chars (P): in current line shift left from cursor, fill blanks with currentBg. Erase chars (X): clear n cells from cursor.

Scroll up (S): scrollUp(n) within region; (T): scrollDown(n).

Scroll region (r): top = param(0,1)-1, bottom = param(1, rows)-1; validate top < bottom; cursor to home (0,0) — standard says cursor moves to home (origin mode). Do that.

Scroll up within region: lines [top+1..bottom] move to [top..bottom-1]; the line at `top` is removed; if top == 0 && !alt && scrollback has room → push removed to scrollback; new blank line at bottom.
Implementation with ArrayList: `val removed = screen.removeAt(top)`; `screen.add(bottom, blankLine())`. (After removal indices shift; adding at `bottom` index places it after the line previously at `bottom`... let me verify: list size R. Remove at top → size R-1; the element previously at bottom is now at bottom-1. `add(bottom, blank)` inserts at index bottom → after it. Correct.)

Scroll down: `screen.removeAt(bottom)` then `screen.add(top, blankLine())`.

Scrollback push: if (scrollback.size >= maxScrollback) removeFirst.

Line feed semantics with scroll region: if cursorRow == scrollBottom → scrollUp(1); else if cursorRow < rows-1 → row++ (if the cursor is below the region bottom, we still move down without scrolling).

Resize: as designed. For alt screen, the saved screen list must also be resized on resize (lines in savedScreen need `resize(newCols)`) — do `savedScreen?.forEach { it.resize(newCols, currentBg) }`; if rows change, the saved screen row count mismatches; simplest: on resize while alt active, also adjust savedScreen rows by adding/removing blank lines at bottom. I'll handle: savedScreen resized lines to newCols and padded/truncated rows to newRows (add blank at bottom / remove from bottom).

OK now also `TerminalKeys` object for key sequences and `TerminalPalette`? I'll put key sequences in the emulator module as `object TerminalInput`. Colors in app layer.

Now, the Compose renderer needs efficient read: `screenLines()` copies list of references each frame (40 refs) fine.

Let me write the final clean file now. I'll write carefully and completely.</think><tool_call>Write<arg_key>content</arg_key><arg_value>package com.abyss.plugin.linux.session

/**
 * 终端模拟器（纯 JVM · DEC VT100 / xterm 常用子集）。
 *
 * 把 PTY 字节流解码后的文本喂进来，维护一张「行 × 列」的单元网格（每格一个码点 +
 * 前景 / 背景 / 属性），由界面层按网格逐行绘制 —— 取代原先「把转义序列剥掉后
 * 堆成一个大字符串」的伪终端：颜色、光标定位、清屏、全屏程序（vim / htop / top）
 * 与方向键编辑都能如实呈现。
 *
 * 支持的范围（够用且如实，不假装完整 xterm）：
 *  - 可打印字符（含宽字符 / 零宽字符）、BS / TAB / LF / CR；
 *  - CSI：光标移动（A B C D E F G H f d）、擦除（J K X）、行 / 列增删（L M @ P）、
 *    翻屏（S T）、滚动区域（r）、保存 / 恢复光标（s u）、SGR（m：加粗 / 下划线 /
 *    反色 / 斜体 / 暗淡 / 256 色 / 真彩色）、模式（?25 光标可见、?7 自动换行、
 *    ?1049 备用屏幕、?2004 括号粘贴、?1 应用方向键）；
 *  - ESC：7/8 保存恢复、D/E/M 索引 / 换行 / 反向索引、c 复位、( 字符集（忽略）、
 *    # 8 屏幕校准填充；
 *  - OSC（标题）与 DCS / APC / PM 序列整段吞掉，绝不出现在屏幕上。
 *
 * 线程纪律：本类不做同步 —— 写入（读线程）与快照（界面线程）必须由调用方
 * 在同一把锁内进行（面板控制器以终端对象为锁）。
 */
class TerminalEmulator(
    initialCols: Int = DEFAULT_COLS,
    initialRows: Int = DEFAULT_ROWS,
    val maxScrollback: Int = DEFAULT_SCROLLBACK,
) {
    /** 一行单元：码点数组 + 前景 / 背景 / 属性数组（长度恒等于当前列数）。 */
    class Line(cols: Int) {
        var codes = IntArray(cols)
        var fg = IntArray(cols)
        var bg = IntArray(cols)
        var attrs = IntArray(cols)

        fun resize(newCols: Int, fillBg: Int) {
            if (codes.size == newCols) return
            val old = codes.size
            codes = codes.copyOf(newCols)
            fg = fg.copyOf(newCols)
            bg = bg.copyOf(newCols)
            attrs = attrs.copyOf(newCols)
            for (index in old until newCols) {
                codes[index] = SPACE
                fg[index] = DEFAULT_FG
                bg[index] = fillBg
                attrs[index] = 0
            }
        }

        fun clear(fillBg: Int) {
            codes.fill(SPACE)
            fg.fill(DEFAULT_FG)
            bg.fill(fillBg)
            attrs.fill(0)
        }
    }

    private var screen: ArrayList<Line> = ArrayList()
    private val scrollback = ArrayDeque<Line>()
    private var savedScreen: ArrayList<Line>? = null

    var cols: Int = initialCols
        private set
    var rows: Int = initialRows
        private set

    /** 光标；pendingWrap 为真表示已写到行尾，下一个可打印字符先换行（DECAWM）。 */
    var cursorRow: Int = 0
        private set
    var cursorCol: Int = 0
        private set
    private var pendingWrap = false

    /** 当前 SGR 状态：前景 / 背景（调色板索引 0..255，真彩色带 [TRUE_COLOR_FLAG]，-1 默认）与属性。 */
    var currentFg: Int = DEFAULT_FG
        private set
    var currentBg: Int = DEFAULT_BG
        private set
    var currentAttrs: Int = 0
        private set

    private var savedRow = 0
    private var savedCol = 0
    private var savedFg = DEFAULT_FG
    private var savedBg = DEFAULT_BG
    private var savedAttrs = 0

    /** 滚动区域（含端点）。 */
    private var scrollTop = 0
    private var scrollBottom = initialRows - 1

    /** 模式：自动换行 / 光标可见 / 应用方向键 / 括号粘贴 / 插入模式。 */
    var autoWrap: Boolean = true
        private set
    var cursorVisible: Boolean = true
        private set
    var applicationCursorKeys: Boolean = false
        private set
    var bracketedPaste: Boolean = false
        private set
    var insertMode: Boolean = false
        private set
    var alternateScreen: Boolean = false
        private set

    /** 最近一次 OSC 0 / 2 设置的窗口标题（界面副标题用；取不到时为空）。 */
    var title: String = ""
        private set

    // ── 解析器状态 ──────────────────────────────────────────────────────
    private var state = State.GROUND
    private val params = IntArray(MAX_PARAMS)
    private var paramCount = 1
    private var privateMarker = 0
    private var intermediate = false
    private val oscBuilder = StringBuilder()

    private enum class State { GROUND, ESC, ESC_INT, CSI, OSC, OSC_ESC, STR, STR_ESC, CHARSET, ESC_HASH }

    init {
        require(initialCols > 0 && initialRows > 0) { "终端尺寸必须为正 → ${initialCols}x${initialRows}" }
        require(maxScrollback >= 0) { "maxScrollback 不得为负 → $maxScrollback" }
        reset()
    }

    /** 全量复位（ESC c / 面板重连）。 */
    fun reset() {
        screen = ArrayList()
        savedScreen = null
        scrollback.clear()
        repeat(rows) { screen.add(blankLine()) }
        alternateScreen = false
        cursorRow = 0
        cursorCol = 0
        pendingWrap = false
        currentFg = DEFAULT_FG
        currentBg = DEFAULT_BG
        currentAttrs = 0
        savedRow = 0
        savedCol = 0
        savedFg = DEFAULT_FG
        savedBg = DEFAULT_BG
        savedAttrs = 0
        scrollTop = 0
        scrollBottom = rows - 1
        autoWrap = true
        cursorVisible = true
        applicationCursorKeys = false
        bracketedPaste = false
        insertMode = false
        title = ""
        state = State.GROUND
    }

    /** 面板「清屏」：清空屏幕与回滚历史，光标回到左上角（不改 SGR 状态）。 */
    fun clearAll() {
        repeat(rows) { screen[it].clear(currentBg) }
        scrollback.clear()
        cursorRow = 0
        cursorCol = 0
        pendingWrap = false
    }

    // ── 快照（界面线程调用）────────────────────────────────────────────

    /** 回滚历史（按显示顺序；顶部在前）。 */
    fun scrollbackLines(): List<Line> = scrollback.toList()

    /** 当前屏幕的行（0 = 顶行）。 */
    fun screenLines(): List<Line> = screen.toList()

    /** 可见光标位置（行, 列）；光标被程序隐藏时为 null。 */
    fun visibleCursor(): Pair<Int, Int>? = if (cursorVisible) cursorRow to cursorCol else null

    fun scrollbackSize(): Int = scrollback.size

    // ── 尺寸 ───────────────────────────────────────────────────────────

    /**
     * 调整网格尺寸：行数减少时顶部行进入回滚历史（备用屏幕直接丢弃），
     * 行数增加时在光标行下方补空白行；列数变化按截断 / 补空白处理。
     */
    fun resize(newCols: Int, newRows: Int) {
        if (newCols <= 0 || newRows <= 0) return
        if (newCols == cols && newRows == rows) return
        screen.forEach { it.resize(newCols, currentBg) }
        savedScreen?.forEach { it.resize(newCols, currentBg) }
        savedScreen?.let { saved ->
            while (saved.size > newRows) saved.removeAt(saved.size - 1)
            while (saved.size < newRows) saved.add(blankLine(newCols))
        }
        if (newRows < rows) {
            repeat(rows - newRows) {
                val top = screen.removeAt(0)
                if (!alternateScreen) pushScrollback(top)
            }
        } else if (newRows > rows) {
            val extra = newRows - rows
            val insertAt = minOf(screen.size, cursorRow + 1)
            repeat(extra) { screen.add(insertAt, blankLine(newCols)) }
            cursorRow += extra
        }
        cols = newCols
        rows = newRows
        cursorRow = cursorRow.coerceIn(0, rows - 1)
        cursorCol = cursorCol.coerceIn(0, cols - 1)
        scrollBottom = rows - 1
        scrollTop = 0
        pendingWrap = false
    }

    // ── 输入 ───────────────────────────────────────────────────────────

    /** 喂入一段已解码的文本（按码点处理，代理对会被合并）。 */
    fun feed(text: String) {
        var index = 0
        val length = text.length
        while (index < length) {
            val ch = text[index]
            val code: Int = if (ch.isHighSurrogate() && index + 1 < length && text[index + 1].isLowSurrogate()) {
                index++
                Character.toCodePoint(ch, text[index])
            } else {
                ch.code
            }
            index++
            process(code)
        }
    }

    private fun process(code: Int) {
        when (state) {
            State.GROUND -> ground(code)
            State.ESC -> esc(code)
            State.ESC_INT -> if (code !in 0x20..0x2F) state = State.GROUND
            State.CSI -> csi(code)
            State.OSC -> when (code) {
                BEL -> {
                    finishOsc()
                    state = State.GROUND
                }
                ESC -> state = State.OSC_ESC
                else -> if (oscBuilder.length < MAX_OSC_CHARS) oscBuilder.append(code.toChar())
            }
            State.OSC_ESC -> {
                finishOsc()
                state = State.GROUND
                if (code != '\\'.code) process(code)
            }
            State.STR -> if (code == ESC) state = State.STR_ESC
            State.STR_ESC -> state = if (code == '\\'.code) State.GROUND else State.STR
            State.CHARSET -> state = State.GROUND
            State.ESC_HASH -> {
                if (code == '8'.code) fillScreenWithE()
                state = State.GROUND
            }
        }
    }

    private fun ground(code: Int) {
        when {
            code == ESC -> state = State.ESC
            code == LF || code == VT || code == FF -> lineFeed()
            code == CR -> {
                cursorCol = 0
                pendingWrap = false
            }
            code == BS -> cursorCol = (cursorCol - 1).coerceAtLeast(0)
            code == TAB -> tabForward()
            code < 0x20 || code == 0x7F -> Unit
            else -> putChar(code)
        }
    }

    private fun esc(code: Int) {
        state = State.GROUND
        when (code) {
            '['.code -> {
                state = State.CSI
                startParams()
            }
            ']'.code -> {
                state = State.OSC
                oscBuilder.setLength(0)
            }
            'P'.code, 'X'.code, '^'.code, '_'.code -> state = State.STR
            '7'.code -> saveCursor()
            '8'.code -> restoreCursor()
            'D'.code -> lineFeed()
            'E'.code -> {
                cursorCol = 0
                lineFeed()
            }
            'M'.code -> reverseIndex()
            'c'.code -> reset()
            '('.code, ')'.code -> state = State.CHARSET
            '#'.code -> state = State.ESC_HASH
            else -> if (code in 0x20..0x2F) state = State.ESC_INT
        }
    }

    private fun startParams() {
        params.fill(0)
        paramCount = 1
        privateMarker = 0
        intermediate = false
    }

    private fun csi(code: Int) {
        when {
            code in 0x30..0x39 -> {
                val slot = paramCount - 1
                params[slot] = (params[slot] * 10 + (code - 0x30)).coerceAtMost(9999)
            }
            code == ';'.code || code == ':'.code -> if (paramCount < MAX_PARAMS) {
                paramCount++
            }
            code in 0x3A..0x3F -> privateMarker = code
            code in 0x20..0x2F -> intermediate = true
            code in 0x40..0x7E -> {
                state = State.GROUND
                if (!intermediate) dispatchCsi(code)
            }
            else -> state = State.GROUND
        }
    }

    /** 参数值：缺省或 0 取 [default]。 */
    private fun param(index: Int, default: Int): Int =
        if (index < paramCount && params[index] > 0) params[index] else default

    /** 原始参数值（缺省为 0）：用于模式类参数（0 本身是合法取值）。 */
    private fun rawParam(index: Int): Int = if (index < paramCount) params[index] else 0

    private fun dispatchCsi(code: Int) {
        if (privateMarker == '?'.code) {
            privateMode(code)
            return
        }
        if (privateMarker != 0) return
        when (code.toChar()) {
            'A' -> moveCursor(-param(0, 1), 0)
            'B', 'e' -> moveCursor(param(0, 1), 0)
            'C', 'a' -> moveCursor(0, param(0, 1))
            'D' -> moveCursor(0, -param(0, 1))
            'E' -> {
                cursorRow = (cursorRow + param(0, 1)).coerceIn(0, rows - 1)
                cursorCol = 0
                pendingWrap = false
            }
            'F' -> {
                cursorRow = (cursorRow - param(0, 1)).coerceIn(0, rows - 1)
                cursorCol = 0
                pendingWrap = false
            }
            'G', '`' -> setCursor(cursorRow, param(0, 1) - 1)
            'H', 'f' -> setCursor(param(0, 1) - 1, param(1, 1) - 1)
            'I' -> repeat(param(0, 1)) { tabForward() }
            'J' -> eraseInDisplay(rawParam(0))
            'K' -> eraseInLine(rawParam(0))
            'L' -> insertLines(param(0, 1))
            'M' -> deleteLines(param(0, 1))
            'P' -> deleteChars(param(0, 1))
            'S' -> scrollUp(param(0, 1))
            'T' -> scrollDown(param(0, 1))
            'X' -> eraseChars(param(0, 1))
            '@' -> insertChars(param(0, 1))
            'd' -> setCursor(param(0, 1) - 1, cursorCol)
            'h' -> if (rawParam(0) == 4) insertMode = true
            'l' -> if (rawParam(0) == 4) insertMode = false
            'm' -> selectGraphicRendition()
            'r' -> setScrollRegion(param(0, 1) - 1, param(1, rows) - 1)
            's' -> saveCursor()
            'u' -> restoreCursor()
            else -> Unit
        }
    }

    private fun privateMode(code: Int) {
        val set = code == 'h'.code
        if (!set && code != 'l'.code) return
        for (index in 0 until paramCount) {
            when (params[index]) {
                1 -> applicationCursorKeys = set
                4 -> insertMode = set
                7 -> autoWrap = set
                25 -> cursorVisible = set
                47, 1047, 1049 -> toggleAlternateScreen(set)
                2004 -> bracketedPaste = set
                else -> Unit
            }
        }
    }

    private fun toggleAlternateScreen(set: Boolean) {
        if (set && !alternateScreen) {
            saveCursor()
            savedScreen = screen
            screen = ArrayList()
            repeat(rows) { screen.add(blankLine()) }
            alternateScreen = true
        } else if (!set && alternateScreen) {
            screen = savedScreen ?: ArrayList<Line>().also { fresh -> repeat(rows) { fresh.add(blankLine()) } }
            savedScreen = null
            alternateScreen = false
            restoreCursor()
        }
    }

    private fun finishOsc() {
        val text = oscBuilder.toString()
        val separator = text.indexOf(';')
        if (separator <= 0) return
        val code = text.substring(0, separator).toIntOrNull()
        if (code == 0 || code == 2) title = text.substring(separator + 1).take(MAX_TITLE_CHARS)
    }

    private fun fillScreenWithE() {
        screen.forEach { line ->
            line.codes.fill('E'.code)
            line.fg.fill(DEFAULT_FG)
            line.bg.fill(DEFAULT_BG)
            line.attrs.fill(0)
        }
    }

    private fun blankLine(width: Int = cols): Line = Line(width).also { it.clear(currentBg) }

    private fun setCursor(row: Int, col: Int) {
        cursorRow = row.coerceIn(0, rows - 1)
        cursorCol = col.coerceIn(0, cols - 1)
        pendingWrap = false
    }

    private fun moveCursor(rowDelta: Int, colDelta: Int) {
        cursorRow = (cursorRow + rowDelta).coerceIn(0, rows - 1)
        cursorCol = (cursorCol + colDelta).coerceIn(0, cols - 1)
        pendingWrap = false
    }

    private fun saveCursor() {
        savedRow = cursorRow
        savedCol = cursorCol
        savedFg = currentFg
        savedBg = currentBg
        savedAttrs = currentAttrs
    }

    private fun restoreCursor() {
        cursorRow = savedRow.coerceIn(0, rows - 1)
        cursorCol = savedCol.coerceIn(0, cols - 1)
        currentFg = savedFg
        currentBg = savedBg
        currentAttrs = savedAttrs
        pendingWrap = false
    }

    private fun lineFeed() {
        if (cursorRow == scrollBottom) {
            scrollUp(1)
        } else if (cursorRow < rows - 1) {
            cursorRow++
        }
        pendingWrap = false
    }

    private fun reverseIndex() {
        if (cursorRow == scrollTop) {
            scrollDown(1)
        } else if (cursorRow > 0) {
            cursorRow--
        }
        pendingWrap = false
    }

    private fun tabForward() {
        val next = (cursorCol / TAB_WIDTH + 1) * TAB_WIDTH
        cursorCol = if (next >= cols) cols - 1 else next
        pendingWrap = false
    }

    private fun selectGraphicRendition() {
        var index = 0
        while (index < paramCount) {
            val p = params[index]
            when {
                p == 0 -> {
                    currentFg = DEFAULT_FG
                    currentBg = DEFAULT_BG
                    currentAttrs = 0
                }
                p == 1 -> currentAttrs = currentAttrs or ATTR_BOLD
                p == 2 -> currentAttrs = currentAttrs or ATTR_DIM
                p == 3 -> currentAttrs = currentAttrs or ATTR_ITALIC
                p == 4 -> currentAttrs = currentAttrs or ATTR_UNDERLINE
                p == 7 -> currentAttrs = currentAttrs or ATTR_INVERSE
                p == 22 -> currentAttrs = currentAttrs and (ATTR_BOLD or ATTR_DIM).inv()
                p == 23 -> currentAttrs = currentAttrs and ATTR_ITALIC.inv()
                p == 24 -> currentAttrs = currentAttrs and ATTR_UNDERLINE.inv()
                p == 27 -> currentAttrs = currentAttrs and ATTR_INVERSE.inv()
                p in 30..37 -> currentFg = p - 30
                p == 38 -> index += consumeExtendedColor(index, foreground = true)
                p == 39 -> currentFg = DEFAULT_FG
                p in 40..47 -> currentBg = p - 40
                p == 48 -> index += consumeExtendedColor(index, foreground = false)
                p == 49 -> currentBg = DEFAULT_BG
                p in 90..97 -> currentFg = p - 90 + 8
                p in 100..107 -> currentBg = p - 100 + 8
                else -> Unit
            }
            index++
        }
    }

    /** 38/48 扩展颜色：`5;n`（索引）或 `2;r;g;b`（真彩色）。返回额外消费的参数个数。 */
    private fun consumeExtendedColor(index: Int, foreground: Boolean): Int {
        val mode = rawParam(index + 1)
        val value: Int = when (mode) {
            5 -> rawParam(index + 2).coerceIn(0, 255)
            2 -> {
                val r = rawParam(index + 2).coerceIn(0, 255)
                val g = rawParam(index + 3).coerceIn(0, 255)
                val b = rawParam(index + 4).coerceIn(0, 255)
                TRUE_COLOR_FLAG or (r shl 16) or (g shl 8) or b
            }
            else -> return 0
        }
        if (foreground) currentFg = value else currentBg = value
        return if (mode == 5) 2 else 4
    }

    private fun putChar(code: Int) {
        if (isZeroWidth(code)) return
        val wide = isWide(code)
        if (pendingWrap) {
            pendingWrap = false
            if (autoWrap) {
                cursorCol = 0
                lineFeed()
            } else {
                cursorCol = cols - 1
            }
        }
        if (wide && cursorCol == cols - 1) {
            if (!autoWrap) {
                clearCell(cursorRow, cursorCol)
                return
            }
            cursorCol = 0
            lineFeed()
        }
        val line = screen[cursorRow]
        val width = if (wide) 2 else 1
        if (insertMode) shiftRight(line, cursorCol, width)
        clearCell(cursorRow, cursorCol)
        if (wide) clearCell(cursorRow, cursorCol + 1)
        for (offset in 0 until width) {
            val column = cursorCol + offset
            if (column >= cols) break
            line.codes[column] = if (offset == 0) code else WIDE_CONTINUATION
            line.fg[column] = currentFg
            line.bg[column] = currentBg
            line.attrs[column] = currentAttrs
        }
        cursorCol += width
        if (cursorCol >= cols) {
            cursorCol = cols - 1
            pendingWrap = true
        }
    }

    private fun shiftRight(line: Line, from: Int, count: Int) {
        if (from < 0 || from >= cols || count <= 0) return
        val moved = cols - from - count
        if (moved > 0) {
            System.arraycopy(line.codes, from, line.codes, from + count, moved)
            System.arraycopy(line.fg, from, line.fg, from + count, moved)
            System.arraycopy(line.bg, from, line.bg, from + count, moved)
            System.arraycopy(line.attrs, from, line.attrs, from + count, moved)
        }
        for (column in from until minOf(cols, from + count)) blankCell(line, column)
    }

    /** 清除一个格子；若它落在宽字符上，把整个宽字符一起清掉。 */
    private fun clearCell(row: Int, col: Int) {
        if (row !in 0 until rows || col !in 0 until cols) return
        val line = screen[row]
        when {
            line.codes[col] == WIDE_CONTINUATION && col > 0 -> blankCell(line, col - 1)
            col + 1 < cols && line.codes[col + 1] == WIDE_CONTINUATION -> blankCell(line, col + 1)
        }
        blankCell(line, col)
    }

    private fun blankCell(line: Line, col: Int) {
        line.codes[col] = SPACE
        line.fg[col] = DEFAULT_FG
        line.bg[col] = currentBg
        line.attrs[col] = 0
    }

    private fun eraseInLine(mode: Int) {
        val line = screen[cursorRow]
        when (mode) {
            0 -> for (column in cursorCol until cols) clearCell(cursorRow, column)
            1 -> for (column in 0..cursorCol) clearCell(cursorRow, column)
            2 -> line.clear(currentBg)
        }
        pendingWrap = false
    }

    private fun eraseInDisplay(mode: Int) {
        when (mode) {
            0 -> {
                for (column in cursorCol until cols) clearCell(cursorRow, column)
                for (row in cursorRow + 1 until rows) screen[row].clear(currentBg)
            }
            1 -> {
                for (row in 0 until cursorRow) screen[row].clear(currentBg)
                for (column in 0..cursorCol) clearCell(cursorRow, column)
            }
            2, 3 -> {
                for (row in 0 until rows) screen[row].clear(currentBg)
                if (mode == 3) scrollback.clear()
            }
        }
        pendingWrap = false
    }

    private fun insertLines(count: Int) {
        if (cursorRow !in scrollTop..scrollBottom) return
        repeat(minOf(count, scrollBottom - cursorRow + 1)) {
            screen.removeAt(scrollBottom)
            screen.add(cursorRow, blankLine())
        }
        pendingWrap = false
    }

    private fun deleteLines(count: Int) {
        if (cursorRow !in scrollTop..scrollBottom) return
        repeat(minOf(count, scrollBottom - cursorRow + 1)) {
            screen.removeAt(cursorRow)
            screen.add(scrollBottom, blankLine())
        }
        pendingWrap = false
    }

    private fun deleteChars(count: Int) {
        val line = screen[cursorRow]
        val moved = cols - cursorCol - count
        if (moved > 0) {
            System.arraycopy(line.codes, cursorCol + count, line.codes, cursorCol, moved)
            System.arraycopy(line.fg, cursorCol + count, line.fg, cursorCol, moved)
            System.arraycopy(line.bg, cursorCol + count, line.bg, cursorCol, moved)
            System.arraycopy(line.attrs, cursorCol + count, line.attrs, cursorCol, moved)
        }
        for (column in maxOf(cursorCol, cols - count) until cols) blankCell(line, column)
        pendingWrap = false
    }

    private fun insertChars(count: Int) {
        shiftRight(screen[cursorRow], cursorCol, minOf(count, cols - cursorCol))
        pendingWrap = false
    }

    private fun eraseChars(count: Int) {
        val end = minOf(cols, cursorCol + count)
        for (column in cursorCol until end) clearCell(cursorRow, column)
    }

    private fun setScrollRegion(top: Int, bottom: Int) {
        if (rows < 2) return
        val boundedTop = top.coerceIn(0, rows - 2)
        val boundedBottom = bottom.coerceIn(boundedTop + 1, rows - 1)
        scrollTop = boundedTop
        scrollBottom = boundedBottom
        setCursor(0, 0)
    }

    private fun scrollUp(count: Int) {
        repeat(minOf(count, scrollBottom - scrollTop + 1)) {
            val top = screen.removeAt(scrollTop)
            if (scrollTop == 0 && !alternateScreen) pushScrollback(top)
            screen.add(scrollBottom, blankLine())
        }
    }

    private fun scrollDown(count: Int) {
        repeat(minOf(count, scrollBottom - scrollTop + 1)) {
            screen.removeAt(scrollBottom)
            screen.add(scrollTop, blankLine())
        }
    }

    private fun pushScrollback(line: Line) {
        if (maxScrollback <= 0) return
        while (scrollback.size >= maxScrollback) scrollback.removeFirst()
        scrollback.addLast(line)
    }

    companion object {
        const val DEFAULT_COLS = 80
        const val DEFAULT_ROWS = 24
        const val DEFAULT_SCROLLBACK = 500

        /** 默认前景 / 背景（由界面按主题取色）。 */
        const val DEFAULT_FG = -1
        const val DEFAULT_BG = -1

        /** 真彩色标记：`TRUE_COLOR_FLAG or 0xRRGGBB`。 */
        const val TRUE_COLOR_FLAG = 1 shl 24

        const val ATTR_BOLD = 1
        const val ATTR_UNDERLINE = 2
        const val ATTR_INVERSE = 4
        const val ATTR_ITALIC = 8
        const val ATTR_DIM = 16

        /** 宽字符的续格（界面跳过不绘制）。 */
        const val WIDE_CONTINUATION = -2

        /** 空白格的码点。 */
        const val SPACE = ' '.code

        private const val ESC = 0x1B
        private const val BEL = 0x07
        private const val LF = 0x0A
        private const val VT = 0x0B
        private const val FF = 0x0C
        private const val CR = 0x0D
        private const val BS = 0x08
        private const val TAB = 0x09
        private const val MAX_PARAMS = 32
        private const val MAX_OSC_CHARS = 1024
        private const val MAX_TITLE_CHARS = 120
        private const val TAB_WIDTH = 8

        /**
         * 256 色调色板 → 0xRRGGBB。0..15 取一组对深色终端友好的 ANSI 配色，
         * 16..231 为标准 6×6×6 色 cube，232..255 为 24 级灰度。
         */
        fun paletteColor(index: Int): Int {
            val i = index.coerceIn(0, 255)
            if (i < 16) return BASIC_PALETTE[i]
            if (i < 232) {
                val n = i - 16
                val r = CUBE_LEVELS[n / 36]
                val g = CUBE_LEVELS[(n / 6) % 6]
                val b = CUBE_LEVELS[n % 6]
                return (r shl 16) or (g shl 8) or b
            }
            val gray = 8 + (i - 232) * 10
            return (gray shl 16) or (gray shl 8) or gray
        }

        private val CUBE_LEVELS = intArrayOf(0, 0x5F, 0x87, 0xAF, 0xD7, 0xFF)
        private val BASIC_PALETTE = intArrayOf(
            0x1B1B1B, 0xCD0000, 0x00CD00, 0xCDCD00,
            0x0000EE, 0xCD00CD, 0x00CDCD, 0xE5E5E5,
            0x7F7F7F, 0xFF0000, 0x00FF00, 0xFFFF00,
            0x5C5CFF, 0xFF00FF, 0x00FFFF, 0xFFFFFF,
        )

        /** 东亚宽字符 / 全角字符（占两格）。 */
        fun isWide(code: Int): Boolean = when (code) {
            in 0x1100..0x115F, in 0x2E80..0x303E, in 0x3041..0x33FF, in 0x3400..0x4DBF,
            in 0x4E00..0x9FFF, in 0xA000..0xA4CF, in 0xAC00..0xD7A3, in 0xF900..0xFAFF,
            in 0xFE30..0xFE4F, in 0xFF00..0xFF60, in 0xFFE0..0xFFE6, in 0x1F300..0x1F64F,
            in 0x1F900..0x1F9FF, in 0x20000..0x2FFFD, in 0x30000..0x3FFFD -> true
            else -> false
        }

        /** 零宽字符（组合符号 / 变体选择符 / 零宽空格）：不占格。 */
        fun isZeroWidth(code: Int): Boolean = when (code) {
            in 0x0300..0x036F, in 0x200B..0x200F, in 0xFE00..0xFE0F, in 0xFE20..0xFE2F, 0x00AD -> true
            else -> false
        }
    }
}
