package com.abyss.plugin.linux.runtime.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * v3 契约族能力描述符与协商（FR-001 / FR-005 · AC-001 双解析 · AC-007 协商降级）。
 *
 * 夹具与 `tools/tests/fixtures/capability-v*.json` 同源（测试夹具即通道契约镜像，DC-010）。
 */
class CapabilityDescriptorTest {

    private val v2Json = """
        {
          "capability": "linux-runtime-v2",
          "provider": "abyss-plugin-linux",
          "since": "0.5.0",
          "stable": false,
          "hostApi": 3,
          "domains": [
            {
              "id": "PROOT_USERLAND", "kernel": "shared-android", "coldStartMs": 8000,
              "features": ["EXEC", "PTY", "FILE_IO", "PKG_INSTALL", "SERVICE_LIFECYCLE"],
              "plannedFeatures": ["PORT_FORWARD", "RESIDENT_SESSION"],
              "assets": ["rootfs", "toolchain"], "residentCapable": false, "implemented": true
            },
            {
              "id": "QEMU_VM", "kernel": "guest-linux", "coldStartMs": 180000,
              "features": ["EXEC", "PTY", "FILE_IO", "PKG_INSTALL", "PORT_FORWARD", "VNC", "SNAPSHOT",
                           "RESIDENT_SESSION", "REAL_KERNEL", "PRIVATE_NETSTACK", "SERVICE_LIFECYCLE"],
              "assets": ["image"], "residentCapable": true, "implemented": false
            },
            {
              "id": "UML_GUEST", "kernel": "guest-uml", "coldStartMs": 20000,
              "features": ["EXEC", "PTY", "FILE_IO", "PKG_INSTALL", "PORT_FORWARD",
                           "RESIDENT_SESSION", "REAL_KERNEL", "PRIVATE_NETSTACK", "SERVICE_LIFECYCLE"],
              "assets": ["image"], "residentCapable": true, "implemented": false
            }
          ],
          "arch": ["arm64"],
          "limits": {"maxMemoryMb": 2048, "maxExecTimeoutSec": 1800, "maxOutputBytes": 1048576,
                     "maxConcurrentExec": 1, "defaultQuotaGb": 8},
          "auth": {"shizuku": "ownAuth", "grantTtlSec": 300, "mediator": "PluginBroker"},
          "extensions": [
            {"id": "abyss-plugin-linux.status", "type": "WORKSPACE_PANEL", "provides": "status",
             "slot": "workspace", "version": "1.0.0", "rank": 10, "title": "环境状态",
             "activity": "com.abyss.plugin.linux.ui.MainActivity"}
          ],
          "negotiation": "DEGRADE",
          "futureField": {"unknown": true}
        }
    """.trimIndent()

    /** v1 描述（plugin.json v2 形态：无 capability / since，来自 provides[] 侧信息）。 */
    private val v1Json = """
        {
          "hostApi": 2,
          "domains": [
            {"id": "PROOT_USERLAND", "kernel": "shared-android", "coldStartMs": 8000,
             "features": ["EXEC", "PTY", "FILE_IO", "PKG_INSTALL"], "assets": ["rootfs", "toolchain"]},
            {"id": "QEMU_VM", "kernel": "guest-linux", "coldStartMs": 180000,
             "features": ["EXEC", "PTY", "FILE_IO", "PKG_INSTALL", "VNC", "SNAPSHOT", "PORT_FORWARD"],
             "assets": ["image"]}
          ],
          "arch": ["arm64"],
          "limits": {"maxMemoryMb": 2048, "maxExecTimeoutSec": 1800, "maxOutputBytes": 1048576,
                     "maxConcurrentExec": 1, "defaultQuotaGb": 8},
          "auth": {"shizuku": "ownAuth", "grantTtlSec": 300, "mediator": "PluginBroker"}
        }
    """.trimIndent()

    @Test
    fun `v2 描述符解析 - 未知键忽略且三域登记`() {
        val d = CapabilityDescriptorParser.parse(v2Json)
        assertEquals(CapabilityId.LINUX_RUNTIME_V2, d.id)
        assertEquals(3, d.domains.size)
        assertEquals(NegotiationPolicy.DEGRADE, d.negotiation)
        assertEquals(1, d.extensions.size)
        assertEquals("abyss-plugin-linux.status", d.extensions.single().id)
        // features 全集缺省 = 各域声明特性并集
        assertTrue(Feature.VNC in d.features)
        assertTrue(Feature.REAL_KERNEL in d.features)
        // 已实现特性只来自 implemented=true 的域
        assertEquals(PROOT_SUPPORTED_FEATURES, d.implementedFeatures())
        assertTrue(d.isOpenable(RuntimeDomain.PROOT_USERLAND))
        assertFalse(d.isOpenable(RuntimeDomain.QEMU_VM))
        assertFalse(d.isOpenable(RuntimeDomain.UML_GUEST))
    }

