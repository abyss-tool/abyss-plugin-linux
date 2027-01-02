package com.abyss.plugin.linux.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonSkippableComposable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * 文件面板（扩展点 `abyss-plugin-linux.files` · FILE_SYSTEM）：
 * 浏览会话工作区（容器内 /workspace），经系统文档选择器导入 / 导出，
 * 支持重命名、删除、属性、文本预览与目录打包导出。
 * 所有读写都走会话的 `writeFile / readFile`（canonical 断言），不直接触碰容器路径。
 *
 * 布局（M3）：顶部一行是路径（进入子目录后左侧出现「上一级」）与刷新；文件列表通栏铺满，
 * 每行带目录 / 文件图标，更多操作在行尾菜单里；右下角的「+」负责导入文件与新建目录。
 */
@NonSkippableComposable
@Composable
internal fun FilesTab(controller: DashboardController) {
    LaunchedEffect(Unit) {
        if (!controller.fileBusy && controller.fileEntries.isEmpty()) controller.openDirectory("")
    }
    val context = androidx.compose.ui.platform.LocalContext.current
    var showNewDirectory by remember { mutableStateOf(false) }
    var newDirectoryName by remember { mutableStateOf("") }
    var pendingExport by remember { mutableStateOf<DashboardController.FileEntry?>(null) }
    var pendingExportDir by remember { mutableStateOf<DashboardController.FileEntry?>(null) }
    var renameTarget by remember { mutableStateOf<DashboardController.FileEntry?>(null) }
    var renameText by remember { mutableStateOf("") }
    var deleteTarget by remember { mutableStateOf<DashboardController.FileEntry?>(null) }
    var menuFor by remember { mutableStateOf<String?>(null) }
    var addMenu by remember { mutableStateOf(false) }
    var pendingImport by remember { mutableStateOf<List<Pair<Uri, String>>>(emptyList()) }

    // 所选文件里有与当前目录同名的：先确认再替换，不悄悄覆盖
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNullOrEmpty()) return@rememberLauncherForActivityResult
        val pairs = uris.map { it to it.displayName(context) }
        // 与导入时用同一条文件名清洗规则判断「同名」
        val clashes = pairs.map { controller.sanitizeFileName(it.second) }.filter { name -> controller.fileEntries.any { it.name == name } }
        if (clashes.isEmpty()) {
            controller.importFiles(pairs.map { it.first }, pairs.map { it.second })
        } else {
            pendingImport = pairs
        }
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val target = pendingExportDir
        pendingExportDir = null
        if (uri != null && target != null) controller.exportDirectory(joinRelative(controller.fileCwd, target.name), uri)
        pendingExport = null
    }
    val exportFileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val target = pendingExport
        pendingExport = null
        if (uri != null && target != null) controller.exportFile(joinRelative(controller.fileCwd, target.name), uri)
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                if (controller.fileCwd.isNotBlank()) {
                    TextButton(
                        onClick = { controller.openDirectory(parentOf(controller.fileCwd)) },
                        enabled = !controller.fileBusy,
                    ) { Text("上一级") }
                }
                Text(
                    text = "/${controller.fileCwd}",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(horizontal = 16.dp),
                )
                IconButton(onClick = { controller.openDirectory(controller.fileCwd) }, enabled = !controller.fileBusy) {
                    Icon(Icons.Filled.Refresh, contentDescription = "刷新")
                }
            }
            if (controller.fileBusy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

            LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                items(controller.fileEntries, key = { "${it.isDirectory}:${it.name}" }) { entry ->
                    // 列表项各自是重组范围：读一下刷新计数，控制器字段变了这一行才会重组
                    controller.revision.intValue
                    val relative = joinRelative(controller.fileCwd, entry.name)
                    ListItem(
                        modifier = Modifier.clickable(enabled = !controller.fileBusy) {
                            if (entry.isDirectory) controller.openDirectory(relative) else controller.previewText(entry)
                        },
                        leadingContent = {
                            Icon(
                                imageVector = if (entry.isDirectory) FolderIcon else FileIcon,
                                contentDescription = if (entry.isDirectory) "目录" else "文件",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        headlineContent = { Text(entry.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        supportingContent = { Text(if (entry.isDirectory) "目录" else formatBytes(entry.sizeBytes)) },
                        trailingContent = {
                            controller.revision.intValue
                            Box {
                                IconButton(onClick = { menuFor = entry.name }, enabled = !controller.fileBusy) {
                                    Icon(Icons.Filled.MoreVert, contentDescription = "更多操作")
                                }
                                DropdownMenu(expanded = menuFor == entry.name, onDismissRequest = { menuFor = null }) {
                                    if (entry.isDirectory) {
                                        DropdownMenuItem(
                                            text = { Text("打包导出（tar.gz）") },
                                            onClick = {
                                                menuFor = null
                                                pendingExportDir = entry
                                                exportLauncher.launch("${entry.name}.tar.gz")
                                            },
                                        )
                                    } else {
                                        DropdownMenuItem(
                                            text = { Text("导出") },
                                            onClick = {
                                                menuFor = null
                                                pendingExport = entry
                                                exportFileLauncher.launch(entry.name)
                                            },
                                        )
                                        DropdownMenuItem(text = { Text("预览") }, onClick = { menuFor = null; controller.previewText(entry) })
                                    }
                                    DropdownMenuItem(
                                        text = { Text("重命名") },
                                        onClick = {
                                            menuFor = null
                                            renameTarget = entry
                                            renameText = entry.name
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text("属性") },
                                        onClick = {
                                            menuFor = null
                                            controller.statEntry(entry)
                                        },
                                    )
                                    DropdownMenuItem(text = { Text("删除") }, onClick = { menuFor = null; deleteTarget = entry })
                                }
                            }
                        },
                    )
                }
                if (controller.fileEntries.isEmpty() && !controller.fileBusy) {
                    item { EmptyNote("空目录。点右下角的「+」导入文件或新建目录。") }
                }
            }
            if (controller.fileLog.isNotBlank()) {
                Text(
                    text = controller.fileLog,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }

        Box(modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp)) {
            FloatingActionButton(onClick = { if (!controller.fileBusy) addMenu = true }) {
                Icon(Icons.Filled.Add, contentDescription = "导入文件或新建目录")
            }
            DropdownMenu(expanded = addMenu, onDismissRequest = { addMenu = false }) {
                DropdownMenuItem(
                    text = { Text("导入文件") },
                    onClick = {
                        addMenu = false
                        importLauncher.launch(arrayOf("*/*"))
                    },
                )
                DropdownMenuItem(
                    text = { Text("新建目录") },
                    onClick = {
                        addMenu = false
                        showNewDirectory = true
                    },
                )
            }
        }
    }

    if (pendingImport.isNotEmpty()) {
        val clashes = pendingImport.map { controller.sanitizeFileName(it.second) }.filter { name -> controller.fileEntries.any { it.name == name } }
        AlertDialog(
            onDismissRequest = { pendingImport = emptyList() },
            title = { Text("替换同名文件？") },
            text = { Text("当前目录里已经有：${clashes.joinToString("、")}。继续导入会覆盖它们，且无法恢复。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        val pairs = pendingImport
                        pendingImport = emptyList()
                        controller.importFiles(pairs.map { it.first }, pairs.map { it.second })
                    },
                ) { Text("替换并导入") }
            },
            dismissButton = { TextButton(onClick = { pendingImport = emptyList() }) { Text("取消") } },
        )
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

    renameTarget?.let { entry ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("重命名") },
            text = {
                OutlinedTextField(value = renameText, onValueChange = { renameText = it }, singleLine = true, label = { Text("新名称") })
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        controller.renameEntry(entry, renameText)
                        renameTarget = null
                    },
                ) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { renameTarget = null }) { Text("取消") } },
        )
    }

    deleteTarget?.let { entry ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除 ${entry.name}？") },
            text = { Text(if (entry.isDirectory) "目录及其全部内容将被删除，且无法恢复。" else "文件将被删除，且无法恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    controller.deleteEntry(entry)
                    deleteTarget = null
                }) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("取消") } },
        )
    }

    controller.fileStat?.let { stat ->
        AlertDialog(
            onDismissRequest = { controller.dismissStat() },
            title = { Text(stat.name) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("类型：${if (stat.isDirectory) "目录" else if (stat.isLink) "符号链接" else "文件"}")
                    Text("大小：${formatBytes(stat.sizeBytes)}")
                    Text("权限：${stat.permission}")
                    Text("路径：/${joinRelative(controller.fileCwd, stat.name)}")
                }
            },
            confirmButton = { TextButton(onClick = { controller.dismissStat() }) { Text("关闭") } },
        )
    }

    controller.preview?.let { (name, content) ->
        AlertDialog(
            onDismissRequest = { controller.dismissPreview() },
            title = { Text(name) },
            text = {
                Text(
                    text = if (content.isEmpty()) "（空文件）" else content,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.verticalScroll(rememberScrollState()).padding(vertical = 4.dp),
                )
            },
            confirmButton = { TextButton(onClick = { controller.dismissPreview() }) { Text("关闭") } },
        )
    }
}

