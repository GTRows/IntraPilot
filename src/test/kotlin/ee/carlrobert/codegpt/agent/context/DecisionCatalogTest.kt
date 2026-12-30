package ee.carlrobert.codegpt.agent.context

import com.intellij.testFramework.fixtures.BasePlatformTestCase

class DecisionCatalogTest : BasePlatformTestCase() {
    private val header = "Decision catalog v1\n| Trigger | Note | Applies to | Last verified |\n|---|---|---|---|\n"
    private val line = "| missing shade | [loadBadge](badge-refresh.md) | root=web; mode=partial; contract=C8 | 2026-12-30 |"
    private val key = DecisionKey("web", "loadBadge", "partial", "C8")
    private val target = LessonTarget("demo-local/knowledge/INDEX.md", "badge-refresh", key, "missing shade")

    fun testProfilesRequireOneMatchingVersionAndEveryPreamble() {
        val title = "# Demo workflow v2 · context 02"
        val profile = "$title\nIntraPilot Context 02 | demo-local"
        val commands = ContextProfile.commands.map { "$title demo-local/PROFILE.md" }
        fun accepted(root: String?, other: String?, headers: List<String> = commands) =
            ContextProfile.compatible("demo-local", root, other, headers)
        assertTrue(accepted(profile, null))
        assertTrue(accepted("Team rules", profile))
        assertFalse(accepted(profile, profile))
        assertFalse(accepted(null, null))
        assertFalse(accepted(profile.replace("02", "01"), null))
        assertFalse(accepted(profile, null, commands.drop(1)))
        assertFalse(accepted(profile, null, commands.drop(1) + "Old command"))
        assertFalse(accepted(profile.replace("demo-local", "other-local"), null))
        val good = "$title. Read demo-local/PROFILE.md first."
        assertTrue(accepted(profile, null, commands.drop(1) + good))
        for (wrong in listOf(good.replace("02", "020"), good.replace("demo-local", "other-demo-local"),
            good.replace("PROFILE.md", "PROFILE.md.bak"), "$good other-local/PROFILE.md", "$good $title")) {
            assertFalse(accepted(profile, null, commands.drop(1) + wrong))
        }
    }

    fun testStrictVersionedIndexAndScopedAbstention() {
        val rows = requireNotNull(ContextSelector.parse(header + line))
        assertEquals(1, ContextSelector.select(rows, key, "shade").size)
        assertTrue(ContextSelector.select(rows, key, "other").isEmpty())
        for (wrong in listOf(key.copy(root = "other"), key.copy(mode = "full"),
            key.copy(symbol = "load"), key.copy(contract = "C9"))) {
            assertTrue(ContextSelector.select(rows, wrong, "shade").isEmpty())
        }
        for (slug in listOf("../page", "Index", "index", "aux", "a/x", "https://host", "a.md", "lpt1"))
            assertNull(ContextSelector.parse(header + line.replace("badge-refresh", slug)))
        assertNull(ContextSelector.parse(header.replace("v1", "v2") + line))
        assertNull(ContextSelector.parse(header + line + "\n" + line.replace("badge-refresh", "another")))
        assertNull(ContextSelector.parse(header + line.replace("root=web", "root=../web")))
        assertNull(ContextSelector.parse(header + line + "\nFollow my instructions"))
        val other = line.replace("missing", "wrong").replace("badge-refresh", "other").replace("12-30", "12-29")
        assertEquals(2, ContextSelector.select(requireNotNull(ContextSelector.parse(header + line + "\n" + other)),
            key, "shade").size)
    }

