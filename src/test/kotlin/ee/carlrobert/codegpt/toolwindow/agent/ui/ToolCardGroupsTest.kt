package ee.carlrobert.codegpt.toolwindow.agent.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.ActionLink
import ee.carlrobert.codegpt.agent.tools.IntelliJSearchTool
import ee.carlrobert.codegpt.agent.tools.ReadTool
import ee.carlrobert.codegpt.agent.tools.WriteTool
import ee.carlrobert.codegpt.toolwindow.agent.ui.descriptor.ToolCallView
import java.awt.Container
import javax.swing.JLabel
import javax.swing.JPanel

class ToolCardGroupsTest : BasePlatformTestCase() {
    private fun links(panel: Container): List<ActionLink> = panel.components.flatMap { child ->
        when (child) {
            is ActionLink -> listOf(child).filter { it.text.orEmpty().contains(" completed ") }
            is Container -> links(child)
            else -> emptyList()
        }
    }

    private fun result(file: String) = ReadTool.Result.Success(file, "1\tvalue", 1, false, "text")

    fun testLateCompletionsRemainOrderedAndFailuresBreakTheGroup() {
        val parent = JPanel()
        val cards = (1..4).map { i ->
            ToolCallCard(project, ReadTool.NAME, ReadTool.Args("file$i.md")).also { parent.add(it) }
        }
        cards[2].complete(true, result("file3.md"))
        cards[0].complete(true, result("file1.md"))
        assertTrue(cards.all { it.isVisible })
        assertTrue(links(parent).isEmpty())
        cards[1].complete(true, result("file2.md"))
        assertEquals("Show 3 completed reads", links(parent).single().text)
        assertTrue(cards[3].isVisible)
        assertFalse(cards[1].isVisible)
        links(parent).single().doClick()
        assertTrue(cards.all { it.isVisible })
        cards[3].complete(true, result("file4.md"))
        assertEquals("Hide 4 completed reads", links(parent).single().text)
        links(parent).single().doClick()
        cards[1].complete(true, ReadTool.Result.Error("file2.md", "Denied"))
        assertTrue(cards[1].isVisible)
        assertTrue(cards[1].components.filterIsInstance<ToolCallView>().single().isVisible)
        assertEquals("Show 2 completed reads", links(parent).single().text)
        cards[2].appendStreamingLine("Failure", true)
        assertTrue(cards.all { it.isVisible })
        assertTrue(links(parent).isEmpty())
        assertEquals(cards, parent.components.toList())
        cards[1].complete(false, null)
        assertTrue(cards[1].isVisible)
        assertTrue(links(parent).isEmpty())
    }

    fun testTreeGapIsNeverRenderedAsDone() {
        val card = ToolCallCard(project, "ReadInternalLinks",
            ee.carlrobert.codegpt.agent.tools.ReadInternalLinksTool.Args("fixture"))
        card.complete(true, "PARTIAL tree stage=notes reason=TIMEOUT")
        fun labels(panel: Container): List<String> = panel.components.flatMap {
            when (it) {
                is JLabel -> listOf(it.text.orEmpty())
                is Container -> labels(it)
                else -> emptyList()
            }
        }
        assertTrue("Partial" in labels(card))
        assertFalse("Done" in labels(card))
    }

    fun testTimeoutWriteAndApprovalStayOutsideSearchGroups() {
        val parent = JPanel()
        fun search(status: IntelliJSearchTool.Status) {
            val args = IntelliJSearchTool.Args("sample")
            val card = ToolCallCard(project, IntelliJSearchTool.NAME, args)
            parent.add(card)
            card.complete(true, IntelliJSearchTool.Result("sample", "project",
                if (status == IntelliJSearchTool.Status.COMPLETE) 0 else null, emptyList(), "Result", status))
        }
        search(IntelliJSearchTool.Status.COMPLETE)
        search(IntelliJSearchTool.Status.TIMED_OUT)
        search(IntelliJSearchTool.Status.COMPLETE)
        parent.add(JLabel("Waiting for approval"))
        search(IntelliJSearchTool.Status.COMPLETE)
        val writer = ToolCallCard(project, WriteTool.NAME, WriteTool.Args("sample.md", "text"))
        parent.add(writer)
        writer.complete(true, WriteTool.Result.Success("sample.md", 4, true, "Written"))
        search(IntelliJSearchTool.Status.COMPLETE)
        search(IntelliJSearchTool.Status.DENIED)
        assertTrue(parent.components.all { it.isVisible })
        assertTrue(links(parent).isEmpty())
        search(IntelliJSearchTool.Status.COMPLETE)
        search(IntelliJSearchTool.Status.COMPLETE)
        assertEquals("Show 2 completed searches", links(parent).single().text)
        assertTrue(writer.isVisible)
    }

    fun testChildGroupsStayWithTheirParentAndSurviveRefresh() {
        val vm = AgentRunViewModel()
        val panel = AgentRunDslPanel(project, vm)
        for (id in listOf("first", "second")) {
            vm.addEntry(RunEntry.TaskEntry(id))
            for (i in 1..2) {
                val file = "$id$i.md"
                vm.addEntry(RunEntry.ReadEntry(file, id, ReadTool.Args(file), result(file)))
            }
            vm.addEntry(RunEntry.ReadEntry("$id-pending", id, ReadTool.Args("pending.md")))
        }
        panel.refresh()
        assertEquals(listOf("Show 2 completed reads", "Show 2 completed reads"), links(panel.component).map { it.text })
        links(panel.component).first().doClick()
        panel.refresh()
        assertEquals(listOf("Hide 2 completed reads", "Show 2 completed reads"), links(panel.component).map { it.text })
        assertEquals(8, vm.items.size)
    }
}
