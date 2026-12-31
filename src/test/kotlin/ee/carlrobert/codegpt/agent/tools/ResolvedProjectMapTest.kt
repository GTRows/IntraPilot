package ee.carlrobert.codegpt.agent.tools

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import ee.carlrobert.codegpt.agent.tools.IntelliJSearchTool.Args
import ee.carlrobert.codegpt.settings.hooks.HookManager
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

class ResolvedProjectMapTest : BasePlatformTestCase() {
    private fun fixtureRoot(name: String = "map-src"): Path {
        val root = Files.createDirectories(Path.of(requireNotNull(project.basePath)))
        val fs = LocalFileSystem.getInstance()
        val folder = requireNotNull(fs.refreshAndFindFileByNioFile(root))
        if (!ProjectFileIndex.getInstance(project).isInContent(folder)) PsiTestUtil.addContentRoot(myFixture.module, folder)
        val source = Files.createDirectories(root.resolve(name))
        PsiTestUtil.addSourceRoot(myFixture.module, requireNotNull(fs.refreshAndFindFileByNioFile(source)))
        return source
    }

    private fun add(root: Path, name: String, content: String): VirtualFile {
        val path = root.resolve(name)
        Files.createDirectories(path.parent)
        Files.writeString(path, content)
        return requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
    }