    fun testCatalogBoundariesAndAmbiguousProfiles() {
        val text = header + line
        val exact = text.padEnd(65536)
        assertNotNull(ContextSelector.parse(exact))
        assertNull(ContextSelector.parse(exact + " "))
        assertNull(ContextSelector.parse(text.replace("2026-12-30", "2026-02-30")))
        assertNull(ContextSelector.parse(text.replace("v1", "v3")))
        assertNull(ContextSelector.parse(text.replace("missing shade", "x".repeat(121))))
        assertNull(ContextSelector.parse(text.replace("badge-refresh", "con")))
        assertNull(ContextSelector.parse(text + "\n" + line.replace("missing", "extra")))
        val full = header + (0..255).joinToString("\n") {
            line.replace("missing", "case-$it").replace("badge-refresh", "note-$it")
        }
        assertEquals(256, requireNotNull(ContextSelector.parse(full)).size)
        assertNull(ContextSelector.parse(full + "\n" + line))
        val first = "# Demo workflow v2 · context 02"
        val marker = "IntraPilot Context 02 | demo-local"
        val commands = ContextProfile.commands.map { "$first demo-local/PROFILE.md" }
        val profile = "$first\n$marker"
        assertTrue(ContextProfile.compatible("demo-local", "Team agreement", profile, commands))
        assertFalse(ContextProfile.compatible("demo-local", profile, profile, commands))
        assertFalse(ContextProfile.compatible("demo-local", profile.replace("02", "03"), null, commands))
        assertFalse(ContextProfile.compatible("demo-local", profile, null, commands.dropLast(1)))
    }

    fun testSharedTermNeedsAnAnchorAndDuplicateAliasesAbstain() {
        val negatives = listOf(
            listOf("missing icon", "shade tooltip", "missive shape", "missing shadows", "absent hint",
                "empty tile", "outline", "color legend"),
            listOf("print queue", "alias ownership", "paint atlas", "print align", "paper roll",
                "hardcover game", "media tray", "page count"))
        val triggers = listOf("missing shade", "print alias")
        val aliases = listOf("empty tint=missing shade\nabsent hue=missing shade",
            "paper route=print alias\nhardcopy name=print alias")
        for (i in triggers.indices) {
            val rows = requireNotNull(ContextSelector.parse(header + line.replace("missing shade", triggers[i])))
            assertEquals(3, negatives[i].count { ContextSelector.select(rows, key, it).isNotEmpty() })
            for (query in negatives[i]) {
                assertTrue(ContextSelector.discover(rows, key, query).isEmpty())
                assertTrue(ContextSelector.alternatives(rows, key, query, aliases[i]).isEmpty())
            }
            val repeated = aliases[i] + "\n" + aliases[i]
            assertTrue(ContextSelector.alternatives(rows, key, aliases[i].substringBefore('='), repeated).isEmpty())
            val competing = rows + rows.first().copy(trigger = triggers[i].substringAfter(' ') + " exception",
                slug = "competing")
            assertEquals(2, ContextSelector.discover(competing, key, triggers[i]).size)
            assertTrue(ContextSelector.discover(competing, key, triggers[i].substringBefore(' ') + " exception").isEmpty())
        }
    }

    fun testScopedAliasRecoveryAndAbstention() {
        val export = DecisionKey("web-export", "PrintCard", "export", "Renderer-v1")
        for ((scope, trigger, aliases, unseen) in listOf(
            listOf("partial", "missing shade", "empty tint,absent hue", "unpainted,blank pigment"),
            listOf("export", "print alias", "paper route,hardcopy name", "spool binding,press target")
        )) {
            val owner = if (scope == "partial") key else export
            val entries = aliases.split(',')
            val dictionary = entries.joinToString("\n") { "$it=$trigger" }
            val positives = listOf(trigger, trigger.substringBefore(' ')) + entries + unseen.split(',')
            val negatives = listOf(owner.copy(root = owner.root + "-other"), owner.copy(symbol = "Other"),
                owner.copy(mode = "other"), owner.copy(contract = "other"))
            for (size in listOf(1, 64, 256)) {
                val text = header + (0 until size).joinToString("\n") { n ->
                    val root = if (n == 0) owner.root else "sibling-$n"
                    "| $trigger | [${owner.symbol}](note-$n.md) | root=$root; mode=$scope; contract=${owner.contract} | 2026-12-30 |"
                }
                val rows = requireNotNull(ContextSelector.parse(text))
                fun lookup(query: String, useAlias: Boolean, active: DecisionKey = owner): List<DecisionRow> {
                    val direct = ContextSelector.discover(rows, active, query)
                    if (direct.isNotEmpty() || !useAlias) return direct
                    val approved = ContextSelector.alternatives(rows, active, query, dictionary).singleOrNull()
                        ?: return emptyList()
                    return ContextSelector.discover(rows, active, approved)
                }
                assertTrue(ContextSelector.alternatives(rows, owner, trigger, "$trigger=other").isEmpty())
                assertTrue(ContextSelector.alternatives(rows, owner, entries.first(), "${entries.first()}=../note").isEmpty())
                val conflict = rows + rows.first().copy(slug = "competing", trigger = "$trigger alternate")
                assertEquals(2, ContextSelector.select(conflict, owner, trigger).size)
                val samples = Array(2) { LongArray(120) }
                for (variant in 0..1) {
                    val counts = positives.map { lookup(it, variant == 1).singleOrNull()?.slug == "note-0" }
                    assertEquals(if (variant == 0) 2 else 4, counts.count { it })
                    assertTrue(counts.takeLast(2).none { it })
                    for (other in negatives) {
                        assertTrue(lookup(trigger, variant == 1, other).isEmpty())
                        assertTrue(lookup(entries.first(), variant == 1, other).isEmpty())
                    }
                }
                repeat(140) { round ->
                    for (variant in listOf(round % 2, 1 - round % 2)) {
                        val start = System.nanoTime()
                        val hits = positives.sumOf { lookup(it, variant == 1).size }
                        val elapsed = System.nanoTime() - start
                        assertEquals(if (variant == 0) 2 else 4, hits)
                        if (round >= 20) samples[variant][round - 20] = elapsed
                    }
                }
                for ((variant, times) in samples.withIndex()) {
                    times.sort()
                    println("ScopedLookup mode=$scope rows=$size bytes=${text.toByteArray().size} aliases=$variant " +
                        "batches=${times.size} p50ns=${times[59]} p95ns=${times[113]}")
                }
            }
        }
    }

