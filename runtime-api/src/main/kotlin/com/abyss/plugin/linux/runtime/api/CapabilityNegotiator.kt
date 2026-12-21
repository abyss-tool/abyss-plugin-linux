package com.abyss.plugin.linux.runtime.api

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * 能力协商器（FR-005 · 纯 JVM，L2 能力总线）。
 *
 * 输入：能力描述符 × 宿主 API 版本 × 消费方请求的特性；输出四种结论之一。
 * 纪律：降级必须**附带可用能力清单**（`Degraded.features`），禁止用降级掩盖
 * 真实不兼容（DS §13.2）；未提供的特性一律明确拒绝并给出特性名（禁止隐藏失败）。
 */
object CapabilityNegotiator {

    sealed interface Outcome {

        /** 全量放行：宿主满足描述符，且请求特性全部已实现。 */
        data class Full(val features: Set<Feature>, val limits: CapabilityLimits) : Outcome

        /** 降级放行：宿主 API 不足，按稳定档收紧（诊断码 `X_NEG_HOST_API_DEGRADED`）。 */
        data class Degraded(
            val features: Set<Feature>,
            val limits: CapabilityLimits,
            val code: String = CODE_DEGRADED,
        ) : Outcome

        /** 预览档：仅注册描述符，不开放会话（诊断码 `X_NEG_PROVISIONAL`）。 */
        data class Provisional(val code: String = CODE_PROVISIONAL, val reason: String) : Outcome

        /** 拒绝（fail-closed）：code ∈ DC-102 错误码表。 */
        data class Rejected(val code: String, val reason: String) : Outcome
    }

    const val CODE_DEGRADED: String = "X_NEG_HOST_API_DEGRADED"
    const val CODE_PROVISIONAL: String = "X_NEG_PROVISIONAL"

    /**
     * 不指定执行域的协商：请求特性必须落在「已实现域」提供的特性并集内。
     */
    fun negotiate(descriptor: CapabilityDescriptor, hostApi: Int, requested: Set<Feature>): Outcome {
        hostGate(descriptor, hostApi, requested)?.let { return it }
        val unsupported = requested - descriptor.implementedFeatures()
        if (unsupported.isNotEmpty()) {
            return Outcome.Rejected(
                "E_FEATURE_UNSUPPORTED",
                "当前版本不支持的特性：${unsupported.joinToString { it.id }}（执行域尚未随本版本提供）",
            )
        }
        return Outcome.Full(requested, descriptor.limits)
    }

    /**
     * 指定执行域的协商（切域 / 面板展示用）：域未登记或引擎未实现 → `E_DOMAIN_UNAVAILABLE`，
     * 该域未声明的特性 → `E_FEATURE_UNSUPPORTED`。
     */
    fun negotiateForDomain(
        descriptor: CapabilityDescriptor,
        domain: RuntimeDomain,
        hostApi: Int,
        requested: Set<Feature>,
    ): Outcome {
        hostGate(descriptor, hostApi, requested)?.let { return it }
        val described = descriptor.domain(domain)
            ?: return Outcome.Rejected("E_DOMAIN_UNAVAILABLE", "执行域 ${domain.id} 未在能力描述符中登记")
        if (!described.implemented) {
            return Outcome.Rejected(
                "E_DOMAIN_UNAVAILABLE",
                "执行域 ${domain.id} 尚未随本版本提供（冷启动约 ${described.coldStartMs / 1000} 秒，规格已声明，引擎待接入）",
            )
        }
        val unsupported = requested - described.features
        if (unsupported.isNotEmpty()) {
            val planned = unsupported intersect described.plannedFeatures
            val reason = if (planned.isNotEmpty()) {
                "执行域 ${domain.id} 的特性 ${planned.joinToString { it.id }} 规划中，本版本尚未提供"
            } else {
                "执行域 ${domain.id} 不支持特性：${unsupported.joinToString { it.id }}"
            }
            return Outcome.Rejected("E_FEATURE_UNSUPPORTED", reason)
        }
        return Outcome.Full(requested, descriptor.limits)
    }

