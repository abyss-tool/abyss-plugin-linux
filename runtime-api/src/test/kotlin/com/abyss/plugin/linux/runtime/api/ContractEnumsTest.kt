package com.abyss.plugin.linux.runtime.api

import com.abyss.plugin.linux.runtime.api.Feature.EXEC
import com.abyss.plugin.linux.runtime.api.Feature.FILE_IO
import com.abyss.plugin.linux.runtime.api.Feature.PTY
import com.abyss.plugin.linux.runtime.api.Feature.SNAPSHOT
import com.abyss.plugin.linux.runtime.api.Feature.VNC
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 契约枚举与标识（SRS-101 AC-003：代码常量与枚举逐项一致）。 */
class ContractEnumsTest {

    @Test
    fun `执行域枚举完整（v1 双域 + v3 增量 UML）`() {
        assertEquals(3, RuntimeDomain.entries.size)
        assertEquals("PROOT_USERLAND", RuntimeDomain.PROOT_USERLAND.id)
        assertEquals("QEMU_VM", RuntimeDomain.QEMU_VM.id)
        assertEquals("UML_GUEST", RuntimeDomain.UML_GUEST.id)
        assertEquals("shared-android", RuntimeDomain.PROOT_USERLAND.kernel)
        assertEquals("guest-linux", RuntimeDomain.QEMU_VM.kernel)
        assertEquals("guest-uml", RuntimeDomain.UML_GUEST.kernel)
    }

    @Test
    fun `fromId 反查大小写敏感且未知返回 null`() {
        assertEquals(RuntimeDomain.QEMU_VM, RuntimeDomain.fromId("QEMU_VM"))
        assertNull(RuntimeDomain.fromId("qemu_vm"))
        assertNull(RuntimeDomain.fromId(""))
    }

    @Test
    fun `会话状态机 10 状态`() {
        assertEquals(10, SessionState.entries.size)
        assertEquals(
            listOf(
                "UNINITIALIZED", "ASSET_CHECKING", "ASSET_DOWNLOADING", "PROBING",
                "DEGRADED", "READY", "BUSY", "UNAVAILABLE", "CLOSING", "CLOSED",
            ),
            SessionState.entries.map { it.id },
        )
    }

    @Test
    fun `能力 id 形态与主版本`() {
        assertEquals("linux-runtime-v1", CapabilityId.LINUX_RUNTIME_V1.value)
        assertEquals(1, CapabilityId.LINUX_RUNTIME_V1.major)
        try {
            CapabilityId("linux-runtime")
            fail("非法 capability id 应被拒绝")
        } catch (expected: IllegalArgumentException) {
        }
    }

    @Test
    fun `能力特性 11 项 - v1 稳定档 7 项 + v3 增量 4 项`() {
        assertEquals(11, Feature.entries.size)
        assertEquals(7, Feature.V1.size)
        assertEquals(
            listOf("RESIDENT_SESSION", "REAL_KERNEL", "PRIVATE_NETSTACK", "SERVICE_LIFECYCLE"),
            Feature.entries.drop(7).map { it.id },
        )
        // QEMU 矩阵显式列举：新增枚举不得被静默并入「已支持」
        assertEquals(Feature.V1, QEMU_SUPPORTED_FEATURES)
        // UML：真内核 + 独立网络栈，但无快照（LIN-006 FR-010）
        assertTrue(Feature.REAL_KERNEL in UML_SUPPORTED_FEATURES)
        assertTrue(Feature.SNAPSHOT !in UML_SUPPORTED_FEATURES)
        assertTrue(Feature.VNC !in UML_SUPPORTED_FEATURES)
        assertEquals(2, CapabilityId.REGISTERED.size)
        assertEquals(2, CapabilityId.LINUX_RUNTIME_V2.major)
    }

    @Test
    fun `域能力矩阵 - PRoot 不支持 VNC 快照`() {
        assertTrue(VNC !in PROOT_SUPPORTED_FEATURES)
        assertTrue(SNAPSHOT !in PROOT_SUPPORTED_FEATURES)
        assertTrue(EXEC in PROOT_SUPPORTED_FEATURES)
        assertTrue(PTY in PROOT_SUPPORTED_FEATURES)
        assertTrue(FILE_IO in PROOT_SUPPORTED_FEATURES)
        assertTrue(VNC in QEMU_SUPPORTED_FEATURES)
        assertTrue(SNAPSHOT in QEMU_SUPPORTED_FEATURES)
    }