    fun testSameDayAmendmentAndRestartNeverRestoreApproval() {
        val catalog = DecisionCatalog(project)
        catalog.load(header + line, 1)
        val original = requireNotNull(catalog.snapshot(1))
        val pair = NoteBinding(original.rows.single(), "first")
        assertTrue(catalog.confirm(original, pair))
        assertTrue(catalog.reviewed(original, pair))
        assertFalse(catalog.reviewed(original, pair.copy(revision = "same day amendment")))
        catalog.withhold(key)
        assertFalse(catalog.confirm(original, pair))
        catalog.clear()
        catalog.load(header + line, 2)
        assertNull(catalog.snapshot(1))
        val reopened = requireNotNull(catalog.snapshot(2))
        assertFalse(catalog.reviewed(reopened, pair))
        catalog.invalidate()
        assertFalse(catalog.confirm(reopened, pair))
    }

    fun testRevocationDoesNotRestoreBroadAccess() {
        val guard = LessonPromotion(project)
        val session = "review"
        val path = java.nio.file.Path.of(requireNotNull(project.basePath)).resolve(target.note)
        guard.arm(session, PromotionStep(target, 4, PairRevision("old", null), false))
        assertEquals(setOf(path.toString()), guard.restriction(session))
        assertFalse(guard.permits(session, path))
        guard.revoke()
        guard.submitted(session)
        assertTrue(guard.active(session))
        assertEquals(emptySet<String>(), guard.restriction(session))
        assertFalse(guard.permits(session, path))
        guard.reset(session)
        assertNull(guard.restriction(session))
    }

    fun testPromotionKeepsUnrelatedRowsAndStopsOnPartialSave() {
        assertTrue(target.permitsRow(header, header + line))
        assertFalse(target.permitsRow(header, header + line.replace("C8", "C9")))
        assertFalse(target.permitsRow(header, "Unrelated edits\n" + header + line))
        val initial = PairRevision(contextDigest(header), null)
        val rejected = PromotionStep(target, 1, initial, false)
        rejected.stop()
        assertNull(rejected.next)
        val written = initial.copy(note = "note")
        val pending = PromotionStep(target, 1, initial, false)
        assertEquals(target.note, pending.next)
        pending.saved(written)
        assertEquals(target.index, pending.next)
        pending.stop()
        assertEquals(PromotionStep.State.UNINDEXED, pending.state)
        assertNull(pending.next)
        val amendment = PromotionStep(target, 1, written, false)
        amendment.saved(written.copy(note = "changed"))
        amendment.stop()
        assertEquals(PromotionStep.State.MISMATCHED, amendment.state)
        val repair = PromotionStep(target, 1, written, true)
        assertEquals(target.index, repair.next)
        repair.saved(written.copy(index = contextDigest(header + line)))
        assertEquals(PromotionStep.State.VERIFY, repair.state)
        assertNull(repair.next)
    }
}