/** 目录图标（自绘的简单形状；图标库 core 集里没有目录 / 文件图标）。 */
private val FolderIcon: ImageVector by lazy {
    ImageVector.Builder(name = "Folder", defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f).apply {
        addPath(
            pathData = addPathNodes("M3 7a2 2 0 0 1 2-2h4.2l2 2.4H19a2 2 0 0 1 2 2V17a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V7z"),
            fill = SolidColor(Color.Black),
        )
    }.build()
}

/** 文件图标（带折角的纸页轮廓）。 */
private val FileIcon: ImageVector by lazy {
    ImageVector.Builder(name = "File", defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f).apply {
        addPath(
            pathData = addPathNodes("M5 3.5A1.5 1.5 0 0 1 6.5 2h7L19 7.5v13a1.5 1.5 0 0 1-1.5 1.5h-11A1.5 1.5 0 0 1 5 20.5v-17z"),
            fill = SolidColor(Color.Black),
        )
    }.build()
}

private fun parentOf(relative: String): String = relative.substringBeforeLast('/', "")

private fun joinRelative(base: String, child: String): String = if (base.isBlank()) child else "$base/$child"

internal fun formatBytes(bytes: Long): String = when {
    bytes >= 1L shl 30 -> "%.1f GB".format(bytes.toDouble() / (1L shl 30))
    bytes >= 1L shl 20 -> "%.1f MB".format(bytes.toDouble() / (1L shl 20))
    bytes >= 1L shl 10 -> "%.1f KB".format(bytes.toDouble() / (1L shl 10))
    else -> "$bytes B"
}

/** 文档选择器返回的 content:// Uri 的显示名（取不到时退回路径末段，不猜内容）。 */
private fun Uri.displayName(context: Context): String {
    val name = runCatching {
        context.contentResolver.query(this, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()
    return name?.takeIf { it.isNotBlank() } ?: lastPathSegment.orEmpty()
}