    @Test
    fun `v1 描述转换 - 声明即支持且协商策略 STRICT`() {
        val d = CapabilityDescriptor.fromV1(LinuxCapabilityParser.parse(v1Json))
        assertEquals(CapabilityId.LINUX_RUNTIME_V1, d.id)
        assertEquals(NegotiationPolicy.STRICT, d.negotiation)
        assertEquals(2, d.hostApi)
        assertTrue(d.isOpenable(RuntimeDomain.QEMU_VM))
        assertTrue(d.extensions.isEmpty())
    }

    @Test
    fun `同帧双解析 - v1 与 v2 描述并存`() {
        val raw = """{"linux-runtime-v1": $v1Json, "linux-runtime-v2": $v2Json, "antivirus-engine-v1": {"x": 1}}"""
        val all = CapabilityDescriptorParser.parseCapabilities(raw)
        assertEquals(setOf(CapabilityId.LINUX_RUNTIME_V1, CapabilityId.LINUX_RUNTIME_V2), all.keys)
        assertEquals(NegotiationPolicy.STRICT, all.getValue(CapabilityId.LINUX_RUNTIME_V1).negotiation)
        assertEquals(NegotiationPolicy.DEGRADE, all.getValue(CapabilityId.LINUX_RUNTIME_V2).negotiation)
    }

    @Test
    fun `协商 - 宿主满足描述符且特性已实现则全量放行`() {
        val d = CapabilityDescriptorParser.parse(v2Json)
        val outcome = CapabilityNegotiator.negotiate(d, hostApi = 3, requested = setOf(Feature.EXEC, Feature.PTY))
        assertTrue(outcome is CapabilityNegotiator.Outcome.Full)
        assertEquals(setOf(Feature.EXEC, Feature.PTY), (outcome as CapabilityNegotiator.Outcome.Full).features)
    }

    @Test
    fun `协商 - 宿主满足但特性未实现则明确拒绝并点名特性`() {
        val d = CapabilityDescriptorParser.parse(v2Json)
        val outcome = CapabilityNegotiator.negotiate(d, hostApi = 3, requested = setOf(Feature.EXEC, Feature.VNC))
        assertTrue(outcome is CapabilityNegotiator.Outcome.Rejected)
        outcome as CapabilityNegotiator.Outcome.Rejected
        assertEquals("E_FEATURE_UNSUPPORTED", outcome.code)
        assertTrue(outcome.reason.contains("VNC"))
    }

    @Test
    fun `协商 - STRICT 宿主不足时硬拒 E_HOST_API_TOO_LOW（旧插件行为不变）`() {
        val d = CapabilityDescriptorParser.parse(v2Json).copy(negotiation = NegotiationPolicy.STRICT)
        val outcome = CapabilityNegotiator.negotiate(d, hostApi = 2, requested = setOf(Feature.EXEC))
        assertTrue(outcome is CapabilityNegotiator.Outcome.Rejected)
        assertEquals("E_HOST_API_TOO_LOW", (outcome as CapabilityNegotiator.Outcome.Rejected).code)
    }

    @Test
    fun `协商 - DEGRADE 宿主不足时给出稳定档能力清单而非硬拒`() {
        val d = CapabilityDescriptorParser.parse(v2Json)
        val outcome = CapabilityNegotiator.negotiate(d, hostApi = 2, requested = setOf(Feature.EXEC, Feature.PTY, Feature.VNC))
        assertTrue(outcome is CapabilityNegotiator.Outcome.Degraded)
        outcome as CapabilityNegotiator.Outcome.Degraded
        assertEquals(CapabilityNegotiator.CODE_DEGRADED, outcome.code)
        assertEquals("X_NEG_HOST_API_DEGRADED", outcome.code)
        // 降级档 = 请求 ∩ v1 稳定档 ∩ 已实现：VNC 被剔除，EXEC / PTY 保留（附可用能力清单）
        assertEquals(setOf(Feature.EXEC, Feature.PTY), outcome.features)
    }

    @Test
    fun `协商 - DEGRADE 下没有稳定档能力则拒绝（不以降级掩盖不兼容）`() {
        val d = CapabilityDescriptorParser.parse(v2Json)
        val outcome = CapabilityNegotiator.negotiate(d, hostApi = 2, requested = setOf(Feature.VNC, Feature.SNAPSHOT))
        assertTrue(outcome is CapabilityNegotiator.Outcome.Rejected)
        assertEquals("E_FEATURE_UNSUPPORTED", (outcome as CapabilityNegotiator.Outcome.Rejected).code)
    }

