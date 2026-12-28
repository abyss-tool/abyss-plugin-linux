package com.abyss.plugin.linux.appearance

/*
 * N-APR-001 / DC-026 · abyss-appearance-v1 外观跨进程契约（唯一事实源）。
 *
 * 镜像纪律（与 PluginContract 镜像同款）：本文件是外观快照契约的唯一
 * 事实源，abyss-plugin-virus-guard / abyss-plugin-app-builder /
 * abyss-plugin-linux 三仓各持一份逐字镜像副本（仅 package 行不同），
 * 主仓 tools/appearance_scope_gate.py 与各插件仓 tools/appearance_follow_gate.py
 * 以「去掉 package 行后的规范化哈希」钉死四处同值 —— 改本文件必须同批
 * 同步四处镜像，否则四处 CI 同时红。
 *
 * 契约定位（ADR-022）：宿主把「已解析的有效外观快照」经签名双向鉴权的
 * ContentProvider 下发给且仅下发给三个引擎级插件；插件统一经
 * AbyssAppearanceTheme 渲染；任何失败（宿主缺失 / 校验失败 / 过期 /
 * 版本过旧）一律回落 BASE 冻结色板（见 BASE_DARK_ARGB / BASE_LIGHT_ARGB），
 * 绝不静默当作成功（fail-closed，AGENTS.md 数据契约纪律）。
 *
 * 本文件保持纯 JVM（kotlinx.serialization + java.security，零 Android /
 * Compose 依赖）：与 core:common 模块纪律一致，可单测、可镜像进插件仓。
 */

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

// ── 枚举（wire 值 = 宿主持久化 storageValue / key / id，与设置页同一词表）──

/** 主题档 id：九布尔 ThemeFlags 的合法投影（恰 10 态，ThemeFlags.isLegal 同源）。 */
enum class AppearanceThemeId {
    BASE,
    MONO,
    CYBERPUNK,
    STOMPBOX,
    TUFT,
    POSY,
    EMBER,
    IVORY,
    TIDELAMP,
    CANDYWHEEL,
}

/** 底栏指示器档位（AbyssIndicatorStyle.storageValue 同词表）。 */
enum class AppearanceIndicatorStyle(val wire: String) {
    @SerialName("frosted") FROSTED("frosted"),
    @SerialName("clear") CLEAR("clear"),
}

/** 玻璃边缘光色温（AbyssEdgeTint.storageValue 同词表）。 */
enum class AppearanceEdgeTint(val wire: String) {
    @SerialName("cold") COLD("cold"),
    @SerialName("warm") WARM("warm"),
    @SerialName("aurora") AURORA("aurora"),
}

/** 赛博强调色（CyberpunkAccent.key 同词表）。 */
enum class AppearanceCyberpunkAccent(val wire: String) {
    @SerialName("eye_red") EYE_RED("eye_red"),
    @SerialName("neon_cyan") NEON_CYAN("neon_cyan"),
    @SerialName("flux_yellow") FLUX_YELLOW("flux_yellow"),
}

/** 糖果机身五选一子档（CandyWheelBody.id 同词表）。 */
enum class AppearanceCandyWheelBody(val wire: String) {
    @SerialName("cyan") CYAN("cyan"),
    @SerialName("magenta") MAGENTA("magenta"),
    @SerialName("grape") GRAPE("grape"),
    @SerialName("lime") LIME("lime"),
    @SerialName("gunmetal") GUNMETAL("gunmetal"),
}

/** 字族 id：宿主随包 11 个 OFL 子集 + 四个系统族的闭集映射。 */
enum class AppearanceFontFamilyId {
    DEFAULT,
    SANS_SERIF,
    SERIF,
    MONOSPACE,
    RAJDHANI,
    BALOO2,
    ARCHIVO_BLACK,
    JETBRAINS_MONO,
}

/** HUD 动效档（HudMotion.key 同词表；仅 themeId=CYBERPUNK 时 hud.enabled 可为 true）。 */
enum class AppearanceHudMotion(val wire: String) {
    @SerialName("full") FULL("full"),
    @SerialName("reduced") REDUCED("reduced"),
    @SerialName("static") STATIC("static"),
    @SerialName("high_contrast") HIGH_CONTRAST("high_contrast"),
    @SerialName("fusion") FUSION("fusion"),
}

