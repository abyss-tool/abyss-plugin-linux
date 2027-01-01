package com.abyss.plugin.linux.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.abyss.plugin.linux.session.TerminalEmulator
import com.abyss.plugin.linux.session.TerminalInput
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * 终端视图：把 [TerminalEmulator] 的网格按「同一样式的连续格子」合并成文本段逐行绘制
 * （Canvas + TextMeasurer，等宽字体），并按实际宽高自动算出行列数同步给 PTY。
 *
 * 输入：一层透明的文本框承接软键盘（回车 / 退格 / 粘贴照常），点击画面弹出键盘；
 * 退格靠「哨兵空格」识别 —— 文本框被删空即视为一次退格；为避免中文输入法在开始
 * 组词时先删哨兵的探测行为误发退格，退格延迟 120ms 发送，期间出现组词即取消。
 * 实体键盘经 [HardwareKeys] 映射为转义序列（方向 / Tab / Esc / Ctrl 组合 / 功能键）。
 *
 * 回滚历史：上下拖动画面查看（拖回底部或点击画面后回到最新输出）；双指缩放调整字号；
 * 长按某一行为其文本复制到剪贴板。
 *
 * 重绘纪律：绘制块只读取 [DashboardController.terminalRevision] 与滚动偏移两项快照状态，
 * 其它面板的刷新（列目录、装包、拖字号）不会再连带把终端整屏重画一遍。
 */
