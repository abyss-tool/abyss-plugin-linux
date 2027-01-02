package com.abyss.plugin.linux.ui

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material3.AlertDialog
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
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.abyss.plugin.linux.asset.ApkMirror
import com.abyss.plugin.linux.asset.Distro
import com.abyss.plugin.linux.runtime.PhantomProcessGuard
import com.abyss.plugin.linux.asset.BundledAssets
import com.abyss.plugin.linux.probe.EngineProbe
import com.abyss.plugin.linux.runtime.RuntimeKernel
import com.abyss.plugin.linux.runtime.api.HostContractActions
import com.abyss.plugin.linux.runtime.api.RuntimeInfo
import com.abyss.plugin.linux.runtime.api.ShizukuAuthState

/**
 * 面板入口：终端 / 轚件包 / 文件 / 设置四个页签，默认落在终端。
 *
 * 扩展点承载（abyss-extension-v1）：宿主经 `ACTION_EXTENSION_OPEN` + `extensionId` extra
 * 直接打开某个面板（见 [DashTab.fromIntent]）；「环境状态」「关于与许可」两个扩展都落到设置页。
 */
class MainActivity : ComponentActivity() {

    private val frame = mutableIntStateOf(0)
    private val initialTab = mutableIntStateOf(DashTab.TERMINAL.index)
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
        // 只断开终端并停掉后台线程；会话与工作区由进程级 RuntimeKernel 保留，下次打开直接复用。
        controller.close()
        super.onDestroy()
    }
}

/** 面板页签；[extensionIds] 是落在该页签的扩展声明 id（plugin.json.extensions[]）。 */
internal enum class DashTab(val index: Int, val label: String, val icon: ImageVector, val extensionIds: Set<String>) {
    TERMINAL(0, "终端", Icons.Filled.Build, setOf("abyss-plugin-linux.terminal")),
    PACKAGES(1, "软件包", Icons.Filled.ShoppingCart, setOf("abyss-plugin-linux.packages")),
    FILES(2, "文件", Icons.Filled.List, setOf("abyss-plugin-linux.files")),
    SETTINGS(3, "设置", Icons.Filled.Settings, setOf("abyss-plugin-linux.status", "abyss-plugin-linux.about"));

    companion object {
        /** 由打开面板的 Intent 解析初始页签：扩展点动作串按 extensionId 路由，未知 id 回到「终端」。 */
        fun fromIntent(intent: Intent?): Int {
            if (intent?.action != HostContractActions.ACTION_EXTENSION_OPEN) return TERMINAL.index
            val id = intent.getStringExtra(HostContractActions.EXTRA_EXTENSION_ID)
            return entries.firstOrNull { id in it.extensionIds }?.index ?: TERMINAL.index
        }
    }
}