    /** 宿主 API 门槛：满足 → null（继续后续校验）；不满足 → 按协商策略给结论。 */
    private fun hostGate(descriptor: CapabilityDescriptor, hostApi: Int, requested: Set<Feature>): Outcome? {
        if (hostApi >= descriptor.hostApi) return null
        return when (descriptor.negotiation) {
            NegotiationPolicy.STRICT -> Outcome.Rejected(
                "E_HOST_API_TOO_LOW",
                "请升级深渊工具主壳：${descriptor.id.value} 需要 HOST_API ≥ ${descriptor.hostApi}（当前 $hostApi）",
            )
            NegotiationPolicy.DEGRADE -> {
                // 降级档 = 请求特性 ∩ v1 稳定档特性 ∩ 已实现特性；EXEC 是公共子集，缺了就不成会话。
                val stable = requested intersect Feature.V1 intersect descriptor.implementedFeatures()
                if (Feature.EXEC !in stable) {
                    Outcome.Rejected(
                        "E_FEATURE_UNSUPPORTED",
                        "兼容模式下没有可用能力（请求的 ${requested.joinToString { it.id }} 均需 HOST_API ≥ ${descriptor.hostApi}）",
                    )
                } else {
                    Outcome.Degraded(stable, descriptor.limits)
                }
            }
            NegotiationPolicy.PROVISIONAL -> Outcome.Provisional(
                reason = "${descriptor.id.value} 为预览档能力：待主壳升级到 HOST_API ≥ ${descriptor.hostApi} 后可用（当前 $hostApi）",
            )
        }
    }
}

/**
 * v3 能力描述符 JSON 解析器（`capabilities["linux-runtime-v2"]` 对象）。
 *
 * 解析纪律与 v1 [LinuxCapabilityParser] 一致：`ignoreUnknownKeys` 前向兼容、不 isLenient、
 * 坏数据一律抛 [IllegalArgumentException]（调用方 fail-closed）。未登记的执行域 id
 * 允许出现在描述符里（注册表式前向兼容），但其会话能否打开以提供方引擎为准。
 */
