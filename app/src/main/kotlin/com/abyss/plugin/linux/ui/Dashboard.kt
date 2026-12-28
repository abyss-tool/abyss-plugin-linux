package com.abyss.plugin.linux.ui

import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material.icons.filled.List
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.abyss.plugin.linux.asset.ApkMirror
import com.abyss.plugin.linux.asset.BundledAssets
import com.abyss.plugin.linux.probe.EngineProbe
import com.abyss.plugin.linux.runtime.RuntimeKernel
import com.abyss.plugin.linux.runtime.api.RuntimeDomain
import com.abyss.plugin.linux.runtime.api.RuntimeInfo
import com.abyss.plugin.linux.runtime.api.HostContractActions
import com.abyss.plugin.linux.runtime.api.ShizukuAuthState

/**
 * 面板入口：状态 / 终端 / 软件包 / 文件 / 关于五个页签。
 *
 * 扩展点承载（abyss-extension-v1）：宿主经 `ACTION_EXTENSION_OPEN` + `extensionId` extra
 * 直接打开某个面板（见 [DashTab.fromIntent]）；不带动作串时从「状态」页进入。
 */
class MainActivity : ComponentActivity() {

    private val frame = mutableIntStateOf(0)
    private val initialTab = mutableIntStateOf(DashTab.STATUS.index)
    private lateinit var controller: DashboardController

    override fun onStart() {
        super.onStart()
        // N-APR-001：每次回前台重查（ContentObserver 负责停驻实时刷新）。
        com.abyss.plugin.linux.appearance.AppearanceClientHub.shared.refresh(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        controller = DashboardController(RuntimeKernel.get(this), this) { frame.intValue++ }
        initialTab.intValue = DashTab.fromIntent(intent)
        // N-APR-001：外观快照刷新（冷启动吃缓存首帧，Provider 结果随后覆盖）。
        com.abyss.plugin.linux.appearance.AppearanceClientHub.shared.refresh(this)
        setContent {
            com.abyss.plugin.linux.appearance.AbyssAppearanceTheme(
                client = com.abyss.plugin.linux.appearance.AppearanceClientHub.shared,
            ) {
                Dashboard(controller, frame.intValue, initialTab.intValue)
            }
        }
        controller.prepare()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        initialTab.intValue = DashTab.fromIntent(intent)
    }

    override fun onDestroy() {
        controller.close()
        super.onDestroy()
    }
}

/** 面板页签；[extensionId] 是该面板对应的扩展声明 id（plugin.json.extensions[]）。 */
internal enum class DashTab(val index: Int, val label: String, val icon: ImageVector, val extensionId: String) {
    STATUS(0, "状态", Icons.Filled.Home, "abyss-plugin-linux.status"),
    TERMINAL(1, "终端", Icons.Filled.Build, "abyss-plugin-linux.terminal"),
    PACKAGES(2, "软件包", Icons.Filled.ShoppingCart, "abyss-plugin-linux.packages"),
    FILES(3, "文件", Icons.Filled.List, "abyss-plugin-linux.files"),
    ABOUT(4, "关于", Icons.Filled.Info, "abyss-plugin-linux.about");

