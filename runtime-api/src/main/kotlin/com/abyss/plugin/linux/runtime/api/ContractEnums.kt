package com.abyss.plugin.linux.runtime.api

import kotlinx.serialization.Serializable

/**
 * 执行域（SRS-101 术语事实源 / ADR-100 D-2）。
 *
 * - [PROOT_USERLAND]：复用 Android 内核的 Alpine 用户空间（PRoot ptrace
 *   用户态 chroot 模拟）。冷启动目标 ≤8s，默认域。
 * - [QEMU_VM]：自带 Linux 内核的完整系统（QEMU TCG arm64）。冷启动
 *   目标 ≤180s，显式切换的兼容域（非默认）。
 * - [UML_GUEST]：User-Mode Linux 真内核执行域（LIN-006 / SRS-106 D-4）。
 *   一个真内核进程换来完整 Linux 语义，代价是约 384MB 常驻内存与一份
 *   ext4 磁盘；冷启动目标 10–20s。**声明域能力，引擎尚未随版本提供** ——
 *   打开该域会话返回 `E_DOMAIN_UNAVAILABLE`（诚实降级，不假装 READY）。
 *
 * 执行域的**描述**自 v3 契约族起改由 [DomainDescriptor] 注册表承载
 * （新增域只需在 L0 落实现 + L2 登记描述符）；本枚举保留为会话规格
 * （[SessionSpec.preferredDomain]）可寻址的已知域集合。
 *
 * 纪律（ARC-101 §2）：会话不可原地换域 —— 切域 = close 旧会话 +
 * openSession 新会话，必须经用户确认并展示耗时/存储/性能预期。
 */
enum class RuntimeDomain(val id: String, val kernel: String) {
    PROOT_USERLAND("PROOT_USERLAND", "shared-android"),
    QEMU_VM("QEMU_VM", "guest-linux"),
    UML_GUEST("UML_GUEST", "guest-uml");

    companion object {
        fun fromId(raw: String): RuntimeDomain? = entries.firstOrNull { it.id == raw }
    }
}

/** 能力标识（SRS-101）：`linux-runtime-v1` 稳定档；`linux-runtime-v2` 为 v3 契约族增量档。 */
@Serializable
data class CapabilityId(val value: String) {
    init {
        require(CAPABILITY_PATTERN.matches(value)) {
            "capability id 形态非法 → $value（应为 ^[a-z0-9-]+-v[0-9]+\$，DC-100 §2）"
        }
    }

    val major: Int get() = value.substringAfterLast("-v").toInt()

    override fun toString(): String = value

    companion object {
        val CAPABILITY_PATTERN = Regex("^[a-z0-9-]+-v[0-9]+$")

        /** 稳定档能力（HOST_API v2 起提供，描述结构固定为 [LinuxCapability]）。 */
        val LINUX_RUNTIME_V1 = CapabilityId("linux-runtime-v1")

        /**
         * v3 契约族增量档：描述结构为 [CapabilityDescriptor]（域注册表 /
         * 协商策略 / 扩展声明 / 常驻与端口特性）。v1 与 v2 **并存** ——
         * 旧消费方继续依赖 v1，新消费方按需依赖 v2（AC-001 双解析）。
         */
        val LINUX_RUNTIME_V2 = CapabilityId("linux-runtime-v2")

        /** 组织内已注册的 Linux 运行时能力。 */
        val REGISTERED: Set<CapabilityId> = setOf(LINUX_RUNTIME_V1, LINUX_RUNTIME_V2)
    }
}

/**
 * 会话状态机（ARC-101 §2，10 状态）。
 *
 * 迁移表（节选关键边，完整门禁见 :session 的 SessionStateMachine）：
 * ```
 * UNINITIALIZED ─openSession→ ASSET_CHECKING
 * ASSET_CHECKING ─资产缺失→ ASSET_DOWNLOADING ─失败→ UNAVAILABLE
 * ASSET_DOWNLOADING ─校验通过→ PROBING
 * PROBING ─探测通过→ READY ─exec/pty→ BUSY ─完成→ READY
 * PROBING ─平台限制→ DEGRADED ─拒绝/无法切域→ UNAVAILABLE
 * READY ─close/引用归零→ CLOSING ─回收完成→ CLOSED
 * ```
 */
enum class SessionState(val id: String) {
    UNINITIALIZED("UNINITIALIZED"),
    ASSET_CHECKING("ASSET_CHECKING"),
    ASSET_DOWNLOADING("ASSET_DOWNLOADING"),
    PROBING("PROBING"),
    DEGRADED("DEGRADED"),
    READY("READY"),
    BUSY("BUSY"),
    UNAVAILABLE("UNAVAILABLE"),
    CLOSING("CLOSING"),
    CLOSED("CLOSED");

    companion object {
        fun fromId(raw: String): SessionState? = entries.firstOrNull { it.id == raw }
    }
}