// N-APR-001：本文件原 AbyssTheme（系统暗色 + Android 12 动态取色 + 自写双板）
// 已由 appearance/AbyssAppearanceTheme.kt 接管（宿主外观快照唯一事实源）；
// 旧入口删除以防双事实源（门禁 tools/appearance_follow_gate.py M3）。

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Dashboard(controller: DashboardController, frame: Int, initialTab: Int = DashTab.TERMINAL.index) {
    val tab = remember { mutableIntStateOf(initialTab) }
    val snackbar = remember { SnackbarHostState() }
    var showMirrorDialog by remember { mutableStateOf(false) }
    var showDistroDialog by remember { mutableStateOf(false) }
    var pendingDistro by remember { mutableStateOf<Distro?>(null) }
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

    val currentTab = DashTab.entries.firstOrNull { it.index == tab.intValue } ?: DashTab.TERMINAL
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    val title = controller.terminal.title.takeIf { currentTab == DashTab.TERMINAL && it.isNotBlank() }
                    Text(title ?: currentTab.label, maxLines = 1)
                },
                actions = {
                    // 只在设置页放「刷新」：终端页的刷新没有意义，重新自检收进诊断区，避免同一动作三个入口。
                    if (currentTab == DashTab.SETTINGS) {
                        IconButton(onClick = { controller.refreshAll() }, enabled = !controller.busy) {
                            Icon(Icons.Filled.Refresh, contentDescription = "刷新状态")
                        }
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
                DashTab.TERMINAL.index -> TerminalTab(controller, onOpenSettings = { tab.intValue = DashTab.SETTINGS.index })
                DashTab.PACKAGES.index -> PackagesTab(controller, onOpenTerminal = { tab.intValue = DashTab.TERMINAL.index })
                DashTab.FILES.index -> FilesTab(controller)
                else -> SettingsTab(
                    controller,
                    onOpenTerminal = { tab.intValue = DashTab.TERMINAL.index },
                    onMirrorClick = { showMirrorDialog = true },
                    onDistroClick = { showDistroDialog = true },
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

    if (showDistroDialog) {
        AlertDialog(
            onDismissRequest = { showDistroDialog = false },
            title = { Text("Linux 发行版") },
            text = {
                Column {
                    Distro.entries.forEach { option ->
                        ListItem(
                            leadingContent = {
                                RadioButton(
                                    selected = controller.distro == option,
                                    onClick = {
                                        showDistroDialog = false
                                        if (option != controller.distro) pendingDistro = option
                                    },
                                )
                            },
                            headlineContent = { Text(option.label) },
                            supportingContent = { Text(option.blurb) },
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("切换会重新安装系统：容器内已安装的软件会被清空，工作区里的文件保留。")
                }
            },
            confirmButton = {
                TextButton(onClick = { showDistroDialog = false }) { Text("关闭") }
            },
        )
    }

    pendingDistro?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDistro = null },
            title = { Text("切换到 ${target.label}？") },
            text = { Text("将删除当前的 ${controller.distro.label} 系统并重新安装，容器内已安装的软件会被清空；工作区里的文件保留。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDistro = null
                        controller.switchDistro(target)
                    },
                ) { Text("切换并重装") }
            },
            dismissButton = { TextButton(onClick = { pendingDistro = null }) { Text("取消") } },
        )
    }

    if (showMirrorDialog) {
        AlertDialog(
            onDismissRequest = { showMirrorDialog = false },
            title = { Text("软件源") },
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
                    Text("同时作用于 Alpine（apk）与 Ubuntu（apt）；切换后下次安装软件包时生效。")
                }
            },
            confirmButton = {
                TextButton(onClick = { showMirrorDialog = false }) { Text("关闭") }
            },
        )
    }
}

/**
 * 设置页：一张状态卡（结论 + 下一步动作）→ 快捷设置 → 存储占用 → 可折叠诊断 → 关于 → 重置。
 * 面向用户只说「能不能用、下一步做什么」；执行宿主、组件版本、执行域等诊断信息默认折叠。
 */
