package com.abyss.plugin.linux.runtime.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 扩展点契约（abyss-extension-v1 · FR-002 类型白名单封顶 10 种 · AC-002）。 */
class ExtensionContractTest {

    @Test
    fun `扩展点类型恰好 10 种且 id 唯一`() {
        assertEquals(10, ExtensionPointType.entries.size)
        assertEquals(
            listOf(
                "NAV_ENTRY", "WORKSPACE_PANEL", "TERMINAL_BACKEND", "FILE_SYSTEM", "DISPLAY_BRIDGE",
                "PORT_FORWARDER", "SNAPSHOT_STORE", "TASK_STEP", "SETTINGS_SECTION", "THEME_CONTRIB",
            ),
            ExtensionPointType.entries.map { it.id },
        )
        assertNull(ExtensionPointType.fromId("SUPER_PLUGIN"))
    }

    @Test
    fun `每类扩展点至少有一个默认槽位可落座`() {
        val slots = SlotDescriptor.DEFAULT
        ExtensionPointType.entries.forEach { type ->
            assertTrue("类型 ${type.id} 无槽位可落", slots.any { it.accepts(type) })
        }
        assertEquals(
            listOf("nav", "workspace", "panel", "terminal", "settings", "service"),
            slots.map { it.id },
        )
    }

    @Test
    fun `槽位只接受白名单类型`() {
        val workspace = SlotDescriptor.DEFAULT.first { it.id == SlotDescriptor.WORKSPACE }
        assertTrue(workspace.accepts(ExtensionPointType.WORKSPACE_PANEL))
        assertTrue(workspace.accepts(ExtensionPointType.DISPLAY_BRIDGE))
        assertFalse(workspace.accepts(ExtensionPointType.NAV_ENTRY))
        val service = SlotDescriptor.DEFAULT.first { it.id == SlotDescriptor.SERVICE }
        assertTrue(service.accepts(ExtensionPointType.TASK_STEP))
        assertFalse(service.accepts(ExtensionPointType.THEME_CONTRIB))
    }

    @Test
    fun `扩展声明形态校验`() {
        val d = ExtensionDeclaration(
            id = "abyss-plugin-linux.terminal",
            type = ExtensionPointType.TERMINAL_BACKEND,
            provides = "pty",
            slot = SlotDescriptor.TERMINAL,
            version = "1.0.0",
            requiresFeatures = setOf(Feature.PTY),
            requiresCapabilities = setOf("linux-runtime-v2"),
        )
        assertEquals(3, d.minHostApi)
        assertEquals(0, d.rank)

        val bad = listOf<(String) -> ExtensionDeclaration>(
            { ExtensionDeclaration(it, ExtensionPointType.NAV_ENTRY, "x", "nav", "1.0.0") },
            { ExtensionDeclaration("ok.id", ExtensionPointType.NAV_ENTRY, "x", "Nav", "1.0.0") },
            { ExtensionDeclaration("ok.id", ExtensionPointType.NAV_ENTRY, "x", "nav", "1.0") },
            { ExtensionDeclaration("ok.id", ExtensionPointType.NAV_ENTRY, "x", "nav", "1.0.0", rank = 5000) },
            { ExtensionDeclaration("ok.id", ExtensionPointType.NAV_ENTRY, "", "nav", "1.0.0") },
        )
        listOf("Bad Id", "ok.id", "ok.id", "ok.id", "ok.id").zip(bad).forEachIndexed { index, (id, build) ->
            try {
                build(id)
                fail("第 $index 个畸形声明应被拒绝")
            } catch (expected: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun `扩展声明 JSON 解析 - 未知键忽略 畸形类型 fail-closed`() {
        val raw = """
            [{"id": "display-bridge-vnc", "type": "DISPLAY_BRIDGE", "provides": "vnc://127.0.0.1:5900",
              "requiresFeatures": ["VNC"], "requiresCapabilities": ["linux-runtime-v2"], "slot": "workspace",
              "minHostApi": 3, "rank": 20, "version": "1.0.0", "signerSha256": "self-reported-is-ignored"}]
        """.trimIndent()
        val list = ExtensionParser.parseDeclarations(raw)
        assertEquals(1, list.size)
        assertEquals(ExtensionPointType.DISPLAY_BRIDGE, list[0].type)
        assertEquals(setOf(Feature.VNC), list[0].requiresFeatures)
        try {
            ExtensionParser.parseDeclarations("""[{"id": "x.y", "type": "ROOT_SHELL", "provides": "z", "slot": "nav", "version": "1.0.0"}]""")
            fail("未登记类型必须解析失败")
        } catch (expected: IllegalArgumentException) {
        }
    }
}
