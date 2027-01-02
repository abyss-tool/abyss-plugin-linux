package com.abyss.plugin.linux.ui

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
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
import androidx.compose.runtime.NonSkippableComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.abyss.plugin.linux.asset.ApkMirror
import com.abyss.plugin.linux.asset.Distro
import com.abyss.plugin.linux.runtime.PhantomProcessGuard
import com.abyss.plugin.linux.asset.BundledAssets
import com.abyss.plugin.linux.probe.EngineProbe
import com.abyss.plugin.linux.runtime.RuntimeKernel
import com.abyss.plugin.linux.runtime.api.HostContractActions
import com.abyss.plugin.linux.runtime.api.ShizukuAuthState
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch

/**
 * 面板入口：终端 / 轚件包 / 文件 / 设置四个页签，默认落在终端。
 *
 * 扩展点承载（abyss-extension-v1）：宿主经 `ACTION_EXTENSION_OPEN` + `extensionId` extra
 * 直接打开某个面板（见 [DashTab.fromIntent]）；「环境状态」「关于与许可」两个扩展都落到设置页。
 */
class MainActivity : ComponentActivity() {

    private val initialTab = mutableIntStateOf(DashTab.TERMINAL.index)
    // 宿主每次经扩展点打开面板都会 +1：即使落在同一个页签，也要把用户带回该页签
    private val openTick = mutableIntStateOf(0)
    private lateinit var controller: DashboardController

