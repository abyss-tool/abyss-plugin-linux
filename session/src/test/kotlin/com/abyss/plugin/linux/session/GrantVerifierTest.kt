package com.abyss.plugin.linux.session

import com.abyss.plugin.linux.runtime.api.SessionGrant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class GrantVerifierTest {

    private val now = 1_800_000_000_000L
    private val driverSigner = "a".repeat(64)
    private val pins = SessionPins(
        sessionId = "s-1",
        driverPackage = "com.abyss.plugin.appbuilder",
        driverSignerSha256 = driverSigner,
    )

    private fun grant(
        sessionId: String = "s-1",
        pkg: String = pins.driverPackage,
        signer: String = driverSigner,
        ttlMs: Long = 60_000,
        nonce: String = "n".repeat(16),
    ) = SessionGrant(
        callerPackage = pkg,
        callerSignerSha256 = signer,
        sessionId = sessionId,
        nonce = nonce,
        issuedAtEpochMs = now,
        expiryEpochMs = now + ttlMs,
        hostSignature = "host-signature",
    )

    @Test
    fun `本进程调用放行运行时入口`() {
        assertEquals(GrantCheck.Allowed, GrantVerifier.checkRuntimeEntry(CallerIdentity(uid = 10042, isLocal = true)))
    }

    @Test
    fun `非宿主的外部应用直接绑定被拒绝`() {
        val stranger = CallerIdentity(
            uid = 10123,
            packages = listOf("com.evil.app"),
            signerSha256 = setOf("b".repeat(64)),
        )
        val check = GrantVerifier.checkRuntimeEntry(stranger)
        assertTrue(check is GrantCheck.Denied)
        assertEquals("E_DIRECT_BIND_DENIED", (check as GrantCheck.Denied).code)
    }

    @Test
    fun `有效 grant 可以打开会话`() {
        assertEquals(GrantCheck.Allowed, GrantVerifier.checkOpen(grant(), now + 1_000))
    }

    @Test
    fun `过期 grant 在 open 与会话方法均被拒绝`() {
        val stale = grant(ttlMs = 1_000)
        val at = now + 1_000 + GrantVerifier.CLOCK_SKEW_MS + 1
        val open = GrantVerifier.checkOpen(stale, at)
        val session = GrantVerifier.checkSession(stale, pins, CallerIdentity(uid = 10150, isLocal = false), at)
        assertTrue(open is GrantCheck.Denied)
        assertTrue(session is GrantCheck.Denied)
        assertTrue((open as GrantCheck.Denied).code.startsWith("E_GRANT"))
    }

    @Test
    fun `grant 不属于本会话被拒绝`() {
        val check = GrantVerifier.checkSession(grant(sessionId = "s-2"), pins, CallerIdentity(uid = 10150), now)
        assertEquals(GrantCheck.Denied("E_GRANT_INVALID", "grant 不属于本会话（sessionId 不一致）"), check)
    }

    @Test
    fun `grant 的 driver 与会话签发时不一致被拒绝`() {
        val forged = grant(pkg = "com.other.plugin", signer = "c".repeat(64))
        val check = GrantVerifier.checkSession(forged, pins, CallerIdentity(uid = 10150), now)
        assertTrue(check is GrantCheck.Denied)
        assertEquals("E_GRANT_INVALID", (check as GrantCheck.Denied).code)
    }

    @Test
    fun `driver 身份的调用方可以执行会话方法（签名摘要不分大小写）`() {
        val driver = CallerIdentity(
            uid = 10150,
            packages = listOf(pins.driverPackage),
            signerSha256 = setOf(driverSigner.uppercase()),
        )
        assertEquals(GrantCheck.Allowed, GrantVerifier.checkSession(grant(), pins, driver, now + 30_000))
    }

    @Test
    fun `与 grant 无关的调用方被拒绝`() {
        val other = CallerIdentity(
            uid = 10150,
            packages = listOf("com.abyss.plugin.other"),
            signerSha256 = setOf("d".repeat(64)),
        )
        val check = GrantVerifier.checkSession(grant(), pins, other, now + 30_000)
        assertTrue(check is GrantCheck.Denied)
        assertTrue((check as GrantCheck.Denied).code.startsWith("E_"))
    }

    @Test
    fun `grant 形态约束：TTL 不超过 300 秒且 nonce 足够长`() {
        try {
            grant(ttlMs = SessionGrant.TTL_MAX_SEC * 1000 + 1)
            fail("TTL 超限必须被拒绝")
        } catch (expected: IllegalArgumentException) {
        }
        try {
            grant(nonce = "short")
            fail("nonce 过短必须被拒绝")
        } catch (expected: IllegalArgumentException) {
        }
    }
}