    companion object {
        /** 由打开面板的 Intent 解析初始页签：扩展点动作串按 extensionId 路由，未知 id 回到「状态」。 */
        fun fromIntent(intent: Intent?): Int {
            if (intent?.action != HostContractActions.ACTION_EXTENSION_OPEN) return STATUS.index
            val id = intent.getStringExtra(HostContractActions.EXTRA_EXTENSION_ID)
            return entries.firstOrNull { it.extensionId == id }?.index ?: STATUS.index
        }
    }
}

// N-APR-001：本文件原 AbyssTheme（系统暗色 + Android 12 动态取色 + 自写双板）
// 已由 appearance/AbyssAppearanceTheme.kt 接管（宿主外观快照唯一事实源）；
// 旧入口删除以防双事实源（门禁 tools/appearance_follow_gate.py M3）。

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Dashboard(controller: DashboardController, frame: Int, initialTab: Int = DashTab.STATUS.index) {
    val tab = remember { mutableIntStateOf(initialTab) }
    val snackbar = remember { SnackbarHostState() }
    var showMirrorDialog by remember { mutableStateOf(false) }
    var showResetDialog by remember { mutableStateOf(false) }
    val shownMessage = remember { mutableStateOf("") }

    // 宿主经扩展点动作串再次打开面板（onNewIntent）时切到对应页签。
    LaunchedEffect(initialTab) { tab.intValue = initialTab }

    LaunchedEffect(frame) {
        val current = controller.message
        if (current.isNotEmpty() && current != shownMessage.value) {
            shownMessage.value = current
            snackbar.showSnackbar(current)
            controller.clearMessage()
        }
    }

    val currentTab = DashTab.entries.firstOrNull { it.index == tab.intValue } ?: DashTab.STATUS
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(currentTab.label) },
                actions = {
                    IconButton(onClick = { controller.reprobe() }, enabled = !controller.busy) {
                        Icon(Icons.Filled.Refresh, contentDescription = "重新自检")
                    }
                    if (controller.busy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp).padding(end = 12.dp),
                            strokeWidth = 2.dp,
                        )
                    }
                },
            )
        },
        bottomBar = {
            NavigationBar {
                DashTab.entries.forEach { item ->
                    NavigationBarItem(
                        selected = tab.intValue == item.index,
                        onClick = { tab.intValue = item.index },
                        icon = { Icon(item.icon, contentDescription = item.label) },
                        label = { Text(item.label) },
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        androidx.compose.foundation.layout.Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            when (tab.intValue) {
                DashTab.TERMINAL.index -> TerminalTab(controller)
                DashTab.PACKAGES.index -> PackagesTab(controller)
                DashTab.FILES.index -> FilesTab(controller)
                DashTab.ABOUT.index -> AboutTab(controller.info)
                else -> StatusTab(
                    controller,
                    onMirrorClick = { showMirrorDialog = true },
                    onResetClick = { showResetDialog = true },
                )
            }
        }
    }

    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            title = { Text("重置运行环境？") },
            text = {
                Text(
                    "将关闭全部会话并删除已解包的 PRoot 引擎与 Alpine 根文件系统（含已安装的软件包与工作区文件），" +
                        "下次启动重新解包并校验。面板设置（镜像源、字号等）会保留。",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResetDialog = false
                        controller.resetEnvironment()
                    },
                ) { Text("重置") }
            },
            dismissButton = { TextButton(onClick = { showResetDialog = false }) { Text("取消") } },
        )
    }

    if (showMirrorDialog) {
        AlertDialog(
            onDismissRequest = { showMirrorDialog = false },
            title = { Text("apk 镜像源") },
            text = {
                Column {
                    ApkMirror.entries.forEach { option ->
                        ListItem(
                            leadingContent = {
                                RadioButton(
                                    selected = controller.mirror == option,
                                    onClick = {
                                        controller.setMirror(option)
                                        showMirrorDialog = false
                                    },
                                )
                            },
                            headlineContent = { Text(option.label) },
                            supportingContent = { Text(option.baseUrl) },
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("切换后会重写容器内的 /etc/apk/repositories，下次安装软件包时生效。")
                }
            },
            confirmButton = {
                TextButton(onClick = { showMirrorDialog = false }) { Text("关闭") }
            },
        )
    }
}

@Composable
private fun StatusTab(controller: DashboardController, onMirrorClick: () -> Unit, onResetClick: () -> Unit) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { HeroCard(controller) }
        item { PayloadCard(controller, onResetClick) }
        item { StorageCard(controller) }
        item { HostCard(controller) }
        item { DomainCard(controller.info) }
        item { ShizukuCard(controller) }
        item { SettingsCard(controller, onMirrorClick) }
    }
}

