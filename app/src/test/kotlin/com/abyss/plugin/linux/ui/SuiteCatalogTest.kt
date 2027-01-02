package com.abyss.plugin.linux.ui

import com.abyss.plugin.linux.asset.Distro
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 套件目录 / 一键部署方案里的纯函数与数据钉子测试（不触碰 Android 运行时）。 */
class SuiteCatalogTest {

    // ── Node 版本门槛（DeepSeek Harness 要求 ^24.22.3 || >=26.13.1）──────

    @Test
    fun `24_x 不低于 24-22-3 才满足`() {
        assertTrue(DeployCatalog.nodeSatisfiesDsh("24.22.3"))
        assertTrue(DeployCatalog.nodeSatisfiesDsh("v24.24.0"))
        assertTrue(DeployCatalog.nodeSatisfiesDsh("24.23.0"))
        assertFalse(DeployCatalog.nodeSatisfiesDsh("24.22.2"))
        assertFalse(DeployCatalog.nodeSatisfiesDsh("24.15.0"))
    }

    @Test
    fun `25 一律不满足 26 需不低于 26-13-1 27 及以上满足`() {
        assertFalse(DeployCatalog.nodeSatisfiesDsh("25.0.0"))
        assertFalse(DeployCatalog.nodeSatisfiesDsh("26.13.0"))
        assertTrue(DeployCatalog.nodeSatisfiesDsh("26.13.1"))
        assertTrue(DeployCatalog.nodeSatisfiesDsh("27.0.0"))
    }

    @Test
    fun `22 与解析不了的版本串一律不满足`() {
        assertFalse(DeployCatalog.nodeSatisfiesDsh("22.24.0"))
        assertFalse(DeployCatalog.nodeSatisfiesDsh("23.11.1"))
        assertFalse(DeployCatalog.nodeSatisfiesDsh("abc"))
        assertFalse(DeployCatalog.nodeSatisfiesDsh("24"))
        assertFalse(DeployCatalog.nodeSatisfiesDsh(""))
    }

    // ── npm latest 元数据解析 ────────────────────────────────────────────

    @Test
    fun `从紧凑 JSON 里取版本号`() {
        val json = """{"_id":"opencode-ai@1.19.6","name":"opencode-ai","version":"1.19.6","bin":{"opencode":"bin/opencode"}}"""
        assertEquals("1.19.6", DeployCatalog.parseLatestVersion(json))
        assertEquals("0.4.0-rc.2", DeployCatalog.parseLatestVersion("""{"version": "0.4.0-rc.2"}"""))
        assertNull(DeployCatalog.parseLatestVersion("Not Found"))
        assertNull(DeployCatalog.parseLatestVersion("""{"name":"x","versions":{"a":"1"}}"""))
    }

    @Test
    fun `uname 架构映射到 npm 平台包的架构名`() {
        assertEquals("arm64", DeployCatalog.npmArch("aarch64"))
        assertEquals("arm64", DeployCatalog.npmArch("arm64"))
        assertEquals("x64", DeployCatalog.npmArch("x86_64"))
        assertNull(DeployCatalog.npmArch("i686"))
    }

    // ── 套件安装状态 ─────────────────────────────────────────────────────

    @Test
    fun `套件里的包全部已安装才算已安装`() {
        val suites = listOf(
            AppSuite("a", "A", "", listOf("x", "y"), ""),
            AppSuite("b", "B", "", listOf("z"), ""),
        )
        assertEquals(setOf("b"), SuiteCatalog.installedSuiteIds("x\nz\n", suites = suites, distro = Distro.ALPINE))
        assertEquals(setOf("a", "b"), SuiteCatalog.installedSuiteIds("y\nx\nz\n", suites = suites, distro = Distro.ALPINE))
        assertEquals(emptySet<String>(), SuiteCatalog.installedSuiteIds("", suites = suites, distro = Distro.ALPINE))
    }

    @Test
    fun `套件与方案 id 唯一 且套件至少含一个包`() {
        val suiteIds = SuiteCatalog.suites.map { it.id }
        assertEquals(suiteIds.size, suiteIds.toSet().size)
        val recipeIds = DeployCatalog.recipes.map { it.id }
        assertEquals(recipeIds.size, recipeIds.toSet().size)
        SuiteCatalog.suites.forEach {
            assertTrue("套件 ${it.id} 没有包", it.packages.isNotEmpty())
            assertEquals("套件 ${it.id} 有重复包", it.packages.size, it.packages.toSet().size)
        }
        // 状态检查命令覆盖全部套件的包（argv 形式，不经 shell）
        assertEquals("apk", SuiteCatalog.checkArgv(Distro.ALPINE).first())
        assertEquals(SuiteCatalog.suites.flatMap { it.packages }.distinct(), SuiteCatalog.checkArgv(Distro.ALPINE).drop(3))
        assertEquals(SuiteCatalog.ubuntuSuites.flatMap { it.packages }.distinct(), SuiteCatalog.checkArgv(Distro.UBUNTU).drop(3))
        assertEquals(9, SuiteCatalog.forDistro(Distro.UBUNTU).size)
        assertTrue(SuiteCatalog.cacheCleanScript(Distro.ALPINE).contains("\napk cache clean"))
        assertTrue(SuiteCatalog.cacheCleanScript(Distro.UBUNTU).contains("\napt-get clean"))
        assertTrue(DeployCatalog.npmRegistryScript(mirror = true).contains("registry.npmmirror.com"))
        assertTrue(DeployCatalog.npmRegistryScript(mirror = false).contains("registry.npmjs.org"))
    }

