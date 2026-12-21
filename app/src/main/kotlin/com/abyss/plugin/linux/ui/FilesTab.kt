package com.abyss.plugin.linux.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.unit.dp

/**
 * 文件面板（扩展点 `abyss-plugin-linux.files` · FILE_SYSTEM）：
 * 浏览会话工作区（容器内 /workspace），经系统文档选择器导入 / 导出文件。
 * 所有读写都走会话的 `writeFile / readFile`（canonical 断言），不直接触碰容器路径；
 * 目录列举走 `ls`（argv 数组）。
 */
@Composable
internal fun FilesTab(controller: DashboardController) {
    LaunchedEffect(Unit) {
        if (!controller.fileBusy && controller.fileEntries.isEmpty()) controller.openDirectory("")
    }
    val context = androidx.compose.ui.platform.LocalContext.current
    var showNewDirectory by remember { mutableStateOf(false) }
    var newDirectoryName by remember { mutableStateOf("") }
    var pendingExport by remember { mutableStateOf<String?>(null) }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) controller.importFile(uri, uri.displayName(context))
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val relative = pendingExport
        pendingExport = null
        if (uri != null && relative != null) controller.exportFile(relative, uri)
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("文件 · /${controller.fileCwd}", style = MaterialTheme.typography.titleMedium)
        Text(
            "这里是 Linux 会话的工作区（容器内 /workspace），与终端面板共享同一目录。",
            style = MaterialTheme.typography.bodySmall,
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = { importLauncher.launch(arrayOf("*/*")) },
                enabled = !controller.fileBusy,
            ) { Text("导入文件") }
            OutlinedButton(onClick = { showNewDirectory = true }, enabled = !controller.fileBusy) { Text("新建目录") }
            OutlinedButton(
                onClick = { controller.openDirectory(controller.fileCwd) },
                enabled = !controller.fileBusy,
            ) { Text("刷新") }
            if (controller.fileCwd.isNotBlank()) {
                TextButton(
                    onClick = { controller.openDirectory(parentOf(controller.fileCwd)) },
                    enabled = !controller.fileBusy,
                ) { Text("上一级") }
            }
        }
        if (controller.fileBusy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

        LazyColumn(modifier = Modifier.weight(1f)) {
            items(controller.fileEntries, key = { "${it.first}:${it.second}" }) { (isDirectory, name) ->
                val relative = joinRelative(controller.fileCwd, name)
                ListItem(
                    modifier = if (isDirectory) {
                        Modifier.clickable(enabled = !controller.fileBusy) { controller.openDirectory(relative) }
                    } else {
                        Modifier
                    },
                    headlineContent = { Text(if (isDirectory) "📁 $name" else name) },
                    supportingContent = { Text(if (isDirectory) "目录" else "文件") },
                    trailingContent = {
                        if (!isDirectory) {
                            TextButton(
                                onClick = {
                                    pendingExport = relative
                                    exportLauncher.launch(name)
                                },
                                enabled = !controller.fileBusy,
                            ) { Text("导出") }
                        }
                    },
                )
            }
        }
        if (controller.fileLog.isNotBlank()) {
            HorizontalDivider()
            Text(text = controller.fileLog, style = MaterialTheme.typography.bodySmall, maxLines = 4)
        }
    }

    if (showNewDirectory) {
        AlertDialog(
            onDismissRequest = { showNewDirectory = false },
            title = { Text("新建目录") },
            text = {
                OutlinedTextField(
                    value = newDirectoryName,
                    onValueChange = { newDirectoryName = it },
                    singleLine = true,
                    label = { Text("目录名") },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        controller.createDirectory(newDirectoryName)
                        newDirectoryName = ""
                        showNewDirectory = false
                    },
                ) { Text("创建") }
            },
            dismissButton = { TextButton(onClick = { showNewDirectory = false }) { Text("取消") } },
        )
    }
}

private fun parentOf(relative: String): String = relative.substringBeforeLast('/', "")

private fun joinRelative(base: String, child: String): String = if (base.isBlank()) child else "$base/$child"

/** 文档选择器返回的 content:// Uri 的显示名（取不到时退回路径末段，不猜内容）。 */
private fun Uri.displayName(context: Context): String {
    val name = runCatching {
        context.contentResolver.query(this, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()
    return name?.takeIf { it.isNotBlank() } ?: lastPathSegment.orEmpty()
}
