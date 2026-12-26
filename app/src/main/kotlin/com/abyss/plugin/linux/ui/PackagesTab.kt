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
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.abyss.plugin.linux.asset.BundledAssets

/**
 * 软件包面板（扩展点 `abyss-plugin-linux.packages` · WORKSPACE_PANEL）：
 * 把 `apk search / add / del / info / update / upgrade` 包装成可视化操作。
 * 列表分「已安装 / 搜索结果」两页，名称 / 版本 / 描述结构化展示。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PackagesTab(controller: DashboardController) {
    LaunchedEffect(Unit) {
        if (!controller.packageBusy && controller.installedPackages.isEmpty()) controller.refreshInstalledPackages()
    }
    var query by remember { mutableStateOf("") }
    var mode by remember { mutableIntStateOf(0) }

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
        if (controller.packageBusy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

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
                            TextButton(onClick = { controller.uninstallPackage(row.name) }, enabled = !controller.packageBusy) {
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
                            if (controller.packageBusy) "正在读取已安装列表……" else "还没有已安装的软件包"
                        } else if (query.isBlank()) {
                            "输入关键词后搜索"
                        } else {
                            "没有匹配的软件包（可先「更新索引」再试）"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(vertical = 16.dp),
                    )
                }
            }
        }
        if (controller.packageLog.isNotBlank()) {
            HorizontalDivider()
            Text(
                text = controller.packageLog,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 6,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }
    }
}
