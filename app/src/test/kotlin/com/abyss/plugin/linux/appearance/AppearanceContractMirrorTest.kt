package com.abyss.plugin.linux.appearance

// 本仓单测基座是 JUnit 4（与 :session / :probe 等模块同款），非 kotlin.test。
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * N-APR-001 · 契约镜像单测（与主仓 AppearanceContractTest 分工：这里钉
 * 「镜像不漂移」的形态底线与 BASE 回退值，完整校验矩阵在主仓侧）。
 */
class AppearanceContractMirrorTest {

    @Test
    fun mirrorConstantsMatchContract() {
        assertEquals("abyss-appearance-v1", AppearanceContract.SCHEMA)
        assertEquals("com.abyss.tools.appearance", AppearanceContract.AUTHORITY)
        assertEquals("com.abyss.tools", AppearanceContract.HOST_PACKAGE)
        assertEquals(
            setOf("com.abyss.plugin.appbuilder", "com.abyss.plugin.virusguard", "com.abyss.plugin.linux"),
            AppearanceContract.ALLOWED_PLUGIN_PACKAGES,
        )
        assertEquals(8 * 1024, AppearanceContract.MAX_JSON_BYTES)
        assertEquals(6L * 60L * 60L * 1000L, AppearanceContract.TTL_MS)
    }

    @Test
    fun baseFrozenTablesCarryOriginalTheme() {
        // 原始主题回归锚点（FR-004）：深渊底色与主色逐值钉死。
        assertEquals(0xFF0A0E13L, AppearanceContract.BASE_DARK_ARGB.getValue("background"))
        assertEquals(0xFF7EC8FFL, AppearanceContract.BASE_DARK_ARGB.getValue("primary"))
        assertEquals(0xFFF7FAFEL, AppearanceContract.BASE_LIGHT_ARGB.getValue("background"))
        assertEquals(36, AppearanceContract.COLOR_ROLES.size)
        assertEquals(15, AppearanceContract.TYPE_ROLES.size)
        assertEquals(8, AppearanceContract.SHAPE_ROLES.size)
        assertTrue(AppearanceContract.BASE_DARK_ARGB.keys.all { it in AppearanceContract.COLOR_ROLES })
    }

    @Test
    fun badPayloadFailsClosed() {
        val result = AppearanceContract.parseAndValidate("{bad-json", nowEpochMs = 0, minHostVersionCode = 0)
        assertTrue(result is AppearanceParseResult.Err)
    }
}
