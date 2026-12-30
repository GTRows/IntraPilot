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

    private suspend fun checkReadTurn(maxSteps: Int) {
        val session = AgentSession("fixture", Conversation())
        val input = MessageWithContext("Inspect the contents of Probe.java")
        val lessons = project.service<LearningCoordinator>()
        val turn = requireNotNull(lessons.begin(session, input, lessons.submitted(session, input)))
        assertEquals(".", project.service<IndexCoordinator>().currentOwner("Probe.java"))
        var requests = 0
        var readDelivered = false
        var afterRead = "pending"
        val executor = object : PromptExecutor() {
            override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): List<Message.Response> {
                assertSame(turn, currentCoroutineContext()[TurnEvidence])
                if (++requests == 1)
                    return listOf(Message.Tool.Call("first", "Read", """{"file_path":"Probe.java"}""", ResponseMetaInfo.Empty))
                afterRead = turn.status()
                readDelivered = prompt.messages.filterIsInstance<Message.Tool.Result>().singleOrNull()
                    ?.content?.contains("class Probe") == true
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

    fun testCompatibleProfileStillNeedsActivationAndAliasChangesRevokeIt() {
        val root = Files.createDirectories(Path.of(requireNotNull(project.basePath)))
        val fs = LocalFileSystem.getInstance()
        val folder = requireNotNull(fs.refreshAndFindFileByNioFile(root))
        if (!ProjectFileIndex.getInstance(project).isInContent(folder)) PsiTestUtil.addContentRoot(myFixture.module, folder)
        val index = project.service<IndexCoordinator>()
        val map = project.service<ProjectCodeMap>()
        val prior = map.dictionary()
        val originals = linkedMapOf<Path, ByteArray?>()
        fun write(relative: String, text: String) {
            val path = root.resolve(relative)
            Files.createDirectories(path.parent)
            if (path !in originals) originals[path] = if (Files.exists(path)) Files.readAllBytes(path) else null
            Files.writeString(path, text)
            requireNotNull(fs.refreshAndFindFileByNioFile(path))
        }
        try {
            val title = "Test workflow v2 · context 02"
            write("AGENTS.md", "$title\nIntraPilot Context 02 | demo-local\n")
            ContextProfile.commands.forEach { write(".intrapilot/commands/$it.md", "$title demo-local/PROFILE.md\n{{arguments}}") }
            write(selected.index, "Decision catalog v1\n| Trigger | Note | Applies to | Last verified |\n|---|---|---|---|\n")
            write("demo-local/knowledge/example.md", "Local note")
            assertNull(index.epoch())
            assertNotNull(outside { ContextProfile.inspect(project, "demo-local") })
            assertFalse(outside { index.activate(selected.copy(folder = "wrong-local")) })
            assertFalse(outside { index.activate(selected.copy(recall = true)) })
            assertFalse(outside { index.activate(selected.copy(background = true)) })
            assertTrue(outside { index.activate(selected) })
            val epoch = requireNotNull(index.epoch())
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
            assertTrue(outside { index.activate(selected.copy(recall = true, background = true)) })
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
            write(".intrapilot/settings.json", """{"permissions":{"ask":["Read(AGENTS.md)"]}}""")
            assertFalse(outside { index.activate(selected) })
            write(".intrapilot/settings.json", """{"permissions":{"deny":["Read(AGENTS.md)"]}}""")
            assertFalse(outside { index.activate(selected) })
            write(".intrapilot/settings.json", """{"hooks":{"beforeReadFile":[{"command":"disabled-fixture"}]}}""")
            assertFalse(outside { index.activate(selected) })
            write(".intrapilot/settings.json", "{")
            assertFalse(outside { index.activate(selected) })
        } finally {
            index.stop()
            map.setDictionary(prior)
            for ((path, bytes) in originals) {
                if (bytes == null) Files.deleteIfExists(path) else Files.write(path, bytes)
            }
        }
    }
}