@Composable
private fun SettingsTab(controller: DashboardController, onOpenTerminal: () -> Unit, onMirrorClick: () -> Unit, onDistroClick: () -> Unit, onResetClick: () -> Unit) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { StatusCard(controller, onOpenTerminal) }
        item { QuickSettingsCard(controller, onMirrorClick, onDistroClick) }
        item { PhantomProcessCard(controller) }
        item { StorageRow(controller) }
        item { DiagnosticsCard(controller) }
        item { AboutCard(controller.info) }
        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                TextButton(onClick = onResetClick, enabled = !controller.busy) {
                    Text("重置运行环境…", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

/** 状态结论 + 唯一主操作：就绪 → 打开终端；安装中 → 进度；受阻 → 授权 / 指引。 */
@Composable
private fun StatusCard(controller: DashboardController, onOpenTerminal: () -> Unit) {
    val info = controller.info
    val decision = controller.decision
    val ready = info.assetsReady && decision?.level == EngineProbe.Level.SANDBOX
    val degraded = info.assetsReady && decision?.level == EngineProbe.Level.SHELL
    val shizuku = info.shizukuState
    val (title, subtitle) = when {
        controller.busy -> {
            val progress = controller.installProgress
            "正在安装 ${controller.distro.label}" to if (progress == null) {
                "正在准备运行环境，请稍候。"
            } else if (progress.first.startsWith("正在下载") && progress.second in 1..94) {
                "${progress.first} ${progress.second}%"
            } else {
                "${progress.first}……"
            }
        }
        !info.assetsReady -> "内置组件未就绪" to "解包或校验失败。点右上角刷新重试；仍失败请重置运行环境或重装插件。"
        ready -> "Linux 环境已就绪" to "可以直接使用终端、安装软件包、管理文件。"
        degraded -> "Linux 环境可用（单命令模式）" to "应用沙箱内无法启动引擎，现由 Shizuku 代为运行：软件包与文件照常，终端只能逐条执行命令。"
        decision?.code == EngineProbe.CODE_SHIZUKU_NOT_RUNNING ->
            "需要先启动 Shizuku" to "应用沙箱内无法启动 Linux 引擎。请先启动 Shizuku（无线调试或电脑 ADB），再回到这里授权。"
        decision?.code == EngineProbe.CODE_SHIZUKU_NOT_GRANTED ->
            "需要 Shizuku 授权" to "应用沙箱内无法启动 Linux 引擎。请为「Linux 运行环境」授权 Shizuku 后重试。"
        decision != null -> "运行环境受阻" to decision.humanMessage
        else -> "尚未完成自检" to "点右上角刷新重新检测。"
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            Text(subtitle, style = MaterialTheme.typography.bodyMedium)
            if (controller.busy) {
                val percent = controller.installProgress?.second
                if (percent != null && percent > 0) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), progress = { percent / 100f })
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    when {
                        ready || degraded -> Button(onClick = onOpenTerminal) { Text("打开终端") }
                        shizuku == ShizukuAuthState.NOT_RUNNING || shizuku == ShizukuAuthState.NOT_INSTALLED ->
                            OutlinedButton(onClick = { controller.refreshAll() }, enabled = !controller.busy) { Text("已启动，重新检测") }
                        decision?.code == EngineProbe.CODE_SHIZUKU_NOT_GRANTED ->
                            Button(onClick = { controller.requestShizuku() }) { Text("授权 Shizuku") }
                        else -> OutlinedButton(onClick = { controller.refreshAll() }, enabled = !controller.busy) { Text("重新检测") }
                    }
                    if (degraded) {
                        OutlinedButton(onClick = onOpenTerminal) { Text("软件包") }
                    }
                }
            }
        }
    }
}

/** 快捷设置：镜像源 / 终端字号 / 启动动画 / 高级（优先 Shizuku）。 */
@Composable
private fun QuickSettingsCard(controller: DashboardController, onMirrorClick: () -> Unit, onDistroClick: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(vertical = 4.dp)) {
            ListItem(
                headlineContent = { Text("Linux 发行版") },
                supportingContent = { Text(controller.distro.blurb) },
                trailingContent = { TextButton(onClick = onDistroClick, enabled = !controller.busy) { Text("切换") } },
            )
            ListItem(
                headlineContent = { Text("软件源") },
                supportingContent = { Text(controller.mirror.label) },
                trailingContent = { TextButton(onClick = onMirrorClick) { Text("切换") } },
            )
            ListItem(
                headlineContent = { Text("终端字号") },
                supportingContent = { Text("${controller.fontSizeSp.toInt()} sp · 也可在终端双指缩放") },
                trailingContent = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(
                            onClick = { controller.setFontSize(controller.fontSizeSp - 1f) },
                            enabled = controller.fontSizeSp > DashboardController.MIN_FONT_SP,
                        ) { Text("−") }
                        Text(
                            text = controller.fontSizeSp.toInt().toString(),
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.width(28.dp),
                        )
                        TextButton(
                            onClick = { controller.setFontSize(controller.fontSizeSp + 1f) },
                            enabled = controller.fontSizeSp < DashboardController.MAX_FONT_SP,
                        ) { Text("+") }
                    }
                },
            )
            ListItem(
                headlineContent = { Text("启动动画") },
                supportingContent = {
                    Text(
                        if (controller.splashEnabled) {
                            "打开面板时播放深渊龙卷动画，落幕后显示 ABYSS 字标与 Linux 企鹅。播放时点一下终端即可跳过。"
                        } else {
                            "已关闭：打开面板直接进入终端提示符。终端页的「动画」按钮可随时重播。"
                        },
                    )
                },
                trailingContent = {
                    Switch(checked = controller.splashEnabled, onCheckedChange = { controller.setSplashEnabled(it) })
                },
            )
            ListItem(
                headlineContent = { Text("息屏继续运行") },
                supportingContent = {
                    Text(
                        if (controller.keepAwake) {
                            "已开启：息屏时 CPU 不休眠，下载、安装与服务不会因锁屏而暂停；更耗电。"
                        } else {
                            "默认关闭：息屏后系统可休眠，进行中的下载 / 安装会暂停到点亮屏幕。长时间任务建议开启。"
                        },
                    )
                },
                trailingContent = {
                    Switch(checked = controller.keepAwake, onCheckedChange = { controller.setKeepAwake(it) })
                },
            )
            ListItem(
                headlineContent = { Text("优先使用 Shizuku（高级）") },
                supportingContent = {
                    Text(
                        if (controller.preferShell) {
                            "沙箱内能启动引擎时也改走 Shizuku：该方式不支持交互终端，只在沙箱模式出问题时使用。"
                        } else {
                            "默认关闭：沙箱内能启动引擎就用沙箱（支持交互终端），启动不了才自动改用 Shizuku。"
                        },
                    )
                },
                trailingContent = {
                    Switch(checked = controller.preferShell, onCheckedChange = { controller.setPreferShell(it) })
                },
            )
        }
    }
}

