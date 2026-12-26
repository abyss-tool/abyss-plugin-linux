package com.abyss.plugin.linux.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp

/**
 * 终端页签：网格绘制的终端视图（[TerminalScreen]）+ 附加按键栏；当前宿主不支持 PTY
 * （Shizuku 壳身份）时降级为单命令模式，底部提供命令输入框。
 */
@Composable
internal fun TerminalTab(controller: DashboardController) {
    // 自检占用后台线程（busy）时稍后重试，而不是永远停在「未就绪」的转圈上。
    LaunchedEffect(controller.busy, controller.terminalReady) {
        if (!controller.terminalReady && !controller.busy) controller.startTerminal()
    }
    var command by remember { mutableStateOf("") }
    val cols: Int
    val rows: Int
    synchronized(controller.terminal) {
        cols = controller.terminal.cols
        rows = controller.terminal.rows
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (controller.terminalPiped) "单命令模式 · 当前宿主不支持交互终端" else "交互终端 · $cols×$rows",
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { controller.clearTerminal() }) { Text("清屏") }
            TextButton(onClick = { controller.startTerminal() }, enabled = !controller.busy) { Text("重连") }
        }
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            TerminalScreen(controller, modifier = Modifier.fillMaxSize())
            if (!controller.terminalReady) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface.copy(alpha = 0.6f)) {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        CircularProgressIndicator()
                        Text(
                            text = if (controller.busy) "正在安装内置组件并自检……" else "正在连接 Alpine 容器……",
                            modifier = Modifier.padding(top = 12.dp),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
        }
        if (controller.terminalPiped) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = command,
                    onValueChange = { command = it },
                    modifier = Modifier.weight(1f),
                    label = { Text("输入命令后回车") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(
                        onSend = {
                            controller.sendInput(command + "\n")
                            command = ""
                        },
                    ),
                )
                Button(
                    onClick = {
                        controller.sendInput(command + "\n")
                        command = ""
                    },
                    enabled = controller.terminalReady,
                ) { Text("执行") }
            }
        }
    }
}