    override fun onStart() {
        super.onStart()
        // N-APR-001：每次回前台重查（ContentObserver 负责停驻实时刷新）。
        com.abyss.plugin.linux.appearance.AppearanceClientHub.shared.refresh(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        controller = DashboardController(RuntimeKernel.get(this), this)
        initialTab.intValue = DashTab.fromIntent(intent)
        // N-APR-001：外观快照刷新（冷启动吃缓存首帧，Provider 结果随后覆盖）。
        com.abyss.plugin.linux.appearance.AppearanceClientHub.shared.refresh(this)
        setContent {
            com.abyss.plugin.linux.appearance.AbyssAppearanceTheme(
                client = com.abyss.plugin.linux.appearance.AppearanceClientHub.shared,
            ) {
                Dashboard(controller, initialTab.intValue, openTick.intValue)
            }
        }
        controller.prepare()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        initialTab.intValue = DashTab.fromIntent(intent)
        openTick.intValue++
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
@NonSkippableComposable
internal fun Dashboard(controller: DashboardController, initialTab: Int = DashTab.TERMINAL.index, openTick: Int = 0) {
    // 控制器的字段不是可观察状态：读一下刷新计数，它的每次 notifyChanged() 才会重组到这里
    controller.revision.intValue
    val tab = remember { mutableIntStateOf(initialTab) }
    val snackbar = remember { SnackbarHostState() }
    val uiScope = rememberCoroutineScope()
    var showMirrorDialog by remember { mutableStateOf(false) }
    var showDistroDialog by remember { mutableStateOf(false) }
    var pendingDistro by remember { mutableStateOf<Distro?>(null) }
    var showResetDialog by remember { mutableStateOf(false) }
    var showExitDialog by remember { mutableStateOf(false) }
    val activity = androidx.compose.ui.platform.LocalContext.current as? android.app.Activity
    // 正在安装系统时按返回键先确认：离开会中断安装
    BackHandler(enabled = controller.installing) { showExitDialog = true }
    if (showExitDialog) {
        AlertDialog(
            onDismissRequest = { showExitDialog = false },
            title = { Text("安装还在进行，现在离开？") },
            text = { Text("离开后本次安装会中断；已完成的部分会保留，下次打开可以继续。") },
            confirmButton = {
                TextButton(onClick = { showExitDialog = false; activity?.finish() }) { Text("离开") }
            },
            dismissButton = { TextButton(onClick = { showExitDialog = false }) { Text("继续等待") } },
        )
    }

    // 宿主经扩展点动作串再次打开面板（onNewIntent）时切到对应页签；openTick 保证落在同一页签时也生效
    LaunchedEffect(openTick, initialTab) { tab.intValue = initialTab }

    // 提示条：每次刷新都重新读取待显示的提示；取到就先清掉再显示（同一条提示下次还会再出现），
    // 显示挂在界面作用域上 —— 不随某个 LaunchedEffect 重启而被取消
    LaunchedEffect(Unit) {
        snapshotFlow {
            controller.revision.intValue
            controller.message
        }.filter { it.isNotEmpty() }.collect { text ->
            controller.clearMessage()
            uiScope.launch { snackbar.showSnackbar(text) }
        }
    }

    val currentTab = DashTab.entries.firstOrNull { it.index == tab.intValue } ?: DashTab.TERMINAL
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    // 终端页跟随程序设置的窗口标题（如 shell 显示当前目录），单独观察终端网格的代数
                    val terminalTitle = controller.terminal.title.takeIf { currentTab == DashTab.TERMINAL && it.isNotBlank() }
                    controller.terminalRevision.longValue
                    Text(terminalTitle ?: currentTab.label, maxLines = 1)
                },
                actions = {
                    // 这段是独立的重组范围：读一下刷新计数，忙碌状态与按钮可用性才会随之更新
                    controller.revision.intValue
                    // 每个页签自己的操作放顶栏（M3：顶栏放 1～2 个操作），页面里不再各摆一排按钮
                    when (currentTab) {
                        DashTab.TERMINAL -> {
                            if (controller.splashPlaying) {
                                TextButton(onClick = { controller.skipSplash() }) { Text("跳过动画") }
                            } else {
                                TextButton(onClick = { controller.clearTerminal() }, enabled = controller.terminalReady) { Text("清屏") }
                                IconButton(
                                    onClick = { controller.startTerminal() },
                                    enabled = !controller.busy && controller.terminalReady,
                                ) {
                                    Icon(Icons.Filled.Refresh, contentDescription = "重启 Shell")
                                }
                            }
                        }
                        DashTab.PACKAGES -> {
                            TextButton(onClick = { controller.updateIndex() }, enabled = !controller.packageBusy) { Text("更新索引") }
                            TextButton(
                                onClick = { controller.upgradeAll() },
                                enabled = !controller.packageBusy && controller.installedPackages.isNotEmpty(),
                            ) { Text("全部升级") }
                        }
                        DashTab.SETTINGS -> {
                            IconButton(onClick = { controller.refreshAll() }, enabled = !controller.busy) {
                                Icon(Icons.Filled.Refresh, contentDescription = "刷新状态")
                            }
                        }
                        else -> {}
                    }
                    // 自检或软件包操作进行中：顶栏转一圈，切到别的页签也看得到
                    if (controller.busy || controller.packageBusy) {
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
                // 各页签标注了 @NonSkippableComposable：控制器的字段不是可观察状态，
                // 页签必须跟着这里的每次重组一起重组，否则读到的都是旧值
                DashTab.TERMINAL.index -> TerminalTab(controller, onOpenSettings = { tab.intValue = DashTab.SETTINGS.index })
                DashTab.PACKAGES.index -> PackagesTab(controller, onOpenTerminal = { tab.intValue = DashTab.TERMINAL.index })
                DashTab.FILES.index -> FilesTab(controller)
                else -> SettingsTab(
                    controller,
                    onOpenTerminal = { tab.intValue = DashTab.TERMINAL.index },
                    onOpenPackages = { tab.intValue = DashTab.PACKAGES.index },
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
                    "将关闭全部会话并删除已解包的 PRoot 引擎与 ${controller.distro.label} 根文件系统（含已安装的软件包与工作区文件），" +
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
 * 设置页（M3 列表式，不套卡片）：状态区只在需要用户处理时出现（安装中 / 未就绪 / 受阻），
 * 其余是「分区标题 + 列表项」—— 系统、终端、高级、关于。开关用 Switch（整行可点），
 * 单选项在对话框里用单选按钮、当前值写在列表项的说明位；一句话说得清的设置不再配长说明。
 */
@NonSkippableComposable
@Composable
private fun SettingsTab(controller: DashboardController, onOpenTerminal: () -> Unit, onOpenPackages: () -> Unit, onMirrorClick: () -> Unit, onDistroClick: () -> Unit, onResetClick: () -> Unit) {
    val decision = controller.decision
    // 沙箱模式已就绪 = 用户不需要做任何事，状态区收起；重新检测时的短暂 busy 不算，免得列表上下跳动
    val needsAttention = controller.installing || !controller.info.assetsReady || decision?.level != EngineProbe.Level.SANDBOX
    // 设置页只有十几行：普通可滚动 Column 即可，所有条目都在本页签的重组范围里（见页签上的注解）
    Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        if (needsAttention) {
            StatusCard(controller, onOpenTerminal, onOpenPackages)
        }

        SectionHeader("系统")
        ListItem(
            modifier = Modifier.clickable(enabled = !controller.busy, onClick = onDistroClick),
            headlineContent = { Text("Linux 发行版") },
            supportingContent = { controller.revision.intValue; Text(controller.distro.label) },
        )
        ListItem(
            modifier = Modifier.clickable(enabled = !controller.busy, onClick = onMirrorClick),
            headlineContent = { Text("软件源") },
            supportingContent = { controller.revision.intValue; Text(controller.mirror.label) },
        )
        ListItem(
            headlineContent = { Text("存储占用") },
            supportingContent = {
                controller.revision.intValue
                Text("系统 ${formatBytes(controller.storage.rootfsBytes)} · 工作区 ${formatBytes(controller.storage.workspaceBytes)}")
            },
        )
        ListItem(
            modifier = Modifier.clickable(
                enabled = !controller.packageBusy && controller.info.assetsReady,
                onClick = { controller.cleanPackageCache() },
            ),
            headlineContent = { Text("清理软件包下载缓存") },
        )
        if (controller.phantomApplicable) {
            PhantomProcessRow(controller)
        }

        SectionHeader("终端")
        ListItem(
            headlineContent = { Text("终端字号") },
            supportingContent = { Text("也可在终端里双指缩放") },
            trailingContent = { FontSizeStepper(controller) },
        )
        SwitchRow(
            title = "音量减键当作 Ctrl",
            detail = "只在终端里生效：按住音量减再按字母",
            checked = controller.volumeDownAsCtrl,
            onChange = { controller.setVolumeDownAsCtrl(it) },
        )
        SwitchRow(
            title = "启动动画",
            detail = "打开面板时播放，点一下可跳过",
            checked = controller.splashEnabled,
            onChange = { controller.setSplashEnabled(it) },
        )
        ListItem(
            modifier = Modifier.clickable(enabled = controller.splashEnabled && controller.terminalReady, onClick = {
                controller.replaySplash()
                onOpenTerminal()
            }),
            headlineContent = { Text("重播启动动画") },
        )

        SectionHeader("高级")
        SwitchRow(
            title = "息屏继续运行",
            detail = "长时间下载或安装时建议开启：息屏后任务继续跑，更耗电",
            checked = controller.keepAwake,
            onChange = { controller.setKeepAwake(it) },
        )
        SwitchRow(
            title = "优先使用 Shizuku",
            detail = "开启后始终由 Shizuku 运行：不支持交互终端，仅在沙箱模式异常时使用",
            checked = controller.preferShell,
            onChange = { controller.setPreferShell(it) },
        )
        DiagnosticsRow(controller)
        ListItem(
            modifier = Modifier.clickable(enabled = !controller.busy && !controller.installing, onClick = onResetClick),
            headlineContent = { Text("重置运行环境…", color = MaterialTheme.colorScheme.error) },
        )

        SectionHeader("关于")
        AboutBlock(controller)
    }
}
/** 分区标题（M3 列表的 section header，各页签共用）：TitleSmall + 主题色，左右与列表项文字对齐（16dp）。 */
@Composable
internal fun SectionHeader(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
    )
}

/** 空状态说明（各页签共用）：居中的一句话，告诉用户下一步做什么。 */
@Composable
internal fun EmptyNote(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 48.dp),
    )
}

/** 开关行：整行可点并与右侧 Switch 联动，读屏软件把它朗读成一个开关。 */
@NonSkippableComposable
@Composable
private fun SwitchRow(title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    ListItem(
        modifier = Modifier.toggleable(value = checked, onValueChange = onChange, role = Role.Switch),
        headlineContent = { Text(title) },
        supportingContent = { Text(detail) },
        trailingContent = { Switch(checked = checked, onCheckedChange = null) },
    )
}

/** 状态结论 + 唯一主操作：安装中 → 进度；未就绪 / 受阻 → 授权或指引；单命令模式 → 说明与入口。 */
@NonSkippableComposable
@Composable
private fun StatusCard(controller: DashboardController, onOpenTerminal: () -> Unit, onOpenPackages: () -> Unit) {
    val info = controller.info
    val decision = controller.decision
    val ready = info.assetsReady && decision?.level == EngineProbe.Level.SANDBOX
    val degraded = info.assetsReady && decision?.level == EngineProbe.Level.SHELL
    val shizuku = info.shizukuState
    val (title, subtitle) = when {
        controller.installing -> {
            val progress = controller.installProgress
            "正在安装 ${controller.distro.label}" to if (progress == null) {
                "正在准备运行环境，请稍候。"
            } else if (progress.first.startsWith("正在下载") && progress.second in 1..94) {
                "${progress.first} ${progress.second}%"
            } else {
                "${progress.first}……"
            }
        }
        controller.busy -> "正在检测运行环境" to "通常只需一两秒。"
        !info.assetsReady -> {
            val downloadFailed = controller.installFailure?.first == "E_ASSET_DOWNLOAD"
            if (downloadFailed) {
                "Ubuntu 基础镜像没有下载完" to "网络中断或镜像站暂时不可用。已下载的部分会保留，点「重试」从断点继续。"
            } else {
                "系统没有安装成功" to (controller.installFailure?.second ?: "解包或校验失败。点「重试」再来一次；仍失败请重置运行环境或重装插件。")
            }
        }
        degraded -> "Linux 环境可用（单命令模式）" to "应用沙箱内无法启动引擎，现由 Shizuku 代为运行：软件包与文件照常，终端只能逐条执行命令。"
        decision?.code == EngineProbe.CODE_SHIZUKU_NOT_RUNNING ->
            "需要先启动 Shizuku" to "应用沙箱内无法启动 Linux 引擎。请先启动 Shizuku（无线调试或电脑 ADB），再回到这里授权。"
        decision?.code == EngineProbe.CODE_SHIZUKU_NOT_GRANTED ->
            "需要 Shizuku 授权" to "应用沙箱内无法启动 Linux 引擎。请为「Linux 运行环境」授权 Shizuku 后重试。"
        decision != null -> "运行环境受阻" to decision.humanMessage
        else -> "尚未完成自检" to "点右上角刷新重新检测。"
    }
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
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
                    controller.revision.intValue
                    when {
                        ready || degraded -> Button(onClick = onOpenTerminal) { Text("打开终端") }
                        shizuku == ShizukuAuthState.NOT_RUNNING || shizuku == ShizukuAuthState.NOT_INSTALLED ->
                            OutlinedButton(onClick = { controller.refreshAll() }, enabled = !controller.busy) { Text("已启动，重新检测") }
                        decision?.code == EngineProbe.CODE_SHIZUKU_NOT_GRANTED ->
                            Button(onClick = { controller.requestShizuku() }) { Text("授权 Shizuku") }
                        !info.assetsReady -> Button(onClick = { controller.prepare() }, enabled = !controller.busy) { Text("重试") }
                        else -> OutlinedButton(onClick = { controller.refreshAll() }, enabled = !controller.busy) { Text("重新检测") }
                    }
                    if (degraded || ready) {
                        OutlinedButton(onClick = onOpenPackages) { Text("软件包") }
                    }
                }
            }
        }
    }
}

