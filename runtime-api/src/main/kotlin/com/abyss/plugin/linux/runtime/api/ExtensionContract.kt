package com.abyss.plugin.linux.runtime.api

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * 扩展点类型（`abyss-extension-v1` · L3 扩展点与 SDK，FR-002）。
 *
 * 宿主只认「槽」不认插件：任何能力（终端 / 文件 / 包管理 / 图形桥接 / 主题）
 * 都以扩展点接入，新增扩展点时宿主 APK 二进制不变（AC-010）。
 *
 * 类型白名单**封顶 10 种**（AC-002）：新增类型必须走 ADR 评审，防止扩展点膨胀
 * 把宿主重新拖回「硬编码工具页」的老路。
 */
@Serializable
enum class ExtensionPointType(val id: String) {
    /** 导航入口（承接 N-PLG-003 META_UI_ENTRIES）。 */
    NAV_ENTRY("NAV_ENTRY"),

    /** 工作台面板（状态 / 终端页 / 文件 / 包管理 / 图形……）。 */
    WORKSPACE_PANEL("WORKSPACE_PANEL"),

    /** PTY 后端实现。 */
    TERMINAL_BACKEND("TERMINAL_BACKEND"),

    /** fileIn / fileOut 之上的文件视图。 */
    FILE_SYSTEM("FILE_SYSTEM"),

    /** X11 / VNC / Wayland 图形桥接。 */
    DISPLAY_BRIDGE("DISPLAY_BRIDGE"),

    /** 端口转发实现。 */
    PORT_FORWARDER("PORT_FORWARDER"),

    /** 快照存储。 */
    SNAPSHOT_STORE("SNAPSHOT_STORE"),

    /** 任务蓝图步骤（跨插件编排）。 */
    TASK_STEP("TASK_STEP"),

    /** 设置分区。 */
    SETTINGS_SECTION("SETTINGS_SECTION"),

    /** 主题贡献（只贡献外观效果偏好，不得改 M3 语义令牌）。 */
    THEME_CONTRIB("THEME_CONTRIB");

    companion object {
        fun fromId(raw: String): ExtensionPointType? = entries.firstOrNull { it.id == raw }
    }
}

/**
 * 扩展声明（`abyss-extension-v1`）—— 插件在 `plugin.json.extensions[]` 与
 * APK `meta-data`（[HostContractActions.META_EXTENSIONS]）中声明的元数据。
 *
 * 纪律：
 *  - [id] 全局唯一；重名由宿主注册表仲裁（`X_EXT_DUPLICATE_ID`）；
 *  - [slot] 必须在槽位白名单内且接受该类型（`X_EXT_SLOT_DENIED`）；
 *  - [requiresFeatures] / [requiresCapabilities] 由宿主做超集判定 —— 不满足时
 *    **显示但标不可用并给出原因**（禁止隐藏失败，N-PLG-003 FR-002）；
 *  - 签名摘要由宿主在发现时填充，**不采信插件自报**，故本结构不含签名字段。
 */
@Serializable
data class ExtensionDeclaration(
    val id: String,
    val type: ExtensionPointType,
    /** 能力或实现标识（如 `vnc://127.0.0.1:5900`、`apk`、`workspace-files`）。 */
    val provides: String,
    val slot: String,
    /** 扩展点独立版本（热更新粒度，FR-018）。 */
    val version: String,
    val requiresFeatures: Set<Feature> = emptySet(),
    /** 依赖的能力 id 集合（如 `linux-runtime-v2`）。 */
    val requiresCapabilities: Set<String> = emptySet(),
    val minHostApi: Int = MIN_HOST_API_V3,
    /** 排序权重：数值越小越靠前；同槽位超限时按 rank 截断（防刷屏）。 */
    val rank: Int = 0,
    /** 人话标题（宿主直出；空 = 取 provides）。 */
    val title: String = "",
    /** 图标键（宿主图标表内的键名，禁止携带任意资源引用）。 */
    val iconKey: String = "",
    /** 承载该扩展点界面的 Activity 类名（宿主经 ACTION_EXTENSION_OPEN 拉起）。 */
    val activity: String = "",
) {
    init {
        require(ID_PATTERN.matches(id)) {
            "扩展点 id 形态非法 → $id（应为小写字母数字与连字符，推荐以插件 id 为前缀：abyss-plugin-linux.status）"
        }
        require(provides.isNotBlank()) { "extensions[$id].provides 不得为空" }
        require(SLOT_PATTERN.matches(slot)) { "extensions[$id].slot 形态非法 → $slot" }
        require(VERSION_PATTERN.matches(version)) { "extensions[$id].version 非法 SemVer → $version" }
        require(minHostApi >= 1) { "extensions[$id].minHostApi 应为正整数 → $minHostApi" }
        require(rank in 0..MAX_RANK) { "extensions[$id].rank 应在 0..$MAX_RANK → $rank" }
        require(title.length <= 40) { "extensions[$id].title ≤40 字符 → ${title.length}" }
        require(iconKey.length <= 64) { "extensions[$id].iconKey ≤64 字符 → ${iconKey.length}" }
        require(activity.length <= 255) { "extensions[$id].activity ≤255 字符" }
    }

    companion object {
        /** 推荐以插件 id 为前缀保证全局唯一（`abyss-plugin-linux.status`）；无前缀形态（`display-bridge-vnc`）亦合法，重名由宿主仲裁。 */
        val ID_PATTERN: Regex = Regex("^[a-z0-9]+(-[a-z0-9]+)*(\\.[a-z0-9]+(-[a-z0-9]+)*)*$")
        val SLOT_PATTERN: Regex = Regex("^[a-z][a-z0-9-]*$")
        val VERSION_PATTERN: Regex = Regex("""^\d+\.\d+\.\d+$""")
        const val MAX_RANK: Int = 1000

        /** v3 契约族的扩展点默认要求 HOST_API ≥ 3（旧宿主忽略声明，不报错）。 */
        const val MIN_HOST_API_V3: Int = 3
    }
}