@Composable
internal fun TerminalScreen(
    controller: DashboardController,
    inputEnabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val fontSize = controller.fontSizeSp
    val style = remember(fontSize) { TextStyle(fontFamily = FontFamily.Monospace, fontSize = fontSize.sp) }
    val textMeasurer = rememberTextMeasurer()
    val metrics = remember(style) { textMeasurer.measure("M", style) }
    val cell = IntSize(metrics.size.width.coerceAtLeast(1), metrics.size.height.coerceAtLeast(1))
    val onSurface = MaterialTheme.colorScheme.onSurface
    val surface = MaterialTheme.colorScheme.surface
    val colors = remember(onSurface, surface) { TerminalColors(onSurface, surface) }
    var scrollOffset by remember { mutableStateOf(0) }
    var field by remember { mutableStateOf(TextFieldValue(" ")) }
    var ctrlLatched by remember { mutableStateOf(false) }
    var altLatched by remember { mutableStateOf(false) }
    var pendingBackspaces by remember { mutableIntStateOf(0) }
    var backspaceJob by remember { mutableStateOf<Job?>(null) }
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    fun focusTerminal() {
        runCatching { focusRequester.requestFocus() }
        keyboard?.show()
    }

    /** 组词开始：取消可能误发的退格（部分输入法开始组词时会先删掉光标前一个字符做探测）。 */
    fun cancelBackspaces() {
        backspaceJob?.cancel()
        backspaceJob = null
        pendingBackspaces = 0
    }

    fun scheduleBackspace() {
        // 连按 / 长按退格会连续把文本框删空：逐次计数，延迟后按次数一并补发。
        // 此前每次新事件都取消上一次，按住退格删一个词只会删掉一个字符。
        pendingBackspaces++
        backspaceJob?.cancel()
        backspaceJob = scope.launch {
            delay(BACKSPACE_DEBOUNCE_MS)
            val count = pendingBackspaces
            pendingBackspaces = 0
            repeat(count) { controller.sendKey(TerminalInput.BACKSPACE) }
        }
    }

    /** 实体键盘：方向 / Tab / Esc / Ctrl 组合 / 功能键映射为转义序列并消费；普通字符交给文本框。 */
    fun terminalKeys(event: KeyEvent): Boolean {
        if (event.type != KeyEventType.KeyDown) return false
        val applicationCursor = synchronized(controller.terminal) { controller.terminal.applicationCursorKeys }
        val sequence = HardwareKeys.sequenceFor(
            key = event.key,
            ctrl = event.isCtrlPressed,
            alt = event.isAltPressed,
            shift = event.isShiftPressed,
            applicationCursorKeys = applicationCursor,
        ) ?: return false
        controller.sendKey(sequence)
        return true
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val cols = (constraints.maxWidth / cell.width).coerceAtLeast(MIN_COLS)
        val rows = (constraints.maxHeight / cell.height).coerceAtLeast(MIN_ROWS)
        LaunchedEffect(cols, rows) { controller.resizeTerminal(cols, rows) }

        // 绘制块记住稳定引用：只有网格内容（terminalRevision）或滚动偏移变化时才重绘。
        val drawBlock: DrawScope.() -> Unit = remember(cell, cols, rows, style, colors, controller) {
            {
                controller.terminalRevision.longValue // 快照读取：变化即触发重绘
                val emulator = controller.terminal
                val snapshot = synchronized(emulator) {
                    val history = emulator.scrollbackLines()
                    val limit = history.size
                    if (scrollOffset > limit) scrollOffset = limit
                    TerminalSnapshot(history, emulator.screenLines(), emulator.visibleCursor())
                }
                drawRect(colors.surface)
                val total = snapshot.history.size + snapshot.screen.size
                val first = (total - rows - scrollOffset).coerceAtLeast(0)
                var visibleRow = 0
                for (index in first until total) {
                    if (visibleRow >= rows) break
                    val line = if (index < snapshot.history.size) {
                        snapshot.history[index]
                    } else {
                        snapshot.screen[index - snapshot.history.size]
                    }
                    drawTerminalLine(line, visibleRow, cols, cell.width, cell.height, textMeasurer, style, colors)
                    visibleRow++
                }
                val cursor = snapshot.cursor
                if (cursor != null && scrollOffset == 0) {
                    val top = (snapshot.history.size - first + cursor.first) * cell.height
                    drawRect(
                        color = colors.onSurface.copy(alpha = 0.45f),
                        topLeft = Offset(cursor.second * cell.width.toFloat(), top.toFloat()),
                        size = Size(cell.width.toFloat(), cell.height.toFloat()),
                    )
                }
            }
        }

        /** 当前滚动位置下第 [visibleRow] 行的文本（长按复制用）。 */
        fun lineTextAt(visibleRow: Int): String {
            val emulator = controller.terminal
            val line = synchronized(emulator) {
                val history = emulator.scrollbackLines()
                val screen = emulator.screenLines()
                val total = history.size + screen.size
                val first = (total - rows - scrollOffset).coerceAtLeast(0)
                val index = first + visibleRow
                when {
                    index < 0 -> null
                    index < history.size -> history.getOrNull(index)
                    index < total -> screen.getOrNull(index - history.size)
                    else -> null
                }
            } ?: return ""
            return line.plainText()
        }

        // 手势层：有逐键输入时挂在透明的文本框上；单命令模式没有逐键输入，挂在画布上
        // （否则点一下网格就弹出键盘、每敲一个字母就被当成一条命令执行）
        val gestures = Modifier
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = {
                        scrollOffset = 0
                        // 启动动画播放中：点一下只跳过动画、不弹键盘，再点一下才进入输入
                        if (controller.splashPlaying) controller.skipSplash() else focusTerminal()
                    },
                    onLongPress = { offset ->
                        val row = (offset.y / cell.height).toInt().coerceIn(0, rows - 1)
                        val text = lineTextAt(row)
                        if (text.isNotBlank()) {
                            clipboard.setText(AnnotatedString(text))
                            controller.postMessage("已复制本行")
                        }
                    },
                )
            }
            .pointerInput(cell.height) {
                var zoomAccumulator = 1f
                detectTransformGestures { _, pan, zoom, _ ->
                    if (zoom != 1f) {
                        zoomAccumulator *= zoom
                        if (zoomAccumulator > ZOOM_STEP || zoomAccumulator < 1f / ZOOM_STEP) {
                            controller.setFontSize(controller.fontSizeSp * zoomAccumulator)
                            zoomAccumulator = 1f
                        }
                    } else if (pan.y != 0f) {
                        val maxScroll = controller.terminal.scrollbackSize()
                        scrollOffset = (scrollOffset - (pan.y / cell.height).roundToInt()).coerceIn(0, maxScroll)
                    }
                }
            }

        Canvas(
            modifier = (if (inputEnabled) Modifier else gestures).fillMaxSize(),
        ) { drawBlock() }

        if (inputEnabled) {
            // 透明的软键盘承接层：值始终回到「哨兵空格」，输入一律即时转发给 PTY。
            BasicTextField(
                value = field,
                onValueChange = { next ->
                    if (next.composition != null) {
                        // 正在组词（中文 / 拼音）：先不发，等上屏；并取消可能误发的退格。
                        cancelBackspaces()
                        field = next
                        return@BasicTextField
                    }
                    val text = next.text
                    when {
                        text.isEmpty() -> scheduleBackspace()
                        text.length > 1 -> {
                            val inserted = text.substring(1)
                            when {
                                ctrlLatched -> {
                                    // Ctrl + 数字 / 空白 / 非 ASCII 没有 Ctrl 形态：按普通字符处理，不再崩溃。
                                    inserted.firstOrNull()?.let { first ->
                                        val sequence = TerminalInput.ctrl(first)
                                        if (sequence != null) controller.sendKey(sequence) else controller.sendInput(first.toString())
                                    }
                                    ctrlLatched = false
                                }
                                altLatched -> {
                                    // Alt + 字母按 xterm 惯例发小写（Shift 同时按下才发大写）
                                    inserted.firstOrNull()?.let { first ->
                                        val letter = if (first.isLetter()) (if (first.isUpperCase()) first else first.lowercaseChar()) else first
                                        controller.sendKey("${TerminalInput.ESC}$letter")
                                    }
                                    altLatched = false
                                }
                                inserted.isNotEmpty() -> if (inserted.length > 1 && inserted.contains('\n')) controller.paste(inserted) else controller.sendInput(inserted.replace("\n", "\r"))
                            }
                        }
                    }
                    field = TextFieldValue(" ")
                },
                textStyle = style.copy(color = Color.Transparent),
                cursorBrush = SolidColor(Color.Transparent),
                keyboardOptions = KeyboardOptions(
                    // 终端输入：关闭自动纠错与大写锁定，否则输入法会「纠正」命令与路径
                    autoCorrect = false,
                    capitalization = KeyboardCapitalization.None,
                    keyboardType = KeyboardType.Text,
                    // 多行文本框不指定动作键：软键盘给出回车键并写入换行，终端按回车处理
                    imeAction = ImeAction.None,
                ),
                modifier = Modifier
                    .fillMaxSize()
                    .then(gestures)
                    .onPreviewKeyEvent { event -> terminalKeys(event) }
                    .focusRequester(focusRequester),
            )
        }
    }

    ExtraKeysRow(
        ctrlLatched = ctrlLatched,
        altLatched = altLatched,
        onCtrlToggle = { ctrlLatched = !ctrlLatched; if (ctrlLatched) altLatched = false },
        onAltToggle = { altLatched = !altLatched; if (altLatched) ctrlLatched = false },
        onKey = { key -> controller.sendKey(key) },
        onPaste = { text -> controller.paste(text) },
        clipboardText = { clipboard.getText()?.text.orEmpty() },
        onCopyScreen = {
            val emulator = controller.terminal
            val text = synchronized(emulator) { emulator.screenLines().joinToString("\n") { it.plainText().trimEnd() } }
            if (text.isNotBlank()) {
                clipboard.setText(AnnotatedString(text))
                controller.postMessage("已复制当前屏幕")
            }
        },
    )
}

