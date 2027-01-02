package com.abyss.plugin.linux.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonSkippableComposable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.abyss.plugin.linux.session.TerminalEmulator
import com.abyss.plugin.linux.session.TerminalInput

/**
 * 终端视图：原生自绘的 [TerminalView]（绘制、软键盘输入、滚动、缩放都在视图内完成），
 * 下面一排附加按键。终端输出不再触发 Compose 重组 —— 视图经宿主的变更回调自行重绘。
 *
 * 单命令模式（当前执行方式不支持 PTY）没有逐键输入：视图只负责显示，点一下不弹键盘，
 * 命令一律从下方的输入框发出。
 */
@NonSkippableComposable
@Composable
internal fun TerminalScreen(
    controller: DashboardController,
    inputEnabled: Boolean = true,
    volumeDownAsCtrl: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    // 终端固定为深色底：ANSI 的亮黄 / 亮青 / 白色在浅色主题的浅底上没法读，启动动画的配色也按深底设计
    val foreground = TERMINAL_FOREGROUND
    val background = TERMINAL_BACKGROUND
    val view = remember { TerminalView(context) }
    var ctrlLatched by remember { mutableStateOf(false) }
    var altLatched by remember { mutableStateOf(false) }
    // 动画落幕后自动获得焦点：外接键盘可以直接敲，不必先点一下画面（软键盘仍由点按唤出）
    LaunchedEffect(controller.splashPlaying) {
        if (!controller.splashPlaying) view.requestFocus()
    }
    DisposableEffect(view) {
        view.onLatchesChanged = { ctrl, alt ->
            ctrlLatched = ctrl
            altLatched = alt
        }
        onDispose {
            view.onLatchesChanged = null
            view.unbind()
        }
    }
    AndroidView(
        factory = { view },
        modifier = modifier.fillMaxSize(),
        update = { bound ->
            bound.setKeyboardEnabled(inputEnabled)
            bound.volumeDownAsCtrl = volumeDownAsCtrl
            bound.bind(controller, foreground, background, controller.fontSizeSp)
        },
    )

    // 单命令模式（宿主不支持交互终端）下附加键没有用，不显示
    ExtraKeysRow(
        enabled = inputEnabled,
        ctrlLatched = ctrlLatched,
        altLatched = altLatched,
        onCtrlToggle = { view.toggleCtrlLatch() },
        onAltToggle = { view.toggleAltLatch() },
        onKey = { key -> controller.sendKey(key) },
    )
}

/** 终端配色：深渊蓝黑底 + 柔白前景（不跟随浅色主题，见 [TerminalScreen] 内说明）。 */
internal const val TERMINAL_FOREGROUND: Int = 0xFFE6EDF3.toInt()
internal const val TERMINAL_BACKGROUND: Int = 0xFF0B0F19.toInt()

/** 一行的可读文本（跳过宽字符的续格；行尾空白裁掉）。 */
internal fun TerminalEmulator.Line.plainText(): String {
    val builder = StringBuilder()
    for (code in codes) {
        if (code != TerminalEmulator.WIDE_CONTINUATION && code != TerminalEmulator.SPACE) builder.appendCodePoint(code)
        else if (code == TerminalEmulator.SPACE) builder.append(' ')
    }
    return builder.toString().trimEnd()
}

/**
 * 附加按键栏：固定两行、每键等宽（与 Termux 的默认布局一致，方向键不用横向滑动去找）。
 * 第一行 ESC / - / HOME / ↑ / END / PgUp，第二行 TAB / Ctrl / Alt / ← / ↓ / → / PgDn；
 * 粘贴与复制在终端的长按菜单里。
 */
@Composable
private fun ExtraKeysRow(
    enabled: Boolean,
    ctrlLatched: Boolean,
    altLatched: Boolean,
    onCtrlToggle: () -> Unit,
    onAltToggle: () -> Unit,
    onKey: (String) -> Unit,
) {
    if (!enabled) return
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            KeyCap("ESC", Modifier.weight(1f)) { onKey(TerminalInput.ESC) }
            KeyCap("-", Modifier.weight(1f)) { onKey("-") }
            KeyCap("HOME", Modifier.weight(1f)) { onKey(TerminalInput.HOME_KEY) }
            KeyCap("↑", Modifier.weight(1f)) { onKey(TerminalInput.arrowKey('A')) }
            KeyCap("END", Modifier.weight(1f)) { onKey(TerminalInput.END_KEY) }
            KeyCap("PGUP", Modifier.weight(1f)) { onKey(TerminalInput.PAGE_UP) }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            KeyCap("TAB", Modifier.weight(1f)) { onKey(TerminalInput.TAB) }
            KeyCap("CTRL", Modifier.weight(1f), active = ctrlLatched, onClick = onCtrlToggle)
            KeyCap("ALT", Modifier.weight(1f), active = altLatched, onClick = onAltToggle)
            KeyCap("←", Modifier.weight(1f)) { onKey(TerminalInput.arrowKey('D')) }
            KeyCap("↓", Modifier.weight(1f)) { onKey(TerminalInput.arrowKey('B')) }
            KeyCap("→", Modifier.weight(1f)) { onKey(TerminalInput.arrowKey('C')) }
            KeyCap("PGDN", Modifier.weight(1f)) { onKey(TerminalInput.PAGE_DOWN) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun KeyCap(label: String, modifier: Modifier = Modifier, active: Boolean = false, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = MaterialTheme.shapes.small,
        color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Text(
            text = label,
            textAlign = TextAlign.Center,
            maxLines = 1,
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            style = MaterialTheme.typography.labelLarge,
        )
    }
}