/** 首屏总览：一句话说明运行环境现在能不能用，以及下一步该做什么。 */
@Composable
private fun HeroCard(controller: DashboardController) {
    val info = controller.info
    val decision = controller.decision
    val ready = info.assetsReady && decision?.level == EngineProbe.Level.SANDBOX
    val degraded = info.assetsReady && decision?.level == EngineProbe.Level.SHELL
    val (title, subtitle) = when {
        !info.assetsReady -> "正在安装内置组件" to "首次启动需要解包并校验 PRoot 引擎与 Alpine 根文件系统，请稍候。"
        ready -> "Linux 运行环境已就绪" to "应用沙箱内可直接使用终端、软件包与文件面板。"
        degraded -> "运行环境可用（降级模式）" to "当前由 Shizuku 的 ADB shell 身份运行，不支持交互终端，其余功能照常。"
        decision != null -> "运行环境受阻" to decision.humanMessage
        else -> "尚未自检" to "点击右上角刷新或「安装 / 校验」开始。"
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.headlineSmall)
            Text(subtitle, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun PayloadCard(controller: DashboardController, onResetClick: () -> Unit) {
    val info = controller.info
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("内置组件", style = MaterialTheme.typography.titleMedium)
            ListItem(
                leadingContent = { Icon(Icons.Filled.Build, contentDescription = null) },
                headlineContent = { Text("PRoot 引擎 ${BundledAssets.ENGINE_VERSION}") },
                supportingContent = {
                    Text(if (info.engineVersions.containsKey(BundledAssets.ENGINE_NAME)) "已随包安装" else "尚未安装")
                },
                trailingContent = {
                    StateBadge(ok = info.engineVersions.isNotEmpty(), okText = "就绪", badText = "缺失")
                },
            )
            ListItem(
                leadingContent = { Icon(Icons.Filled.Home, contentDescription = null) },
                headlineContent = { Text("Alpine 根文件系统 ${BundledAssets.ROOTFS_VERSION}") },
                supportingContent = { Text("架构 aarch64 · 随 APK 分发，首次启动解包") },
                trailingContent = { StateBadge(ok = info.assetsReady, okText = "就绪", badText = "安装中") },
            )
            LinearProgressIndicator(
                progress = { if (info.assetsReady) 1f else 0.35f },
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { controller.prepare() }, enabled = !controller.busy) { Text("安装 / 校验") }
                OutlinedButton(onClick = { controller.refresh() }) { Text("刷新状态") }
                OutlinedButton(onClick = onResetClick, enabled = !controller.busy) { Text("重置环境") }
            }
        }
    }
}

/** 纯展示的状态标记：只读信息没有可触发的动作，因此不用带 onClick 的交互组件。 */
@Composable
private fun StateBadge(ok: Boolean, okText: String, badText: String) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = if (ok) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.errorContainer,
        contentColor = if (ok) {
            MaterialTheme.colorScheme.onSecondaryContainer
        } else {
            MaterialTheme.colorScheme.onErrorContainer
        },
    ) {
        Text(
            text = if (ok) okText else badText,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelMedium,
        )
    }
}

