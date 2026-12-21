package com.abyss.plugin.linux.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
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
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.abyss.plugin.linux.asset.BundledAssets

/**
 * 软件包面板（扩展点 `abyss-plugin-linux.packages` · WORKSPACE_PANEL）：
 * 把 `apk search / add / del / info` 包装成可视化操作 —— 比让用户在终端里
 * 敲命令友好，也仍然走同一条会话（argv 数组，不拼接 shell 字符串）。
 */
@Composable
internal fun PackagesTab(controller: DashboardController) {
    LaunchedEffect(Unit) {
        if (!controller.packageBusy && controller.installedPackages.isEmpty()) controller.refreshInstalledPackages()
    }
    var query by remember { mutableStateOf("") }

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("软件包（apk · Alpine ${BundledAssets.ROOTFS_VERSION}）", style = MaterialTheme.typography.titleMedium)
        Text(
            "软件包安装在容器自己的根文件系统里，与 Android 系统相互隔离；重置运行环境会一并清除。",
            style = MaterialTheme.typography.bodySmall,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.weight(1f),
                label = { Text("搜索软件包（如 curl nginx）") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { controller.searchPackages(query) }),
            )
            Button(onClick = { controller.searchPackages(query) }, enabled = !controller.packageBusy) { Text("搜索") }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "已安装 ${controller.installedPackages.size} 个",
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(
                onClick = { controller.refreshInstalledPackages() },
                enabled = !controller.packageBusy,
            ) { Text("刷新") }
        }
        if (controller.packageBusy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

        LazyColumn(modifier = Modifier.weight(1f)) {
            items(controller.packageResults, key = { "r:$it" }) { line ->
                val token = line.substringBefore(' ').trim()
                val name = packageNameOf(token)
                ListItem(
                    headlineContent = { Text(name) },
                    supportingContent = { Text(line.substringAfter(' ', "").trim()) },
                    trailingContent = {
                        OutlinedButton(
                            onClick = { controller.installPackage(name) },
                            enabled = !controller.packageBusy,
                        ) { Text("安装") }
                    },
                )
            }
            items(controller.installedPackages, key = { "i:$it" }) { name ->
                ListItem(
                    headlineContent = { Text(name) },
                    trailingContent = {
                        OutlinedButton(
                            onClick = { controller.uninstallPackage(name) },
                            enabled = !controller.packageBusy,
                        ) { Text("卸载") }
                    },
                )
            }
        }
        if (controller.packageLog.isNotBlank()) {
            HorizontalDivider()
            Text(
                text = controller.packageLog,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 6,
            )
        }
    }
}

/** `apk search` 输出的首个词是 `名字-版本`（如 `nginx-1.26.3-r0`）；安装用去掉版本段的名字。 */
internal fun packageNameOf(token: String): String = token.replace(Regex("-[0-9][^ ]*$"), "").ifBlank { token }
