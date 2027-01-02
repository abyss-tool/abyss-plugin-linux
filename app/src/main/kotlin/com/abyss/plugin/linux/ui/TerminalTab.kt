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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonSkippableComposable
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
 * 终端页签：网格绘制的终端视图（[TerminalScreen]）+ 附加按键栏；当前执行方式不支持 PTY
 * （Shizuku 壳身份）时降级为单命令模式，底部提供命令输入框。
 *
 * 打开失败且不会自动恢复时（例如运行环境受阻）显示原因与下一步动作，不再原地转圈。
 */
@NonSkippableComposable
@Composable
internal fun TerminalTab(controller: DashboardController, onOpenSettings: () -> Unit) {
    // 自检占用后台线程（busy）时稍后重试；打开失败（terminalError 非空）时停止自动重试，
    // 由用户点「重试」或去设置页处理后再连。
    LaunchedEffect(controller.busy, controller.terminalReady, controller.terminalError) {
        if (!controller.terminalReady && controller.terminalError == null && !controller.busy) controller.startTerminal()
    }
    var command by remember { mutableStateOf("") }

    // 标题与操作（清屏 / 重启 Shell / 跳过动画）在顶栏，页面里不再重复一行状态文字
    Column(modifier = Modifier.fillMaxSize()) {
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            // 单命令模式没有逐键输入：终端网格不再承接软键盘，命令一律从下方输入框发出
            TerminalScreen(
                controller,
                inputEnabled = !controller.terminalPiped,
                volumeDownAsCtrl = controller.volumeDownAsCtrl,
                modifier = Modifier.fillMaxSize(),
            )
            val error = controller.terminalError
            val connectingText = if (controller.installing) "正在安装 ${controller.distro.label}……" else "正在连接 ${controller.distro.label}……"
            when {
                error != null -> BlockingOverlay(
                    message = error,
                    actions = {
                        controller.revision.intValue
                        OutlinedButton(onClick = { controller.startTerminal() }, enabled = !controller.busy) { Text("重试") }
                        Button(onClick = onOpenSettings) { Text("查看设置") }
                    },
                )
                // 启动动画期间不盖加载层：动画本身就是在等连接
                !controller.terminalReady && !controller.splashPlaying -> Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.6f),
                ) {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        CircularProgressIndicator()
                        Text(
                            text = connectingText,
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
                controller.revision.intValue
                OutlinedTextField(
                    value = command,
                    onValueChange = { command = it },
                    modifier = Modifier.weight(1f),
                    label = { Text("输入命令后回车（单命令模式，不支持交互终端）") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(
                        onSend = {
                            controller.sendText(command + "\n")
                            command = ""
                        },
                    ),
                )
                Button(
                    onClick = {
                        controller.sendText(command + "\n")
                        command = ""
                    },
                    enabled = controller.terminalReady,
                ) { Text("执行") }
            }
        }
    }
}

/** 终端打不开时的说明层：原因 + 下一步（不再显示无限转圈）。 */
@Composable
private fun BlockingOverlay(message: String, actions: @Composable () -> Unit) {
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f)) {
        Column(
            modifier = Modifier.fillMaxSize().padding(24.dp).verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text("终端暂时无法打开", style = MaterialTheme.typography.titleMedium)
            Text(
                text = message,
                modifier = Modifier.padding(top = 8.dp, bottom = 16.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { actions() }
        }
    }
}