/**
 * 槽位描述（L4 宿主只认槽位，不认插件 id）。
 *
 * 六个槽位：`nav`（导航）/ `workspace`（工作台面板容器）/ `panel`（面板槽）/
 * `terminal`（终端槽）/ `settings`（设置槽）/ `service`（非界面扩展点：
 * 端口转发、蓝图步骤 —— 它们没有界面，不该伪装成界面槽位）。
 */
@Serializable
data class SlotDescriptor(
    val id: String,
    val accepts: Set<ExtensionPointType>,
    /** 数量上限（N-PLG-003 FR-004 防刷屏；超出按 rank 截断并写诊断）。 */
    val maxEntries: Int,
) {
    init {
        require(SLOT_ID_PATTERN.matches(id)) { "slot.id 形态非法 → $id" }
        require(accepts.isNotEmpty()) { "slot[$id].accepts 不得为空" }
        require(maxEntries in 1..MAX_SLOT_ENTRIES) { "slot[$id].maxEntries 应在 1..$MAX_SLOT_ENTRIES → $maxEntries" }
    }

    fun accepts(type: ExtensionPointType): Boolean = type in accepts

    companion object {
        val SLOT_ID_PATTERN: Regex = Regex("^[a-z][a-z0-9-]*$")
        const val MAX_SLOT_ENTRIES: Int = 64

        const val NAV: String = "nav"
        const val WORKSPACE: String = "workspace"
        const val PANEL: String = "panel"
        const val TERMINAL: String = "terminal"
        const val SETTINGS: String = "settings"
        const val SERVICE: String = "service"

        /** 宿主默认槽位表（新增槽位须走 ADR；每类扩展点至少有一个可落槽位）。 */
        val DEFAULT: List<SlotDescriptor> = listOf(
            SlotDescriptor(NAV, setOf(ExtensionPointType.NAV_ENTRY), maxEntries = 8),
            SlotDescriptor(
                WORKSPACE,
                setOf(ExtensionPointType.WORKSPACE_PANEL, ExtensionPointType.DISPLAY_BRIDGE),
                maxEntries = 12,
            ),
            SlotDescriptor(
                PANEL,
                setOf(ExtensionPointType.WORKSPACE_PANEL, ExtensionPointType.FILE_SYSTEM, ExtensionPointType.SNAPSHOT_STORE),
                maxEntries = 12,
            ),
            SlotDescriptor(TERMINAL, setOf(ExtensionPointType.TERMINAL_BACKEND), maxEntries = 4),
            SlotDescriptor(
                SETTINGS,
                setOf(ExtensionPointType.SETTINGS_SECTION, ExtensionPointType.THEME_CONTRIB),
                maxEntries = 16,
            ),
            SlotDescriptor(
                SERVICE,
                setOf(ExtensionPointType.PORT_FORWARDER, ExtensionPointType.TASK_STEP),
                maxEntries = 32,
            ),
        )
    }
}

/** 扩展声明 JSON 解析（`ignoreUnknownKeys` 前向兼容；畸形值一律抛 IllegalArgumentException，不猜）。 */
object ExtensionParser {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
    }

    fun parseDeclaration(raw: String): ExtensionDeclaration = json.decodeFromString(ExtensionDeclaration.serializer(), raw)

    fun parseDeclarations(raw: String): List<ExtensionDeclaration> =
        json.decodeFromString(ListSerializer(ExtensionDeclaration.serializer()), raw)
}
