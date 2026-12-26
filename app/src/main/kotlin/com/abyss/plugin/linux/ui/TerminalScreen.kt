package com.abyss.plugin.linux.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BasicText
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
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
 * 回滚历史：上下拖动画面查看（新输出到达时自动回到最底部）。
 */
@Composable
internal fun TerminalScreen(
    controller: DashboardController,
    modifier: Modifier = Modifier,
) {
    val fontSize = controller.fontSizeSp
    val style = remember(fontSize) {
        TextStyle(fontFamily = FontFamily.Monospace, fontSize = fontSize.sp)
    }
    val textMeasurer = rememberTextMeasurer()
    val metrics = remember(style, textMeasurer) { textMeasurer.measure("M", style) }
    val cell = with(LocalDensity.current) {
        IntSize(
            metrics.size.width.coerceAtLeast(1),
            metrics.size.height.coerceAtLeast(1),
        )
    }
    val onSurface = androidx.compose.material3.MaterialTheme.colorScheme.onSurface
    val surface = androidx.compose.material3.MaterialTheme.colorScheme.surface
    val colors = remember(onSurface, surface) { TerminalColors(onSurface, surface) }
    var scrollOffset by remember { mutableStateOf(0) }
    var field by remember { mutableStateOf(TextFieldValue(" ")) }
    var ctrlLatched by remember { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    val pendingBackspace = remember { mutableListOf<Job>() }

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
                if (scrollOffset > emulator.scrollbackSize()) scrollOffset = emulator.scrollbackSize()
                TerminalSnapshot(
                    history = emulator.scrollbackLines(),
                    screen = emulator.screenLines(),
                    cursor = emulator.visibleCursor(),
                    rows = emulator.rows,
                )
            }
            drawRect(surface)
            val total = snapshot.history.size + snapshot.screen.size
            val first = (total - rows - scrollOffset).coerceAtLeast(0)
            var visibleRow = 0
            for (index in first until total) {
                if (visibleRow >= rows) break
                val line = if (index < snapshot.history.size) snapshot.history[index] else snapshot.screen[index - snapshot.history.size]
                drawLine(line, visibleRow, cols, cell.width, cell.height, textMeasurer, style, colors)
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
                    // 正在组词（中文 / 拼音）：先不发，等上屏。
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
                        if (inserted.isNotEmpty()) {
                            if (ctrlLatched) {
                                inserted.firstOrNull()?.let { controller.sendKey(TerminalInput.ctrl(it)) }
                                ctrlLatched = false
                            } else {
                                controller.sendInput(inserted.replace("\n", "\r"))
                            }
                        }
                    }
                }
                field = TextFieldValue(" ")
            },
            textStyle = style.copy(color = Color.Transparent),
            cursorBrush = SolidColor(Color.Transparent),
            keyboardOptions = KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Default),
            modifier = Modifier
                .fillMaxSize()
                .focusRequester(focusRequester),
        )
        // 让 BasicTextField 保持可测量尺寸（透明层本身不绘制任何内容）。
        @Suppress("UNUSED_EXPRESSION")
        BasicText(text = "", style = style)
    }

    // 新输出到达时自动回到最底部（滚在历史里时不动，等用户松手后再回）。
    LaunchedEffect(controller.terminal.scrollbackSize()) {
        if (scrollOffset > 0 && scrollOffset > controller.terminal.scrollbackSize()) scrollOffset = 0
    }

    ExtraKeysRow(
        ctrlLatched = ctrlLatched,
        onCtrlToggle = { ctrlLatched = !ctrlLatched },
        onKey = { key -> controller.sendKey(key) },
        modifier = modifier,
    )
}

