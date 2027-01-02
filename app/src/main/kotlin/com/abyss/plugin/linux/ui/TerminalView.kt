package com.abyss.plugin.linux.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.HapticFeedbackConstants
import android.content.Intent
import android.net.Uri
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.OverScroller
import android.widget.ArrayAdapter
import android.widget.ListPopupWindow
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.abyss.plugin.linux.session.TerminalEmulator
import com.abyss.plugin.linux.session.TerminalLinks
import com.abyss.plugin.linux.session.TerminalInput
import kotlin.math.ceil
import kotlin.math.max

/** 终端视图需要的全部宿主能力（面板控制器与主壳各实现一份）。 */
interface TerminalViewHost {
    val emulator: TerminalEmulator

    /** 网格内容变化时在主线程回调；宿主负责按帧合并（输出再快也最多每帧一次）。 */
    fun addTerminalListener(listener: () -> Unit)
    fun removeTerminalListener(listener: () -> Unit)

    /** 视图量出实际行列数后同步网格与 PTY 尺寸。 */
    fun resizeTerminal(cols: Int, rows: Int)

    /** 软键盘上屏的文本。 */
    fun sendText(text: String)

    /** 按键序列（转义序列或控制字符）。 */
    fun sendKey(sequence: String)
    fun paste(text: String)

    val splashPlaying: Boolean
    fun skipSplash()

    /** 双指缩放：累计比例超过一档时回调。 */
    fun onFontScale(factor: Float)

    /** 长按复制了某一行。 */
    fun onLineCopied(text: String)
}

/**
 * 原生自绘终端视图（纯 Android View，不经 Compose 文本框）。
 *
 * 为什么不是「透明文本框 + 哨兵字符」：那套做法每个按键都要经 Compose 文本编辑与输入法
 * 对账，退格要靠延迟猜测，连按会丢、长按只删一个，中文输入法上屏也不稳。成熟安卓终端
 * （Termux）的做法是视图自己实现输入连接：输入法把文本直接提交给视图、按键直接分发，
 * 中间没有可编辑文本可以对账。这里采用同样的结构：
 *
 *  - 输入：[onCreateInputConnection] 以 `TYPE_NULL` 声明「不组词、不纠错、不预测」，
 *    提交的文本与删除事件直接转给宿主；实体键盘在 [onKeyDown] 里映射为终端序列。
 *  - 绘制：Paint 按格绘制。ASCII 连续同样式合并成一段（等宽字体每格一个字符），
 *    宽字符与非 ASCII 字符逐个按列定位 —— 回退字体的字宽和等宽格子不一致也不会错位。
 *  - 滚动：手指拖动查看回滚，松手带惯性（OverScroller）；程序开启鼠标上报时手势改为
 *    发送滚轮事件，在备用屏幕里（如 less）改为发送上下方向键。
 *  - 刷新：由宿主的变更回调触发 invalidate，宿主按帧合并，输出再快也不卡界面线程。
 */
class TerminalView(context: Context) : View(context) {

    private var host: TerminalViewHost? = null

    private val regular: Typeface = Typeface.MONOSPACE
    private val bold: Typeface = Typeface.create(regular, Typeface.BOLD)
    private val italic: Typeface = Typeface.create(regular, Typeface.ITALIC)
    private val boldItalic: Typeface = Typeface.create(regular, Typeface.BOLD_ITALIC)

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val backPaint = Paint()
    private val cursorPaint = Paint()
    private val run = StringBuilder()

    private var defaultFg: Int = 0xFFE6E6E6.toInt()
    private var defaultBg: Int = 0xFF101318.toInt()

    /** ANSI 16 色的覆盖表（HUD 主题用）；为空时用终端调色板。 */
    private var basicColors: IntArray? = null

    private var textSizeSp: Float = DEFAULT_TEXT_SIZE_SP
    private var cellWidth = 1f
    private var cellHeight = 1f
    private var fontAscent = 0f

    /** 距底部的行数：0 = 贴着最新输出，负数 = 向上翻的历史行数（可为小数，平滑滚动）。 */
    private var topRow = 0f
    private var scrollRemainder = 0f
    private val scroller = OverScroller(context)
    private var cols = 0
    private var rows = 0

    private var cursorBlinkOn = true
    private val blinkRunnable = object : Runnable {
        override fun run() {
            cursorBlinkOn = !cursorBlinkOn
            invalidate()
            postDelayed(this, CURSOR_BLINK_MS)
        }
    }