/**
 * 会话能力特性（ARC-101 §1 能力矩阵）。
 *
 * 前 7 项为 v1 稳定档；后 4 项为 v3 契约族增量（LIN-007 常驻与转发 /
 * SRV-100 服务器扩展点 / LIN-006 UML 真内核）。增量特性按域声明于
 * [DomainDescriptor]，请求未提供的特性一律 `E_FEATURE_UNSUPPORTED`（禁止隐藏失败）。
 */
enum class Feature(val id: String) {
    EXEC("EXEC"),
    PTY("PTY"),
    FILE_IO("FILE_IO"),
    PKG_INSTALL("PKG_INSTALL"),
    PORT_FORWARD("PORT_FORWARD"),
    VNC("VNC"),
    SNAPSHOT("SNAPSHOT"),
    /** 常驻会话：READY 的可逆子态（不新增顶层状态，AC-005）。 */
    RESIDENT_SESSION("RESIDENT_SESSION"),
    /** 真内核语义（UML / QEMU 域；PRoot 复用 Android 内核，不具备）。 */
    REAL_KERNEL("REAL_KERNEL"),
    /** 客户机独立网络栈（slirp / UML 独立栈；PRoot 共享宿主网络）。 */
    PRIVATE_NETSTACK("PRIVATE_NETSTACK"),
    /** 服务生命周期托管（有界重启 + 退避 + FGS 承载）。 */
    SERVICE_LIFECYCLE("SERVICE_LIFECYCLE");

    companion object {
        fun fromId(raw: String): Feature? = entries.firstOrNull { it.id == raw }

        /** v1 稳定档特性集合（7 项）。 */
        val V1: Set<Feature> = setOf(EXEC, PTY, FILE_IO, PKG_INSTALL, PORT_FORWARD, VNC, SNAPSHOT)
    }
}

/** PRoot 域能力矩阵（ARC-101 §1：VNC/SNAPSHOT 不支持，返回 E_FEATURE_UNSUPPORTED）。 */
val PROOT_SUPPORTED_FEATURES: Set<Feature> = setOf(
    Feature.EXEC, Feature.PTY, Feature.FILE_IO, Feature.PKG_INSTALL, Feature.SERVICE_LIFECYCLE,
)

/**
 * QEMU 域能力矩阵（公共子集 + VNC / SNAPSHOT / PORT_FORWARD）。
 * 显式列举而非 `Feature.entries.toSet()` —— 否则后续新增的任何枚举都会被
 * 静默并入「已支持」，把声明能力伪装成可用能力。
 */
val QEMU_SUPPORTED_FEATURES: Set<Feature> = Feature.V1

/**
 * UML 域能力矩阵（LIN-006 FR-010）：真内核与独立网络栈，但**无快照**
 * （快照请求须显式说明不支持，AC-014），也不提供 VNC（图形走 X11 转发 / 客户端视图）。
 */
val UML_SUPPORTED_FEATURES: Set<Feature> = setOf(
    Feature.EXEC,
    Feature.PTY,
    Feature.FILE_IO,
    Feature.PKG_INSTALL,
    Feature.PORT_FORWARD,
    Feature.RESIDENT_SESSION,
    Feature.REAL_KERNEL,
    Feature.PRIVATE_NETSTACK,
    Feature.SERVICE_LIFECYCLE,
)

/**
 * Shizuku 授权展示状态（LIN-005 §4，消费方握手时只读 RuntimeInfo.shizukuState，
 * 不自行判断）。
 */
enum class ShizukuAuthState(val id: String) {
    /** 未检测到 Shizuku + 安装引导。 */
    NOT_INSTALLED("NOT_INSTALLED"),

    /** 已安装未运行 + 无线调试/ADB 启动引导。 */
    NOT_RUNNING("NOT_RUNNING"),

    /** 运行中但未授权本插件 + 跳转授权列表引导。 */
    NOT_GRANTED("NOT_GRANTED"),

    /** 已授权（显示授权包名与 uid 2000；允许 uid2000 链路）。 */
    GRANTED("GRANTED"),

    /** 授权被撤销 → 重新授权引导。 */
    REVOKED("REVOKED"),

    /** 授权失效（Shizuku 重启等）→ 重新检测。 */
    STALE("STALE");

    companion object {
        fun fromId(raw: String): ShizukuAuthState? = entries.firstOrNull { it.id == raw }
    }
}

/** 探测摘要原因码（非 E_ 前缀的诊断标签，LIN-001/004）。 */
object ProbeSummary {
    /** ptrace 被平台限制（ColorOS 15/16 / MagicOS；已知 ROM 清单 + 切域建议）。 */
    const val PROOT_BLOCKED: String = "PROOT_BLOCKED"

    /** ptrace 经 App 沙箱可用。 */
    const val VIA_APP_SANDBOX: String = "app_sandbox"

    /** ptrace 经 Shizuku uid2000 上下文可用。 */
    const val VIA_UID2000: String = "uid2000"

    /** Shizuku 授权缺失（降级链第 2 步，最多重探测 1 次）。 */
    const val NEED_SHIZUKU: String = "NEED_SHIZUKU"

    /** 平台限制且无法绕过（降级链第 3 步）。 */
    const val PLATFORM_BLOCKED: String = "PLATFORM_BLOCKED"
}