object CapabilityDescriptorParser {

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
    }

    @Serializable
    private data class DomainDto(
        val id: String? = null,
        val kernel: String? = null,
        val coldStartMs: Int? = null,
        val features: List<String> = emptyList(),
        val plannedFeatures: List<String> = emptyList(),
        val assets: List<String> = emptyList(),
        val residentCapable: Boolean = false,
        val implemented: Boolean = true,
    )

    @Serializable
    private data class LimitsDto(
        val maxMemoryMb: Int? = null,
        val maxExecTimeoutSec: Int? = null,
        val maxOutputBytes: Long? = null,
        val maxConcurrentExec: Int? = null,
        val defaultQuotaGb: Int? = null,
    )

    @Serializable
    private data class AuthDto(
        val shizuku: String? = null,
        val grantTtlSec: Int? = null,
        val mediator: String? = null,
    )

    @Serializable
    private data class DescriptorDto(
        val capability: String? = null,
        val provider: String? = null,
        val since: String? = null,
        val stable: Boolean? = null,
        val hostApi: Int? = null,
        val domains: List<DomainDto> = emptyList(),
        val features: List<String> = emptyList(),
        val arch: List<String> = emptyList(),
        val limits: LimitsDto? = null,
        val auth: AuthDto? = null,
        val extensions: List<ExtensionDeclaration> = emptyList(),
        val negotiation: NegotiationPolicy? = null,
    )

    /** 解析 `capabilities` 对象内单个能力的描述（v2 描述符形态）。 */
    fun parse(raw: String): CapabilityDescriptor {
        val dto = json.decodeFromString(DescriptorDto.serializer(), raw)
        return fromDto(dto)
    }

    /**
     * 解析 `capabilities` 整个对象：同一帧读入 v1 与 v2 两份描述（AC-001 ②）。
     * 键为能力 id；未知键忽略（前向兼容）。
     */
    fun parseCapabilities(raw: String): Map<CapabilityId, CapabilityDescriptor> {
        val element = json.parseToJsonElement(raw)
        require(element is JsonObject) { "capabilities 应为对象（能力 id → 描述）" }
        return element.entries.mapNotNull { (key, value) ->
            // 只解析 Linux 运行时能力（`linux-runtime-v*`）：其余能力（如 antivirus-engine-v1）
            // 的描述结构由各自提供方定义，不是本解析器的职责 —— 跳过而非误判为坏数据。
            if (!key.startsWith("linux-runtime-v")) return@mapNotNull null
            val id = runCatching { CapabilityId(key) }.getOrNull() ?: return@mapNotNull null
            val text = value.toString()
            // 一旦出现 v2 专有键，就只按 v2 描述符解析（坏数据直接抛，不回落 v1 把扩展声明静默丢掉）；
            // 纯 v1 描述（无 since / features 全集等 v2 必填项）经 v1 解析器转换。
            val declaresV2 = (value as? JsonObject)?.keys?.any { it in V2_ONLY_KEYS } == true
            val descriptor = if (declaresV2) {
                parse(text)
            } else {
                runCatching { parse(text) }.getOrElse { CapabilityDescriptor.fromV1(LinuxCapabilityParser.parse(text)) }
            }
            id to descriptor
        }.toMap()
    }

    private val V2_ONLY_KEYS = setOf("capability", "since", "features", "extensions", "negotiation", "stable")

    private fun fromDto(dto: DescriptorDto): CapabilityDescriptor {
        val domains = dto.domains.map { d ->
            val id = requireNotNull(d.id) { "domains[].id 缺失" }
            val kernel = d.kernel ?: RuntimeDomain.fromId(id)?.kernel
                ?: throw IllegalArgumentException("domains[$id].kernel 缺失（未登记的执行域必须显式声明 kernel）")
            DomainDescriptor(
                id = id,
                kernel = kernel,
                coldStartMs = requireNotNull(d.coldStartMs) { "domains[$id].coldStartMs 缺失（切域弹层耗时预期数据源）" },
                features = features(id, d.features),
                plannedFeatures = features(id, d.plannedFeatures),
                assets = d.assets.toSet(),
                residentCapable = d.residentCapable,
                implemented = d.implemented,
            )
        }
        // features 全集缺省 = 各域声明特性的并集（描述符自洽，无需重复维护）。
        val union = domains.flatMap { it.declaredFeatures }.toSet()
        return CapabilityDescriptor(
            id = dto.capability?.let { CapabilityId(it.trim()) } ?: CapabilityId.LINUX_RUNTIME_V2,
            provider = dto.provider ?: "abyss-plugin-linux",
            since = dto.since ?: "",
            stable = dto.stable ?: false,
            hostApi = dto.hostApi ?: CapabilityDescriptor.HOST_API_V3,
            domains = domains,
            features = if (dto.features.isEmpty()) union else features("capabilities", dto.features),
            arch = dto.arch.toSet().ifEmpty { setOf("arm64") },
            limits = CapabilityLimits(
                maxMemoryMb = dto.limits?.maxMemoryMb ?: ResourceLimits.DEFAULT_MAX_MEMORY_MB,
                maxExecTimeoutSec = dto.limits?.maxExecTimeoutSec ?: ResourceLimits.DEFAULT_EXEC_TIMEOUT_SEC,
                maxOutputBytes = dto.limits?.maxOutputBytes ?: SessionSpec.MAX_OUTPUT_BYTES,
                maxConcurrentExec = dto.limits?.maxConcurrentExec ?: 1,
                defaultQuotaGb = dto.limits?.defaultQuotaGb ?: CapabilityLimits.DEFAULT_QUOTA_GB,
            ),
            auth = CapabilityAuth(
                shizuku = dto.auth?.shizuku ?: "ownAuth",
                grantTtlSec = dto.auth?.grantTtlSec ?: SessionGrant.TTL_MAX_SEC.toInt(),
                mediator = dto.auth?.mediator ?: "PluginBroker",
            ),
            extensions = dto.extensions,
            negotiation = dto.negotiation ?: NegotiationPolicy.STRICT,
        )
    }

    private fun features(where: String, raw: List<String>): Set<Feature> =
        raw.map { f -> requireNotNull(Feature.fromId(f)) { "$where.features 非法 → $f" } }.toSet()
}
