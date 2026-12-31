package com.abyss.plugin.linux.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.abyss.plugin.linux.asset.BundledAssets

/**
 * 软件包面板（扩展点 `abyss-plugin-linux.packages` · WORKSPACE_PANEL）：
 * 把 `apk search / add / del / info / update / upgrade` 包装成可视化操作。
 * 列表分「已安装 / 搜索结果」两页，名称 / 版本 / 描述结构化展示；包操作的输出流式显示在底部
 * 日志区（显示**末尾**若干行 —— apk 的结论与错误都在最后），卸载需确认。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PackagesTab(controller: DashboardController) {
    LaunchedEffect(Unit) {
        if (!controller.packageBusy && controller.installedPackages.isEmpty()) controller.refreshInstalledPackages()
    }
    var query by remember { mutableStateOf("") }
    var mode by remember { mutableIntStateOf(0) }
    var uninstallTarget by remember { mutableStateOf<DashboardController.PackageRow?>(null) }

    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.weight(1f),
                label = { Text("搜索软件包（如 curl nginx python3）") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(
                    onSearch = {
                        controller.searchPackages(query)
                        mode = 1
                    },
                ),
            )
            Button(
                onClick = {
                    controller.searchPackages(query)
                    mode = 1
                },
                enabled = !controller.packageBusy && query.isNotBlank(),
            ) { Text("搜索") }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { controller.updateIndex() }, enabled = !controller.packageBusy) { Text("更新索引") }
            OutlinedButton(onClick = { controller.upgradeAll() }, enabled = !controller.packageBusy) { Text("全部升级") }
            Text(
                text = "Alpine ${BundledAssets.ROOTFS_VERSION} · ${controller.mirror.label}",
                style = MaterialTheme.typography.labelSmall,
            )
        }
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            SegmentedButton(
                selected = mode == 0,
                onClick = { mode = 0 },
                shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
            ) { Text("已安装 ${controller.installedPackages.size}") }
            SegmentedButton(
                selected = mode == 1,
                onClick = { mode = 1 },
                shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
            ) { Text("搜索结果 ${controller.packageResults.size}") }
        }
        if (controller.packageBusy) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                LinearProgressIndicator(modifier = Modifier.weight(1f))
                Text(
                    text = " ${controller.packageAction}…",
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }

        val rows = if (mode == 0) controller.installedPackages else controller.packageResults
        LazyColumn(modifier = Modifier.weight(1f)) {
            items(rows, key = { "$mode:${it.name}" }) { row ->
                ListItem(
                    headlineContent = { Text(row.name) },
                    supportingContent = {
                        Column {
                            Text("版本 ${row.version}", style = MaterialTheme.typography.bodySmall)
                            if (row.description.isNotBlank()) Text(row.description, style = MaterialTheme.typography.bodySmall)
                        }
                    },
                    trailingContent = {
                        if (row.installed) {
                            TextButton(onClick = { uninstallTarget = row }, enabled = !controller.packageBusy) {
                                Text("卸载")
                            }
                        } else {
                            TextButton(onClick = { controller.installPackage(row.name) }, enabled = !controller.packageBusy) {
                                Text("安装")
                            }
                        }
                    },
                )
                HorizontalDivider()
            }
            if (rows.isEmpty()) {
                item {
                    Text(
                        text = if (mode == 0) {
                            if (controller.packageBusy) "正在读取已安装列表……" else "还没有安装额外软件包（Alpine 自带 busybox 与 apk）"
                        } else if (query.isBlank()) {
                            "输入关键词后搜索"
                        } else if (controller.packageIndexReady) {
                            "没有匹配的软件包"
                        } else {
                            "没有匹配的软件包 —— 软件包索引可能还没下载，先点「更新索引」"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(vertical = 16.dp),
                    )
                }
            }
        }
        if (controller.packageLog.isNotBlank()) {
            HorizontalDivider()
            // 显示日志尾部：apk 的结论 / 报错在最后几行，此前固定显示开头会把结论截掉
            Text(
                text = controller.packageLog.trimEnd().lines().takeLast(LOG_TAIL_LINES).joinToString("\n"),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 140.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 6.dp),
            )
        }
    }

    uninstallTarget?.let { row ->
        AlertDialog(
            onDismissRequest = { uninstallTarget = null },
            title = { Text("卸载 ${row.name}？") },
            text = { Text("依赖它的其他软件包可能一并被移除。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        controller.uninstallPackage(row.name)
                        uninstallTarget = null
                    },
                ) { Text("卸载") }
            },
            dismissButton = { TextButton(onClick = { uninstallTarget = null }) { Text("取消") } },
        )
    }
}

/** 日志区默认展示的末尾行数。 */
private const val LOG_TAIL_LINES = 8