private const val MIN_COLS = 4
private const val MIN_ROWS = 2
private const val BACKSPACE_DEBOUNCE_MS = 120L

/** 双指缩放累计超过该比例才调一档字号（避免抖动）。 */
private const val ZOOM_STEP = 1.12f

/** 一行的可读文本（跳过宽字符的续格；行尾空白裁掉）。 */
internal fun TerminalEmulator.Line.plainText(): String {
    val builder = StringBuilder()
    for (code in codes) {
        if (code != TerminalEmulator.WIDE_CONTINUATION && code != TerminalEmulator.SPACE) builder.appendCodePoint(code)
        else if (code == TerminalEmulator.SPACE) builder.append(' ')
    }
    return builder.toString().trimEnd()
}

/** 终端配色：默认前景 / 背景跟随 Material 主题，其余取 256 色调色板或真彩色。 */
private class TerminalColors(val onSurface: Color, val surface: Color) {
    fun raw(value: Int): Color? = when {
        value == TerminalEmulator.DEFAULT_FG || value == TerminalEmulator.DEFAULT_BG -> null
        value and TerminalEmulator.TRUE_COLOR_FLAG != 0 -> Color(0xFF000000L or (value and 0xFFFFFF).toLong())
        else -> Color(0xFF000000L or TerminalEmulator.paletteColor(value).toLong())
    }
}

private class TerminalSnapshot(
    val history: List<TerminalEmulator.Line>,
    val screen: List<TerminalEmulator.Line>,
    val cursor: Pair<Int, Int>?,
)