    @Test
    fun `Shizuku 授权展示状态完备（含 REVOKED 与 STALE）`() {
        assertEquals(6, ShizukuAuthState.entries.size)
        assertEquals("GRANTED", ShizukuAuthState.GRANTED.id)
        assertNotNull(ShizukuAuthState.fromId("NOT_GRANTED"))
        assertNull(ShizukuAuthState.fromId("granted"))
    }

    @Test
    fun `探测摘要原因码常量`() {
        assertEquals("PROOT_BLOCKED", ProbeSummary.PROOT_BLOCKED)
        assertEquals("app_sandbox", ProbeSummary.VIA_APP_SANDBOX)
        assertEquals("uid2000", ProbeSummary.VIA_UID2000)
        assertEquals("NEED_SHIZUKU", ProbeSummary.NEED_SHIZUKU)
        assertEquals("PLATFORM_BLOCKED", ProbeSummary.PLATFORM_BLOCKED)
    }
}

/** 统一错误码表（DC-102 AC-002/AC-004：表内检索 + 人话 + 可恢复标记）。 */
class AbyssErrorCodesTest {

    @Test
    fun `全表条目唯一且非空人话`() {
        val codes = AbyssErrorCodes.ALL.map { it.code }
        assertEquals(codes.size, codes.toSet().size)
        AbyssErrorCodes.ALL.forEach { e ->
            assertTrue("${e.code} hint 为空", e.hint.isNotBlank())
        }
    }

    @Test
    fun `DC-102 表内代表码全部注册`() {
        listOf(
            "E_DEP_MISSING", "E_DEP_VERSION", "E_DEPENDENCY_CYCLE", "E_CAPABILITY_MISMATCH",
            "E_HOST_API_TOO_LOW", "E_SIGNATURE_MISMATCH", "E_GRANT_INVALID", "E_GRANT_EXPIRED",
            "E_GRANT_REPLAY", "E_DIRECT_BIND_DENIED", "E_ASSET_INDEX_BAD", "E_ASSET_URL_DENIED",
            "E_ASSET_VOLUME_HASH", "E_ASSET_WHOLE_HASH", "E_ASSET_FORMAT", "E_STORAGE_INSUFFICIENT",
            "E_ASSET_MIN_PLUGIN", "E_PROBE_PTRACE_BLOCKED", "E_PROBE_TIMEOUT", "E_TOOLCHAIN_LIBC",
            "E_VM_RESOURCE", "E_VM_TCG_UNAVAILABLE", "E_SHIZUKU_NOT_RUNNING", "E_SHIZUKU_NOT_GRANTED",
            "E_SHIZUKU_REVOKED", "E_SESSION_CLOSED", "E_CONCURRENT_LIMIT", "E_EXEC_TIMEOUT",
            "E_EXEC_TRUNCATED", "E_PATH_TRAVERSAL", "E_FEATURE_UNSUPPORTED", "E_RUNTIME_UNAVAILABLE",
            "E_RUNTIME_DEAD", "E_ARTIFACT_EMPTY", "E_ARTIFACT_FORMAT", "E_ARTIFACT_ALIGN",
            "E_ARTIFACT_SIGN", "E_ARTIFACT_DIGEST", "E_ARTIFACT_META", "E_INSTALL_TIMEOUT",
            "E_INSTALL_REJECTED",
        ).forEach { code ->
            assertTrue("错误码未注册 → $code", AbyssErrorCodes.isRegistered(code))
        }
    }

    @Test
    fun `ARC-101 域级原语码已纳入注册表`() {
        assertTrue(AbyssErrorCodes.isRegistered("E_PTY_UNSUPPORTED"))
        assertTrue(AbyssErrorCodes.isRegistered("E_FILE_NOT_FOUND"))
        assertTrue(AbyssErrorCodes.isRegistered("E_MOUNT_DENIED"))
    }