private class TerminalColors(val onSurface: Color, val surface: Color) {
    fun resolve(value: Int, foreground: Boolean): Color = when {
        value == TerminalEmulator.DEFAULT_FG -> if (foreground) onSurface else surface
        value == TerminalEmulator.DEFAULT_BG -> if (foreground) surface else onSurface
        value and TerminalEmulator.TRUE_COLOR_FLAG != 0 -> Color(0xFF000000L or (value and 0xFFFFFF).toLong())
        else -> {
            val rgb = TerminalEmulator.paletteColor(value)
            Color(0xFF000000L or rgb.toLong())
        }
    }
}

private class TerminalSnapshot(
    val history: List<TerminalEmulator.Line>,
    val screen: List<TerminalEmulator.Line>,
    val cursor: Pair<Int, Int>?,
    val rows: Int,
)

private fun DrawScope.drawLine(
    line: TerminalEmulator.Line,
    row: Int,
    cols: Int,
    cellWidth: Int,
    cellHeight: Int,
    textMeasurer: androidx.compose.ui.text.TextMeasurer,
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
        val styleFg = fg[col]
        val styleBg = bg[col]
        val styleAttrs = attrs[col]
        var end = col + 1
        while (end < cols && end < codes.size && fg[end] == styleFg && bg[end] == styleBg && attrs[end] == styleAttrs) end++
        val builder = AnnotatedString.Builder()
        for (index in col until end) {
            if (codes[index] != TerminalEmulator.WIDE_CONTINUATION) builder.appendCodePoint?
        }
        val text = builder.toAnnotatedString()
        ...
        col = end
    }
}
```

I got tangled writing the drawLine; let me write it cleanly:

```kotlin
        val inverse = styleAttrs and TerminalEmulator.ATTR_INVERSE != 0
        val resolvedFg = colors.resolve(if (inverse) styleBg else styleFg, foreground = true)
        val resolvedBg = colors.resolve(if (inverse) styleFg else styleBg, foreground = false)
        val width = (end - col) * cellWidth
        val topLeft = Offset(col * cellWidth.toFloat(), row * cellHeight.toFloat())
        if (resolvedBg != colors.surface) drawRect(resolvedBg, topLeft, Size(width.toFloat(), cellHeight.toFloat()))
        val builder = AnnotatedString.Builder()
        val span = SpanStyle(
            color = resolvedFg,
            fontWeight = if (styleAttrs and ATTR_BOLD != 0) FontWeight.Bold else null,
            fontStyle = if (styleAttrs and ATTR_ITALIC != 0) FontStyle.Italic else null,
            textDecoration = if (styleAttrs and ATTR_UNDERLINE != 0) TextDecoration.Underline else null,
            alpha = if (styleAttrs and ATTR_DIM != 0) 0.6f else 1f,
        )
        builder.pushStyle(span)
        for (index in col until end) { val code = codes[index]; if (code != WIDE_CONTINUATION) builder.append(code.toChar().toString()) }
```
Hmm, `appendCodePoint` isn't in AnnotatedString.Builder; convert code point → String: `String(Character.toChars(code))`. Use that.
```
        builder.pop()
        if (text.text.isNotBlank()) drawText(textMeasurer, builder.toAnnotatedString(), topLeft, style)
