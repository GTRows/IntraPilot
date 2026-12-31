package ee.carlrobert.codegpt.agent.context

import ai.koog.agents.core.agent.AIAgentService
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.features.tokenizer.feature.MessageTokenizer
import ai.koog.prompt.dsl.ModerationResult
import ai.koog.prompt.dsl.Prompt
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.streaming.StreamFrame
import ai.koog.prompt.tokenizer.Tokenizer
import com.intellij.openapi.components.service
import ee.carlrobert.codegpt.agent.AgentEvents
import ee.carlrobert.codegpt.agent.MessageWithContext
import ee.carlrobert.codegpt.agent.clients.CustomOpenAILLMClient
import ee.carlrobert.codegpt.agent.koogJsonSerializer
import ee.carlrobert.codegpt.agent.learning.LearningCoordinator
import ee.carlrobert.codegpt.agent.learning.TurnEvidence
import ee.carlrobert.codegpt.agent.learning.TerminalOutcome
import ai.koog.agents.core.environment.ReceivedToolResult
import ai.koog.agents.core.environment.ToolResultKind
import ai.koog.serialization.JSONObject
import ai.koog.serialization.typeToken
import ee.carlrobert.codegpt.agent.strategy.HistoryCompressionConfig
import ee.carlrobert.codegpt.agent.strategy.SingleRunStrategyProvider
import ee.carlrobert.codegpt.agent.strategy.codeAgentCompression
import ee.carlrobert.codegpt.agent.tools.IdeChanges
import ee.carlrobert.codegpt.agent.tools.IdeTool
import ee.carlrobert.codegpt.agent.tools.SessionWriteScope
import ee.carlrobert.codegpt.agent.tools.ReadTool
import ee.carlrobert.codegpt.conversations.Conversation
import ee.carlrobert.codegpt.settings.hooks.HookManager
import ee.carlrobert.codegpt.settings.service.ServiceType
import ee.carlrobert.codegpt.toolwindow.agent.AgentSession
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import java.util.ArrayDeque
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import ee.carlrobert.codegpt.agent.tools.ProjectCodeMap
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

class IndexCoordinatorTest : BasePlatformTestCase() {
    private val selected = ContextScope("demo-local", setOf("."), true, true, true, true)

    fun testNestedContentRootsAreDiscoveredAndNewRootsCannotInheritScope() {
        val base = Files.createDirectories(Path.of(requireNotNull(project.basePath)))
        val fs = LocalFileSystem.getInstance()
        val names = (1..40).map { "modules/part-$it" } + listOf("modules", "modules/part-1/child")
        fun register(items: List<String>) {
            val roots = items.map { requireNotNull(fs.refreshAndFindFileByNioFile(Files.createDirectories(base.resolve(it)))) }
            com.intellij.openapi.roots.ModuleRootModificationUtil.updateModel(myFixture.module) { model ->
                roots.forEach { model.addContentEntry(it) }
            }
            val module = myFixture.module
            val urls = roots.map { it.url }.toSet()
            com.intellij.openapi.util.Disposer.register(testRootDisposable) {
                com.intellij.openapi.roots.ModuleRootModificationUtil.updateModel(module) { model ->
                    model.contentEntries.filter { it.url in urls }.forEach(model::removeContentEntry)
                }
            }
        }
        register(names)
        // Light projects share services across tests. This scenario starts with no observed roots.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val index = IndexCoordinator(project, scope)
        com.intellij.openapi.util.Disposer.register(testRootDisposable) {
            com.intellij.openapi.util.Disposer.dispose(index)
            scope.cancel()
        }
        val available = outside { index.roots() }
        assertTrue(available.toString(), available.containsAll(names))
        val first = requireNotNull(outside { index.foreground() })
        assertTrue(first.selection.roots.containsAll(names))
        val added = "modules/part-1/new"
        register(listOf(added))
        assertFalse(outside { first.current() })
        val next = requireNotNull(outside { index.foreground() })
        assertTrue(added in next.available)
        assertFalse(added in next.selection.roots)
        assertNull(next.selection.owner("$added/Probe.java", next.available))
        assertEquals("modules/part-1/child", next.selection.owner("modules/part-1/child/Probe.java", next.available))
        assertNull(index.savedContext())
    }

    fun testRootPickerDefaultsSubtreesExclusionsAndNewModules() {
        val roots = listOf(".", "app", "app/api", "app/api/model", "app2", "app2/test") +
            (1..400).map { "modules/service-$it" }
        val picker = ee.carlrobert.codegpt.toolwindow.agent.ContextRootsPanel(roots, null)
        assertEquals(roots.toSet(), picker.selection())
        fun components(c: java.awt.Container): List<java.awt.Component> =
            c.components.toList() + c.components.filterIsInstance<java.awt.Container>().flatMap(::components)
        fun button(panel: javax.swing.JPanel, label: String) = components(panel)
            .filterIsInstance<javax.swing.JButton>().single { it.text == label }
        val table = components(picker).filterIsInstance<javax.swing.JTable>().single()
        assertEquals(roots.size, table.rowCount)
        table.setRowSelectionInterval(1, 1)
        button(picker, "Exclude subtree").doClick(0)
        assertEquals(roots.toSet() - setOf("app", "app/api", "app/api/model"), picker.selection())
        button(picker, "Include subtree").doClick(0)
        assertEquals(roots.toSet(), picker.selection())
        table.setValueAt(false, 2, 0)
        assertTrue("app/api/model" in picker.selection())
        assertFalse("app/api" in picker.selection())
        val memory = ee.carlrobert.codegpt.agent.learning.ContinuousMemory()
        val approval = ee.carlrobert.codegpt.agent.learning.ContextApproval(contextDigest("ui"),
            selected.copy(roots = picker.selection()), roots.toSet(), contextDigest("scope"), "-")
        assertTrue(memory.save(approval))
        val next = ee.carlrobert.codegpt.toolwindow.agent.ContextRootsPanel(roots + "app/new", approval)
        assertEquals(picker.selection(), next.selection())
        button(next, "Add new (1)").doClick(0)
        assertTrue("app/new" in next.selection())
        assertFalse("app/api" in next.selection())
        assertFalse(button(next, "Add new (1)").isEnabled)
        button(next, "Clear").doClick(0)
        assertTrue(next.selection().isEmpty())
        button(next, "Select all").doClick(0)
        assertEquals(roots.size + 1, next.selection().size)
        assertEquals(approval, memory.saved(approval.project))
        assertNull(memory.current(approval.project))
        picker.setSize(600, 300)
        fun layout(c: java.awt.Container) {
            c.doLayout()
            c.components.filterIsInstance<java.awt.Container>().forEach(::layout)
        }
        layout(picker)
        assertTrue(table.width > 0)
        assertTrue(table.height > picker.height)
        System.getProperty("intrapilot.fixture.images")?.let {
            val image = java.awt.image.BufferedImage(600, 300, java.awt.image.BufferedImage.TYPE_INT_RGB)
            val graphics = image.createGraphics()
            try { picker.printAll(graphics) } finally { graphics.dispose() }
            javax.imageio.ImageIO.write(image, "png", java.io.File(it, "roots.png"))
        }
    }