    @Test
    fun `表外码 fail-closed 通用提示`() {
        assertFalse(AbyssErrorCodes.isRegistered("E_NOT_IN_TABLE"))
        assertTrue(AbyssErrorCodes.hintFor("E_NOT_IN_TABLE").contains("未知错误"))
        assertFalse(AbyssErrorCodes.isRecoverable("E_NOT_IN_TABLE"))
    }

    @Test
    fun `可恢复标记逐类抽检`() {
        // 可恢复 → 允许重试按钮
        assertTrue(AbyssErrorCodes.isRecoverable("E_DEP_MISSING"))
        assertTrue(AbyssErrorCodes.isRecoverable("E_GRANT_EXPIRED"))
        // 平台限制 / 信任类 → 禁无限重试
        assertFalse(AbyssErrorCodes.isRecoverable("E_PROBE_PTRACE_BLOCKED"))
        assertFalse(AbyssErrorCodes.isRecoverable("E_SIGNATURE_MISMATCH"))
        assertFalse(AbyssErrorCodes.isRecoverable("E_GRANT_REPLAY"))
    }

    @Test
    fun `requireRegistered 表外码抛出`() {
        try {
            AbyssErrorCodes.requireRegistered("E_FREE_TEXT")
            fail("自由文本错误码必须被拒绝（DC-102 FR-004）")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("DC-102"))
        }
    }
}

/** v3 契约族错误码分级（FR-006 · AC-008）：E_* 契约码保持不动，X_EXT_/X_NEG_/X_RES_ 分级登记。 */
class V3ErrorCodesTest {

    @Test
    fun `v1 稳定档 43 条 E 码原样保留`() {
        val v1 = AbyssErrorCodes.ALL.take(AbyssErrorCodes.V1_COUNT)
        assertEquals(43, v1.size)
        assertTrue(v1.all { it.code.startsWith("E_") })
        assertTrue(v1.all { it.code != "E_DOMAIN_UNAVAILABLE" })
    }

    @Test
    fun `X 分级码全部登记且前缀归类正确`() {
        val x = AbyssErrorCodes.ALL.filter { it.code.startsWith("X_") }
        assertEquals(
            setOf(
                "X_EXT_SLOT_DENIED", "X_EXT_TYPE_UNKNOWN", "X_EXT_DUPLICATE_ID", "X_EXT_UNAVAILABLE",
                "X_EXT_SLOT_FULL", "X_EXT_HOST_API_TOO_LOW", "X_EXT_SIGNATURE_UNVERIFIED",
                "X_EXT_DISPLAY_BRIDGE_UNAVAILABLE", "X_NEG_HOST_API_DEGRADED", "X_NEG_PROVISIONAL",
                "X_RES_RESTART_EXHAUSTED", "X_RES_NOT_RESIDENT", "X_RES_RESTORE_FAILED",
            ),
            x.map { it.code }.toSet(),
        )
        assertTrue(x.all { code -> AbyssErrorCodes.isRegistered(code.code) })
        assertTrue(x.all { it.hint.isNotBlank() })
        // 常驻耗尽 / 槽位拒绝 / 签名未验：不得给「重试」按钮（禁止无限重试）
        assertFalse(AbyssErrorCodes.isRecoverable("X_RES_RESTART_EXHAUSTED"))
        assertFalse(AbyssErrorCodes.isRecoverable("X_EXT_SLOT_DENIED"))
        assertFalse(AbyssErrorCodes.isRecoverable("X_EXT_SIGNATURE_UNVERIFIED"))
        assertTrue(AbyssErrorCodes.isRecoverable("X_NEG_HOST_API_DEGRADED"))
    }

    @Test
    fun `E_DOMAIN_UNAVAILABLE 已登记且不可自动重试`() {
        assertTrue(AbyssErrorCodes.isRegistered("E_DOMAIN_UNAVAILABLE"))
        assertFalse(AbyssErrorCodes.isRecoverable("E_DOMAIN_UNAVAILABLE"))
    }

    @Test
    fun `Diagnostic 表内校验对 X 码同样生效`() {
        Diagnostic.of("X_EXT_SLOT_DENIED").requireRegistered()
        try {
            Diagnostic.of("X_EXT_NOT_REGISTERED").requireRegistered()
            fail("未登记的 X 码必须 fail-closed")
        } catch (expected: IllegalArgumentException) {
        }
    }
}