    private fun run(args: Args, recover: Boolean = false): IntelliJSearchTool.Result =
        PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
            runBlocking {
                val tool = IntelliJSearchTool(project, "synthetic", HookManager(project))
                if (recover) tool.recoverTimeout(args) else tool.execute(args)
            }
        })

    private fun sources(root: Path): VirtualFile {
        add(root, "sample/Cart.java", """
            package sample;
            class Cart {
                void checkout() {
                    new Store().lookup(1);
                }
            }
        """.trimIndent())
        add(root, "sample/Other.java", "package sample; class Other { void lookup(int key) {} }")
        return add(root, "sample/Store.java", """
            package sample;
            class Store {
                void lookup(int key) {}
                void lookup(boolean key) {}
            }
        """.trimIndent())
    }

    private fun caller(args: Args): String {
        val result = run(args)
        val match = result.matches.singleOrNull { it.text == "sample.Cart#checkout()" }
        assertNotNull(result.output, match)
        return requireNotNull(match?.context)
    }

    fun testResolvedCallUsesCorrectOverloadAndRefreshesWhenOnlyTargetChanges() {
        val store = sources(fixtureRoot())
        val args = Args("checkout", mode = "map", path = "map-src")
        val evidence = caller(args)
        assertTrue(evidence, "resolved L4 -> map-src/sample/Store.java:3 sample.Store#lookup(int)" in evidence)
        assertFalse(evidence, "Other.java" in evidence || "lookup(boolean)" in evidence)
        assertEquals(evidence, caller(args))
        val graph = project.service<ProjectCodeMap>()
        assertTrue(graph.status(), "0 refreshed" in graph.status())
        val doc = requireNotNull(FileDocumentManager.getInstance().getDocument(store))
        val initial = doc.text
        fun replace(text: String) {
            WriteCommandAction.runWriteCommandAction(project) { doc.setText(text) }
            PsiDocumentManager.getInstance(project).commitDocument(doc)
        }
        try {
            replace("\n$initial")
            val moved = caller(args)
            assertTrue(moved, "Store.java:4 sample.Store#lookup(int)" in moved)
            assertTrue(graph.status(), "1 refreshed" in graph.status())
            replace(initial.replace("lookup(int key)", "renamed(int key)"))
            val missing = caller(args)
            assertFalse(missing, "resolved L" in missing || "Other.java" in missing)
            assertTrue(missing, "inferred calls by name: lookup" in missing)
        } finally {
            replace(initial)
        }
    }

    fun testWarmGraphDoesNotRevealTargetsExcludedByScopeOrRules() {
        val root = fixtureRoot()
        sources(root)
        val args = Args("checkout", mode = "map", path = "map-src")
        assertTrue("Store.java" in caller(args))
        val narrow = caller(args.copy(scope = "file", path = "map-src/sample/Cart.java"))
        assertFalse(narrow, "Store" in narrow || "resolved L" in narrow)
        val settings = Files.createDirectories(root.parent.resolve(".intrapilot")).resolve("settings.json")
        Files.writeString(settings, """{"ignore":["map-src/sample/Store.java"]}""")
        val restricted = caller(args)
        assertFalse(restricted, "Store" in restricted || "resolved L" in restricted || "Other.java" in restricted)
    }

    fun testLargeCandidateSetUsesExplicitResolutionBudget() {
        val root = fixtureRoot()
        val body = (1..30).joinToString("\n") {
            "void call$it() { one(); two(); three(); }"
        }
        add(root, "large/Example.java",
            "package large; class Example { void one() {} void two() {} void three() {} $body }")
        val result = run(Args("*", mode = "map", path = "map-src/large", limit = 5))
        assertTrue(result.output, "Resolution budget reached." in result.output)
        assertTrue(IntelliJSearchTool.Limit.RESOLUTION in result.limits)
        assertEquals(IntelliJSearchTool.Coverage.PARTIAL, result.resolution)
        assertTrue(result.output, "64 resolved Java edges" in result.output)
        assertEquals(5, result.matches.size)
    }

    fun testScopedSubstringIndexKeepsDirtyDocumentsAndShortLiterals() {
        val root = fixtureRoot("substring-src")
        val dirty = add(root, "demo/Editor.java", "class Editor { int before; }")
        add(root, "demo/LongName.java", "class LongName { int someNeedleHere; }")
        add(root, "other/Elsewhere.java", "class Elsewhere { int someNeedleHere; }")
        com.intellij.testFramework.IndexingTestUtil.waitUntilIndexesAreReady(project)
        val args = Args("needle", mode = "text", path = "substring-src/demo", scope = "directory")
        assertTrue(run(args).matches.single().file.endsWith("/LongName.java"))
        val document = requireNotNull(FileDocumentManager.getInstance().getDocument(dirty))
        WriteCommandAction.runWriteCommandAction(project) { document.setText("class Editor { int needle; }") }
        try {
            assertEquals(2, run(args).matches.size)
            assertEquals(1, run(args.copy(caseSensitive = true)).matches.size)
            assertEquals(2, run(args.copy(pattern = "ee")).matches.size)
        } finally {
            WriteCommandAction.runWriteCommandAction(project) { document.setText("class Editor { int before; }") }
        }
    }

    fun testLiteralSearchMixedLinesAndFileLimits() {
        val root = fixtureRoot("literal-src")
        add(root, "demo/a.txt", "text\r\nXTest test\r\rTEST\n\n  test")
        add(root, "demo/b.txt", "test\nTEST")
        val args = Args("test", mode = "text", path = "literal-src/demo/a.txt", scope = "file")
        val result = run(args)
        assertEquals(listOf(2, 4, 6), result.matches.map { it.line })
        assertEquals(listOf(1, 0, 2), result.matches.map { it.column })
        assertEquals(listOf("Test", "TEST", "test"), result.matches.map { it.text })
        assertEquals(listOf("XTest test", "TEST", "  test"), result.matches.map { it.context })
        assertEquals(listOf(2, 6), run(args.copy(caseSensitive = true)).matches.map { it.line })
        assertEquals(1, run(args.copy(limit = 1)).matches.size)
        val files = args.copy(path = "literal-src/demo", scope = "directory", outputMode = "files_with_matches")
        assertEquals(2, run(files).matches.map { it.file }.distinct().size)
        assertEquals(0, run(files.copy(pattern = "absent")).totalMatches)
    }

    fun testLargeIndexedProjectRepeatedSearchAndMap() {
        val root = fixtureRoot("large-map-src")
        val filler = "// fixture\n".repeat(100)
        for (i in 0 until 1000) {
            val group = "pkg" + i / 50
            val dir = Files.createDirectories(root.resolve(group))
            Files.writeString(dir.resolve("Example$i.java"),
                "package $group;\n" + filler + "class Example$i { int uniqueField$i; }\n")
        }
        val folder = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root))
        folder.refresh(false, true)
        com.intellij.testFramework.IndexingTestUtil.waitUntilIndexesAreReady(project)
        val search = Args("uniqueField997", mode = "text", path = "large-map-src", fileType = "java", limit = 1)
        add(root, "zz/End.java", "package zz; class End { void lastTarget() {} }")
        add(root, "zz/Start.java", "package zz; class Start { void firstCaller() { new End().lastTarget(); } }")
        val graph = run(Args("firstCaller", mode = "map", path = "large-map-src"))
        assertTrue(graph.output, "resolved L1 -> large-map-src/zz/End.java" in graph.output)
        val timings = (0 until 21).map {
            val start = System.nanoTime()
            val result = run(search)
            assertTrue(result.output, result.matches.singleOrNull()?.file?.endsWith("/Example997.java") == true)
            (System.nanoTime() - start) / 1000
        }
        val negative = search.copy(pattern = "absentLiteral", path = "large-map-src/pkg19", limit = 10)
        val misses = (0 until 5).map {
            val start = System.nanoTime()
            val empty = run(negative)
            assertEquals(IntelliJSearchTool.Status.COMPLETE, empty.status)
            assertEquals(0, empty.totalMatches)
            (System.nanoTime() - start) / 1000
        }
        println("NegativeLiteral files=50 searchUs=$misses")
        val started = System.nanoTime()
        val wide = run(negative.copy(path = "large-map-src"))
        assertTrue(wide.output, wide.matches.isEmpty())
        println("WideNegative files=1002 status=" + wide.status + " ms=" + (System.nanoTime() - started) / 1000000)
        val map = search.copy(pattern = "Example997", mode = "map", path = "large-map-src/pkg19")
        val maps = (0 until 6).map {
            val start = System.nanoTime()
            val result = run(map)
            assertTrue(result.output, "Example997" in result.output)
            (System.nanoTime() - start) / 1000
        }
        println("LargeProject files=1002 lines=102002 searchUs=$timings mapUs=$maps")
    }

    fun testImpactFollowsOnlyBoundResourcesAndHidesValues() {
        val root = fixtureRoot("orders")
        add(root, "client/orders.js", """
            document.querySelector('#lookup').addEventListener('click', findOrder);
            document.querySelector('#other').addEventListener('click', other);
            function findOrder() { return fetch('/orders/find'); }
        """.trimIndent())
        add(root, "data/schema.sql", "CREATE TABLE orders (code INTEGER);")
        add(root, "decoy/schema.sql", "CREATE TABLE other (code INTEGER);")
        add(root, "server/OrderController.java", """
            package server;
            @RequestMapping("/orders") class OrderController {
                @GetMapping("/find") void find() { new OrderDao().lookup(); }
            }
        """.trimIndent())
        add(root, "server/OrderDao.java", """package server; class OrderDao {
            void lookup() { System.getProperty("orders.region"); }
        }""")
        add(root, "data/OrderMapper.xml", """<mapper namespace="server.OrderDao">
            <select id="lookup">select * from orders where code = 12</select>
            </mapper>""")
        add(root, "decoy/Other.xml", """<mapper namespace="other.OrderDao"><select id="lookup"/></mapper>""")
        add(root, "other/application.properties", "spring.profiles.active=other")
        add(root, "other/application-other.properties", "another.key=unrelated")
        add(root, "config/application.properties", "orders.region=hiddenValue\nspring.profiles.active=local")
        add(root, "config/application-local.properties", "orders.region=otherValue")
        val args = Args("web:orders/client/orders.js", mode = "impact", path = "orders")
        val result = run(args)
        val byName = run(args.copy(pattern = "web:?order"))
        assertEquals(result.matches, byName.matches)
        assertTrue(result.output, "orders.js:1" in result.output && "orders.js:3" in result.output &&
            "findOrder" in result.output && "data/schema.sql:1" in result.output)
        assertFalse(result.output, "orders.js:2" in result.output || "decoy/schema.sql" in result.output)
        assertTrue(result.output, "WHERE code" in result.output && "application-local.properties" in result.output)
        for (expected in listOf("OrderMapper.xml:2", "application.properties:1", "application.properties:2",
            "application-local.properties:1", "orders.region")) assertTrue(result.output, expected in result.output)
        for (secret in listOf("Other.xml", "other/application", "hiddenValue", "otherValue", "code = 12"))
            assertFalse(result.output, secret in result.output)
        assertFalse(run(args.copy(path = "orders/client")).output.contains("OrderMapper"))
        val mapper = root.resolve("data/OrderMapper.xml")
        val original = Files.readString(mapper)
        Files.writeString(mapper, original.replace("server.OrderDao", "unrelated.Dao"))
        val changed = run(args)
        assertFalse(changed.output, "OrderMapper.xml" in changed.output || "schema.sql" in changed.output)
        assertTrue(changed.output, "orders.js:3" in changed.output)
        Files.writeString(mapper, original)
        val restored = run(args)
        assertTrue(restored.output, "OrderMapper.xml:2" in restored.output && "data/schema.sql:1" in restored.output)
        add(root, "client/multi.js", """
            button.addEventListener('click', other);
            function other(){fetch('/wrong')} function wanted(){fetch('/orders/find')}
        """.trimIndent())
        val multi = run(args.copy(pattern = "web:orders/client/multi.js"))
        assertTrue(multi.output, "multi.js:2" in multi.output && "multi.js:1" !in multi.output)
        val timestamp = Files.getLastModifiedTime(mapper)
        Files.writeString(mapper, original.replace("server.OrderDao", "server.OtherDao"))
        Files.setLastModifiedTime(mapper, timestamp)
        val replaced = run(args)
        assertFalse(replaced.output, "OrderMapper.xml" in replaced.output || "schema.sql" in replaced.output)
        assertTrue(replaced.output, "orders.js:3" in replaced.output)
        val alternate = root.resolve("data/Alternate.xml")
        add(root, "data/Alternate.xml", original.replace("server.OrderDao", "server.OtherDao"))
        val saved = Files.getLastModifiedTime(alternate)
        assertFalse("Alternate.xml" in run(args).output)
        Files.writeString(alternate, original)
        Files.setLastModifiedTime(alternate, saved)
        val discovered = run(args)
        assertTrue(discovered.output, "Alternate.xml:2" in discovered.output && "OrderMapper.xml" !in discovered.output)
    }

    fun testConfigurationBudgetCannotStarveSqlOrInferAnUnrelatedProfile() {
        val root = fixtureRoot("bulk")
        add(root, "screen.js", """fetch('/find');""")
        add(root, "Controller.java", """
            class Controller {
                @GetMapping("/find") void find() { System.getProperty("sample.flag"); }
            }
        """.trimIndent())
        add(root, "Mapper.xml", """<mapper namespace="Controller"><select id="find">select * from t</select></mapper>""")
        repeat(100) { add(root, "app$it/application.properties", "spring.profiles.active=dev") }
        val result = run(Args("web:bulk/screen.js", mode = "impact", path = "bulk"))
        assertTrue(result.output, "Mapper.xml:1" in result.output)
        assertFalse(result.output, "spring.profiles.active" in result.output)
    }

    fun testWebImpactFollowsScriptsAndResolvedCallsWithinScope() {
        val root = fixtureRoot("web-src")
        add(root, "webapp/view.jsp", """<script src="/js/widget.js?v=2"></script>""")
        add(root, "webapp/js/widget.js", """fetch('/cart/load?key=private');""")
        add(root, "sample/CartController.java", """
            package sample;
            @RequestMapping("/cart") class CartController {
                @GetMapping(path="/load") void load() { new CartService().find(); }
            }
        """.trimIndent())
        add(root, "sample/CartService.java", "package sample; class CartService { void find() { new CartDao().read(1); } }")
        add(root, "sample/CartDao.java", "package sample; class CartDao { void read(int i) {} void read(boolean i) {} }")
        val args = Args("web:web-src/webapp/view.jsp", mode = "impact", path = "web-src")
        val web = run(args)
        assertEquals(IntelliJSearchTool.Evidence.CANDIDATE, web.evidence)
        assertTrue(IntelliJSearchTool.Limit.UNSUPPORTED in web.limits)
        assertFalse(web.definitiveEmpty())
        val output = web.output
        for (expected in listOf("widget.js", "CartController#load", "CartService#find", "CartDao#read(int)", "Inferred", "resolved"))
            assertTrue(output, expected in output)
        assertFalse(output, "read(boolean)" in output || "key=private" in output || requireNotNull(project.basePath) in output)
        val narrow = run(args.copy(path = "web-src/webapp")).output
        assertFalse(narrow, "CartController" in narrow || "CartDao" in narrow)
        assertTrue(run(args.copy(path = "web-src/sample")).matches.isEmpty())
        assertTrue(run(args.copy(pattern = "web:../view.jsp")).matches.isEmpty())
        assertEquals(1, run(args.copy(limit = 1)).matches.size)
        val settings = Files.createDirectories(root.parent.resolve(".intrapilot")).resolve("settings.json")
        val backup = if (Files.exists(settings)) Files.readAllBytes(settings) else null
        try {
            Files.writeString(settings, """{"ignore":["web-src/webapp/js/widget.js"]}""")
            val restricted = run(args).output
            assertFalse(restricted, "widget.js" in restricted || "CartDao" in restricted)
        } finally {
            if (backup != null) Files.write(settings, backup) else Files.deleteIfExists(settings)
        }
    }

    fun testTimeoutRecoversScopedLiteralWithoutClaimingComplete() {
        val root = fixtureRoot("web-src")
        val file = add(root, "in/Entry.java", "class Entry { int lookupTarget; }")
        add(root, "out/Other.java", "class Other { int lookupTarget; }")
        val args = Args("lookupTarget", scope = "directory", path = "web-src/in", mode = "text")
        val result = run(args, recover = true)
        assertNull(result.totalMatches)
        assertEquals(result.output, listOf(file.path), result.matches.map { it.file })
        assertTrue(result.output, "literal match" in result.output && "int lookupTarget" !in result.output)
        assertTrue(run(args.copy(fileType = "txt"), recover = true).matches.isEmpty())
    }

}