@NonSkippableComposable
@Composable
private fun FontSizeStepper(controller: DashboardController) {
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
}

/**
 * 系统子进程限制：Android 12 起系统会直接杀掉应用派生的子进程（全机超过 32 个或持续占用 CPU 时），
 * 容器里的 npm 安装、AI 助手等任务会因此莫名中断。平时只占一行（状态 + 一键关闭），
 * 点行展开说明与手动步骤。
 */
@NonSkippableComposable
@Composable
private fun PhantomProcessRow(controller: DashboardController) {
    LaunchedEffect(Unit) { controller.refreshPhantomState() }
    var showSteps by rememberSaveable { mutableStateOf(false) }
    val state = controller.phantomState
    val disabled = state == PhantomProcessGuard.State.DISABLED
    // 关闭后多数设备要重启才真正生效：这期间不能显示成「已关闭」
    val settled = disabled && !controller.phantomRebootPending
    val restricting = state == PhantomProcessGuard.State.RESTRICTING
    ListItem(
        modifier = Modifier.clickable { showSteps = !showSteps },
        headlineContent = { Text("系统子进程限制") },
        supportingContent = {
            controller.revision.intValue
            Column {
                Text(
                    text = when {
                        settled -> "已关闭"
                        disabled -> "已关闭，重启手机后生效"
                        restricting -> "系统正在限制，长时间任务可能被中断"
                        state == null -> "正在检测……"
                        else -> "未能检测（需要 Shizuku 授权）"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (restricting) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                AnimatedVisibility(visible = showSteps) {
                    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "Android 12 起，系统会把应用派生的进程限制在 32 个以内，持续占用 CPU 的也会被终止 —— " +
                                "npm 安装、AI 助手等任务可能因此莫名中断。关闭后多数设备需要重启手机才生效。",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text("没有 Shizuku 也可以手动关闭：", style = MaterialTheme.typography.bodySmall)
                        controller.phantomManualSteps().forEach { Text("· $it", style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
        },
        trailingContent = {
            controller.revision.intValue
            if (!disabled) {
                TextButton(
                    onClick = {
                        if (controller.shizukuGranted) controller.applyPhantomRemedy() else controller.requestShizukuForPhantom()
                    },
                    enabled = !controller.phantomBusy,
                ) { Text(if (controller.shizukuGranted) "关闭限制" else "授权后关闭") }
            }
        },
    )
}

/** 诊断信息（默认折叠）：执行方式 / Shizuku / 内置组件 —— 用人话，不露枚举名与工单号。 */
@NonSkippableComposable
@Composable
private fun DiagnosticsRow(controller: DashboardController) {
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
    Column {
        ListItem(
            modifier = Modifier.clickable { expanded = !expanded },
            headlineContent = { Text("诊断信息") },
            supportingContent = { Text("执行方式：$hostLabel · Shizuku：$shizukuLabel") },
            trailingContent = {
                Icon(
                    if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                    contentDescription = if (expanded) "收起诊断信息" else "展开诊断信息",
                )
            },
        )
        AnimatedVisibility(visible = expanded) {
            // 展开区是独立的重组范围：读一下刷新计数
            controller.revision.intValue
            Column {
                ListItem(
                    headlineContent = { Text("执行方式") },
                    supportingContent = { Text(decision?.humanMessage ?: "尚未完成检测") },
                    trailingContent = {
                        TextButton(onClick = { controller.reprobe() }, enabled = !controller.busy) { Text("重新检测") }
                    },
                )
                ListItem(
                    headlineContent = { Text("Shizuku") },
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
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                ListItem(
                    headlineContent = { Text("内置组件") },
                    supportingContent = {
                        Text(
                            "PRoot 引擎 ${BundledAssets.ENGINE_VERSION} · ${controller.distro.label}" +
                                if (controller.info.assetsReady) " · 已就绪" else " · 未就绪",
                        )
                    },
                )
            }
        }
    }
}

/** 关于：插件用途、外观同步状态、版本与许可。 */
@NonSkippableComposable
@Composable
private fun AboutBlock(controller: DashboardController) {
    Column(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Linux 运行环境", style = MaterialTheme.typography.titleMedium)
        Text(
            "为其他插件提供 PRoot 用户态 Linux 会话：命令执行、交互终端、文件读写、软件包安装与常驻服务进程。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        // N-APR-001 · 外观同步状态条（三态诚实展示：已同步 / 同步中 / 未跟随 + 错误码）。
        com.abyss.plugin.linux.appearance.AppearanceStatusChip(
            client = com.abyss.plugin.linux.appearance.AppearanceClientHub.shared,
        )
        Text(
            "插件版本 ${controller.info.pluginVersion} · PRoot ${BundledAssets.ENGINE_VERSION}（GPL-2.0-or-later）· " +
                "${controller.distro.label}（各软件包沿用上游许可）",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