/** 外观设置项在插件侧的生效模式（诚实边界，D-6）。 */
enum class AppearanceFollowMode {
    /** 插件逐项跟随（主题 / 玻璃调校 / 指示器等）。 */
    FOLLOW,

    /** 仅语义结论跟随（身份徽章 / 灰度 / scrim 值），不传像素 / URI / 位图。 */
    MAPPED,

    /** 宿主窗口语义，插件侧无对应面，不宣称生效。 */
    HOST_ONLY,
}

// ── DTO（紧凑序列化；全部字段必填，字段序即 wire 序，两侧同源）──────────

/** M3 type-scale 单角色快照（15 角色共用）。 */
@Serializable
data class AppearanceTypeSpec(
    val fontSizeSp: Double,
    val lineHeightSp: Double? = null,
    val fontWeight: Int? = null,
    val letterSpacingSp: Double? = null,
    val fontFamilyId: AppearanceFontFamilyId = AppearanceFontFamilyId.DEFAULT,
)

/** 液态玻璃 19 项调校快照（与设置页玻璃分区一一对应；插件侧只读映射）。 */
@Serializable
data class AppearanceGlassSpec(
    val intensity: Double,
    val chromatic: Boolean,
    val edgeGlow: Double,
    val edgeLightEnabled: Boolean,
    val tintOpacity: Double,
    val blurScale: Double,
    val lensScale: Double,
    val dropletMagnify: Boolean,
    val edgeTint: AppearanceEdgeTint,
    val liquidBounce: Boolean,
    val zeroDisplacement: Boolean,
    val touchRim: Double,
    val pressDeform: Double,
    val reboundDamping: Double,
    val samplingLive: Boolean,
    val lensEnabled: Boolean,
    val snapshotScale: Int,
    val inAppScrimLight: Double,
    val paletteId: String,
)

/** HUD 旁路皮肤档位（只读映射；非赛博档 enabled 恒 false）。 */
@Serializable
data class AppearanceHudSpec(
    val enabled: Boolean,
    val motion: AppearanceHudMotion = AppearanceHudMotion.FULL,
)

/** 背景语义结论（MAPPED：不含任何 URI / 路径 / 位图 / 图片字节）。 */
@Serializable
data class AppearanceBackgroundSpec(
    val enabled: Boolean,
    val grayscale: Boolean,
    val scrim: Double,
    val sourceChoice: String,
    val bridgeEnabled: Boolean,
)

/** 宿主身份徽章（仅供插件 About / 状态条展示）。 */
@Serializable
data class AppearanceIdentitySpec(
    val launcherIcon: String,
    val hostLabel: String,
)

/** 外观设置项生效矩阵（压缩形态：三个 id 清单，D-6 诚实边界的 wire 面）。 */
@Serializable
data class AppearanceApplicability(
    val follow: List<String>,
    val mapped: List<String>,
    val hostOnly: List<String>,
)

/** 外观快照（abyss-appearance-v1 载荷本体）。 */
@Serializable
data class AppearanceSnapshot(
    val schema: String,
    val revision: String,
    val issuedAtEpochMs: Long,
    val hostVersionCode: Int,
    val hostPackage: String,
    val themeId: AppearanceThemeId,
    val darkTheme: Boolean,
    val dynamicColorEffective: Boolean,
    val colors: Map<String, String>,
    val typography: Map<String, AppearanceTypeSpec>,
    val shapes: Map<String, Double>,
    /** 形状族：true = 切角阶梯（HUD 赛博档），false = 圆角阶梯。 */
    val shapeCut: Boolean = false,
    val glass: AppearanceGlassSpec,
    val indicatorStyle: AppearanceIndicatorStyle,
    val cyberpunkAccent: AppearanceCyberpunkAccent = AppearanceCyberpunkAccent.EYE_RED,
    val candyWheelBody: AppearanceCandyWheelBody = AppearanceCandyWheelBody.CYAN,
    val hud: AppearanceHudSpec,
    val background: AppearanceBackgroundSpec,
    val identity: AppearanceIdentitySpec,
    val applicability: AppearanceApplicability,
)