    // ── 部署脚本的内容钉子（脚本本身在 Alpine 3.22 musl 环境里实测过）──────

    @Test
    fun `每个方案都有步骤 版本检查 启动命令与卸载脚本`() {
        DeployCatalog.recipes.forEach { recipe ->
            val steps = DeployCatalog.steps(recipe, Distro.ALPINE)
            assertTrue("${recipe.id} 没有步骤", steps.isNotEmpty())
            assertTrue(steps.all { it.script.isNotBlank() && it.label.isNotBlank() })
            // 两个发行版的第一步都是准备基础工具，且各用各的包管理器
            assertTrue(DeployCatalog.steps(recipe, Distro.ALPINE).first().script.contains("apk add"))
            assertTrue(DeployCatalog.steps(recipe, Distro.UBUNTU).first().script.contains("apt-get install"))
            assertTrue(recipe.checkScript.contains("command -v"))
            assertTrue(recipe.launchCommand.startsWith("cd /workspace && "))
            assertTrue(recipe.uninstallScript.contains("rm -f /usr/local/bin/"))
        }
    }

    @Test
    fun `所有脚本都自带 PATH 与 HOME 不依赖登录环境 也不走 GitHub 下载`() {
        val scripts = DeployCatalog.recipes.flatMap { r -> DeployCatalog.steps(r, Distro.ALPINE).map { s -> s.script } } +
            DeployCatalog.recipes.flatMap { r -> DeployCatalog.steps(r, Distro.UBUNTU).map { s -> s.script } } +
            DeployCatalog.recipes.map { it.checkScript } +
            DeployCatalog.recipes.map { it.uninstallScript }
        scripts.forEach { script ->
            assertTrue(script.startsWith("export PATH="))
            assertTrue(script.contains("export HOME="))
            // 前导之后必须换行：此前前导末尾没有换行，与后面的命令粘成一行（export HOME=...apk add），
            // 所有部署在第一步就失败；此断言钉死这一缺陷
            assertTrue("前导之后要换行：$script", script.contains("\nexport HOME="))
            assertTrue("前导之后要另起一行：$script", Regex("export HOME=[^\\n]*\\n\\S").containsMatchIn(script))
            assertTrue(script.lines().size >= 3)
            assertFalse("不应依赖 GitHub 下载：$script", script.contains("github.com"))
        }
    }

    @Test
    fun `OpenCode 不需要 Node 并安装 musl 平台包与其依赖`() {
        val opencode = DeployCatalog.byId("opencode")!!
        val text = DeployCatalog.steps(opencode, Distro.ALPINE).joinToString("\n") { it.script }
        assertFalse(text.contains("npm install"))
        assertTrue(text.contains("opencode-linux-"))
        assertTrue(text.contains("-musl"))
        assertTrue("opencode 的 musl 二进制依赖 libstdc++", text.contains("libstdc++"))
        assertTrue("国内源在前", text.indexOf("https://registry.npmmirror.com") < text.indexOf("https://registry.npmjs.org"))
    }

    @Test
    fun `DeepSeek Harness 用 Node 24 的 musl 构建并校验固定摘要`() {
        val dsh = DeployCatalog.byId("dsh")!!
        val nodeStep = dsh.body.first { it.label.contains("Node") }.script
        val dshStep = dsh.body.first { it.label.contains("DeepSeek") }.script
        assertTrue(nodeStep.contains("ver=24.24.0"))
        assertTrue(nodeStep.contains("node-v\$ver-linux-"))
        assertTrue(nodeStep.contains("sha256sum -c"))
        assertTrue(nodeStep.contains("3f0a3885bf3c93db5500486815ea373998a29321d3db85dd87e332509deff91a"))
        assertTrue(dshStep.contains("@deepseek-ai/dsh"))
        assertTrue("npm 全局目录必须显式指定到运行时目录", dshStep.contains("--prefix"))
        assertTrue(dsh.launchCommand.contains("dsh web --no-open"))
    }
}
