package com.abyss.plugin.linux.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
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
 * 回滚历史：上下拖动画面查看（拖回底部或点击画面后回到最新输出）。
 */
@Composable
internal fun TerminalScreen(controller: DashboardController, modifier: Modifier = Modifier) {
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
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    val pendingBackspace = remember { mutableListOf<Job>() }
    val clipboard = LocalClipboardManager.current

    fun focusTerminal() {
        runCatching { focusRequester.requestFocus() }
        keyboard?.show()
    }

    fun scheduleBackspace() {
        pendingBackspace.forEach { it.cancel() }
        pendingBackspace.clear()
        pendingBackspace += scope.launch {
            delay(BACKSPACE_DEBOUNCE_MS)
            controller.sendKey(TerminalInput.BACKSPACE)
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val cols = (constraints.maxWidth / cell.width).coerceAtLeast(MIN_COLS)
        val rows = (constraints.maxHeight / cell.height).coerceAtLeast(MIN_ROWS)
        LaunchedEffect(cols, rows) { controller.resizeTerminal(cols, rows) }

        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures {
                        scrollOffset = 0
                        focusTerminal()
                    }
                }
                .pointerInput(cell.height) {
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        val maxScroll = controller.terminal.scrollbackSize()
                        scrollOffset = (scrollOffset - (dragAmount.y / cell.height).roundToInt()).coerceIn(0, maxScroll)
                    }
                },
        ) {
            val emulator = controller.terminal
            val snapshot = synchronized(emulator) {
                val history = emulator.scrollbackLines()
                val limit = history.size
                if (scrollOffset > limit) scrollOffset = limit
                TerminalSnapshot(history, emulator.screenLines(), emulator.visibleCursor())
            }
            drawRect(surface)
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
                    color = onSurface.copy(alpha = 0.45f),
                    topLeft = Offset(cursor.second * cell.width.toFloat(), top.toFloat()),
                    size = Size(cell.width.toFloat(), cell.height.toFloat()),
                )
            }
        }

        // 透明的软键盘承接层：值始终回到「哨兵空格」，输入一律即时转发给 PTY。
        BasicTextField(
            value = field,
            onValueChange = { next ->
                if (next.composition != null) {
                    // 正在组词（中文 / 拼音）：先不发，等上屏；并取消可能误发的退格。
                    pendingBackspace.forEach { it.cancel() }
                    pendingBackspace.clear()
                    field = next
                    return@BasicTextField
                }
                val text = next.text
                when {
                    text.isEmpty() -> scheduleBackspace()
                    text.length > 1 -> {
                        val inserted = text.substring(1)
                        if (ctrlLatched) {
                            inserted.firstOrNull()?.let { controller.sendKey(TerminalInput.ctrl(it.uppercaseChar())) }
                            ctrlLatched = false
                        } else if (inserted.isNotEmpty()) {
                            controller.sendInput(inserted.replace("\n", "\r"))
                        }
                    }
                }
                field = TextFieldValue(" ")
            },
            textStyle = style.copy(color = Color.Transparent),
            cursorBrush = SolidColor(Color.Transparent),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default),
            modifier = Modifier
                .fillMaxSize()
                .focusRequester(focusRequester),
        )
    }

    ExtraKeysRow(
        ctrlLatched = ctrlLatched,
        onCtrlToggle = { ctrlLatched = !ctrlLatched },
        onKey = { key -> controller.sendKey(key) },
        onPaste = { text -> controller.paste(text) },
        clipboardText = { clipboard.getText()?.text.orEmpty() },
    )
}

private const val MIN_COLS = 4
private const val MIN_ROWS = 2
private const val BACKSPACE_DEBOUNCE_MS = 120L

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
                color = foreground,
                fontWeight = if (runAttrs and TerminalEmulator.ATTR_BOLD != 0) FontWeight.Bold else null,
                fontStyle = if (runAttrs and TerminalEmulator.ATTR_ITALIC != 0) FontStyle.Italic else null,
                textDecoration = if (runAttrs and TerminalEmulator.ATTR_UNDERLINE != 0) TextDecoration.Underline else null,
                alpha = if (runAttrs and TerminalEmulator.ATTR_DIM != 0) 0.6f else 1f,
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

/** 附加按键栏：ESC / Tab / Ctrl 锁存 / 方向键 / 翻页 / 常用符号 / 粘贴。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ExtraKeysRow(
    ctrlLatched: Boolean,
    onCtrlToggle: () -> Unit,
    onKey: (String) -> Unit,
    onPaste: (String) -> Unit,
    clipboardText: () -> String,
) {
    Row(modifier = Modifier.horizontalScroll(rememberScrollState())) {
        KeyCap("ESC") { onKey(TerminalInput.ESC) }
        KeyCap("TAB") { onKey(TerminalInput.TAB) }
        KeyCap("CTRL", active = ctrlLatched, onClick = onCtrlToggle)
        KeyCap("←") { onKey(TerminalInput.arrowKey('D')) }
        KeyCap("↑") { onKey(TerminalInput.arrowKey('A')) }
        KeyCap("↓") { onKey(TerminalInput.arrowKey('B')) }
        KeyCap("→") { onKey(TerminalInput.arrowKey('C')) }
        KeyCap("HOME") { onKey(TerminalInput.HOME_KEY) }
        KeyCap("END") { onKey(TerminalInput.END_KEY) }
        KeyCap("PGUP") { onKey(TerminalInput.PAGE_UP) }
        KeyCap("PGDN") { onKey(TerminalInput.PAGE_DOWN) }
        KeyCap("/"){ onKey("/") }
        KeyCap("-") { onKey("-") }
        KeyCap("|") { onKey("|") }
        KeyCap("粘贴") { onPaste(clipboardText()) }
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