/**
 * 系统子进程限制：Android 12 起系统会直接杀掉应用派生的子进程（全机超过 32 个或持续占用 CPU 时），
 * 容器里的 npm 安装、AI 助手等任务会因此莫名中断。这里检测开关状态，有 Shizuku 时一键关闭，
 * 没有时给出照着做的手动步骤。
 */
@Composable
private fun PhantomProcessCard(controller: DashboardController) {
    if (!controller.phantomApplicable) return
    LaunchedEffect(Unit) { controller.refreshPhantomState() }
    var showSteps by remember { mutableStateOf(false) }
    val state = controller.phantomState
    val disabled = state == PhantomProcessGuard.State.DISABLED
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(vertical = 4.dp)) {
            ListItem(
                headlineContent = { Text("系统子进程限制") },
                supportingContent = {
                    Column {
                        Text("Android 12 起，系统会把应用派生的进程限制在 32 个以内，持续占用 CPU 的也会被杀 —— npm 安装、AI 助手等任务会莫名中断。")
                        Text(
                            text = when {
                                disabled -> "当前：已关闭"
                                state == PhantomProcessGuard.State.RESTRICTING -> "当前：系统正在限制，建议关闭"
                                state == null -> "当前：正在检测……"
                                else -> "当前：未能检测（读取系统开关需要 Shizuku 授权）"
                            },
                            style = MaterialTheme.typography.labelLarge,
                            color = if (state == PhantomProcessGuard.State.RESTRICTING) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                        )
                    }
                },
            )
            if (!disabled) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = {
                            if (controller.shizukuGranted) controller.applyPhantomRemedy() else controller.requestShizukuForPhantom()
                        },
                        enabled = !controller.phantomBusy,
                    ) { Text(if (controller.shizukuGranted) "一键关闭" else "授权 Shizuku 后关闭") }
                    TextButton(onClick = { showSteps = !showSteps }) {
                        Text(if (showSteps) "收起手动步骤" else "手动关闭")
                    }
                }
            }
            if (showSteps) {
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    controller.phantomManualSteps().forEach { Text("· $it", style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
    }
}

/** 存储占用一行 + 刷新（只刷新占用统计，不再触发整套安装流程）。 */
@Composable
private fun StorageRow(controller: DashboardController) {
    Card(modifier = Modifier.fillMaxWidth()) {
        ListItem(
            headlineContent = { Text("存储占用") },
            supportingContent = {
                Column {
                    Text("系统 ${formatBytes(controller.storage.rootfsBytes)}（含已安装软件包）· 工作区 ${formatBytes(controller.storage.workspaceBytes)}")
                    if (!controller.packageBusy) TextButton(onClick = { controller.cleanApkCache() }) { Text("清理软件包下载缓存") }
                }
            },
            trailingContent = {
                IconButton(onClick = { controller.refreshAll() }, enabled = !controller.busy) {
                    Icon(Icons.Filled.Refresh, contentDescription = "刷新存储占用")
                }
            },
        )
    }
}

/** 诊断信息（默认折叠）：执行方式 / Shizuku / 内置组件 / 执行域 —— 用人话，不露枚举名与工单号。 */
@Composable
private fun DiagnosticsCard(controller: DashboardController) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val decision = controller.decision
    val hostLabel = when (decision?.level) {
        EngineProbe.Level.SANDBOX -> "应用沙箱（支持交互终端）"
        EngineProbe.Level.SHELL -> "Shizuku · ADB shell（不支持交互终端）"
        EngineProbe.Level.BLOCKED -> "受阻"
        null -> "尚未检测"
    }
    val shizuku = controller.info.shizukuState
    val shizukuLabel = when (shizuku) {
        ShizukuAuthState.NOT_INSTALLED -> "未安装"
        ShizukuAuthState.NOT_RUNNING -> "未运行"
        ShizukuAuthState.NOT_GRANTED -> "未授权"
        else -> "已授权"
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(vertical = 4.dp)) {
            ListItem(
                headlineContent = { Text("诊断信息") },
                supportingContent = { Text("执行方式、Shizuku 授权、内置组件版本") },
                trailingContent = {
                    IconButton(onClick = { expanded = !expanded }) {
                        Icon(
                            if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                            contentDescription = if (expanded) "收起诊断信息" else "展开诊断信息",
                        )
                    }
                },
            )
            AnimatedVisibility(visible = expanded) {
                Column {
                    ListItem(
                        headlineContent = { Text("执行方式：$hostLabel") },
                        supportingContent = { Text(decision?.humanMessage ?: "尚未完成检测") },
                        trailingContent = {
                            TextButton(onClick = { controller.reprobe() }, enabled = !controller.busy) { Text("重新检测") }
                        },
                    )
                    ListItem(
                        headlineContent = { Text("Shizuku：$shizukuLabel") },
                        supportingContent = {
                            Text(
                                when (shizuku) {
                                    ShizukuAuthState.NOT_INSTALLED -> "未检测到 Shizuku。只有应用沙箱内无法启动引擎时才需要它。"
                                    ShizukuAuthState.NOT_RUNNING -> "Shizuku 未运行 —— 重启手机后通常需要重新启动它。"
                                    ShizukuAuthState.NOT_GRANTED -> "点右侧为「Linux 运行环境」授权。"
                                    else -> "已授权。沙箱内无法启动引擎时会自动改由它运行。"
                                },
                            )
                        },
                        trailingContent = {
                            if (shizuku == ShizukuAuthState.NOT_GRANTED) {
                                TextButton(onClick = { controller.requestShizuku() }) { Text("授权") }
                            }
                        },
                    )
                    HorizontalDivider()
                    ListItem(
                        headlineContent = { Text("内置组件") },
                        supportingContent = {
                            Text(
                                "PRoot 引擎 ${BundledAssets.ENGINE_VERSION} · Alpine ${BundledAssets.ROOTFS_VERSION}（aarch64）" +
                                    if (controller.info.assetsReady) " · 已就绪" else " · 未就绪",
                            )
                        },
                    )
                    ListItem(
                        headlineContent = { Text("执行方式（引擎类型）") },
                        supportingContent = {
                            Column {
                                Text("PRoot 用户态 — 当前使用", style = MaterialTheme.typography.bodySmall)
                                Text("QEMU 完整系统 — 规划中，当前版本不提供", style = MaterialTheme.typography.bodySmall)
                                Text("UML 真内核 — 规划中，当前版本不提供", style = MaterialTheme.typography.bodySmall)
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun AboutCard(info: RuntimeInfo) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Linux 运行环境", style = MaterialTheme.typography.titleMedium)
            Text(
                "为其他插件提供 PRoot 用户态 Linux 会话：命令执行、交互终端、文件读写、软件包安装与常驻服务进程。",
                style = MaterialTheme.typography.bodyMedium,
            )
            // N-APR-001 · 外观同步状态条（三态诚实展示：已同步 / 同步中 / 未跟随 + 错误码）。
            com.abyss.plugin.linux.appearance.AppearanceStatusChip(
                client = com.abyss.plugin.linux.appearance.AppearanceClientHub.shared,
            )
            Text(
                "插件版本 ${info.pluginVersion} · PRoot ${BundledAssets.ENGINE_VERSION}（GPL-2.0-or-later）· " +
                    "Alpine 根文件系统 ${BundledAssets.ROOTFS_VERSION}（各软件包沿用上游许可）",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