    @Test
    fun `协商 - PROVISIONAL 仅注册描述符不开放会话`() {
        val d = CapabilityDescriptorParser.parse(v2Json).copy(negotiation = NegotiationPolicy.PROVISIONAL)
        val outcome = CapabilityNegotiator.negotiate(d, hostApi = 2, requested = setOf(Feature.EXEC))
        assertTrue(outcome is CapabilityNegotiator.Outcome.Provisional)
        assertEquals("X_NEG_PROVISIONAL", (outcome as CapabilityNegotiator.Outcome.Provisional).code)
    }

    @Test
    fun `按域协商 - 未实现域返回 E_DOMAIN_UNAVAILABLE 并如实说明`() {
        val d = CapabilityDescriptorParser.parse(v2Json)
        val outcome = CapabilityNegotiator.negotiateForDomain(d, RuntimeDomain.QEMU_VM, hostApi = 3, requested = setOf(Feature.EXEC))
        assertTrue(outcome is CapabilityNegotiator.Outcome.Rejected)
        outcome as CapabilityNegotiator.Outcome.Rejected
        assertEquals("E_DOMAIN_UNAVAILABLE", outcome.code)
        assertTrue(outcome.reason.contains("尚未随本版本提供"))
    }

    @Test
    fun `按域协商 - 规划中特性点名规划而非笼统拒绝`() {
        val d = CapabilityDescriptorParser.parse(v2Json)
        val outcome = CapabilityNegotiator.negotiateForDomain(d, RuntimeDomain.PROOT_USERLAND, hostApi = 3, requested = setOf(Feature.RESIDENT_SESSION))
        assertTrue(outcome is CapabilityNegotiator.Outcome.Rejected)
        outcome as CapabilityNegotiator.Outcome.Rejected
        assertEquals("E_FEATURE_UNSUPPORTED", outcome.code)
        assertTrue(outcome.reason.contains("规划中"))
    }

    @Test
    fun `按域协商 - PRoot 已实现域全量放行`() {
        val d = CapabilityDescriptorParser.parse(v2Json)
        val outcome = CapabilityNegotiator.negotiateForDomain(d, RuntimeDomain.PROOT_USERLAND, hostApi = 3, requested = PROOT_SUPPORTED_FEATURES)
        assertTrue(outcome is CapabilityNegotiator.Outcome.Full)
    }

    @Test
    fun `描述符自洽 - 域声明了能力全集之外的特性即拒`() {
        try {
            CapabilityDescriptor(
                id = CapabilityId.LINUX_RUNTIME_V2,
                since = "0.5.0",
                features = setOf(Feature.EXEC),
                domains = listOf(DomainDescriptor("PROOT_USERLAND", "shared-android", 8000, setOf(Feature.EXEC, Feature.VNC))),
            )
            fail("域特性超出全集应被拒绝")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("自相矛盾"))
        }
    }

    @Test
    fun `描述符自洽 - planned 与 features 重叠即拒`() {
        try {
            DomainDescriptor("PROOT_USERLAND", "shared-android", 8000, setOf(Feature.EXEC), setOf(Feature.EXEC))
            fail("重叠声明应被拒绝")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("重叠"))
        }
    }

    @Test
    fun `坏数据 fail-closed - v2 专有键出现时坏扩展声明不得回落 v1 被静默丢弃`() {
        val bad = """{"capability": "linux-runtime-v2", "since": "0.5.0", "hostApi": 3,
            "domains": [{"id": "PROOT_USERLAND", "kernel": "shared-android", "coldStartMs": 8000, "features": ["EXEC"]}],
            "extensions": [{"id": "BAD ID", "type": "WORKSPACE_PANEL", "provides": "x", "slot": "workspace", "version": "1.0.0"}]}"""
        try {
            CapabilityDescriptorParser.parseCapabilities("""{"linux-runtime-v2": $bad}""")
            fail("坏扩展声明必须解析失败")
        } catch (expected: Exception) {
            assertTrue(expected is IllegalArgumentException || expected.cause is IllegalArgumentException)
        }
    }

    @Test
    fun `未知执行域允许登记但须显式声明 kernel`() {
        val raw = """{"capability": "linux-runtime-v2", "since": "0.5.0", "hostApi": 3, "negotiation": "STRICT",
            "domains": [{"id": "AVF", "kernel": "guest-avf", "coldStartMs": 30000, "features": ["EXEC"], "implemented": false}]}"""
        val d = CapabilityDescriptorParser.parse(raw)
        // 注册表式前向兼容：描述符可登记契约枚举尚不认识的域（能否开会话以提供方引擎为准）
        assertNotNull(d.domain("AVF"))
        assertNull(RuntimeDomain.fromId("AVF"))
        try {
            CapabilityDescriptorParser.parse(
                """{"capability": "linux-runtime-v2", "since": "0.5.0", "hostApi": 3,
                    "domains": [{"id": "AVF", "coldStartMs": 30000, "features": ["EXEC"]}]}""",
            )
            fail("未登记域缺 kernel 应被拒绝")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("kernel"))
        }
    }
}