```
Wait: `resolve(value, foreground)` — for bg default I return `surface` when `foreground=false`... but with inverse, the fg becomes styleBg resolved as foreground: if styleBg is DEFAULT_BG → `resolve(DEFAULT_BG, foreground=true)` → returns `surface` (per my when: `value == DEFAULT_BG -> if (foreground) surface else onSurface`) ✓ inverse default → fg=surface. And bg with inverse: `resolve(styleFg=DEFAULT_FG, foreground=false)` → onSurface ✓. Non-inverse default bg: `resolve(DEFAULT_BG, foreground=false)` → onSurface ✗!! Wrong: for a non-inverse default background I want surface. Let me restructure: resolve raw color → Color? (null = default):
```
fun raw(value: Int): Color? = when {
   value == DEFAULT_FG || value == DEFAULT_BG -> null
   value and TRUE != 0 -> Color(...)
   else -> palette
}
```
then: `fg = raw(if (inverse) bg else fg) ?: (if (inverse) surface else onSurface)`; `bg = raw(if (inverse) fg else bg) ?: (if (inverse) onSurface else surface)`; and skip drawing bg when bg == surface.

Empty lines: skip quickly if all codes are SPACE and bg default: check `line.codes.all { it == SPACE }` — cost O(cols) fine; but bg may be non-default (e.g., colored background apps like htop) → the all-space check would skip the background fill. Keep it simple: don't skip; draw only when text non-empty or bg non-default. For spaces-only runs with default bg → nothing drawn ✓ automatically (text blank → skip drawText; bg == surface → skip).

Blank `drawText` for wide chars: fine.

The `BasicText(text = "")` line I added is pointless and `BasicText` is not a composable in foundation (`BasicText` is in `androidx.compose.foundation.text.BasicText` ✓ it's a composable). Remove it anyway.

`constraints` inside BoxWithConstraints: `constraints.maxWidth` ✓ (BoxWithConstraintsScope.constraints).

`pointerInput(cell.height)` fine.

ExtraKeysRow: a horizontally scrollable Row of key caps. Write it in this file:

```kotlin
@Composable
private fun ExtraKeysRow(ctrlLatched: Boolean, onCtrlToggle: () -> Unit, onKey: (String) -> Unit, modifier: Modifier) {
    androidx.compose.foundation.horizontalScroll(rememberScrollState()) { Row { keys.forEach { KeyCap(...) } } }
}
```
`Modifier.horizontalScroll(state)` on Row. KeyCap: `Surface(onClick = onClick, shape = MaterialTheme.shapes.small, color = if (active) secondaryContainer else surfaceVariant) { Text(label, Modifier.padding(horizontal = 10.dp, vertical = 8.dp), style = labelLarge) }`. `Surface(onClick=...)` requires `ExperimentalMaterial3Api`? In M3 1.4 `Surface(onClick, ...)` is stable I think (the clickable Surface overload was experimental in 1.0; stable since 1.1?). I'll add `@OptIn(ExperimentalMaterial3Api::class)` to be safe — but if it's not experimental, OptIn on a non-experimental marker gives a warning only ("This annotation is not applicable"?). Using `@OptIn(ExperimentalMaterial3Api::class)` when nothing requires it: just a warning. OK.

Hmm, wait: where to place the extra keys row: TerminalScreen's BoxWithConstraints has `modifier` for the whole; I put ExtraKeysRow after the Box — but a Composable emitting two siblings without a layout parent → placed in the parent's layout (TerminalTab's Column) ✓ fine since the caller places TerminalScreen inside a Column. I'll restructure to make TerminalScreen's modifier apply to the Box only and the keys row separate; OK as written.

TerminalTab:
```kotlin
@Composable
internal fun TerminalTab(controller: DashboardController) {
    LaunchedEffect(controller.busy, controller.terminalReady) { if (!controller.terminalReady && !controller.busy) controller.startTerminal() }
    Column(Modifier.fillMaxSize()) {
        // status strip
        Row { Text(if piped "单命令模式" else "交互终端 · ${cols}×${rows}"), spacer, paste button, clear button, reconnect }
        Box(Modifier.weight(1f)) { TerminalScreen(controller, Modifier.fillMaxSize()) ; if (!terminalReady) overlay CircularProgressIndicator + Text("正在连接…") + Button 重试 }
        if (controller.terminalPiped) { command input row (OutlinedTextField + 发送) }
    }
}
```
Paste: read clipboard: `LocalClipboardManager.current.getText()?.text` → controller.paste(text).

Now write the files properly. Let me write TerminalScreen.kt fully (clean).clean.clean.clean.</think><tool_call>Write<arg_key>content</arg_key><arg_value>package com.abyss.plugin.linux.ui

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
import androidx.compose.ui.platform.LocalDensity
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