    fun testSeparateRootConsentAndDirectOwnership() {
        val roots = setOf(".", "repo", "repo/child")
        assertTrue(selected.valid(roots))
        assertFalse(selected.copy(roots = setOf("unknown")).valid(roots))
        assertFalse(selected.copy(roots = emptySet()).valid(roots))
        assertFalse(selected.copy(catalog = false).valid(roots))
        assertFalse(selected.copy(catalog = false, serve = false).valid(roots))
        assertFalse(selected.copy(folder = "../demo-local").valid(roots))
        assertNull(selected.owner("repo/File.java", roots))
        assertNull(selected.owner("Repo/File.java", roots))
        assertNull(selected.owner("a/../File.java", roots))
        assertNull(selected.owner("demo-local/tasks/item.md", roots))
        assertEquals(".", selected.owner("repository/File.java", roots))
        val child = selected.copy(roots = setOf("repo"))
        assertEquals("repo", child.owner("repo/File.java", roots))
        assertNull(child.owner("repo/child/File.java", roots))
        assertEquals("repo/child", selected.copy(roots = roots).owner("repo/child/File.java", roots))
    }

    fun testIndependentFeatureConsentMatrix() {
        val available = setOf(".", "child")
        for (bits in 0..15) {
            val flags = selected.copy(warm = bits and 1 != 0, catalog = bits and 2 != 0,
                serve = bits and 4 != 0, learn = bits and 8 != 0)
            assertEquals(bits in setOf(1, 2, 3, 6, 7, 10, 11, 14, 15), flags.valid(available))
            assertEquals(bits == 2, flags.copy(roots = emptySet()).valid(available))
            assertFalse(flags.copy(roots = setOf("other")).valid(available))
        }
    }

    fun testReviewTabRejectsShelfAndChangelistMutationsBeforePlanning() {
        val id = "review-tab"
        val review = project.service<LessonPromotion>()
        val target = LessonTarget(selected.index, "example", DecisionKey(".", "Probe", "main", "v1"), "test")
        val changes = IdeChanges(project, id, HookManager(project)) { error("Unexpected file lookup") }
        review.arm(id, PromotionStep(target, 1, PairRevision("before", null), false))
        try {
            review.submitted(id)
            for (action in listOf("shelve", "shelf_copy", "unshelve", "create_changelist", "activate_changelist", "move_change")) {
                val failure = runCatching {
                    runBlocking {
                        changes.execute(IdeTool.Args(action, file = target.note), {}) { _, _, _ -> error("Unexpected approval") }
                    }
                }.exceptionOrNull()
                assertEquals(action, SessionWriteScope.DENIED, failure?.message)
            }
        } finally {
            review.reset(id)
        }
    }

    fun testBurstCoalescesAndCannotPublishAnOldGeneration() {
        val queue = WorkingSet()
        repeat(1000) { queue.change("Entry.java", true) }
        assertEquals(1, queue.size)
        val old = queue.revision
        queue.change("Entry.java", false)
        assertTrue(queue.revision > old)
        assertTrue(queue.take().isEmpty())
        repeat(256) { assertTrue(queue.change("file-$it", true)) }
        assertFalse(queue.change("overflow", true))
        assertEquals(0, queue.size)
        repeat(60) { queue.change("file-$it", true) }
        assertEquals(16, queue.take().size)
        assertEquals(44, queue.size)
        queue.reset()
        assertTrue(queue.take().isEmpty())
    }

    fun testWarmFactsRespectWeightLimitAndDoNotReplaceForegroundHits() {
        val first = ProjectFactStore<String>(3, 10)
        val second = ProjectFactStore<String>(3, 10)
        assertTrue(first.put("main", "hot", 6, false))
        assertTrue(first.put("x", "old", 4, true))
        assertTrue(first.put("y", "new", 3, true))
        assertNull(first.find("x"))
        assertNull(second.find("main"))
        assertEquals("new", first.find("y"))
        assertFalse(first.put("too-large", "candidate", 2, true))
        assertFalse(first.put("main", "late", 1, true))
        assertEquals("hot", first.find("main"))
        assertEquals(2 to 9L, first.usage())
        first.discard("main")
        assertEquals(1 to 3L, first.usage())
        first.clear()
        assertEquals(0 to 0L, first.usage())
    }