// ── 校验错误码（人话映射，fail-closed 不静默降级）───────────────────────

/** 外观快照解析 / 校验错误码（wire 值即对外稳定标识，插件状态条直接展示）。 */
enum class AppearanceErrorCode(val wire: String) {
    SCHEMA("E_APPEARANCE_SCHEMA"),
    REVISION("E_APPEARANCE_REVISION"),
    STALE("E_APPEARANCE_STALE"),
    HOST_VERSION("E_APPEARANCE_HOST_VERSION"),
    ENUM("E_APPEARANCE_ENUM"),
    COLORS("E_APPEARANCE_COLORS"),
    RANGE("E_APPEARANCE_RANGE"),
    CALLER_DENIED("E_APPEARANCE_CALLER_DENIED"),
    HOST_SIGNER("E_APPEARANCE_HOST_SIGNER"),
    UNAVAILABLE("E_APPEARANCE_UNAVAILABLE"),
}

/** parseAndValidate 的两态结果（Ok / Err，禁止半成功）。 */
sealed interface AppearanceParseResult {
    data class Ok(val snapshot: AppearanceSnapshot) : AppearanceParseResult

    data class Err(val code: AppearanceErrorCode, val message: String) : AppearanceParseResult
}

// ── 契约本体 ────────────────────────────────────────────────────────────

object AppearanceContract {

    const val SCHEMA: String = "abyss-appearance-v1"
    const val AUTHORITY: String = "com.abyss.tools.appearance"
    const val PATH_SNAPSHOT: String = "snapshot"
    const val URI: String = "content://$AUTHORITY/$PATH_SNAPSHOT"
    const val HOST_PACKAGE: String = "com.abyss.tools"

    /**
     * 外观下发白名单 —— 恰为三个引擎级插件（D-3 / A2）。
     * 手机变服务器（phone-server）是瘦客户端，不持自有主题面，不入列；
     * 任何其他调用方一律 E_APPEARANCE_CALLER_DENIED。
     */
    val ALLOWED_PLUGIN_PACKAGES: Set<String> = setOf(
        "com.abyss.plugin.appbuilder",
        "com.abyss.plugin.virusguard",
        "com.abyss.plugin.linux",
    )

    /** 载荷上限（含 applicability 全量矩阵的实测余量）。 */
    const val MAX_JSON_BYTES: Int = 8 * 1024

    /** 快照有效期（宿主签发时刻起 6 小时；超时回退 BASE）。 */
    const val TTL_MS: Long = 6L * 60L * 60L * 1000L

    /** 签发时刻容忍的未来偏移（时钟漂移护栏）。 */
    const val FUTURE_SKEW_MS: Long = 5L * 60L * 1000L

    /** 拉起 Intent 上的私有缓存索引提示（仅 16 hex revision，绝不携带主题 JSON）。 */
    const val EXTRA_APPEARANCE_REVISION: String = "com.abyss.tools.plugin.APPEARANCE_REVISION"

    /** Provider query() 返回列（MatrixCursor，顺序即契约）。 */
    val PROJECTION: List<String> = listOf("schema", "revision", "json", "issuedAtEpochMs")

    /** M3 ColorScheme 全角色（material3 1.4.0 / 1.5.0 同集，恰 36 键，缺键 / 多键即拒）。 */
    val COLOR_ROLES: List<String> = listOf(
        "primary", "onPrimary", "primaryContainer", "onPrimaryContainer", "inversePrimary",
        "secondary", "onSecondary", "secondaryContainer", "onSecondaryContainer",
        "tertiary", "onTertiary", "tertiaryContainer", "onTertiaryContainer",
        "background", "onBackground", "surface", "onSurface",
        "surfaceVariant", "onSurfaceVariant", "surfaceTint",
        "inverseSurface", "inverseOnSurface",
        "error", "onError", "errorContainer", "onErrorContainer",
        "outline", "outlineVariant", "scrim", "surfaceDim", "surfaceBright",
        "surfaceContainerLowest", "surfaceContainerLow", "surfaceContainer",
        "surfaceContainerHigh", "surfaceContainerHighest",
    )

