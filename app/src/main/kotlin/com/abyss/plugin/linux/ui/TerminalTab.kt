package com.abyss.plugin.linux.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp

/**
 * 自带终端：会话由插件自己作 driver 打开，PTY 主端直接在这里读写。
 * 当前宿主不支持 PTY（Shizuku 身份）时只显示提示。
 */
@Composable
internal fun TerminalTab(controller: DashboardController) {
    // 自检占用后台线程（busy）时稍后重试：原实现只在首次组合时尝试一次，
    // 撞上 busy 就永远停在「终端未就绪」的转圈上，只能手动点「重连」。
    LaunchedEffect(controller.busy, controller.terminalReady) {
        if (!controller.terminalReady && !controller.busy) controller.startTerminal()
    }
    var input by remember { mutableStateOf("") }

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("交互终端（PRoot · Alpine）", style = MaterialTheme.typography.titleMedium)
        HorizontalDivider()
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            // 新输出到达时自动滚到底部（原先停在顶部，用户要手动下滑才能看到最新一行）。
            val scroll = rememberScrollState()
            LaunchedEffect(controller.terminalText) {
                scroll.scrollTo(scroll.maxValue)
            }
            Text(
                text = controller.terminalText.ifEmpty { "终端未就绪" },
                modifier = Modifier.fillMaxSize().verticalScroll(scroll),
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
            )
            if (!controller.terminalReady) {
                CircularProgressIndicator(Modifier.align(Alignment.Center))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.weight(1f),
                label = { Text("输入命令后回车") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(
                    onSend = {
                        controller.sendCommand(input)
                        input = ""
                    },
                ),
            )
            Button(
                onClick = {
                    controller.sendCommand(input)
                    input = ""
                },
                enabled = controller.terminalReady,
            ) { Text("发送") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { controller.sendInterrupt() },
                enabled = controller.terminalReady && !controller.terminalPiped,
            ) { Text("Ctrl-C") }
            OutlinedButton(onClick = { controller.clearTerminal() }) { Text("清屏") }
            if (controller.terminalPiped) {
                Text(
                    "单命令模式：当前宿主不支持交互终端，命令逐条执行",
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            OutlinedButton(onClick = { controller.startTerminal() }, enabled = !controller.busy) { Text("重连") }
        }
    }
}