    private fun <T> outside(action: () -> T): T =
        PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync { action() })

    private suspend fun checkReadTurn(maxSteps: Int, build: AgentSession? = null, recalled: Boolean = false) {
        val session = build ?: AgentSession("fixture", Conversation())
        val path = if (build == null) "Probe.java" else "Advice.java"
        val input = MessageWithContext(if (build == null) "Inspect the contents of Probe.java" else "Investigate DemoException")
        val lessons = project.service<LearningCoordinator>()
        val turn = requireNotNull(lessons.begin(session, input, lessons.submitted(session, input)))
        assertEquals(".", project.service<IndexCoordinator>().currentOwner(path))
        var requests = 0
        var readDelivered = false
        var afterRead = "pending"
        val executor = object : PromptExecutor() {
            override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): List<Message.Response> {
                assertSame(turn, currentCoroutineContext()[TurnEvidence])
                if (++requests == 1) {
                    if (build != null) {
                        val context = prompt.messages.filterIsInstance<Message.User>().joinToString { it.content }
                        assertEquals(recalled, "SOURCE_VERIFIED" in context && "HTTP 417" in context)
                        assertFalse("@ExceptionHandler" in context)
                    }
                    return listOf(Message.Tool.Call("first", "Read", """{"file_path":"$path"}""", ResponseMetaInfo.Empty))
                }
                afterRead = turn.status()
                readDelivered = prompt.messages.filterIsInstance<Message.Tool.Result>().singleOrNull()
                    ?.content?.contains("class " + path.removeSuffix(".java")) == true
                return listOf(Message.Assistant("Done.", ResponseMetaInfo.Empty).copy(finishReason = "stop"))
            }
            override fun executeStreaming(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Flow<StreamFrame> =
                error("Unexpected stream")
            override suspend fun moderate(prompt: Prompt, model: LLModel): ModerationResult = error("Unexpected moderation")
            override fun close() = Unit
        }
        val events = object : AgentEvents {
            override fun onQueuedMessagesResolved(message: MessageWithContext?) = Unit
        }
        val service = AIAgentService<MessageWithContext, String>(
            promptExecutor = executor,
            strategy = SingleRunStrategyProvider().build(project, executor, ArrayDeque(),
                HistoryCompressionConfig({ _, _ -> false }, codeAgentCompression(executor)),
                events, session.sessionId, ServiceType.CUSTOM_OPENAI, stream = false),
            agentConfig = AIAgentConfig(
                prompt = prompt("fixture") { system("Synthetic read.") },
                model = LLModel(id = "fixture", provider = CustomOpenAILLMClient.CustomOpenAI,
                    capabilities = emptyList(), contextLength = 8192),
                maxAgentIterations = maxSteps, serializer = koogJsonSerializer
            ),
            toolRegistry = ToolRegistry { tool(ReadTool(project, session.sessionId, HookManager(project))) }
        ) {
            install(MessageTokenizer) {
                tokenizer = object : Tokenizer { override fun countTokens(text: String) = text.length }
                enableCaching = false
            }
        }
        val agent = service.createAgent()
        try {
            val output = withContext(turn) { agent.run(input) }
            lessons.publish(turn)
            if (maxSteps == 5) {
                assertTrue(output.startsWith("Incomplete: step budget"))
                assertEquals(1, requests)
                assertNull(lessons.review(session.sessionId))
            } else {
                assertEquals("Done.", output)
                assertEquals(2, requests)
                val info = "Delivered=$readDelivered. After read: $afterRead. After publish: ${turn.status()}"
                assertTrue(info, readDelivered)
                assertTrue(info, turn.fresh())
                if (build != null) return
                val item = lessons.review(session.sessionId)
                assertEquals(info + " After review: " + turn.status(), listOf("Probe.java"), item?.reads)
                val index = project.service<IndexCoordinator>()
                val snapshot = requireNotNull(project.service<DecisionCatalog>().snapshot(turn.epoch))
                index.shelfChanged(listOf("Probe.java"))
                assertNull(lessons.review(session.sessionId))
                assertNotSame(snapshot, project.service<DecisionCatalog>().snapshot(turn.epoch))
                assertEquals(turn.epoch, index.learningEpoch())
            }
            lessons.stop(session.sessionId)
            assertNull(lessons.review(session.sessionId))
        } finally {
            agent.close()
        }
    }

    fun testObservationDecodingRejectsDecodedNulMalformedTextAndKeepsWriteGuard() {
        val access = ee.carlrobert.codegpt.agent.tools.ProjectFileAccess(project.basePath)
        val sample = "a\u00e9"
        for (charset in listOf(Charsets.UTF_16LE, Charsets.UTF_16BE, java.nio.charset.Charset.forName("UTF-32BE"),
            java.nio.charset.Charset.forName("UTF-32LE"), Charsets.UTF_16)) {
            val bytes = sample.toByteArray(charset)
            assertEquals(sample, access.decodeObservation(bytes, charset))
            assertTrue(runCatching { access.decode(bytes, charset) }.isFailure)
            assertTrue(runCatching { access.decodeObservation(bytes.copyOf(bytes.size - 1), charset) }.isFailure)
            assertTrue(runCatching { access.decodeObservation("a\u0000b".toByteArray(charset), charset) }.isFailure)
        }
        assertTrue(runCatching { access.decodeObservation(byteArrayOf(0), Charsets.UTF_8) }.isFailure)
    }

    fun testRankingCancellationStopsWaitingBeforeBlockedWorkerFinishes() {
        val index = project.service<IndexCoordinator>()
        outside {
            runBlocking {
                val entered = CompletableDeferred<Unit>()
                val release = java.util.concurrent.CountDownLatch(1)
                val finished = CompletableDeferred<Boolean>()
                val caller = async {
                    index.boundedRanking { current ->
                        entered.complete(Unit)
                        release.await(3, java.util.concurrent.TimeUnit.SECONDS)
                        finished.complete(current())
                        listOf("late")
                    }
                }
                try {
                    withTimeout(2000) { entered.await() }
                    withTimeout(1500) { caller.cancelAndJoin() }
                    assertTrue(caller.isCancelled)
                    assertFalse(finished.isCompleted)
                } finally {
                    release.countDown()
                }
                assertFalse(withTimeout(3000) { finished.await() })
            }
        }
    }

    fun testRankingDeadlineDropsBlockedWorkAndPreventsOverlap() {
        val index = project.service<IndexCoordinator>()
        val release = java.util.concurrent.CountDownLatch(1)
        val entered = java.util.concurrent.CountDownLatch(1)
        val finished = CompletableDeferred<Boolean>()
        outside {
            runBlocking {
                val start = System.nanoTime()
                try {
                    val result = index.boundedRanking { active ->
                        entered.countDown()
                        release.await(3, java.util.concurrent.TimeUnit.SECONDS)
                        finished.complete(active())
                        listOf("late")
                    }
                    val elapsed = (System.nanoTime() - start) / 1_000_000
                    assertEquals(0L, entered.count)
                    assertTrue(result.isEmpty())
                    assertTrue("Deadline took $elapsed ms", elapsed in 350..1800)
                    assertTrue(index.boundedRanking { listOf("overlap") }.isEmpty())
                } finally {
                    release.countDown()
                }
                assertFalse(withTimeout(3000) { finished.await() })
                withTimeout(3000) {
                    while (index.boundedRanking { listOf("fresh") } != listOf("fresh")) delay(20)
                }
            }
        }
    }

    private fun checkHeldDirectMatches(index: IndexCoordinator) {
        val memory = service<ee.carlrobert.codegpt.agent.learning.ContinuousMemory>()
        val epoch = requireNotNull(index.learningEpoch())
        val grant = requireNotNull(index.continuousGrant(epoch))
        fun evidence(name: String) = requireNotNull(index.observation(epoch, "$name.java", ".", display = true))
        fun pair(left: String, right: String, times: Int) {
            val files = listOf(evidence(left), evidence(right))
            repeat(times) {
                assertTrue(memory.record(grant, files, contextDigest("$left-$right-$it"), null))
            }
        }
        val candidates = listOf("AController.java", "BController.java", "Unrelated.java")
        fun ranking() = index.rankReferences("NextService.java", candidates)
        pair("OneService", "OneController", 2)
        pair("TwoService", "TwoController", 2)
        assertEquals(candidates.take(2), ranking())
        pair("NextService", "AController", 1)
        assertTrue(ranking().isEmpty())
        repeat(6) { pair("NextService", "Other$it", 2) }
        assertTrue(ranking().isEmpty())
        pair("NextService", "BController", 1)
        assertEquals(listOf("BController.java"), ranking())
    }

    fun testEvidenceMemoryFromApprovedBuildAndReopenedScope() {
        val root = Files.createDirectories(Path.of(requireNotNull(project.basePath)))
        val fs = LocalFileSystem.getInstance()
        val base = requireNotNull(fs.refreshAndFindFileByNioFile(root))
        if (!ProjectFileIndex.getInstance(project).isInContent(base)) PsiTestUtil.addContentRoot(myFixture.module, base)
        val index = project.service<IndexCoordinator>()
        val memory = service<ee.carlrobert.codegpt.agent.learning.ContinuousMemory>()
        val prefs = com.intellij.ide.util.PropertiesComponent.getInstance()
        val projectKey = contextDigest(requireNotNull(project.basePath).replace('\\', '/').trimEnd('/'))
        val keys = listOf("intrapilot.context.declined.", "intrapilot.context.evidence.declined.").map { it + projectKey }
        val originals = mutableMapOf<Path, ByteArray?>()
        fun write(path: String, text: String) {
            val file = root.resolve(path)
            Files.createDirectories(file.parent)
            if (file !in originals) originals[file] = if (Files.exists(file)) Files.readAllBytes(file) else null
            Files.writeString(file, text)
            requireNotNull(fs.refreshAndFindFileByNioFile(file))
        }
        val title = "Sample workflow v3 · context 06"
        val features = "Context 06 features | evidence memory | scoped recall | change detection"
        fun handler(name: String, status: String) = """
            import org.springframework.web.bind.annotation.ExceptionHandler;
            import org.springframework.web.bind.annotation.ResponseStatus;
            import org.springframework.http.HttpStatus;
            class $name {
                @ExceptionHandler(DemoException.class)
                @ResponseStatus(HttpStatus.$status)
                void handleDemo(DemoException error) {}
            }
        """.trimIndent()
        val session = AgentSession("source", Conversation())
        val tabs = project.service<ee.carlrobert.codegpt.toolwindow.agent.AgentToolWindowContentManager>()
        tabs.createNewAgentTab(session)
        val message = MessageWithContext("Inspect DemoException")
        val coordinator = project.service<LearningCoordinator>()
        fun capture(path: String, count: Int) = outside {
            runBlocking {
                val ticket = coordinator.submitted(session, message)
                val turn = requireNotNull(coordinator.begin(session, message, ticket))
                val value = ReadTool(project, session.sessionId, HookManager(project)).execute(ReadTool.Args(path))
                val read = value as ReadTool.Result.Success
                val result = ReceivedToolResult(path, "Read", JSONObject(emptyMap()), "Read", read.content,
                    ToolResultKind.Success, koogJsonSerializer.encodeToJSONElement(value, typeToken<ReadTool.Result>()))
                turn.observe(listOf(Message.Tool.Call(path, "Read", "{}", ResponseMetaInfo.Empty)), listOf(result))
                turn.finish(TerminalOutcome.ANSWER)
                coordinator.publish(turn)
                coordinator.finished(session.sessionId, ticket)
                val grant = requireNotNull(index.savedGrant())
                withTimeout(20000) { while (memory.sources(grant).size < count) delay(100) }
            }
        }
        fun hints(task: String = "What HTTP status handles DemoException?") = outside {
            runBlocking { AutomaticContext.prepare(project, session, MessageWithContext(task)).orEmpty() }
        }
        try {
            index.disableLearning(true)
            index.resumeAutomatic()
            keys.forEach { prefs.unsetValue(it) }
            write("AGENTS.md", "Repository guidance")
            write("demo-local/PROFILE.md", "$title\nIntraPilot Context 06 | demo-local\n$features")
            ContextProfile.commands.forEach {
                write(".intrapilot/commands/$it.md", "$title demo-local/PROFILE.md\n{{arguments}}")
            }
            val original = handler("Advice", "EXPECTATION_FAILED")
            write("Advice.java", original)
            write("Second.java", handler("Second", "BAD_REQUEST"))
            write("Client.js", "const status = 417;")
            write("sub/Client.java", "class Client {}")
            PsiTestUtil.addContentRoot(myFixture.module, requireNotNull(fs.refreshAndFindFileByNioFile(root.resolve("sub"))))
            assertTrue(outside { ContextProfile.discover(project) }?.second?.startsWith("06:") == true)
            assertFalse(hints().contains("SOURCE_VERIFIED"))
            assertNull(coordinator.submitted(session, message))
            assertNull(index.savedGrant())
            var prompts = 0
            val probe = IndexCoordinator(project, CoroutineScope(SupervisorJob() + Dispatchers.Default))
            try {
                assertFalse(outside { runBlocking { probe.offerEvidence { _, _ -> prompts++; false } } })
                assertTrue(prefs.getBoolean(keys.last(), false))
                assertFalse(outside { runBlocking { probe.offerEvidence { _, _ -> prompts++; true } } })
                assertEquals(1, prompts)
                assertNull(index.savedGrant())
                assertTrue(memory.getState().evidence.values.none { it.startsWith("$projectKey|") })
                assertFalse(hints().contains("SOURCE_VERIFIED"))
            } finally {
                com.intellij.openapi.util.Disposer.dispose(probe)
                prefs.unsetValue(keys.last())
            }
            prompts = 0
            assertTrue(outside { runBlocking { index.offerEvidence { folder, roots ->
                prompts++
                folder == "demo-local" && "." in roots
            } } })
            assertFalse(outside { runBlocking { index.offerEvidence { _, _ -> prompts++; true } } })
            assertEquals(1, prompts)
            assertEquals("-", index.savedGrant()?.model)
            outside {
                runBlocking {
                    checkReadTurn(20, session)
                    withTimeout(20000) { while (memory.sources(requireNotNull(index.savedGrant())).isEmpty()) delay(100) }
                }
            }
            val report = hints()
            assertTrue(index.continuousStatus() + " " + index.selection() + " " + report, "SOURCE_VERIFIED" in report && "Advice#handleDemo" in report && "HTTP 417" in report)
            assertFalse(report.contains("mode=") || report.contains("contract=") || report.contains("Reviewed decision"))
            assertTrue(hints("Why HTTP 417?").contains("Advice#handleDemo"))
            assertFalse(hints("OtherException").contains("SOURCE_VERIFIED"))
            assertTrue(outside { index.evidenceHints(requireNotNull(index.epoch()), "DemoException", "Client.js") }.isEmpty())
            assertTrue(outside { index.evidenceHints(requireNotNull(index.epoch()), "DemoException", "sub/Client.java") }.isEmpty())
            assertFalse(hints("Inspect sub/Client.java for DemoException").contains("SOURCE_VERIFIED"))
            assertTrue(index.continuousStatus().contains("OBSERVED files: 1"))
            capture("Advice.java", 1)
            val state = memory.getState()
            assertEquals(1, state.evidence.values.count { it.startsWith("$projectKey|") })
            assertFalse(state.evidence.values.any { it.contains("DemoException") })
            index.stop()
            val xml = com.intellij.util.xmlb.XmlSerializer.serialize(state)
            memory.loadState(com.intellij.util.xmlb.XmlSerializer.deserialize(xml,
                ee.carlrobert.codegpt.agent.learning.ContinuousMemory.Records::class.java))
            outside { runBlocking { checkReadTurn(20, session, recalled = true) } }
            assertTrue(hints().contains("HTTP 417"))
            assertFalse(hints("What HTTP status handles NotDemoException?").contains("HTTP 417"))
            assertFalse(hints("Show the JavaScript client").contains("HTTP 417"))
            assertFalse(hints("Inspect Client.js for DemoException").contains("HTTP 417"))
            assertFalse(hints("Check unrelated/Other.java for DemoException").contains("HTTP 417"))
            assertTrue(hints("Inspect handleDemo").contains("HTTP 417"))
            capture("Second.java", 2)
            assertFalse(hints().contains("SOURCE_VERIFIED"))
            Files.delete(root.resolve("Second.java"))
            assertFalse(hints().contains("HTTP 400"))
            write("Advice.java", handler("Advice", "NOT_FOUND"))
            assertFalse(hints().contains("HTTP 417"))
            assertFalse(hints().contains("HTTP 404"))
            capture("Advice.java", 1)
            assertTrue(hints().contains("HTTP 404"))
            Files.delete(root.resolve("Advice.java"))
            assertFalse(hints().contains("SOURCE_VERIFIED"))
            write("Advice.java", original)
            capture("Advice.java", 1)
            assertTrue(hints().contains("HTTP 417"))
            write(".intrapilot/settings.json", """{"permissions":{"deny":["Read(Advice.java)"]}}""")
            assertFalse(hints().contains("SOURCE_VERIFIED"))
            assertNull(index.selection())
            assertFalse(Files.exists(root.resolve("demo-local/knowledge/INDEX.md")))
            index.disableLearning(true)
            assertTrue(memory.getState().evidence.values.none { it.startsWith("$projectKey|") })
            assertFalse(outside { runBlocking { index.offerEvidence { _, _ -> prompts++; true } } })
            assertEquals(1, prompts)
        } finally {
            coordinator.clear()
            tabs.getTabbedPane().closeSession(session.sessionId)
            index.disableLearning(true)
            index.resumeAutomatic()
            keys.forEach { prefs.unsetValue(it) }
            for ((path, bytes) in originals) {
                if (bytes == null) Files.deleteIfExists(path) else Files.write(path, bytes)
            }
        }
    }

    fun testCompatibleProfileStillNeedsActivationAndAliasChangesRevokeIt() {
        val root = Files.createDirectories(Path.of(requireNotNull(project.basePath)))
        val fs = LocalFileSystem.getInstance()
        val folder = requireNotNull(fs.refreshAndFindFileByNioFile(root))
        if (!ProjectFileIndex.getInstance(project).isInContent(folder)) PsiTestUtil.addContentRoot(myFixture.module, folder)
        val index = project.service<IndexCoordinator>()
        val map = project.service<ProjectCodeMap>()
        val prior = map.dictionary()
        val originals = linkedMapOf<Path, ByteArray?>()
        fun write(relative: String, text: String, charset: java.nio.charset.Charset = Charsets.UTF_8) {
            val path = root.resolve(relative)
            Files.createDirectories(path.parent)
            if (path !in originals) originals[path] = if (Files.exists(path)) Files.readAllBytes(path) else null
            Files.writeString(path, text, charset)
            val file = requireNotNull(fs.refreshAndFindFileByNioFile(path))
            if (charset != Charsets.UTF_8) file.charset = charset
        }
        try {
            val title = "Test workflow v2 · context 02"
            write("AGENTS.md", "$title\nIntraPilot Context 02 | demo-local\n")
            ContextProfile.commands.forEach { write(".intrapilot/commands/$it.md", "$title demo-local/PROFILE.md\n{{arguments}}") }
            write(selected.index, "Decision catalog v1\n| Trigger | Note | Applies to | Last verified |\n|---|---|---|---|\n" +
                "| test | [Probe](example.md) | root=.; mode=main; contract=v1 | 2026-10-10 |\n")
            write("demo-local/knowledge/example.md", "Local note")
            assertNull(index.epoch())
            assertNotNull(outside { ContextProfile.inspect(project, "demo-local") })
            assertFalse(outside { index.activate(selected.copy(folder = "wrong-local")) })
            assertFalse(outside { index.activate(selected.copy(recall = true)) })
            assertFalse(outside { index.activate(selected.copy(background = true)) })
            assertTrue(outside { index.activate(selected) })
            val previous = requireNotNull(index.epoch())
            val repo = requireNotNull(project.basePath).replace('\\', '/').trimEnd('/')
            index.repositoryChanged(repo + "-sibling", "topic", "rev")
            assertEquals(previous, index.epoch())
            index.repositoryChanged(repo, "topic", "rev")
            assertNull(index.epoch())
            assertNull(index.learningEpoch())
            assertTrue(outside { index.activate(selected) })
            val epoch = requireNotNull(index.epoch())
            assertTrue(epoch != previous)
            assertEquals(epoch, index.learningEpoch())
            assertEquals("demo-local/knowledge/example.md", outside { index.notePath("example") })
            assertNull(outside { index.notePath("../example") })
            assertNull(outside { index.notePath("index") })
            val pair = LessonTarget(selected.index, "example", DecisionKey(".", "Probe", "main", "v1"), "test")
            val before = requireNotNull(outside { pairRevision(project, pair) })
            assertNotNull(before.noteId)
            assertNotNull(before.indexId)
            assertEquals(before, outside { pairRevision(project, pair) })
            assertNull(requireNotNull(outside { pairRevision(project, pair.copy(slug = "new-probe")) }).note)
            val catalog = project.service<DecisionCatalog>()
            assertTrue(outside {
                val deadline = System.nanoTime() + 10_000_000_000L
                while (catalog.snapshot(epoch) == null && System.nanoTime() < deadline) Thread.sleep(25)
                catalog.snapshot(epoch) != null
            })
            write("Probe.java", "public class Probe { public void demo() {} }")
            val probe = requireNotNull(fs.findFileByNioFile(root.resolve("Probe.java")))
            myFixture.openFileInEditor(probe)
            val warmed = outside {
                val deadline = System.nanoTime() + 10_000_000_000L
                while (map.factUsage().first == 0 && System.nanoTime() < deadline) Thread.sleep(25)
                map.factUsage().first
            }
            assertTrue(index.status(), warmed > 0)
            val snapshot = requireNotNull(catalog.snapshot(epoch))
            fun hints(contract: String) = outside {
                runBlocking {
                    AutomaticContext.prepare(project, AgentSession("decision", Conversation()),
                        MessageWithContext("Explain this file Probe main $contract test")).orEmpty()
                }
            }
            assertFalse("Reviewed decision" in hints("v1"))
            assertTrue(catalog.confirm(snapshot, NoteBinding(snapshot.rows.single(), requireNotNull(before.note))))
            assertTrue("Reviewed decision" in hints("v1"))
            assertFalse("Reviewed decision" in hints("v2"))
            fun stamps() = outside { sourceStamps(project, listOf("Probe.java"), epoch) }
            val stable = requireNotNull(stamps())
            assertEquals(stable, stamps())
            outside {
                runBlocking {
                    withTimeout(15_000) { checkReadTurn(5) }
                    withTimeout(15_000) { checkReadTurn(20) }
                }
            }
            com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).closeFile(probe)
            map.setDictionary("probe=example")
            assertEquals(0, map.factUsage().first)
            assertNull(index.epoch())
            assertNull(catalog.snapshot(epoch))
            assertNull(index.learningEpoch())
            val upgraded = title.replace("02", "03")
            write("AGENTS.md", "$upgraded\nIntraPilot Context 03 | demo-local\n" +
                "Context 03 features | reviewed recall | one-shot background lesson\n")
            ContextProfile.commands.forEach {
                write(".intrapilot/commands/$it.md", "$upgraded demo-local/PROFILE.md\n{{arguments}}")
            }
            val local = selected.copy(recall = true, background = true)
            assertTrue(outside { index.activate(local) })
            assertNull(index.savedGrant())
            index.stop()
            val store = service<ee.carlrobert.codegpt.agent.learning.ContinuousMemory>()
            store.loadState(store.getState())
            assertTrue(outside { index.restore() })
            assertEquals(local, index.selection())
            assertNull(index.continuousGrant(requireNotNull(index.epoch())))
            index.stop()
            val prefs = com.intellij.ide.util.PropertiesComponent.getInstance()
            val prefKey = "intrapilot.agent.permissions." + project.locationHash
            val oldPreference = prefs.getValue(prefKey)
            try {
                prefs.setValue(prefKey, "READ=ASK")
                assertFalse(outside { index.restore() })
                assertNull(index.selection())
                assertEquals(local, index.savedContext()?.scope)
            } finally {
                prefs.setValue(prefKey, oldPreference)
            }
            assertFalse(outside { index.activate(local, reviewedRoots = setOf(".", "unknown")) })
            index.disableLearning()
            assertNull(index.savedContext())
            assertFalse(outside { index.restore() })
            assertTrue(outside { index.activate(local) })
            val current = requireNotNull(index.learningEpoch())
            val key = DecisionKey(".", "Probe", "main", "v1")
            val first = requireNotNull(outside { index.recallKey(current, "Probe.java", key, "color") })
            assertEquals(first, outside { index.recallKey(current, "Probe.java", key, "COLOR") })
            assertNull(outside { index.recallKey(current, "Probe.java", key.copy(root = "other"), "color") })
            assertNull(outside { index.recallKey(epoch, "Probe.java", key, "color") })
            index.stop()
            assertNull(outside { index.recallKey(current, "Probe.java", key, "color") })
            assertTrue(outside { index.activate(selected.copy(recall = true)) })
            val restarted = requireNotNull(index.epoch())
            assertEquals(first, outside { index.recallKey(restarted, "Probe.java", key, "color") })
            assertFalse(index.backgroundReady(restarted))
            write("Probe.java", "public class Probe { public int changed; }")
            assertTrue(first != outside { index.recallKey(restarted, "Probe.java", key, "color") })
            index.stop()
            val auto = selected.copy(warm = false, serve = false, continuous = true)
            assertFalse(outside { index.activate(auto) })
            val latest = title.replace("02", "04")
            write("AGENTS.md", "$latest\nIntraPilot Context 04 | demo-local\n" +
                "Context 04 features | continuous learning | local file relationships\n")
            ContextProfile.commands.forEach {
                write(".intrapilot/commands/$it.md", "$latest demo-local/PROFILE.md\n{{arguments}}")
            }
            write("Second.java", "public class Second {}")
            assertTrue(outside { ContextProfile.inspect(project, auto.folder)?.startsWith("04:") == true })
            outside {
                val access = ee.carlrobert.codegpt.agent.tools.ProjectFileAccess(project.basePath)
                assertEquals(access.directoryIdentity("."), access.directoryIdentity("."))
            }
            val learn = ".intrapilot/commands/learn.md"
            write(learn, "$latest demo-local/PROFILE.md other-local/PROFILE.md\n{{arguments}}")
            assertNull(outside { ContextProfile.discover(project) })
            write(learn, "$latest demo-local/PROFILE.md\n{{arguments}}")
            val detected = outside { ContextProfile.discover(project) }
            assertEquals("demo-local", detected?.first)
            assertTrue(detected?.second?.startsWith("04:") == true)
            index.disableLearning()
            assertTrue(index.disabled())
            assertNull(outside { index.foreground() })
            index.resumeAutomatic()
            assertEquals(detected, outside { index.foreground()?.profile })
            assertNull(index.savedGrant())
            assertTrue(index.offerLearning())
            index.declineLearning()
            assertFalse(index.offerLearning())
            assertNotNull(outside { index.foreground() })
            val allFeatures = auto.copy(warm = true, serve = true, recall = true)
            assertTrue(outside { index.activate(allFeatures) })
            index.stop()
            index.restoreOnOpen()
            assertTrue(outside {
                val end = System.nanoTime() + 8_000_000_000L
                while (index.selection() == null && System.nanoTime() < end) Thread.sleep(25)
                index.selection() == allFeatures
            })
            val bound = requireNotNull(index.savedContext())
            index.stop()
            assertTrue(store.save(bound.copy(boundary = contextDigest("different-branch"))))
            assertFalse(outside { index.restore() })
            assertNull(outside { index.foreground() })
            assertTrue(store.save(bound.copy(scope = allFeatures.copy(modelRank = true), model = contextDigest("unapproved"))))
            assertFalse(outside { index.restore() })
            assertNull(index.selection())
            assertTrue(outside { index.activate(auto) })
            val saved = requireNotNull(index.savedGrant())
            assertEquals(auto, saved.selection())
            index.stop()
            outside {
                runBlocking {
                    val session = AgentSession("continuous", Conversation())
                    val message = MessageWithContext("Inspect the pair")
                    val lessons = project.service<LearningCoordinator>()
                    val ticket = lessons.submitted(session, message)
                    val turn = requireNotNull(lessons.begin(session, message, ticket))
                    assertEquals(saved, index.continuousGrant(turn.epoch))
                    val paths = listOf("Probe.java", "Second.java")
                    val calls = paths.map { Message.Tool.Call(it, "Read", "{}", ResponseMetaInfo.Empty) }
                    val answers = paths.map { path ->
                        val value: ReadTool.Result = ReadTool.Result.Success(path, "synthetic", 1, false, "java")
                        ReceivedToolResult(path, "Read", JSONObject(emptyMap()), "Read", "synthetic",
                            ToolResultKind.Success, koogJsonSerializer.encodeToJSONElement(value, typeToken<ReadTool.Result>()))
                    }
                    turn.observe(calls, answers)
                    turn.finish(TerminalOutcome.ANSWER)
                    lessons.publish(turn)
                    lessons.finished(session.sessionId, ticket)
                    assertNotNull(turn.status(), lessons.review(session.sessionId))
                    val ready = withTimeoutOrNull(15000L) {
                        while (index.companions("Probe.java").isEmpty()) delay(100)
                        true
                    }
                    assertTrue(lessons.automaticStatus() + " " + index.continuousStatus(), ready == true)
                    assertEquals("Second.java", index.companions("Probe.java").single().file.path)
                }
            }
            index.stop()
            assertEquals("Probe.java", outside { index.companions("Second.java") }.single().file.path)
            assertEquals(saved, index.savedGrant())
            index.stop()
            assertEquals(listOf("Second.java"), outside {
                index.rankReferences("Probe.java", listOf("Unrelated.java", "Second.java"))
            })
            assertTrue(outside { index.rankReferences("Probe.java", listOf("Unrelated.java")) }.isEmpty())
            write("Second.java", "public class Second { int value; }")
            assertTrue(outside { index.companions("Probe.java") }.isEmpty())
            index.stop()
            write("AGENTS.md", "$latest\nIntraPilot Context 04 | demo-local\n" +
                "Context 04 features | continuous learning | local file relationships\nChanged rules\n")
            assertFalse(outside { index.restore() })
            assertTrue(outside { index.companions("Probe.java") }.isEmpty())
            assertNull(index.learningEpoch())
            index.disableLearning(true)
            assertNull(index.savedGrant())
            assertFalse(outside { index.restore() })
            val semantic = auto.copy(semantic = true)
            assertFalse(outside { index.activate(semantic) })
            val fifth = title.replace("02", "05")
            write("AGENTS.md", "$fifth\nIntraPilot Context 05 | demo-local\n" +
                "Context 05 features | semantic facts | conflict detection | confidence\n")
            ContextProfile.commands.forEach {
                write(".intrapilot/commands/$it.md", "$fifth demo-local/PROFILE.md\n{{arguments}}")
            }
            for (name in listOf("NextService", "BController", "OneService", "OneController", "TwoService", "TwoController") +
                (0..5).map { "Other$it" }) write("$name.java", "class $name {}")
            write("AController.java", "class AController { boolean active() { return true; } }")
            fun declaration(flag: Boolean) = "class Probe {\nboolean active() { return $flag; } // caf\u00e9\n}"
            write("Probe.java", declaration(true), Charsets.ISO_8859_1)
            write("Wide.java", "class Wide { boolean enabled() { return true; } }", Charsets.UTF_16LE)
            val utf32 = java.nio.charset.Charset.forName("UTF-32BE")
            write("Wide32.java", "class Wide32 { boolean enabled() { return false; } }", utf32)
            assertFalse(outside { index.activate(semantic.copy(evidence = true)) })
            assertTrue(outside { index.activate(semantic) })
            outside {
                checkHeldDirectMatches(index)
                val epoch5 = requireNotNull(index.learningEpoch())
                val partial = ReadTool.Result.Success("Probe.java", "1\tclass Probe {", 1, false, "java", endLine = 1)
                val read = ee.carlrobert.codegpt.agent.learning.JavaEvidence.pageDigest(partial)
                assertNull(read)
                assertNull(index.observation(epoch5, "Probe.java", ".", expectedRead = read)?.facts)
                assertNull(index.observation(epoch5, "Probe.java", ".", expectedRead = contextDigest("class Probe {")))
                assertTrue(index.factReports("Probe.java").isEmpty())
            }
            index.stop()
            fun observeFlag(flag: Boolean, expected: String, pair: Boolean) = outside {
                runBlocking {
                    val session = AgentSession("semantics", Conversation())
                    val message = MessageWithContext("Inspect local flag")
                    val lessons = project.service<LearningCoordinator>()
                    val ticket = lessons.submitted(session, message)
                    val turn = requireNotNull(lessons.begin(session, message, ticket))
                    val paths = if (pair) listOf("Probe.java", "Second.java", "Wide.java", "Wide32.java")
                        else listOf("Probe.java")
                    val calls = paths.map { Message.Tool.Call(it, "Read", "{}", ResponseMetaInfo.Empty) }
                    val answers = paths.map { path ->
                        val value: ReadTool.Result = ReadTool(project, session.sessionId, HookManager(project))
                            .execute(ReadTool.Args(path))
                        val text = (value as ReadTool.Result.Success).content
                        if (path == "Probe.java") assertTrue(text.contains("return $flag; } // caf\u00e9"))
                        ReceivedToolResult(path, "Read", JSONObject(emptyMap()), "Read", text,
                            ToolResultKind.Success, koogJsonSerializer.encodeToJSONElement(value, typeToken<ReadTool.Result>()))
                    }
                    turn.observe(calls, answers)
                    turn.finish(TerminalOutcome.ANSWER)
                    lessons.publish(turn)
                    lessons.finished(session.sessionId, ticket)
                    assertNotNull(turn.status(), lessons.review(session.sessionId))
                    val ready = withTimeoutOrNull(15000L) {
                        while (index.factReports("Probe.java").singleOrNull()?.confidence?.name != expected) delay(200)
                        true
                    }
                    assertTrue(expected + " " + lessons.automaticStatus(), ready == true)
                }
            }
            observeFlag(true, "TENTATIVE", true)
            outside {
                assertTrue(index.factReports("Wide.java").single().fact.label.contains("literal true"))
                assertTrue(index.factReports("Wide32.java").single().fact.label.contains("literal false"))
                assertEquals(setOf("Second.java", "Wide.java", "Wide32.java"),
                    index.companions("Probe.java").map { it.file.path }.toSet())
            }
            fun ranked() = outside { index.rankReferences("Probe.java", listOf("Second.java", "Unrelated.java")) }
            assertTrue(ranked().isEmpty())
            observeFlag(true, "SUPPORTED", false)
            assertTrue(ranked().isEmpty())
            observeFlag(true, "STABLE", false)
            index.stop()
            assertEquals(listOf("Second.java"), ranked())
            write("Probe.java", declaration(false), Charsets.ISO_8859_1)
            assertTrue(outside { index.factReports("Probe.java") }.isEmpty())
            observeFlag(false, "CONFLICT", true)
            assertTrue(ranked().isEmpty())
            index.stop()
            assertTrue(outside { index.factReports("Probe.java") }.single().render().contains("previously returns literal true"))
            index.disableLearning(true)
            assertTrue(outside { index.factReports("Probe.java") }.isEmpty())
            write(".intrapilot/settings.json", """{"permissions":{"ask":["Read(AGENTS.md)"]}}""")
            assertFalse(outside { index.activate(selected) })
            write(".intrapilot/settings.json", """{"permissions":{"deny":["Read(AGENTS.md)"]}}""")
            assertFalse(outside { index.activate(selected) })
            write(".intrapilot/settings.json", """{"hooks":{"beforeReadFile":[{"command":"disabled-fixture"}]}}""")
            assertFalse(outside { index.activate(selected) })
            write(".intrapilot/settings.json", "{")
            assertFalse(outside { index.activate(selected) })
        } finally {
            index.disableLearning(true)
            index.resumeAutomatic()
            map.setDictionary(prior)
            for ((path, bytes) in originals) {
                if (bytes == null) Files.deleteIfExists(path) else Files.write(path, bytes)
            }
        }
    }
}