    /** M3 type-scale 全角色（恰 15 键）。 */
    val TYPE_ROLES: List<String> = listOf(
        "displayLarge", "displayMedium", "displaySmall",
        "headlineLarge", "headlineMedium", "headlineSmall",
        "titleLarge", "titleMedium", "titleSmall",
        "bodyLarge", "bodyMedium", "bodySmall",
        "labelLarge", "labelMedium", "labelSmall",
    )

    /** M3 Shapes 阶梯（material3 1.4.0 / 1.5.0 同集，恰 8 键）。 */
    val SHAPE_ROLES: List<String> = listOf(
        "extraSmall", "small", "medium", "large", "extraLarge",
        "largeIncreased", "extraLargeIncreased", "extraExtraLarge",
    )

    // ── BASE 冻结色板（D-4：原始主题下沉，宿主 Theme.kt 同源构造）────────
    //  迁移自 core:designsystem Theme.kt 的 AbyssDarkColors / AbyssLightColors
    //  逐角色原值；tools/appearance_scope_gate.py A4 + designsystem
    //  AbyssBaseColorsTest 双向钉死「宿主构造处 ↔ 本表」零漂移。

    /** 原始主题深色档（32 显式角色；surfaceTint / scrim / surfaceDim / surfaceBright 走 darkColorScheme 基线缺省）。 */
    val BASE_DARK_ARGB: Map<String, Long> = mapOf(
        "primary" to 0xFF7EC8FF,
        "onPrimary" to 0xFF00293D,
        "primaryContainer" to 0xFF0E425F,
        "onPrimaryContainer" to 0xFFCBE5FF,
        "secondary" to 0xFF4FD8EB,
        "onSecondary" to 0xFF00323A,
        "secondaryContainer" to 0xFF0F454F,
        "onSecondaryContainer" to 0xFFB4EBF7,
        "tertiary" to 0xFFB9A6FF,
        "onTertiary" to 0xFF221040,
        "tertiaryContainer" to 0xFF392968,
        "onTertiaryContainer" to 0xFFDCC7FF,
        "error" to 0xFFFFB4AB,
        "onError" to 0xFF690005,
        "errorContainer" to 0xFF93000A,
        "onErrorContainer" to 0xFFFFDAD6,
        "background" to 0xFF0A0E13,
        "onBackground" to 0xFFDCE3EA,
        "surface" to 0xFF0F141B,
        "onSurface" to 0xFFDCE3EA,
        "surfaceContainerLowest" to 0xFF090D12,
        "surfaceContainerLow" to 0xFF12171E,
        "surfaceContainer" to 0xFF161C24,
        "surfaceContainerHigh" to 0xFF1C242E,
        "surfaceContainerHighest" to 0xFF27303C,
        "surfaceVariant" to 0xFF1A222D,
        "onSurfaceVariant" to 0xFFB3C0CF,
        "outline" to 0xFF5A6B7D,
        "outlineVariant" to 0xFF2C3743,
        "inverseSurface" to 0xFFDCE3EA,
        "inverseOnSurface" to 0xFF12161C,
        "inversePrimary" to 0xFF1E5F86,
    )

