package com.abyss.plugin.linux.runtime.api

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * v3 契约族的能力描述符（FR-001 —— 能力 / 域 / 特性 / 限额 / 授权 / 扩展声明的
 * **唯一事实源**；UI、CLI 与消费方插件都消费同一份描述符，不自判引擎状态）。
 *
 * 与 v1 [LinuxCapability] 的关系（向后兼容，AC-001 双解析）：
 *  - v1 描述结构**原样保留**（`capabilities["linux-runtime-v1"]`），旧宿主与旧消费方零改动；
 *  - 本描述符是 `capabilities["linux-runtime-v2"]` 的结构：域改为**注册表式**
 *    [DomainDescriptor]（新增域不改契约），新增协商策略与扩展声明；
 *  - 解析器 `ignoreUnknownKeys = true`，同一帧可读入 v1 与 v2 两份描述。
 */
@Serializable
data class CapabilityDescriptor(
    val id: CapabilityId,
    val provider: String = "abyss-plugin-linux",
    val since: String = "",
    val stable: Boolean = false,
    /** 本描述符所需的最低宿主 API（v3 契约族 = 3；不满足时按 [negotiation] 协商）。 */
    val hostApi: Int = HOST_API_V3,
    /** 域注册表：至少 1 个；每个域声明的特性必须是 [features] 的子集。 */
    val domains: List<DomainDescriptor> = emptyList(),
    /** 能力特性全集（各域声明特性的并集；必含 EXEC）。 */
    val features: Set<Feature> = emptySet(),
    val arch: Set<String> = setOf("arm64"),
    /** 上限事实源：消费方只能收紧，不得越权提高（FR-007）。 */
    val limits: CapabilityLimits = CapabilityLimits(),
    val auth: CapabilityAuth = CapabilityAuth(),
    /** 本提供方贡献的扩展点（`abyss-extension-v1`）。 */
    val extensions: List<ExtensionDeclaration> = emptyList(),
    /** 协商策略：宿主 API 不足时是硬拒、降级还是仅注册描述符（FR-005）。 */
    val negotiation: NegotiationPolicy = NegotiationPolicy.STRICT,
) {
    init {
        require(domains.isNotEmpty()) { "capabilities[${id.value}].domains 至少声明 1 个执行域" }
        require("arm64" in arch) { "arch 必须含 arm64（当前基线）" }
        require(since.isNotBlank()) { "since 必填（能力起始版本）" }
        require(hostApi >= 2) { "hostApi 必须 ≥ 2（HOST_API v2 起才有能力绑定）" }
        require(Feature.EXEC in features) { "features 必须包含 EXEC（公共子集）" }
        domains.forEach { d ->
            require(d.declaredFeatures.isNotEmpty()) { "domains[${d.id}].features 不得为空" }
            require(d.declaredFeatures.all { it in features }) {
                "域 ${d.id} 声明了能力全集之外的特性：${d.declaredFeatures - features}（描述符自相矛盾）"
            }
        }
        domains.map { it.id }.distinct().size.let { require(it == domains.size) { "domains[].id 重复" } }
        extensions.map { it.id }.distinct().size.let { require(it == extensions.size) { "extensions[].id 重复" } }
    }

    /** 当前版本引擎**真正能打开**的域所提供的特性（请求其余特性一律 E_FEATURE_UNSUPPORTED）。 */
    fun implementedFeatures(): Set<Feature> =
        domains.filter { it.implemented }.flatMap { it.features }.toSet() + setOf(Feature.EXEC)

    fun domain(id: String): DomainDescriptor? = domains.firstOrNull { it.id == id }

    fun domain(domain: RuntimeDomain): DomainDescriptor? = domain(domain.id)

    /** 该域能否打开会话：已登记且引擎已实现（未实现 ≠ 不支持 —— 须如实说明「尚未提供」）。 */
    fun isOpenable(domain: RuntimeDomain): Boolean = domain(domain)?.implemented == true

    companion object {
        /** v3 契约族（协商 + 扩展声明 + 域注册表）。 */
        const val HOST_API_V3: Int = 3

        /**
         * 由 v1 描述转换：v1 的语义是「声明即支持」，故域一律标记为已实现、
         * 协商策略取 STRICT（与 v2 时代 fail-closed 行为一致，旧插件行为不变）。
         */
        fun fromV1(v1: LinuxCapability): CapabilityDescriptor = CapabilityDescriptor(
            id = v1.capability,
            provider = v1.provider,
            since = v1.since,
            stable = true,
            hostApi = v1.hostApi,
            domains = v1.domains.map { d ->
                DomainDescriptor(
                    id = d.id.id,
                    kernel = d.kernel,
                    coldStartMs = d.coldStartMs,
                    features = d.features,
                    assets = d.assets,
                )
            },
            features = v1.domains.flatMap { it.features }.toSet() + setOf(Feature.EXEC),
            arch = v1.arch,
            limits = v1.limits,
            auth = v1.auth,
        )
    }
}

/**
 * 执行域描述符（L0 执行域在 L2 注册表中的登记项）。
 *
 * - [features]：该域提供的特性；[plannedFeatures]：规格已声明、本版本引擎尚未提供的
 *   特性（如实标注，不计入可用能力）；
 * - [coldStartMs]：冷启动预期的单一事实源（收口 v1 时代 `20000 vs 180000` 的口径矛盾）；
 * - [implemented]：引擎在本版本能否打开该域的会话。false 时宿主展示「声明域 · 尚未提供」。
 */
@Serializable
data class DomainDescriptor(
    val id: String,
    val kernel: String,
    val coldStartMs: Int,
    val features: Set<Feature> = emptySet(),
    val plannedFeatures: Set<Feature> = emptySet(),
    /** 依赖的资产类别（rootfs / toolchain / image）。 */
    val assets: Set<String> = emptySet(),
    /** 该域是否可承载常驻会话（LIN-007）。 */
    val residentCapable: Boolean = false,
    val implemented: Boolean = true,
) {
    init {
        require(id.isNotBlank()) { "domains[].id 不得为空" }
        require(kernel.isNotBlank()) { "domains[$id].kernel 不得为空" }
        require(coldStartMs > 0) { "domains[$id].coldStartMs 应为正整数 → $coldStartMs" }
        require(plannedFeatures.none { it in features }) {
            "domains[$id].plannedFeatures 与 features 重叠：${plannedFeatures intersect features}（声明自相矛盾）"
        }
    }

    /** 规格声明的全部特性（已实现 + 规划中），用于能力清单展示。 */
    val declaredFeatures: Set<Feature> get() = features + plannedFeatures
}

/**
 * 协商策略（FR-005 —— 取代 `minHost` 的 fail-closed 硬拒）。
 *
 * 宿主 API 低于描述符 [CapabilityDescriptor.hostApi] 时：
 *  - [STRICT]：拒绝加载（等价 v2 时代行为；**缺省值**，旧插件行为不变）；
 *  - [DEGRADE]：提供降级档（收紧到稳定档特性），UI 显示「当前为兼容模式，可用能力：…」；
 *  - [PROVISIONAL]：仅注册描述符，入口可见但不可用并给出原因。
 */
@Serializable
enum class NegotiationPolicy {
    STRICT,
    DEGRADE,
    PROVISIONAL,
}