private fun DrawScope.drawTerminalLine(
    line: TerminalEmulator.Line,
    row: Int,
    cols: Int,
    cellWidth: Int,
    cellHeight: Int,
    textMeasurer: TextMeasurer,
    style: TextStyle,
    colors: TerminalColors,
) {
    val codes = line.codes
    val fg = line.fg
    val bg = line.bg
    val attrs = line.attrs
    var col = 0
    while (col < cols && col < codes.size) {
        if (codes[col] == TerminalEmulator.WIDE_CONTINUATION) {
            col++
            continue
        }
        val runFg = fg[col]
        val runBg = bg[col]
        val runAttrs = attrs[col]
        var end = col + 1
        while (end < cols && end < codes.size && fg[end] == runFg && bg[end] == runBg && attrs[end] == runAttrs) end++
        val inverse = runAttrs and TerminalEmulator.ATTR_INVERSE != 0
        val foreground = colors.raw(if (inverse) runBg else runFg) ?: if (inverse) colors.surface else colors.onSurface
        val background = colors.raw(if (inverse) runFg else runBg) ?: if (inverse) colors.onSurface else colors.surface
        val topLeft = Offset(col * cellWidth.toFloat(), row * cellHeight.toFloat())
        if (background != colors.surface) {
            drawRect(color = background, topLeft = topLeft, size = Size(((end - col) * cellWidth).toFloat(), cellHeight.toFloat()))
        }
        val builder = AnnotatedString.Builder()
        builder.pushStyle(
            SpanStyle(
                color = if (runAttrs and TerminalEmulator.ATTR_DIM != 0) foreground.copy(alpha = 0.6f) else foreground,
                fontWeight = if (runAttrs and TerminalEmulator.ATTR_BOLD != 0) FontWeight.Bold else null,
                fontStyle = if (runAttrs and TerminalEmulator.ATTR_ITALIC != 0) FontStyle.Italic else null,
                textDecoration = if (runAttrs and TerminalEmulator.ATTR_UNDERLINE != 0) TextDecoration.Underline else null,
            ),
        )
        for (index in col until end) {
            val code = codes[index]
            if (code != TerminalEmulator.WIDE_CONTINUATION && code != TerminalEmulator.SPACE) builder.append(String(Character.toChars(code)))
        }
        builder.pop()
        val text = builder.toAnnotatedString()
        if (text.text.isNotEmpty()) drawText(textMeasurer, text, topLeft, style)
        col = end
    }
}

/** 附加按键栏：ESC / Tab / Ctrl 锁存 / Alt 锁存 / 方向键 / 翻页 / 常用符号 / 粘贴 / 复制屏。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ExtraKeysRow(
    ctrlLatched: Boolean,
    altLatched: Boolean,
    onCtrlToggle: () -> Unit,
    onAltToggle: () -> Unit,
    onKey: (String) -> Unit,
    onPaste: (String) -> Unit,
    clipboardText: () -> String,
    onCopyScreen: () -> Unit,
) {
    Row(modifier = Modifier.horizontalScroll(rememberScrollState())) {
        KeyCap("ESC") { onKey(TerminalInput.ESC) }
        KeyCap("TAB") { onKey(TerminalInput.TAB) }
        KeyCap("CTRL", active = ctrlLatched, onClick = onCtrlToggle)
        KeyCap("ALT", active = altLatched, onClick = onAltToggle)
        KeyCap("←") { onKey(TerminalInput.arrowKey('D')) }
        KeyCap("↑") { onKey(TerminalInput.arrowKey('A')) }
        KeyCap("↓") { onKey(TerminalInput.arrowKey('B')) }
        KeyCap("→") { onKey(TerminalInput.arrowKey('C')) }
        KeyCap("HOME") { onKey(TerminalInput.HOME_KEY) }
        KeyCap("END") { onKey(TerminalInput.END_KEY) }
        KeyCap("PGUP") { onKey(TerminalInput.PAGE_UP) }
        KeyCap("PGDN") { onKey(TerminalInput.PAGE_DOWN) }
        KeyCap("/") { onKey("/") }
        KeyCap("-") { onKey("-") }
        KeyCap("|") { onKey("|") }
        KeyCap("粘贴") { onPaste(clipboardText()) }
        KeyCap("复制屏") { onCopyScreen() }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun KeyCap(label: String, active: Boolean = false, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.small,
        color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Text(
            text = label,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            style = MaterialTheme.typography.labelLarge,
        )
    }
}