    /** 原始主题浅色档（29 显式角色；inverse 三角色与 surfaceTint / scrim / surfaceDim / surfaceBright 走 lightColorScheme 基线缺省）。 */
    val BASE_LIGHT_ARGB: Map<String, Long> = mapOf(
        "primary" to 0xFF1E5F86,
        "onPrimary" to 0xFFFFFFFF,
        "primaryContainer" to 0xFFCBE5FF,
        "onPrimaryContainer" to 0xFF001E2E,
        "secondary" to 0xFF0F6B7A,
        "onSecondary" to 0xFFFFFFFF,
        "secondaryContainer" to 0xFFB4EBF7,
        "onSecondaryContainer" to 0xFF002027,
        "tertiary" to 0xFF5A43A5,
        "onTertiary" to 0xFFFFFFFF,
        "tertiaryContainer" to 0xFFDCC7FF,
        "onTertiaryContainer" to 0xFF17005E,
        "error" to 0xFF93000A,
        "onError" to 0xFFFFFFFF,
        "errorContainer" to 0xFFFFDAD6,
        "onErrorContainer" to 0xFF410002,
        "background" to 0xFFF7FAFE,
        "onBackground" to 0xFF101418,
        "surface" to 0xFFFDFCFF,
        "onSurface" to 0xFF101418,
        "surfaceContainerLowest" to 0xFFFFFFFF,
        "surfaceContainerLow" to 0xFFF0F5FA,
        "surfaceContainer" to 0xFFEAF0F6,
        "surfaceContainerHigh" to 0xFFE4EBF2,
        "surfaceContainerHighest" to 0xFFDEE6EE,
        "surfaceVariant" to 0xFFDEE8F1,
        "onSurfaceVariant" to 0xFF41484F,
        "outline" to 0xFF717881,
        "outlineVariant" to 0xFFC1C7CF,
    )

    // ── 外观设置项生效矩阵（附录 B 口径；A7 门禁断言与设置仓储零遗漏）────

    /** 界面域设置项 → 插件侧生效模式（wire 面；原因码从简，人话在状态条）。 */
    val APPLICABILITY: AppearanceApplicability = AppearanceApplicability(
        follow = listOf(
            "dynamic_color",
            "theme_mono", "theme_cyberpunk", "theme_stompbox", "theme_tuft",
            "theme_posy", "theme_ember", "theme_ivory", "theme_tide_lamp", "theme_candy_wheel",
            "theme_candy_wheel_body", "theme_cyberpunk_accent",
            "glass_intensity", "glass_chromatic", "glass_edge_glow", "glass_edge_light_enabled",
            "glass_tint_opacity", "glass_blur_scale", "glass_lens_scale", "glass_droplet_magnify",
            "glass_edge_tint", "glass_liquid_bounce", "glass_zero_displacement",
            "glass_touch_rim", "glass_press_deform", "glass_rebound_damping",
            "nav_indicator_style",
            "wallpaper_glass_snapshot_scale", "wallpaper_in_app_scrim_light",
        ),
        mapped = listOf(
            "launcher_icon", "icon_custom_mode",
            "appearance_bg_enabled", "appearance_bg_grayscale", "appearance_bg_scrim",
            "wallpaper_source_choice", "bridge_enabled",
        ),
        hostOnly = listOf(
            "secure_screen",
            "appearance_bg_uri", "appearance_bg_scale", "appearance_bg_fit", "appearance_bg_quality",
            "appearance_bg_offset_x", "appearance_bg_offset_y",
            "appearance_bg_blur_enabled", "appearance_bg_blur_radius", "appearance_bg_blur_target",
            "appearance_bg_gaussian_enabled", "appearance_bg_gaussian_profile",
            "appearance_bg_frost_enabled", "appearance_bg_frost_intensity",
            "appearance_bg_scrim_enabled",
        ),
    )

    // ── 主题档投影（九布尔 → 恰 10 态；确定性兜底）────────────────────────

    /**
     * ThemeFlags 九布尔 → [AppearanceThemeId]（确定性优先级投影）。
     *
     * 优先级与 Theme.kt 装配 when 分支顺序逐字同构（mono → stompbox → … →
     * candyWheel → cyberpunk → BASE）：持久化层被外部写入坏值（两档同开的
     * 非法组合）时，界面与快照收敛到**同一个**确定性档位，绝不抛异常
     * （ThemeFlags 读取侧纪律：坏值兜底不猜错方向）。合法态下与
     * ThemeFlags.isLegal 的 10 态一一对应。
     */
    fun themeIdOf(
        mono: Boolean,
        cyberpunk: Boolean,
        stompbox: Boolean,
        tuft: Boolean,
        posy: Boolean,
        ember: Boolean,
        ivory: Boolean,
        tideLamp: Boolean,
        candyWheel: Boolean,
    ): AppearanceThemeId = when {
        mono -> AppearanceThemeId.MONO
        stompbox -> AppearanceThemeId.STOMPBOX
        tuft -> AppearanceThemeId.TUFT
        posy -> AppearanceThemeId.POSY
        ember -> AppearanceThemeId.EMBER
        ivory -> AppearanceThemeId.IVORY
        tideLamp -> AppearanceThemeId.TIDELAMP
        candyWheel -> AppearanceThemeId.CANDYWHEEL
        cyberpunk -> AppearanceThemeId.CYBERPUNK
        else -> AppearanceThemeId.BASE
    }