    /** 附加按键栏的 Ctrl / Alt 锁存：作用于下一次输入的字符。 */
    private var ctrlLatched = false
    private var altLatched = false

    private val changeListener: () -> Unit = { onScreenChanged() }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val target = host ?: return true
            if (target.splashPlaying) {
                target.skipSplash()
            } else if (keyboardEnabled) {
                showSoftKeyboard()
            }
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            val target = host ?: return true
            scroller.abortAnimation()
            val emulator = target.emulator
            val mouseMode = synchronized(emulator) { emulator.mouseTrackingMode }
            val alternate = synchronized(emulator) { emulator.alternateScreen }
            if (mouseMode != 0) {
                // 程序接管了鼠标：手势变成滚轮事件，坐标取手指当前位置
                scrollRemainder += distanceY
                while (scrollRemainder >= cellHeight) {
                    scrollRemainder -= cellHeight
                    target.sendKey(mouseWheel(emulator, down = true, e2))
                }
                while (scrollRemainder <= -cellHeight) {
                    scrollRemainder += cellHeight
                    target.sendKey(mouseWheel(emulator, down = false, e2))
                }
                return true
            }
            if (alternate) {
                // 备用屏幕（less / man 等）：没有回滚历史，用上下方向键代替滚动
                scrollRemainder += distanceY
                while (scrollRemainder >= cellHeight) {
                    scrollRemainder -= cellHeight
                    target.sendKey(TerminalInput.arrowKey('B'))
                }
                while (scrollRemainder <= -cellHeight) {
                    scrollRemainder += cellHeight
                    target.sendKey(TerminalInput.arrowKey('A'))
                }
                return true
            }
            scrollRemainder += distanceY
            while (scrollRemainder >= cellHeight) {
                scrollRemainder -= cellHeight
                topRow -= 1f
            }
            while (scrollRemainder <= -cellHeight) {
                scrollRemainder += cellHeight
                topRow += 1f
            }
            clampScroll()
            awakenScrollBars()
            invalidate()
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            val target = host ?: return false
            val emulator = target.emulator
            val scrollable = synchronized(emulator) { emulator.mouseTrackingMode == 0 && !emulator.alternateScreen && emulator.scrollbackSize() > 0 }
            if (!scrollable) return false
            val minY = -(maxScrollbackRows() * cellHeight).toInt()
            scroller.fling(0, (topRow * cellHeight).toInt(), 0, (-velocityY * FLING_SCALE).toInt(), 0, 0, minY, 0)
            postInvalidateOnAnimation()
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            val target = host ?: return
            val row = (e.y / cellHeight).toInt()
            val text = lineTextAt(row)
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            // 长按在网址上（或一条只有一个网址的逻辑行上）：打开 / 复制链接；其余位置弹通用菜单
            val link = linkAt(row, (e.x / cellWidth).toInt())
            if (link != null) showLinkMenu(link, text, e.x, e.y) else showContextMenu(text, e.x, e.y)
        }
    })

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val target = host ?: return false
            fontScale *= detector.scaleFactor
            if (fontScale > ZOOM_STEP || fontScale < 1f / ZOOM_STEP) {
                target.onFontScale(fontScale)
                fontScale = 1f
            }
            return true
        }
    })
    private var fontScale = 1f

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        setWillNotDraw(false)
        isVerticalScrollBarEnabled = true
        scrollBarStyle = SCROLLBARS_INSIDE_OVERLAY
        updateFont()
    }

    // ── 宿主 ───────────────────────────────────────────────────────────

    fun bind(target: TerminalViewHost, foreground: Int, background: Int, sizeSp: Float) {
        if (host !== target) {
            unbind()
            host = target
            target.addTerminalListener(changeListener)
            topRow = 0f
            lastCols = -1
            lastRows = -1
        }
        defaultFg = foreground
        defaultBg = background
        if (sizeSp != textSizeSp) {
            textSizeSp = sizeSp
            updateFont()
            lastCols = -1
        }
        requestLayout()
        invalidate()
    }

    /** 覆盖 ANSI 16 色（主题取色）；传空恢复终端调色板。 */
    fun setBasicColors(colors: IntArray?) {
        basicColors = colors?.takeIf { it.size >= 16 }
        invalidate()
    }

    /** 是否响应点按弹出软键盘（单命令模式关闭：命令从输入框发出）。 */
    fun setKeyboardEnabled(enabled: Boolean) {
        keyboardEnabled = enabled
    }

    private var keyboardEnabled = true

    fun unbind() {
        host?.removeTerminalListener(changeListener)
        host = null
        stopBlink()
    }

    private fun onScreenChanged() {
        // 回看历史时保持位置；贴着底部时继续贴底。翻过的历史行数不得超过现有回滚行数。
        clampScroll()
        cursorBlinkOn = true
        invalidate()
    }

    // ── 字体与尺寸 ─────────────────────────────────────────────────────

    private fun updateFont() {
        textPaint.typeface = regular
        textPaint.textSize = textSizeSp * resources.displayMetrics.scaledDensity
        cellWidth = ceil(textPaint.measureText("W"))
        fontAscent = ceil(textPaint.ascent()).toFloat()
        cellHeight = ceil(textPaint.descent()) - fontAscent
    }

    private var lastCols = -1
    private var lastRows = -1

    /** 按视图尺寸算出行列数并同步宿主（视图刚绑定 / 旋转 / 改字号后都会走到这里）。 */
    private fun applySize() {
        val target = host ?: return
        if (width <= 0 || height <= 0 || cellWidth <= 0f || cellHeight <= 0f) return
        val newCols = (width / cellWidth).toInt().coerceAtLeast(MIN_COLS)
        val newRows = (height / cellHeight).toInt().coerceAtLeast(MIN_ROWS)
        if (newCols == lastCols && newRows == lastRows) return
        lastCols = newCols
        lastRows = newRows
        cols = newCols
        rows = newRows
        synchronized(target.emulator) {
            target.emulator.cellWidthPx = cellWidth.toInt()
            target.emulator.cellHeightPx = cellHeight.toInt()
        }
        target.resizeTerminal(cols, rows)
        topRow = 0f
    }

    // ── 绘制 ───────────────────────────────────────────────────────────

    override fun onDraw(canvas: Canvas) {
        val target = host ?: return
        applySize()
        val emulator = target.emulator
        synchronized(emulator) {
            canvas.drawColor(defaultBg)
            val viewRows = (height / cellHeight).toInt()
            if (viewRows <= 0) return
            val history = emulator.scrollbackLines()
            val screen = emulator.screenLines()
            val total = history.size + screen.size
            val firstFloat = (total - viewRows + topRow).coerceIn(0f, max(total - viewRows, 0).toFloat())
            val first = firstFloat.toInt()
            val shift = (firstFloat - first) * cellHeight
            var y = shift
            val last = minOf(total, first + viewRows + 1)
            for (index in first until last) {
                val line = if (index < history.size) history[index] else screen[index - history.size]
                drawLine(canvas, line, y)
                y += cellHeight
            }
            val cursorRow = emulator.cursorRow + history.size
            val focused = hasFocus()
            if (emulator.cursorVisible && cursorRow in first until last && (!focused || cursorBlinkOn)) {
                val top = (cursorRow - first) * cellHeight + shift
                cursorPaint.color = defaultFg
                cursorPaint.alpha = if (focused) 110 else 60
                val left = emulator.cursorCol * cellWidth
                canvas.drawRect(left, top, left + cellWidth, top + cellHeight, cursorPaint)
            }
        }
    }

    private fun colorOf(value: Int, foreground: Boolean): Int = when {
        value == TerminalEmulator.DEFAULT_FG || value == TerminalEmulator.DEFAULT_BG -> if (foreground) defaultFg else defaultBg
        value and TerminalEmulator.TRUE_COLOR_FLAG != 0 -> (0xFF000000L or (value and 0xFFFFFF).toLong()).toInt()
        value < 16 && basicColors != null -> basicColors!![value]
        else -> (0xFF000000L or TerminalEmulator.paletteColor(value).toLong()).toInt()
    }

    private fun drawLine(canvas: Canvas, line: TerminalEmulator.Line, y: Float) {
        val codes = line.codes
        val fg = line.fg
        val bg = line.bg
        val attrs = line.attrs
        val count = minOf(codes.size, cols)
        val baseline = y - fontAscent
        var runStart = -1
        var runColor = 0
        // 背景段（含反色的格子）
        for (col in 0 until count) {
            val inverse = attrs[col] and TerminalEmulator.ATTR_INVERSE != 0
            val color = if (inverse) colorOf(fg[col], true) else colorOf(bg[col], false)
            if (color != defaultBg) {
                if (runStart < 0) {
                    runStart = col
                    runColor = color
                } else if (color != runColor) {
                    backPaint.color = runColor
                    canvas.drawRect(runStart * cellWidth, y, col * cellWidth, y + cellHeight, backPaint)
                    runStart = col
                    runColor = color
                }
            } else if (runStart >= 0) {
                backPaint.color = runColor
                canvas.drawRect(runStart * cellWidth, y, col * cellWidth, y + cellHeight, backPaint)
                runStart = -1
            }
        }
        if (runStart >= 0) {
            backPaint.color = runColor
            canvas.drawRect(runStart * cellWidth, y, count * cellWidth, y + cellHeight, backPaint)
        }
        // 文字段
        var col = 0
        while (col < count) {
            val code = codes[col]
            if (code == TerminalEmulator.WIDE_CONTINUATION) {
                col++
                continue
            }
            if (code == TerminalEmulator.SPACE || attrs[col] and TerminalEmulator.ATTR_INVISIBLE != 0) {
                col++
                continue
            }
            val style = attrs[col]
            val color = if (style and TerminalEmulator.ATTR_INVERSE != 0) colorOf(bg[col], false) else colorOf(fg[col], true)
            val wide = col + 1 < count && codes[col + 1] == TerminalEmulator.WIDE_CONTINUATION
            if (wide || code > 0x7F) {
                // 宽字符 / 非 ASCII：单独绘制并按列定位，不依赖回退字体的字宽
                applyStyle(color, style)
                canvas.drawText(Character.toString(code), col * cellWidth, baseline, textPaint)
                col += if (wide) 2 else 1
                continue
            }
            val start = col
            run.setLength(0)
            run.append(code.toChar())
            col++
            while (col < count) {
                val next = codes[col]
                if (next == TerminalEmulator.WIDE_CONTINUATION || next > 0x7F || next == TerminalEmulator.SPACE) break
                if (fg[col] != fg[start] || bg[col] != bg[start] || attrs[col] != style) break
                run.append(next.toChar())
                col++
            }
            applyStyle(color, style)
            canvas.drawText(run, 0, run.length, start * cellWidth, baseline, textPaint)
        }
    }

    private fun applyStyle(color: Int, style: Int) {
        textPaint.typeface = when {
            style and TerminalEmulator.ATTR_BOLD != 0 && style and TerminalEmulator.ATTR_ITALIC != 0 -> boldItalic
            style and TerminalEmulator.ATTR_BOLD != 0 -> bold
            style and TerminalEmulator.ATTR_ITALIC != 0 -> italic
            else -> regular
        }
        textPaint.isUnderlineText = style and TerminalEmulator.ATTR_UNDERLINE != 0
        textPaint.isStrikeThruText = style and TerminalEmulator.ATTR_STRIKE != 0
        textPaint.color = color
        textPaint.alpha = if (style and TerminalEmulator.ATTR_DIM != 0) 150 else 255
    }

    // ── 滚动 ───────────────────────────────────────────────────────────

    private fun maxScrollbackRows(): Int = host?.emulator?.scrollbackSize() ?: 0

    private fun clampScroll() {
        val limit = -maxScrollbackRows().toFloat()
        if (topRow < limit) topRow = limit
        if (topRow > 0f) topRow = 0f
    }

    /** 回到底部（最新输出）。 */
    fun scrollToBottom() {
        scroller.abortAnimation()
        topRow = 0f
        invalidate()
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            topRow = scroller.currY / cellHeight
            clampScroll()
            awakenScrollBars()
            postInvalidateOnAnimation()
        }
    }

    override fun computeVerticalScrollRange(): Int = (host?.emulator?.let { synchronized(it) { it.scrollbackSize() + it.rows } } ?: 0).coerceAtLeast(1)

    override fun computeVerticalScrollExtent(): Int = rows.coerceAtLeast(1)

    override fun computeVerticalScrollOffset(): Int {
        val target = host ?: return 0
        val total = synchronized(target.emulator) { target.emulator.scrollbackSize() + target.emulator.rows }
        return (total - rows + topRow).toInt().coerceAtLeast(0)
    }

    private fun lineTextAt(visibleRow: Int): String {
        val target = host ?: return ""
        val emulator = target.emulator
        synchronized(emulator) {
            val history = emulator.scrollbackLines()
            val screen = emulator.screenLines()
            val total = history.size + screen.size
            val first = (total - rows + topRow).toInt().coerceIn(0, max(total - rows, 0))
            val index = first + visibleRow
            val line = when {
                index < 0 || index >= total -> null
                index < history.size -> history[index]
                else -> screen[index - history.size]
            } ?: return ""
            val builder = StringBuilder()
            for (col in line.codes.indices) {
                val code = line.codes[col]
                if (code == TerminalEmulator.WIDE_CONTINUATION) continue
                if (code == TerminalEmulator.SPACE) builder.append(' ') else builder.appendCodePoint(code)
            }
            return builder.toString().trimEnd()
        }
    }

    /** 触点所在逻辑行里的网址（跨自动换行的行也能定位）；没有 → null。 */
    private fun linkAt(visibleRow: Int, col: Int): String? {
        val target = host ?: return null
        val emulator = target.emulator
        synchronized(emulator) {
            val history = emulator.scrollbackLines()
            val screen = emulator.screenLines()
            val total = history.size + screen.size
            val first = (total - rows + topRow).toInt().coerceIn(0, max(total - rows, 0))
            val width = emulator.cols
            val cells = ArrayList<List<String>>(rows)
            for (visible in 0 until rows) {
                val index = first + visible
                val line = when {
                    index < 0 || index >= total -> null
                    index < history.size -> history[index]
                    else -> screen[index - history.size]
                }
                val rowCells = ArrayList<String>(width)
                if (line == null) {
                    repeat(width) { rowCells.add(" ") }
                } else {
                    for (c in 0 until width) {
                        val code = line.codes[c]
                        rowCells.add(
                            when (code) {
                                TerminalEmulator.WIDE_CONTINUATION -> ""
                                TerminalEmulator.SPACE -> " "
                                else -> String(Character.toChars(code))
                            },
                        )
                    }
                }
                cells.add(rowCells)
            }
            return TerminalLinks.findIn(cells, visibleRow, col)?.url
        }
    }

    /** 网址操作菜单：在触点旁弹出，打开 / 复制链接 / 复制整行。 */
    private fun showLinkMenu(url: String, lineText: String, x: Float, y: Float) {
        val target = host ?: return
        val items = arrayOf("打开链接", "复制链接", "复制整行")
        val popup = ListPopupWindow(context)
        popup.anchorView = this@TerminalView
        popup.setAdapter(ArrayAdapter(context, android.R.layout.simple_list_item_1, items))
        popup.isModal = true
        // 弹窗锚定在本视图上，偏移量即触点位置
        popup.setHorizontalOffset(x.toInt())
        popup.setVerticalOffset(y.toInt())
        popup.setOnItemClickListener { _, _, position, _ ->
            popup.dismiss()
            when (position) {
                0 -> runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                1 -> target.onLineCopied(url)
                else -> target.onLineCopied(lineText)
            }
        }
        runCatching { popup.show() }
    }

    /**
     * 长按菜单（与成熟终端应用一致）：复制整行 / 粘贴 / 复制当前屏幕。
     * 剪贴板为空、屏幕为空时用 Toast 说明，不做无声的失败。
     */
    private fun showContextMenu(lineText: String, x: Float, y: Float) {
        val target = host ?: return
        val hasLine = lineText.isNotBlank()
        val items = (if (hasLine) listOf(MENU_COPY_LINE) else emptyList()) + listOf(MENU_PASTE, MENU_COPY_SCREEN)
        val popup = ListPopupWindow(context)
        popup.anchorView = this@TerminalView
        popup.setAdapter(ArrayAdapter(context, android.R.layout.simple_list_item_1, items))
        popup.isModal = true
        popup.setHorizontalOffset(x.toInt())
        popup.setVerticalOffset(y.toInt())
        popup.setOnItemClickListener { _, _, position, _ ->
            popup.dismiss()
            when (items[position]) {
                MENU_COPY_LINE -> target.onLineCopied(lineText)
                MENU_PASTE -> {
                    val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip
                    val text = clip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                    if (text.isEmpty()) {
                        Toast.makeText(context, "剪贴板是空的", Toast.LENGTH_SHORT).show()
                    } else {
                        target.paste(text)
                    }
                }
                else -> {
                    val text = synchronized(target.emulator) {
                        target.emulator.screenLines().joinToString("\n") { it.plainText() }
                    }
                    if (text.isBlank()) {
                        Toast.makeText(context, "屏幕上没有可复制的内容", Toast.LENGTH_SHORT).show()
                    } else {
                        context.getSystemService(ClipboardManager::class.java)
                            ?.setPrimaryClip(ClipData.newPlainText("terminal", text))
                    }
                }
            }
        }
        runCatching { popup.show() }
    }

    // ── 触摸 ───────────────────────────────────────────────────────────

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val handled = scaleDetector.onTouchEvent(event)
        gestures.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            scroller.abortAnimation()
            scrollRemainder = 0f
        } else if (event.actionMasked == MotionEvent.ACTION_UP) {
            performClick()
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    // ── 鼠标上报 ───────────────────────────────────────────────────────

    private fun mouseCell(event: MotionEvent): Pair<Int, Int> {
        val x = (event.x / cellWidth).toInt().coerceIn(0, max(cols - 1, 0)) + 1
        val y = (event.y / cellHeight).toInt().coerceIn(0, max(rows - 1, 0)) + 1
        return x to y
    }

    /** 滚轮：SGR 模式发 `ESC[<按钮;列;行M`，旧编码发 `ESC[M` + 三个字符（坐标各加 32）。 */
    private fun mouseWheel(emulator: TerminalEmulator, down: Boolean, event: MotionEvent): String {
        val button = if (down) 65 else 64
        val (x, y) = mouseCell(event)
        return synchronized(emulator) { encodeMouse(emulator, button, x, y, pressed = true) }
    }

    private fun encodeMouse(emulator: TerminalEmulator, button: Int, x: Int, y: Int, pressed: Boolean): String {
        if (emulator.sgrMouse) return "${TerminalInput.ESC}[<$button;$x;${y}${if (pressed) 'M' else 'm'}"
        val limit = 223
        val bx = (button + 32).coerceAtMost(255).toChar()
        val cx = (x + 31).coerceAtMost(limit).toChar()
        val cy = (y + 31).coerceAtMost(limit).toChar()
        return "${TerminalInput.ESC}[M$bx$cx$cy"
    }

    // ── 焦点与光标闪烁 ─────────────────────────────────────────────────

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        if (gainFocus) startBlink() else stopBlink()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        host?.emulator?.focusEvent(hasWindowFocus)
        if (hasWindowFocus) startBlink() else stopBlink()
    }

    override fun onDetachedFromWindow() {
        unbind()
        super.onDetachedFromWindow()
    }

    private fun startBlink() {
        if (!isAttachedToWindow) return
        removeCallbacks(blinkRunnable)
        cursorBlinkOn = true
        postDelayed(blinkRunnable, CURSOR_BLINK_MS)
        invalidate()
    }

    private fun stopBlink() {
        removeCallbacks(blinkRunnable)
        cursorBlinkOn = true
        invalidate()
    }

    // ── 输入法 ─────────────────────────────────────────────────────────

    override fun onCheckIsTextEditor(): Boolean = true

    /**
     * 输入连接：`TYPE_NULL` 告诉输入法「这里不组词、不纠错、不预测」，文本经 commitText
     * 直达视图，删除经 deleteSurroundingText 直达视图，回车等按键经 sendKeyEvent 分发。
     */
    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val target = host ?: return null
        outAttrs.inputType = android.text.InputType.TYPE_NULL
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (!text.isNullOrEmpty()) sendFromKeyboard(target, text)
                return true
            }

            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean = commitText(text, newCursorPosition)

            override fun finishComposingText(): Boolean = true

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                repeat(beforeLength.coerceAtLeast(0)) { target.sendKey(TerminalInput.BACKSPACE) }
                repeat(afterLength.coerceAtLeast(0)) { target.sendKey(TerminalInput.DELETE) }
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean = dispatchKeyEvent(event)

            override fun performEditorAction(actionCode: Int): Boolean {
                target.sendKey(TerminalInput.ENTER)
                return true
            }

            override fun getTextBeforeCursor(length: Int, flags: Int): CharSequence = ""

            override fun getTextAfterCursor(length: Int, flags: Int): CharSequence = ""

            override fun getSelectedText(flags: Int): CharSequence? = null
        }
    }

    private fun sendFromKeyboard(target: TerminalViewHost, text: CharSequence) {
        val ctrl = ctrlLatched
        val alt = altLatched
        if (ctrl || alt) {
            ctrlLatched = false
            altLatched = false
            syncLatches()
            // 锁存只作用于第一个字符，其余按普通输入
            val first = Character.codePointAt(text, 0)
            val rest = text.substring(Character.charCount(first))
            keyWithModifiers(target, first, ctrl, alt, shift = false)
            if (rest.isNotEmpty()) target.sendText(rest.replace("\n", "\r"))
            return
        }
        if (text.length > 1 && text.contains('\n')) {
            target.paste(text.toString())
        } else {
            target.sendText(text.toString().replace("\n", "\r"))
        }
        scrollToBottom()
    }

    /** 带修饰键的字符：Ctrl+字母 → 控制字符；Alt+字母 → ESC + 小写字母（Shift 时大写）。 */
    private fun keyWithModifiers(target: TerminalViewHost, code: Int, ctrl: Boolean, alt: Boolean, shift: Boolean) {
        val letter = Character.toChars(code).firstOrNull() ?: return
        if (ctrl) {
            val sequence = TerminalInput.ctrl(letter)
            if (sequence != null) {
                target.sendKey(sequence)
                return
            }
        }
        if (alt) {
            val lower = if (shift || !letter.isLetter()) letter else letter.lowercaseChar()
            target.sendKey("${TerminalInput.ESC}$lower")
            return
        }
        if (code == '\n'.code) target.sendKey(TerminalInput.ENTER) else target.sendText(Character.toString(code))
    }

    private fun showSoftKeyboard() {
        requestFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.showSoftInput(this, 0)
    }

    private fun hideSoftKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.hideSoftInputFromWindow(windowToken, 0)
    }

    private fun keyboardVisible(): Boolean =
        ViewCompat.getRootWindowInsets(this)?.isVisible(WindowInsetsCompat.Type.ime()) == true

    /** 返回键：软键盘露着时先收起键盘，不离开页面。 */
    override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN && keyboardVisible()) {
            hideSoftKeyboard()
            return true
        }
        return super.onKeyPreIme(keyCode, event)
    }

    // ── 实体键盘 ───────────────────────────────────────────────────────

    /** 锁存状态变化时通知附加按键栏刷新高亮。 */
    var onLatchesChanged: ((ctrl: Boolean, alt: Boolean) -> Unit)? = null

    private fun syncLatches() {
        onLatchesChanged?.invoke(ctrlLatched, altLatched)
    }

    /** 附加按键栏：切换 Ctrl / Alt 锁存。 */
    fun toggleCtrlLatch() {
        ctrlLatched = !ctrlLatched
        if (ctrlLatched) altLatched = false
        syncLatches()
    }

    fun toggleAltLatch() {
        altLatched = !altLatched
        if (altLatched) ctrlLatched = false
        syncLatches()
    }

    /** 音量减键当 Ctrl 用（Termux 的惯例，可在设置里关闭）：按住音量减再按字母即 Ctrl+字母。 */
    var volumeDownAsCtrl: Boolean = false

    /** 音量减键正被按住：期间的按键都带 Ctrl。 */
    private var volumeCtrl = false

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (volumeDownAsCtrl && keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            volumeCtrl = true
            return true
        }
        val target = host ?: return super.onKeyDown(keyCode, event)
        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ||
            keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_MUTE
        ) {
            return super.onKeyDown(keyCode, event)
        }
        val ctrl = event.isCtrlPressed || ctrlLatched || volumeCtrl
        val alt = event.isAltPressed || altLatched
        val shift = event.isShiftPressed
        if (ctrlLatched || altLatched) {
            ctrlLatched = false
            altLatched = false
            syncLatches()
        }
        scrollToBottom()
        if (ctrl && keyCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) {
            target.sendKey(((keyCode - KeyEvent.KEYCODE_A + 1).toChar()).toString())
            return true
        }
        val emulator = target.emulator
        val applicationCursor = synchronized(emulator) { emulator.applicationCursorKeys }
        val modified = ctrl || alt || shift
        // 带修饰键时用 xterm 的参数形态（ESC[1;修饰量A），否则按「应用方向键」模式二选一
        fun cursor(code: Char): String = when {
            modified -> "${TerminalInput.ESC}[1;${modifier(ctrl, alt, shift)}$code"
            applicationCursor -> "${TerminalInput.ESC}O$code"
            else -> "${TerminalInput.ESC}[$code"
        }
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> target.sendKey(cursor('A'))
            KeyEvent.KEYCODE_DPAD_DOWN -> target.sendKey(cursor('B'))
            KeyEvent.KEYCODE_DPAD_RIGHT -> target.sendKey(cursor('C'))
            KeyEvent.KEYCODE_DPAD_LEFT -> target.sendKey(cursor('D'))
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> target.sendKey(TerminalInput.ENTER)
            KeyEvent.KEYCODE_TAB -> target.sendKey(if (shift) "${TerminalInput.ESC}[Z" else TerminalInput.TAB)
            KeyEvent.KEYCODE_DEL -> target.sendKey(TerminalInput.BACKSPACE)
            KeyEvent.KEYCODE_FORWARD_DEL -> target.sendKey(TerminalInput.DELETE)
            KeyEvent.KEYCODE_ESCAPE -> target.sendKey(TerminalInput.ESC)
            KeyEvent.KEYCODE_PAGE_UP -> target.sendKey(TerminalInput.PAGE_UP)
            KeyEvent.KEYCODE_PAGE_DOWN -> target.sendKey(TerminalInput.PAGE_DOWN)
            KeyEvent.KEYCODE_MOVE_HOME -> target.sendKey(if (applicationCursor) "${TerminalInput.ESC}OH" else "${TerminalInput.ESC}[H")
            KeyEvent.KEYCODE_MOVE_END -> target.sendKey(if (applicationCursor) "${TerminalInput.ESC}OF" else "${TerminalInput.ESC}[F")
            KeyEvent.KEYCODE_INSERT -> target.sendKey(TerminalInput.INSERT)
            KeyEvent.KEYCODE_F1, KeyEvent.KEYCODE_F2, KeyEvent.KEYCODE_F3, KeyEvent.KEYCODE_F4 ->
                target.sendKey("${TerminalInput.ESC}O${"PQRS"[keyCode - KeyEvent.KEYCODE_F1]}")
            in KeyEvent.KEYCODE_F5..KeyEvent.KEYCODE_F12 ->
                target.sendKey("${TerminalInput.ESC}[${15 + (keyCode - KeyEvent.KEYCODE_F5) * 2}~")
            else -> {
                if (alt) {
                    val code = event.getUnicodeChar(event.metaState and KeyEvent.META_ALT_MASK.inv())
                    if (code != 0) keyWithModifiers(target, code, ctrl, alt, shift) else return super.onKeyDown(keyCode, event)
                } else {
                    val code = event.getUnicodeChar()
                    if (code != 0) keyWithModifiers(target, code, ctrl, alt, shift) else return super.onKeyDown(keyCode, event)
                }
            }
        }
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        // 音量减键当 Ctrl：抬起时结束这一次 Ctrl
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && volumeCtrl) {
            volumeCtrl = false
            return true
        }
        // onKeyDown 处理过的键，抬起时同样消费，避免系统再做一次默认处理
        if (host != null && keyCode in HANDLED_KEYS) return true
        return super.onKeyUp(keyCode, event)
    }

    private fun modifier(ctrl: Boolean, alt: Boolean, shift: Boolean): Int = 1 + (if (shift) 1 else 0) + (if (alt) 2 else 0) + (if (ctrl) 4 else 0)

    companion object {
        private const val DEFAULT_TEXT_SIZE_SP = 13f
        private const val MIN_COLS = 4
        private const val MIN_ROWS = 2
        private const val CURSOR_BLINK_MS = 600L
        private const val ZOOM_STEP = 1.12f

        /** 惯性滚动初速度缩放（过快会一下翻到底）。 */
        private const val FLING_SCALE = 0.25f

        private const val MENU_COPY_LINE = "复制整行"
        private const val MENU_PASTE = "粘贴"
        private const val MENU_COPY_SCREEN = "复制当前屏幕"

        /** onKeyDown 处理过的键（onKeyUp 同样消费，避免系统再处理一遍）。 */
        private val HANDLED_KEYS = (KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_CENTER).toSet() +
            setOf(
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_DEL,
                KeyEvent.KEYCODE_FORWARD_DEL, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN,
                KeyEvent.KEYCODE_MOVE_HOME, KeyEvent.KEYCODE_MOVE_END, KeyEvent.KEYCODE_INSERT,
            ) + (KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12).toSet()
    }
}
