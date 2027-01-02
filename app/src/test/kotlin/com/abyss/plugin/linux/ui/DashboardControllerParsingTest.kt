package com.abyss.plugin.linux.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 面板控制器里纯函数解析器的钉子测试（不触碰 Android 运行时）。 */
class DashboardControllerParsingTest {

    @Test
    fun `目录清点输出按制表符解析 名称中的空格原样保留`() {
        val output = "f\t12\tmy file  with spaces.txt\n" +
            "d\t4096\tdir name\n" +
            "l\t7\tlink\n" +
            "f\t0\t.hidden\n"

        val entries = DashboardController.parseListing(output)

        // 目录在前；其余按名称不分大小写排序
        assertEquals(listOf("dir name", ".hidden", "link", "my file  with spaces.txt"), entries.map { it.name })
        assertTrue(entries[0].isDirectory)
        assertEquals(12L, entries[3].sizeBytes)
        assertFalse(entries[3].isDirectory)
        assertEquals(0L, entries[1].sizeBytes)
        assertEquals(7L, entries[2].sizeBytes)
    }

    @Test
    fun `目录清点脚本不把无匹配的通配符当成条目`() {
        // glob 无匹配时 sh 保留字面量，脚本用 -e / -L 过滤 —— 这里只钉解析器对空行与坏行的处理
        val entries = DashboardController.parseListing("\n\nbad line without tabs\nf\t3\tok\n")

        assertEquals(1, entries.size)
        assertEquals("ok", entries.single().name)
    }

    @Test
    fun `清点脚本是常量且不含调用方可控的拼接`() {
        val argv = DashboardController.LISTING_ARGV
        assertEquals("/bin/sh", argv[0])
        assertEquals("-c", argv[1])
        // 目录经 cwd 传入，脚本本身不得读取任何外部输入
        assertTrue(argv[2].startsWith("for f in .[!.]* ..?* *; do"))
        assertTrue(argv[2].contains("printf '%s\\t%s\\t%s\\n'"))
    }

    @Test
    fun `apk search 行解析 名称版本与描述分离`() {
        val rows = DashboardController.parseSearch("curl-8.14.1-r0 tool for transferring data\nnginx-1.28.0-r0 (web server)\nbad\n")

        assertEquals(2, rows.size)
        assertEquals("curl", rows[0].name)
        assertEquals("8.14.1-r0", rows[0].version)
        assertEquals("tool for transferring data", rows[0].description)
        assertEquals("web server", rows[1].description)
        assertFalse(rows[0].installed)
    }
}