    // ── 序列化（两侧共用同一 Json 配置：字段序 + 默认值全编码 = 确定性）────

    private val json: Json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    /** 规范形态（revision 置空）编码 —— revision 哈希的计算基底。 */
    fun encodeCanonical(snapshot: AppearanceSnapshot): String =
        json.encodeToString(snapshot.copy(revision = ""))

    /** 完整编码（revision 已按 canonical 哈希填充）。 */
    fun encode(snapshot: AppearanceSnapshot): String = json.encodeToString(snapshot)

    /** 解码（仅做结构层反序列化；语义校验在 [parseAndValidate]）。 */
    fun decode(payload: String): AppearanceSnapshot = json.decodeFromString(payload)

    /** canonical JSON 的 SHA-256 前 16 位小写 hex（revision 形态与内容双校验）。 */
    fun revisionOf(canonicalJson: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(canonicalJson.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    /**
     * 完整编码：canonical → revision → 回填。发布器（宿主 AppearancePublisher）
     * 在下发前另行跑 [parseAndValidate] 全量自检 —— 编码本身不做语义校验，
     * 坏值快照允许被构造出来喂给校验器的负样测试（fail-closed 的可测性）。
     */
    fun encodeWithRevision(snapshot: AppearanceSnapshot): String {
        val canonical = encodeCanonical(snapshot)
        return encode(snapshot.copy(revision = revisionOf(canonical)))
    }

    // ── fail-closed 校验（§4.4 十二类坏输入，全部可单测）──────────────────

    /**
     * 完整校验：结构 → 身份 → revision → 时效 → 枚举 → 角色完备 → 数值域 → 组合矛盾。
     *
     * @param nowEpochMs 校验时刻（TTL / 未来偏移裁决）
     * @param minHostVersionCode 插件侧要求的最低宿主 versionCode（旧宿主快照拒收）
     */
    fun parseAndValidate(
        payload: String,
        nowEpochMs: Long,
        minHostVersionCode: Int,
    ): AppearanceParseResult {
        if (payload.toByteArray(Charsets.UTF_8).size > MAX_JSON_BYTES) {
            return err(AppearanceErrorCode.SCHEMA, "载荷超过 ${MAX_JSON_BYTES} 字节上限")
        }
        val snapshot = try {
            decode(payload)
        } catch (e: SerializationException) {
            return err(AppearanceErrorCode.SCHEMA, "JSON 结构非法：${e.message ?: "反序列化失败"}")
        } catch (e: IllegalArgumentException) {
            return err(AppearanceErrorCode.SCHEMA, "JSON 结构非法：${e.message ?: "参数非法"}")
        }
        if (snapshot.schema != SCHEMA) {
            return err(AppearanceErrorCode.SCHEMA, "schema 不符：${snapshot.schema}")
        }
        if (snapshot.hostPackage != HOST_PACKAGE) {
            return err(AppearanceErrorCode.SCHEMA, "hostPackage 不符：${snapshot.hostPackage}")
        }
        // revision 形态 + 重算一致（防重放拼接）。
        if (!Regex("^[0-9a-f]{16}$").matches(snapshot.revision)) {
            return err(AppearanceErrorCode.REVISION, "revision 形态非法：${snapshot.revision}")
        }
        val recomputed = revisionOf(encodeCanonical(snapshot))
        if (recomputed != snapshot.revision) {
            return err(AppearanceErrorCode.REVISION, "revision 重算不一致：${snapshot.revision} ≠ $recomputed")
        }
        // 时效：过期或超出未来偏移即拒（不猜、不静默沿用）。
        val age = nowEpochMs - snapshot.issuedAtEpochMs
        if (age > TTL_MS) {
            return err(AppearanceErrorCode.STALE, "快照已过期（${age / 60000} 分钟前签发，TTL ${TTL_MS / 60000} 分钟）")
        }
        if (age < -FUTURE_SKEW_MS) {
            return err(AppearanceErrorCode.STALE, "签发时刻超前 ${-age / 60000} 分钟（超出容忍偏移）")
        }
        if (snapshot.hostVersionCode < minHostVersionCode) {
            return err(
                AppearanceErrorCode.HOST_VERSION,
                "宿主版本过旧（code ${snapshot.hostVersionCode} < 所需 $minHostVersionCode）",
            )
        }
        // colors：36 角色恰集 + 8 hex + 不透明（A 通道 FF）。
        if (snapshot.colors.keys != COLOR_ROLES.toSet()) {
            val missing = COLOR_ROLES - snapshot.colors.keys
            val extra = snapshot.colors.keys - COLOR_ROLES.toSet()
            return err(
                AppearanceErrorCode.COLORS,
                "colors 角色集不符：缺 ${missing.take(4)}${if (missing.size > 4) "…" else ""}" +
                    "${if (extra.isEmpty()) "" else " / 多 ${extra.take(4)}"}",
            )
        }
        for ((role, value) in snapshot.colors) {
            if (!Regex("^[0-9A-Fa-f]{8}$").matches(value)) {
                return err(AppearanceErrorCode.COLORS, "colors.$role 非法色值：$value")
            }
            if (!value.startsWith("FF", ignoreCase = true)) {
                return err(AppearanceErrorCode.COLORS, "colors.$role 透明度非 FF（快照色板必须不透明）：$value")
            }
        }
        // typography：15 角色恰集 + 数值域。
        if (snapshot.typography.keys != TYPE_ROLES.toSet()) {
            return err(AppearanceErrorCode.ENUM, "typography 角色集不符（应恰 ${TYPE_ROLES.size} 角色）")
        }
        for ((role, spec) in snapshot.typography) {
            if (spec.fontSizeSp !in 1.0..200.0) {
                return err(AppearanceErrorCode.RANGE, "typography.$role.fontSizeSp 越界：${spec.fontSizeSp}")
            }
            if (spec.lineHeightSp != null && spec.lineHeightSp !in 1.0..400.0) {
                return err(AppearanceErrorCode.RANGE, "typography.$role.lineHeightSp 越界：${spec.lineHeightSp}")
            }
            if (spec.fontWeight != null && spec.fontWeight !in 100..1000) {
                return err(AppearanceErrorCode.RANGE, "typography.$role.fontWeight 越界：${spec.fontWeight}")
            }
            if (spec.letterSpacingSp != null && spec.letterSpacingSp !in -10.0..30.0) {
                return err(AppearanceErrorCode.RANGE, "typography.$role.letterSpacingSp 越界：${spec.letterSpacingSp}")
            }
        }
        // shapes：8 阶梯恰集 + 有限值。
        if (snapshot.shapes.keys != SHAPE_ROLES.toSet()) {
            return err(AppearanceErrorCode.ENUM, "shapes 阶梯集不符（应恰 ${SHAPE_ROLES.size} 阶）")
        }
        for ((step, dp) in snapshot.shapes) {
            if (dp.isNaN() || dp.isInfinite() || dp < 0.0 || dp > 200.0) {
                return err(AppearanceErrorCode.RANGE, "shapes.$step 越界：$dp")
            }
        }
        // glass：19 项调校逐项数值域（与设置页 coerceIn 同口径）。
        val glass = snapshot.glass
        val glassErrors = listOfNotNull(
            glass.intensity inRange 0.4..1.6 orError "glass.intensity",
            glass.edgeGlow inRange 0.0..1.0 orError "glass.edgeGlow",
            glass.tintOpacity inRange 0.1..1.0 orError "glass.tintOpacity",
            glass.blurScale inRange 0.4..1.6 orError "glass.blurScale",
            glass.lensScale inRange 0.4..1.6 orError "glass.lensScale",
            glass.touchRim inRange 0.0..1.0 orError "glass.touchRim",
            glass.pressDeform inRange 0.0..0.25 orError "glass.pressDeform",
            glass.reboundDamping inRange 0.3..1.0 orError "glass.reboundDamping",
            glass.inAppScrimLight inRange 0.0..1.0 orError "glass.inAppScrimLight",
        )
        if (glassErrors.isNotEmpty()) {
            return err(AppearanceErrorCode.RANGE, glassErrors.joinToString("；"))
        }
        if (glass.snapshotScale !in 1..3) {
            return err(AppearanceErrorCode.RANGE, "glass.snapshotScale 越界：${glass.snapshotScale}")
        }
        if (glass.paletteId !in GLASS_PALETTE_IDS) {
            return err(AppearanceErrorCode.ENUM, "glass.paletteId 未登记：${glass.paletteId}")
        }
        // background：scrim 数值域（MAPPED 语义结论）。
        if (snapshot.background.scrim !in 0.0..0.75) {
            return err(AppearanceErrorCode.RANGE, "background.scrim 越界：${snapshot.background.scrim}")
        }
        // 组合矛盾：HUD 只在赛博档启用；动态取色与九档互斥（写入侧已裁决，此处兜底）。
        if (snapshot.hud.enabled && snapshot.themeId != AppearanceThemeId.CYBERPUNK) {
            return err(AppearanceErrorCode.ENUM, "hud.enabled 与 themeId=${snapshot.themeId} 矛盾（HUD 仅赛博档）")
        }
        if (snapshot.dynamicColorEffective && snapshot.themeId != AppearanceThemeId.BASE) {
            return err(AppearanceErrorCode.ENUM, "dynamicColorEffective 与 themeId=${snapshot.themeId} 矛盾（九档短路动态取色）")
        }
        // applicability：三清单非空重叠即拒（诚实边界矩阵的完整性底线）。
        val applicability = snapshot.applicability
        val allIds = applicability.follow + applicability.mapped + applicability.hostOnly
        if (allIds.isEmpty()) {
            return err(AppearanceErrorCode.SCHEMA, "applicability 矩阵为空")
        }
        if (allIds.size != allIds.toSet().size) {
            return err(AppearanceErrorCode.SCHEMA, "applicability 存在重复 settingId")
        }
        return AppearanceParseResult.Ok(snapshot)
    }

    /** 玻璃色板 id 闭集（由 themeId / 明暗 / 动态取色派生，工厂侧单点生成）。 */
    val GLASS_PALETTE_IDS: Set<String> = setOf(
        "BASE_DARK", "BASE_LIGHT", "DYNAMIC",
        "MONO", "STOMPBOX", "TUFT", "POSY", "EMBER", "IVORY", "TIDELAMP", "CANDYWHEEL",
    )

    private fun err(code: AppearanceErrorCode, message: String): AppearanceParseResult.Err =
        AppearanceParseResult.Err(code, message)

    // 中缀数值域校验助手（可读性：`x inRange 0.4..1.6 orError "名"` → null | 名）。
    private infix fun Double.inRange(range: ClosedRange<Double>): Boolean =
        !isNaN() && !isInfinite() && this in range

    private infix fun Boolean.orError(name: String): String? = if (this) null else name
}

// ── 拉起提示的进程内修订号 Hub（D-2 双通道的 Intent 侧）──────────────────
//
//  宿主 [com.abyss.tools.appearance.AppearancePublisher] 每次刷新写入本
//  Hub；feature:plugins 的 PluginAppLauncher 读它给白名单三包附加
//  EXTRA_APPEARANCE_REVISION（仅 16 hex 提示，零主题 JSON）。放 core:common
//  纯 JVM 单例：跨模块可读、无 Android 依赖、可单测。

/** 外观快照修订号的进程内广播位（宿主发布器写、拉起器读）。 */
object AppearanceRevisionHub {

    @Volatile
    var revision: String = ""

    /** 最近一次成功签发的完整载荷（Provider 兜底读取面；空串 = 尚未发布）。 */
    @Volatile
    var payloadJson: String = ""
}