@Composable
private fun StorageCard(controller: DashboardController) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("存储占用（近似）", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = { controller.prepare() }, enabled = !controller.busy) { Text("刷新") }
            }
            Text("根文件系统 ${formatBytes(controller.storage.rootfsBytes)}（含已安装软件包）", style = MaterialTheme.typography.bodySmall)
            Text("会话工作区 ${formatBytes(controller.storage.workspaceBytes)}", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun HostCard(controller: DashboardController) {
    val decision = controller.decision
    val label = when (decision?.level) {
        EngineProbe.Level.SANDBOX -> "应用沙箱（支持交互终端）"
        EngineProbe.Level.SHELL -> "Shizuku · ADB shell（不支持交互终端）"
        EngineProbe.Level.BLOCKED -> "受阻"
        null -> "未自检"
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        ListItem(
            leadingContent = { Icon(Icons.Filled.Build, contentDescription = null) },
            headlineContent = { Text("执行宿主 · $label") },
            supportingContent = {
                Text(decision?.humanMessage ?: "尚未完成自检：点击右上角刷新或「安装 / 校验」开始")
            },
            trailingContent = {
                AssistChip(onClick = { controller.reprobe() }, label = { Text("重新自检") }, enabled = !controller.busy)
            },
        )
    }
}

@Composable
private fun DomainCard(info: RuntimeInfo) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("执行域", style = MaterialTheme.typography.titleMedium)
            info.domains.forEach { domain ->
                ListItem(
                    leadingContent = { Icon(Icons.Filled.Settings, contentDescription = null) },
                    headlineContent = { Text(domain.id.name) },
                    supportingContent = {
                        val features = domain.features.joinToString(" · ") { it.id }
                        Text(
                            when {
                                features.isNotEmpty() -> "用户态域 · $features"
                                domain.id == RuntimeDomain.UML_GUEST -> "真内核域 · 规划中（LIN-006），当前版本尚未提供"
                                else -> "完整系统域 · 规划中，当前版本尚未提供"
                            },
                        )
                    },
                )
            }
            HorizontalDivider()
            Text("HOST_API ${info.hostApi} · 插件版本 ${info.pluginVersion}", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun ShizukuCard(controller: DashboardController) {
    val state = controller.info.shizukuState
    val label = when (state) {
        ShizukuAuthState.NOT_INSTALLED -> "未安装"
        ShizukuAuthState.NOT_RUNNING -> "未运行"
        ShizukuAuthState.NOT_GRANTED -> "未授权"
        else -> "已授权"
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        ListItem(
            leadingContent = { Icon(Icons.Filled.Lock, contentDescription = null) },
            headlineContent = { Text("Shizuku · $label") },
            supportingContent = {
                Text("仅在应用沙箱内无法使用 ptrace 时启用；届时由 Shizuku 的 ADB shell 身份代为运行")
            },
            trailingContent = {
                TextButton(onClick = { controller.requestShizuku() }, enabled = state != ShizukuAuthState.NOT_INSTALLED) {
                    Text("授权")
                }
            },
        )
    }
}

@Composable
private fun SettingsCard(controller: DashboardController, onMirrorClick: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("设置", style = MaterialTheme.typography.titleMedium)
            ListItem(
                leadingContent = { Icon(Icons.Filled.Home, contentDescription = null) },
                headlineContent = { Text("apk 镜像源") },
                supportingContent = { Text(controller.mirror.label) },
                trailingContent = { TextButton(onClick = onMirrorClick) { Text("切换") } },
            )
            ListItem(
                headlineContent = { Text("优先使用 Shizuku") },
                supportingContent = { Text("沙箱自检通过时也改走 ADB shell 身份（不支持交互终端）") },
                trailingContent = {
                    Switch(checked = controller.preferShell, onCheckedChange = { controller.setPreferShell(it) })
                },
            )
            ListItem(
                headlineContent = { Text("保留会话工作区") },
                supportingContent = { Text("会话关闭后不删除 /workspace 内的文件，便于多次构建复用") },
                trailingContent = {
                    Switch(checked = controller.keepWorkspace, onCheckedChange = { controller.setKeepWorkspace(it) })
                },
            )
            ListItem(
                headlineContent = { Text("终端字号 ${controller.fontSizeSp.toInt()} sp") },
                supportingContent = { Text("调整后终端行列数自动重算") },
                trailingContent = {
                    Slider(
                        value = controller.fontSizeSp,
                        onValueChange = { controller.setFontSize(it) },
                        valueRange = DashboardController.MIN_FONT_SP..DashboardController.MAX_FONT_SP,
                        steps = ((DashboardController.MAX_FONT_SP - DashboardController.MIN_FONT_SP).toInt() - 1),
                        modifier = Modifier.width(160.dp),
                    )
                },
            )
        }
    }
}

@Composable
private fun AboutTab(info: RuntimeInfo) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Linux 运行环境", style = MaterialTheme.typography.headlineSmall)
                    Text("为其他插件提供 PRoot 用户态 Linux 会话：命令执行、交互终端、文件读写、软件包安装与常驻服务进程。")
                    Spacer(Modifier.height(4.dp))
                    // N-APR-001 · 外观同步状态条（三态诚实展示：已同步 / 同步中 / 未跟随 + 错误码）。
                    com.abyss.plugin.linux.appearance.AppearanceStatusChip(
                        client = com.abyss.plugin.linux.appearance.AppearanceClientHub.shared,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text("插件版本 ${info.pluginVersion} · HOST_API ${info.hostApi}")
                    Text("PRoot ${BundledAssets.ENGINE_VERSION}（GPL-2.0-or-later）")
                    Text("Alpine 根文件系统 ${BundledAssets.ROOTFS_VERSION}（各软件包沿用上游许可）")
                    Text("终端与进程派生助手 libabyss_linux_pty（随本插件，Apache-2.0）")
                }
            }
        }
    }
}
