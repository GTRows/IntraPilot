package ee.carlrobert.codegpt.agent.context

import com.fasterxml.jackson.databind.ObjectMapper
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import ee.carlrobert.codegpt.agent.clients.ContextRoute
import com.intellij.util.xmlb.XmlSerializer
import ee.carlrobert.codegpt.agent.learning.*
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class ContextInferenceTest : BasePlatformTestCase() {
    private val json = ObjectMapper()
    private val key = DecisionKey("web", "loadBadge", "partial", "C8")
    private val entry = DecisionRow("missing shade", "badge", key, java.time.LocalDate.of(2026, 12, 30))
    private val other = entry.copy(trigger = "print alias", slug = "printer")
    private val lookup = requireNotNull(SemanticLookup.prepare(listOf(entry, other), key, "unpainted", ""))
    private val phrases = listOf("Leave full refresh alone", "Restore the shade", "The badge loses color")
    private val evidence = requireNotNull(LessonEvidence.prepare(phrases.joinToString("\n")))
    private val vectors = ContextPurpose.EMBEDDINGS
    private val lesson = ContextPurpose.LESSON
    private val endpoint = "https://inference.example/v1/embeddings"
    private val roles = """{"version":1,"embeddings":{"serviceId":"test","url":"$endpoint","model":"dense","dimensions":3}}"""
    private val managed = """{"version":1,"connections":[{"serviceId":"test","url":"$endpoint","models":["dense"],"addresses":["10.0.0.7"],"credentialVersion":null}]}"""

    private fun grant(model: Boolean = true) = LearningGrant(contextDigest("alpha"), "demo-local",
        setOf("web", "other"), contextDigest("boundary"), if (model) contextDigest("model") else "-")

    private fun file(name: String) = ObservedFile(name, contextDigest(name))

    fun testFactReadDigestRejectsBoundedClippedAndDirtyPages() {
        val page = ee.carlrobert.codegpt.agent.tools.ReadTool.Result.Success(
            "Subject.java", "1\tclass Subject {\n2\t\tboolean status() { return false; }\n3\t}", 3, false, "java")
        val text = "class Subject {\r\n\tboolean status() { return false; }\r\n}\r\n"
        assertEquals(JavaEvidence.sourceDigest(text), JavaEvidence.pageDigest(page))
        for (limited in listOf(page.copy(endLine = 3), page.copy(startLine = 2), page.copy(unsaved = true),
            page.copy(clipped = true), page.copy(truncated = true), page.copy(lineCount = 2),
            page.copy(content = page.content.replace("2\t", "3\t")))) {
            assertNull(JavaEvidence.pageDigest(limited))
        }
        assertNull(JavaEvidence.read(project, "class Holder { @interface NotNull {} @NotNull String value; }"))
    }

    fun testJavaEvidenceUsesExplicitDeclarationsAndSkipsAmbiguousText() {
        val body = """
            package example;
            import jakarta.validation.constraints.NotNull;
            import javax.validation.constraints.DecimalMin;
            class Example {
                @NotNull @DecimalMin(value="0.00", inclusive=false) String amount;
                @jakarta.validation.constraints.PositiveOrZero int count;
                @javax.validation.constraints.AssertFalse boolean disabled;
                @NotNull @jakarta.validation.constraints.Null String clash;
                @DecimalMin("0") String fee;
                @DecimalMin(value="0", groups=String.class) String special;
                @other.NotNull String fake;
                @Unknown String unknown;
                static final boolean ENABLED = true;
                boolean enabled() { return false; }
                boolean depends() { return ENABLED; }
                boolean overload(int value) { return true; }
                // @NotNull String imaginary;
                String example = "return true;";
            }
        """.trimIndent()
        val facts = requireNotNull(JavaEvidence.read(project, body))
        assertEquals(8, facts.size)
        fun value(subject: String, facet: Facet) =
            facts.single { it.subject == "example.Example#$subject" && it.facet == facet }.value
        assertEquals(Finding.NO, value("amount", Facet.NULL))
        assertEquals(Finding.NO, value("amount", Facet.ZERO))
        assertEquals(Finding.YES, value("fee", Facet.ZERO))
        assertEquals(Finding.YES, value("count", Facet.ZERO))
        assertEquals(Finding.BOTH, value("clash", Facet.NULL))
        assertEquals(Finding.NO, value("disabled", Facet.ASSERT))
        assertEquals(Finding.YES, value("ENABLED", Facet.CONSTANT))
        assertEquals(Finding.NO, value("enabled()", Facet.RETURN))
        assertNull(JavaEvidence.read(project, "class Broken {"))
        assertNull(JavaEvidence.read(project, " ".repeat(65537)))
        assertNull(JavaEvidence.read(project, "class Wide {" + (0..32).joinToString("") {
            "static final boolean B$it = true;"
        } + "}"))
        assertTrue(JavaEvidence.read(project, "class Other { @NotNull String ignored; }").orEmpty().isEmpty())
    }

    fun testSpringSourceBindingsRequireExplicitUnambiguousDeclarations() {
        val code = """
            import org.springframework.web.bind.annotation.ExceptionHandler;
            import org.springframework.web.bind.annotation.ResponseStatus;
            import org.springframework.http.HttpStatus;
            import sample.DemoException;
            class Advice {
              @ExceptionHandler(exception = {DemoException.class})
              @ResponseStatus(code = HttpStatus.EXPECTATION_FAILED)
              void handleDemo(DemoException failure) {}
            }
        """.trimIndent()
        fun bindings(text: String) = JavaEvidence.read(project, text)?.let {
            JavaEvidence.bindings(project, text, it)
        }.orEmpty()
        val binding = bindings(code).single()
        assertEquals("Advice#handleDemo | sample.DemoException declares HTTP 417 (EXPECTATION_FAILED)", binding.render())
        assertEquals(setOf("DemoException", "Advice", "handleDemo", "417", "EXPECTATION_FAILED"), binding.terms)
        val moved = code.replace("void handleDemo", "void other() {}\n void handleDemo")
        assertEquals("Advice#other", bindings(moved).single().symbol)
        for (bad in listOf(
            code.replace("org.springframework.web", "other"),
            code.replace("import sample.", "import other.DemoException;\nimport sample."),
            code.replace("HttpStatus.EXPECTATION_FAILED", "other.HttpStatus.EXPECTATION_FAILED"),
            code.replace("import org.springframework.http.HttpStatus;", ""),
            code.replace("class Advice {", "class Advice { Object HttpStatus;"),
            code.replace("DemoException.class", "DemoException.class, Another.class"),
            code.replace("@ResponseStatus", "// @ResponseStatus"),
            code.replace("@ResponseStatus", "void other() {}\n @ResponseStatus"),
            code.replace("EXPECTATION_FAILED", "UNVERIFIED"),
            code.replace("class Advice {", "class Advice { void handleDemo() {}")
        )) assertTrue(bad, bindings(bad).isEmpty())
    }

    fun testV3ContractDoesNotUpgradeEarlierGrants() {
        val title = "Sample workflow v3 · context 06"
        val features = "Context 06 features | evidence memory | scoped recall | change detection"
        val text = "$title\nIntraPilot Context 06 | demo-local\n$features"
        val headers = ContextProfile.commands.map { "$title demo-local/PROFILE.md" }
        assertEquals(9, headers.size)
        assertTrue(ContextProfile.compatible("demo-local", "Repository guidance", text, headers))
        assertTrue(ContextProfile.compatible("demo-local", text, null, headers))
        for (bad in listOf(text.replace("v3", "v2"), "$text\n$features", text.replace("06 |", "05 |"),
            text.replace("change detection", "other"), "$text\nIntraPilot Context 06 | other-local")) {
            assertFalse(ContextProfile.compatible("demo-local", bad, null, headers))
        }
        assertFalse(ContextProfile.compatible("demo-local", text, null, headers.dropLast(1)))
        for (bad in listOf(headers.first().replace("v3", "v2"), "$title other-local/PROFILE.md", headers.first() + " other-local/PROFILE.md")) {
            assertFalse(ContextProfile.compatible("demo-local", text, null, headers.dropLast(1) + bad))
        }
        val old = grant(false).copy(semantic = true)
        val grant = old.copy(evidence = true)
        val memory = ContinuousMemory()
        assertTrue(memory.authorize(old))
        val source = file("web/Api.java")
        assertFalse(memory.remember(grant, "web", source, emptyList()))
        assertTrue(memory.authorize(grant))
        assertFalse(memory.remember(old, "web", source, emptyList()))
        assertFalse(memory.remember(grant, "other", source, emptyList()))
        assertFalse(memory.remember(grant, "web", file("web/Api.js"), emptyList()))
        assertTrue(memory.remember(grant, "web", source, emptyList()))
        assertTrue(memory.evidenceStatus(grant.project).contains("OBSERVED files: 1. SOURCE_VERIFIED bindings at capture: 0"))
        repeat(134) { assertTrue(memory.remember(grant, "web", file("web/C$it.java"), emptyList())) }
        assertEquals(128, memory.sources(grant).size)
        val copy = ContinuousMemory()
        copy.loadState(XmlSerializer.deserialize(XmlSerializer.serialize(memory.getState()), ContinuousMemory.Records::class.java))
        assertEquals(memory.sources(grant), copy.sources(grant))
        for (other in listOf(grant.copy(boundary = contextDigest("new branch")), grant.copy(roots = setOf("other")),
            grant.copy(project = contextDigest("unrelated")))) {
            assertTrue(copy.authorize(other))
            assertTrue(copy.sources(other).isEmpty())
        }
        copy.authorize(grant)
        copy.disable(grant.project)
        assertTrue(copy.sources(grant).isEmpty())
        copy.forget(grant.project)
        assertTrue(copy.getState().evidence.isEmpty())
        var day = 500L
        val storage = EvidenceMemory { day }
        storage.record(grant, "web", source, emptyList())
        val raw = storage.snapshot()
        val corrupted = raw.mapValues { it.value.replace("Api.java", "Other.java") }
        storage.restore(corrupted)
        assertTrue(storage.entries(grant).isEmpty())
        storage.restore(raw)
        day += 89
        assertEquals(1, storage.entries(grant).size)
        day++
        assertTrue(storage.entries(grant).isEmpty())
    }

    fun testSemanticGrantAndProfileAreDistinctFromRelationshipApproval() {
        val title = "Synthetic workflow v2 · context 05"
        val line = "Context 05 features | semantic facts | conflict detection | confidence"
        val root = "$title\nIntraPilot Context 05 | demo-local\n$line"
        val headers = ContextProfile.commands.map { "$title demo-local/PROFILE.md" }
        assertTrue(ContextProfile.compatible("demo-local", root, null, headers))
        assertTrue(ContextProfile.compatible("demo-local", "Team policy", root, headers))
        assertFalse(ContextProfile.compatible("demo-local", "$root\n$line", null, headers))
        assertFalse(ContextProfile.compatible("demo-local", root, null, headers.dropLast(1) + "04"))
        val old = grant(false)
        val current = old.copy(semantic = true)
        val memory = ContinuousMemory()
        assertFalse(old.id == current.id)
        assertFalse(current.selection().copy(continuous = false).valid(current.roots))
        assertTrue(memory.authorize(old))
        val source = file("web/Item.java").copy(facts = listOf(JavaFact("Item#active", Facet.ASSERT, Finding.YES)))
        assertFalse(memory.record(old, listOf(source), contextDigest("read"), null))
        assertFalse(memory.record(current, listOf(source), contextDigest("read"), null))
        assertTrue(memory.authorize(current))
        assertTrue(memory.record(current, listOf(source), contextDigest("read"), null))
        assertEquals(0, memory.count(current.project))
        assertEquals(1, memory.factCount(current.project))
        assertTrue(memory.authorize(old))
        assertTrue(memory.reports(current, source).isEmpty())
        assertTrue(memory.reports(old, source).isEmpty())
    }

    fun testSemanticConflictsAcrossBuildsSurviveXmlWithoutMemberNames() {
        val memory = ContinuousMemory()
        val scope = grant(false).copy(semantic = true)
        assertTrue(memory.authorize(scope))
        fun source(value: Finding, revision: String) = ObservedFile("web/Item.java", contextDigest(revision),
            listOf(JavaFact("Example#privateFlag", Facet.RETURN, value)))
        val first = source(Finding.YES, "one")
        fun learn(file: ObservedFile, id: Int, expected: Confidence) {
            assertTrue(memory.record(scope, listOf(file), contextDigest("turn$id"), null))
            assertEquals(expected, memory.reports(scope, file).single().confidence)
        }
        learn(first, 1, Confidence.TENTATIVE)
        learn(first, 1, Confidence.TENTATIVE)
        learn(first, 2, Confidence.SUPPORTED)
        learn(first, 3, Confidence.STABLE)
        assertTrue(memory.reports(scope, first.copy(path = "other/Item.java")).isEmpty())
        val next = source(Finding.NO, "two")
        assertTrue(memory.reports(scope, next).isEmpty())
        learn(next, 4, Confidence.CONFLICT)
        assertTrue(memory.reports(scope, first).isEmpty())
        val xml = XmlSerializer.serialize(memory.getState())
        assertFalse(memory.getState().facts.values.single().contains("privateFlag"))
        memory.loadState(XmlSerializer.deserialize(xml, ContinuousMemory.Records::class.java))
        assertEquals(scope, memory.current(scope.project))
        assertEquals(Finding.YES, memory.reports(scope, next).single().prior)
        learn(next, 4, Confidence.CONFLICT)
        learn(next, 5, Confidence.SUPPORTED)
        learn(next, 6, Confidence.STABLE)
        assertNull(memory.reports(scope, next).single().prior)
        val clash = source(Finding.BOTH, "three")
        repeat(4) { learn(clash, 10 + it, Confidence.CONFLICT) }
        assertTrue(memory.record(scope, listOf(clash.copy(facts = emptyList())), contextDigest("absent"), null))
        assertEquals(0, memory.factCount(scope.project))
        learn(first, 20, Confidence.TENTATIVE)
        memory.disable(scope.project)
        assertTrue(memory.reports(scope, first).isEmpty())
        memory.forget(scope.project)
        assertTrue(memory.getState().facts.isEmpty())
    }

    fun testUnrelatedRevisionsKeepPriorConflictUntilStable() {
        val memory = ContinuousMemory()
        val scope = grant(false).copy(semantic = true)
        assertTrue(memory.authorize(scope))
        fun observe(rev: String, answer: Finding, id: Int): FactReport {
            val evidence = file("web/Flag.java").copy(stamp = contextDigest(rev),
                facts = listOf(JavaFact("Flag#active()", Facet.RETURN, answer)))
            assertTrue(memory.record(scope, listOf(evidence), contextDigest("task$id"), null))
            return memory.reports(scope, evidence).single()
        }
        observe("original", Finding.YES, 1)
        assertEquals(Confidence.CONFLICT, observe("changed", Finding.NO, 2).confidence)
        val edited = observe("comment", Finding.NO, 3)
        assertEquals(Confidence.CONFLICT, edited.confidence)
        assertEquals(Finding.YES, edited.prior)
        assertEquals(1, edited.observations)
        assertEquals(Confidence.SUPPORTED, observe("comment", Finding.NO, 4).confidence)
        memory.loadState(memory.getState())
        assertEquals(Confidence.CONFLICT, observe("format", Finding.NO, 5).confidence)
        assertEquals(Confidence.SUPPORTED, observe("format", Finding.NO, 6).confidence)
        val stable = observe("format", Finding.NO, 7)
        assertEquals(Confidence.STABLE, stable.confidence)
        assertNull(stable.prior)
        assertEquals(Confidence.TENTATIVE, observe("next", Finding.NO, 8).confidence)
    }

    fun testObservationCounterSurvivesEightOriginWindowAndLegacyReload() {
        val memory = ContinuousMemory()
        val scope = grant(false).copy(semantic = true)
        val evidence = file("web/Counter.java").copy(facts = listOf(JavaFact("Counter#go()", Facet.RETURN, Finding.NO)))
        assertTrue(memory.authorize(scope))
        fun learn(id: Int) = assertTrue(memory.record(scope, listOf(evidence), contextDigest("task$id"), null))
        repeat(8) { learn(it) }
        val legacy = memory.getState()
        legacy.facts.replaceAll { _, raw -> raw.split('|').take(8).joinToString("|") }
        memory.loadState(legacy)
        assertEquals(8, memory.reports(scope, evidence).single().observations)
        learn(8)
        learn(8)
        learn(1)
        val state = memory.getState()
        assertEquals(8, state.facts.values.single().split('|')[7].split(',').size)
        memory.loadState(XmlSerializer.deserialize(XmlSerializer.serialize(state), ContinuousMemory.Records::class.java))
        val report = memory.reports(scope, evidence).single()
        assertEquals(9, report.observations)
        assertTrue(report.render().contains("observations: 9"))
        val bad = memory.getState()
        bad.facts.replaceAll { _, raw -> raw.substringBeforeLast('|') + "|2" }
        memory.loadState(bad)
        assertTrue(memory.reports(scope, evidence).isEmpty())
    }

    fun testSemanticExpiryDamageAndProjectLimit() {
        val scope = grant(false).copy(semantic = true)
        var day = 900L
        val rows = linkedMapOf<String, String>()
        val ledger = SemanticLedger(rows) { day }
        fun sample(index: Int) = file("web/File$index.java").copy(facts = (1..32).map {
            JavaFact("Item#field$it", Facet.NULL, Finding.NO)
        })
        repeat(17) { ledger.record(scope, sample(it), contextDigest("turn$it")) }
        assertEquals(512, rows.size)
        assertTrue(ledger.reports(scope, sample(0)).isEmpty())
        day += 89
        assertEquals(32, ledger.reports(scope, sample(1)).size)
        rows[rows.keys.first()] = "damaged"
        ledger.prune()
        assertEquals(511, rows.size)
        day++
        ledger.prune()
        assertTrue(rows.isEmpty())
    }

    fun testContinuousVersionAndConsentCannotBeMixedWithOneShotOrLegacyProfiles() {
        val title = "Synthetic workflow v2 · context 04"
        val line = "Context 04 features | continuous learning | local file relationships"
        val root = "$title\nIntraPilot Context 04 | demo-local\n$line"
        val headers = ContextProfile.commands.map { "$title demo-local/PROFILE.md" }
        assertTrue(ContextProfile.compatible("demo-local", root, null, headers))
        assertTrue(ContextProfile.compatible("demo-local", "Team policy", root, headers))
        for (bad in listOf(root.substringBefore(line), "$root\n$line", root.replace("04", "03"),
            "$root\nContext 03 features | reviewed recall | one-shot background lesson")) {
            assertFalse(ContextProfile.compatible("demo-local", bad, null, headers))
        }
        val scope = grant().selection()
        assertTrue(scope.valid(scope.roots))
        assertFalse(scope.copy(continuous = false).valid(scope.roots))
        assertFalse(scope.copy(background = true).valid(scope.roots))
        assertFalse(scope.copy(learn = false).valid(scope.roots))
    }

    fun testLargeScopeXmlPreservesExclusionsAndAllFeaturesWithoutCrossProjectGrants() {
        val roots = (1..512).map { "modules/team-$it/" + "long-directory/".repeat(24) + "child" }.toSet()
        val approved = grant().copy(roots = roots, warm = true, serve = true, recall = true, semantic = true)
        val known = roots + setOf(".", "modules", "excluded")
        val binding = ContextApproval(approved.project, approved.selection(), known, approved.boundary, approved.model)
        val other = contextDigest("independent")
        val local = ContextApproval(other, ContextScope("user-local", setOf("modules"), warm = true,
            catalog = true, serve = true, learn = true, recall = true, background = true), known, approved.boundary, "-")
        val memory = ContinuousMemory()
        assertTrue(approved.selection().valid(known))
        assertTrue(memory.save(binding))
        assertTrue(memory.save(local))
        assertNull(memory.current(other))
        val file = roots.first()
        assertTrue(memory.record(approved, listOf(file("$file/A.java"), file("$file/B.java")), contextDigest("turn"), null))
        val state = memory.getState()
        assertTrue(state.grants.getValue(approved.project).length > 8192)
        val xml = com.intellij.openapi.util.JDOMUtil.writeElement(XmlSerializer.serialize(state))
        val restored = ContinuousMemory()
        restored.loadState(XmlSerializer.deserialize(com.intellij.openapi.util.JDOMUtil.load(xml),
            ContinuousMemory.Records::class.java))
        assertEquals(binding, restored.saved(approved.project))
        assertEquals(approved, restored.current(approved.project))
        assertEquals(approved.selection(), restored.current(approved.project)?.selection())
        assertEquals(1, restored.count(approved.project))
        assertEquals(local, restored.saved(other))
        assertNull(restored.current(other))
        restored.disable(other)
        assertNull(restored.saved(other))
        assertEquals(binding, restored.saved(approved.project))
        restored.forget(approved.project)
        assertNull(restored.saved(approved.project))
        assertEquals(0, restored.count(approved.project))
        state.grants[other] = state.grants.getValue(approved.project)
        state.localScopes.clear()
        state.grants[approved.project] = state.grants.getValue(approved.project).dropLast(1)
        restored.loadState(state)
        assertNull(restored.saved(approved.project))
        assertNull(restored.saved(other))
        assertTrue(restored.invalid(approved.project))
        assertTrue(restored.invalid(other))
    }

    fun testLegacyGrantMigrationPreservesIdentityAndProjectQuota() {
        val original = grant(false).copy(semantic = true)
        val state = ContinuousMemory.Records()
        val legacy = listOf(original.storedFolder, original.boundary, original.model) + original.roots.sorted()
        state.grants[original.project] = legacy.joinToString("|")
        val memory = ContinuousMemory()
        memory.loadState(XmlSerializer.deserialize(XmlSerializer.serialize(state), ContinuousMemory.Records::class.java))
        assertEquals(original, memory.current(original.project))
        assertEquals(original.id, memory.current(original.project)?.id)
        assertEquals(original.roots, memory.saved(original.project)?.known)
        assertTrue(memory.getState().grants.getValue(original.project).startsWith("v2|"))
        val many = original.copy(roots = (1..120).map { "module-$it" }.toSet())
        assertTrue(memory.authorize(many))
        repeat(31) { assertTrue(memory.authorize(many.copy(project = contextDigest("project-$it")))) }
        assertFalse(memory.authorize(many.copy(project = contextDigest("overflow"))))
        assertTrue(memory.authorize(original))
        for (bad in listOf("../private", "a|b", "bad\\root", "dir//bad", "a\u202Ename", "a".repeat(4097))) {
            assertFalse(memory.authorize(original.copy(roots = setOf(bad))))
        }
        assertEquals(original, memory.current(original.project))
    }

    fun testMemorySurvivesReloadCountsDistinctEvidenceAndSeparatesOwners() {
        val memory = ContinuousMemory()
        val scope = grant()
        val a = file("web/Badge.java")
        val b = file("web/Card.java")
        val c = file("web/BadgeTest.java")
        val first = contextDigest("first")
        assertFalse(memory.record(scope, listOf(a, b), first, null))
        assertTrue(memory.authorize(scope))
        assertTrue(memory.record(scope, listOf(a, b, c), first, 2))
        assertTrue(memory.record(scope, listOf(a, b, c), first, 2))
        assertEquals(listOf(LearnedFile(c, 1, true), LearnedFile(b, 1, false)), memory.related(scope, a))
        assertTrue(memory.record(scope, listOf(b, a), contextDigest("second"), null))
        assertTrue(memory.record(scope, listOf(a, b, c), first, 2))
        val restored = ContinuousMemory()
        val xml = XmlSerializer.serialize(memory.getState())
        restored.loadState(XmlSerializer.deserialize(xml, ContinuousMemory.Records::class.java))
        assertEquals(scope, restored.current(scope.project))
        assertEquals(LearnedFile(b, 2, false), restored.related(scope, a).first())
        assertEquals(a, restored.related(scope, b).single().file)
        assertTrue(restored.related(scope, a.copy(stamp = contextDigest("replaced"))).isEmpty())
        assertTrue(restored.related(scope.copy(boundary = contextDigest("other branch")), a).isEmpty())
        val otherScope = scope.copy(project = contextDigest("beta"))
        assertTrue(restored.authorize(otherScope))
        assertTrue(restored.related(otherScope, a).isEmpty())
        for (invalid in listOf("other/Badge.java", "hidden/Badge.java", "web/../Badge.java", "web/a\nb.java")) {
            assertFalse(restored.record(scope, listOf(a, file(invalid)), first, null))
        }
        assertFalse(restored.record(scope, listOf(a, a), first, null))
        assertFalse(restored.record(scope, listOf(a, b), first, 2))
        restored.disable(scope.project)
        assertTrue(restored.related(scope, a).isEmpty())
        assertEquals(2, restored.count(scope.project))
        restored.forget(scope.project)
        assertEquals(0, restored.count(scope.project))
        assertEquals(otherScope, restored.current(otherScope.project))
    }

    fun testAutomaticBudgetPersistsAndCannotBeResetByDisablingOrForgetting() {
        val memory = ContinuousMemory()
        val approval = grant()
        assertTrue(memory.authorize(grant(false)))
        assertFalse(memory.reserve(grant(false)))
        assertTrue(memory.authorize(approval))
        repeat(12) { assertTrue(memory.reserve(approval)) }
        memory.forget(approval.project)
        val restored = ContinuousMemory()
        restored.loadState(memory.getState())
        assertTrue(restored.authorize(approval))
        assertFalse(restored.reserve(approval))
        val state = restored.getState()
        val today = java.time.LocalDate.now(java.time.ZoneOffset.UTC).toEpochDay()
        state.attempts[approval.project] = (today + 1).toString() + "|0"
        restored.loadState(state)
        assertFalse(restored.reserve(approval))
        state.attempts[approval.project] = (today - 1).toString() + "|12"
        restored.loadState(state)
        assertTrue(restored.reserve(approval))
    }

    fun testOnlyRepeatedIndependentPairsCanRankNewVerifiedCandidatesInTheSameRoot() {
        val scope = grant(false)
        val memory = ContinuousMemory()
        assertTrue(memory.authorize(scope))
        val callers = listOf("web/NextController.java", "web/NextRepository.java")
        fun rank(anchor: String = "web/NextService.java") = memory.pattern(scope, anchor, callers)
        fun record(name: String, role: String, number: Int) {
            val paths = listOf(file("web/${name}Service.java"), file("web/$name$role.java"))
            assertTrue(memory.record(scope, paths, contextDigest("$name$role$number"), null))
        }
        for (name in listOf("One", "Two")) record(name, "Controller", 1)
        assertTrue(rank().isEmpty())
        record("One", "Controller", 2)
        assertTrue(rank().isEmpty())
        record("Two", "Controller", 2)
        assertEquals(2, rank().size)
        assertTrue(rank("other/NextService.java").isEmpty())
        assertTrue(rank("web/OneService.java").isEmpty())
        assertTrue(rank("web/Next.java").isEmpty())
        for (name in listOf("One", "Two")) repeat(2) { record(name, "Repository", it) }
        assertTrue(rank().isEmpty())
    }

    fun testBoundedContinuousRetentionDropsStaleAndDamagedState() {
        val memory = ContinuousMemory()
        val scope = grant(false)
        assertTrue(memory.authorize(scope))
        repeat(257) {
            assertTrue(memory.record(scope, listOf(file("web/Main.java"), file("web/F$it.java")), contextDigest("$it"), null))
        }
        assertEquals(256, memory.count(scope.project))
        val state = memory.getState()
        val expired = java.time.LocalDate.now(java.time.ZoneOffset.UTC).minusDays(90).toEpochDay()
        state.pairs.replaceAll { _, value -> value.split('|').toMutableList().apply { set(6, expired.toString()) }.joinToString("|") }
        state.pairs[contextDigest("bad")] = "malformed"
        memory.loadState(state)
        assertEquals(0, memory.count(scope.project))
        state.version = 10
        memory.loadState(state)
        assertNull(memory.current(scope.project))
    }

    fun testCompanionRankingUsesOnlyFixedFeaturesAndStrictIndices() {
        val paths = listOf("web/HiddenService.java", "web/HiddenServiceTest.java", "web/NeverExport.jsp")
        val input = CompanionRanking.prepare(paths, paths.first())
        val body = input.body("sort")
        for (term in listOf("Hidden", "web/", "NeverExport", "java", "jsp")) assertFalse(body.contains(term))
        val fields = json.readTree(body)
        val facts = json.readTree(fields["messages"][1]["content"].textValue())
        assertEquals(3, facts.size())
        assertTrue(facts.all { it.exact("role", "saved", "sameDirectory", "sameType", "relatedName") })
        assertEquals("test", facts[1]["role"].textValue())
        assertTrue(facts[1]["relatedName"].booleanValue())
        assertFalse(fields.has("tools"))
        assertEquals(1, input.result(response("""{"companion":1}"""), "sort"))
        for (bad in listOf("""{"abstain":true}""", """{"companion":0}""", """{"companion":3}""",
            """{"companion":1,"file":"new"}""", """{"companion":1.5}""", """{"companion":1,"companion":2}""")) {
            assertNull(input.result(response(bad), "sort"))
        }
        val policy = roles.replace("\"embeddings\":", "\"backgroundLesson\":").replace("/embeddings", "/chat/completions")
            .replace(",\"dimensions\":3", "")
        assertNull(checkContext { ContextRoute.parse(policy.toByteArray(), input.purpose) })
        val separate = policy.replace("backgroundLesson", "continuousLearning").toByteArray()
        assertNotNull(ContextRoute.parse(separate, input.purpose))
        println("ContinuousRanking synthetic request bytes=" + body.toByteArray().size)
    }

    fun testRankedObservationAcrossReloadAndRevocationDuringInference() {
        val files = listOf("web/MainService.java", "web/AController.java", "web/ZRepository.java")
        val scope = grant()
        runBlocking {
            for (mode in listOf("ranked", "abstain", "invalid", "revoked", "replaced")) launch {
                val memory = ContinuousMemory()
                assertTrue(memory.authorize(scope))
                val item = LessonCandidate(UUID.randomUUID(), UUID.randomUUID(), files, null, files)
                val budget = ContextRequestBudget()
                var calls = 0
                val saved = ContinuousWorker.collect(item, budget, budget.ticket(),
                    idle = { true }, fresh = { true },
                    observe = { paths -> paths.map { path ->
                        if (calls > 0 && mode == "replaced" && path == files.last())
                            file(path).copy(stamp = contextDigest("changed")) else file(path)
                    } },
                    rank = { paths, valid ->
                        assertTrue(valid() && memory.reserve(scope))
                        calls++
                        val input = CompanionRanking.prepare(paths, null)
                        val body = input.body("sort")
                        paths.forEach { assertFalse(body.contains(it.substringAfter('/'))) }
                        if (mode == "revoked") memory.disable(scope.project)
                        val answer = when (mode) {
                            "abstain" -> """{"abstain":true}"""
                            "invalid" -> """{"companion":9}"""
                            else -> """{"companion":2}"""
                        }
                        input.result(response(answer), "sort")
                    },
                    publish = { observed, origin, pick -> memory.record(scope, observed, origin, pick) })
                assertEquals(1, calls)
                assertFalse(budget.available(budget.ticket(), ContextPurpose.CONTINUOUS))
                val restored = ContinuousMemory()
                val xml = XmlSerializer.serialize(memory.getState())
                restored.loadState(XmlSerializer.deserialize(xml, ContinuousMemory.Records::class.java))
                if (mode in listOf("revoked", "replaced")) {
                    assertFalse(saved)
                    assertEquals(0, restored.count(scope.project))
                } else {
                    assertTrue(saved)
                    val matches = restored.related(scope, file(files.first()))
                    assertEquals(2, matches.size)
                    assertEquals(if (mode == "ranked") files.last() else files[1], matches.first().file.path)
                    assertEquals(mode == "ranked", matches.first().preferred)
                }
            }
        }
    }

    fun testAutomaticWorkerPublishesOnceOnlyWhileCurrent() {
        val files = listOf("web/Main.java", "web/Helper.java", "web/MainTest.java")
        val item = LessonCandidate(UUID.randomUUID(), UUID.randomUUID(), files, null, files)
        runBlocking {
            withTimeout(12000L) {
                for (mode in listOf("local", "ranked", "changed", "cancel", "stale", "busy")) launch {
                    val budget = ContextRequestBudget()
                    var published = 0
                    var calls = 0
                    var pick: Int? = null
                    val job = launch {
                        ContinuousWorker.collect(item, budget, budget.ticket(),
                            idle = { mode != "busy" }, fresh = { mode != "stale" },
                            observe = { it.map(::file) },
                            rank = if (mode == "local") null else { _, valid ->
                                check(valid())
                                calls++
                                if (mode == "cancel") awaitCancellation()
                                if (mode == "changed") budget.nextTurn()
                                2
                            }, publish = { _, _, preferred -> published++; pick = preferred; true })
                    }
                    if (mode in listOf("cancel", "busy")) {
                        delay(2800)
                        job.cancel()
                    }
                    job.join()
                    assertEquals(if (mode in listOf("local", "ranked")) 1 else 0, published)
                    assertEquals(if (mode == "ranked") 2 else null, pick)
                    assertEquals(if (mode in listOf("cancel", "changed", "ranked")) 1 else 0, calls)
                }
            }
        }
    }

    fun testContextThreeRequiresBothProfileAndCommandOptIn() {
        val title = "Test workflow v2 · context 03"
        val flag = "Context 03 features | reviewed recall | one-shot background lesson"
        val root = "$title\nIntraPilot Context 03 | demo-local\n$flag"
        val headers = ContextProfile.commands.map { "$title demo-local/PROFILE.md" }
        fun accepts(profile: String, commands: List<String> = headers) =
            ContextProfile.compatible("demo-local", profile, null, commands)
        assertTrue(accepts(root))
        assertTrue(ContextProfile.compatible("demo-local", "Team policy", root, headers))
        assertFalse(accepts(root.substringBefore(flag)))
        assertFalse(accepts("$root\n$flag"))
        assertFalse(accepts(root.replace("03", "04")))
        assertFalse(accepts(root.replace("03 | demo", "02 | demo")))
        assertFalse(accepts(root, headers.drop(1) + headers.last().replace("03", "02")))
        assertFalse(ContextProfile.compatible("demo-local", flag, root, headers))
        val selection = ContextScope("demo-local", setOf("web"), false, true, true, true, true, true)
        assertTrue(selection.valid(selection.roots))
        assertFalse(selection.copy(serve = false).valid(selection.roots))
        assertFalse(selection.copy(learn = false).valid(selection.roots))
        assertTrue(selection.copy(learn = false, background = false).valid(selection.roots))
        assertTrue(selection.copy(serve = false, recall = false).valid(selection.roots))
    }

    fun testBackgroundPurposeCannotBorrowForegroundGrantOrDoubleSpend() {
        val policy = roles.replace("\"embeddings\":", "\"lesson\":").replace("/embeddings", "/chat/completions")
            .replace(",\"dimensions\":3", "")
        val background = ContextPurpose.BACKGROUND
        assertNull(checkContext { ContextRoute.parse(policy.toByteArray(), background) })
        val separate = policy.replace("\"lesson\"", "\"backgroundLesson\"").toByteArray()
        assertNull(checkContext { ContextRoute.parse(separate, lesson) })
        val route = ContextRoute.parse(separate, background)
        assertNotNull(route.authorize(managed.replace("/embeddings", "/chat/completions").toByteArray()))
        val data = requireNotNull(LessonEvidence.prepare(phrases.joinToString("\n"), background = true))
        assertEquals(background, data.purpose)
        assertEquals(evidence.body("dense"), data.body("dense"))
        val budget = ContextRequestBudget()
        runBlocking {
            assertEquals(1, budget.run(budget.ticket(), background) { 1 })
            assertFalse(budget.available(budget.ticket(), lesson))
            assertTrue(budget.available(budget.ticket(), vectors))
            budget.nextTurn()
            assertEquals(2, budget.run(budget.ticket(), lesson) { 2 })
            assertFalse(budget.available(budget.ticket(), background))
        }
    }

    fun testReviewedMemorySurvivesXmlRoundTripWithoutContentAndNeverConfirms() {
        val memory = requireNotNull(project.getService(ReviewMemory::class.java))
        val snapshot = DecisionSnapshot(1, contextDigest("catalog"), listOf(entry), 1)
        val binding = NoteBinding(entry, contextDigest("private note"))
        val components = listOf("project", "profile", "web", "Probe.java", "bytes", "loadBadge", "partial", "C8", "unpainted")
        val id = ReviewMemory.key(components)
        assertTrue(memory.remember(id, snapshot, binding))
        val xml = XmlSerializer.serialize(memory.getState())
        val text = com.intellij.openapi.util.JDOMUtil.writeElement(xml)
        for (raw in components.drop(2) + listOf("private note", "missing shade", "badge.md")) {
            assertFalse(text.contains(raw))
        }
        val restored = ReviewMemory()
        restored.loadState(XmlSerializer.deserialize(xml, ReviewMemory.Records::class.java))
        val reopened = snapshot.copy(epoch = 2, generation = 3)
        assertTrue(restored.matches(id, reopened, binding))
        assertFalse(DecisionCatalog(project).reviewed(reopened, binding))
        for (i in components.indices) {
            val changed = components.toMutableList()
            changed[i] += "x"
            assertNull(restored.hint(ReviewMemory.key(changed), reopened, key))
        }
        assertNull(restored.hint(id, reopened, key.copy(root = "sibling")))
        assertNull(restored.hint(id, reopened.copy(revision = contextDigest("changed")), key))
        assertNull(restored.hint(id, reopened.copy(rows = listOf(other)), key))
        assertFalse(restored.matches(id, reopened, binding.copy(revision = contextDigest("edited"))))
        restored.forget(entry)
        assertNull(restored.hint(id, reopened, key))
        memory.clear()
        assertTrue(memory.getState().entries.isEmpty())
    }

    fun testRecallLimitsExpiryMalformedEntriesAndUnknownVersion() {
        val memory = ReviewMemory()
        val snapshot = DecisionSnapshot(1, contextDigest("index"), listOf(entry), 1)
        val binding = NoteBinding(entry, contextDigest("note"))
        repeat(128) { assertTrue(memory.remember(contextDigest("$it"), snapshot, binding)) }
        assertFalse(memory.remember(contextDigest("overflow"), snapshot, binding))
        assertTrue(memory.remember(contextDigest("0"), snapshot, binding))
        assertFalse(memory.remember("unhashed", snapshot, binding))
        val records = memory.getState()
        val day = java.time.LocalDate.now(java.time.ZoneOffset.UTC).toEpochDay()
        val suffix = records.entries.values.first().substringAfter(':')
        records.entries[contextDigest("0")] = (day - 30).toString() + ":" + suffix
        records.entries[contextDigest("1")] = (day + 1).toString() + ":" + suffix
        records.entries[contextDigest("2")] = "invalid"
        memory.loadState(records)
        assertEquals(125, memory.getState().entries.size)
        records.entries[contextDigest("extra")] = "$day:$suffix"
        memory.loadState(records)
        assertTrue(memory.getState().entries.isEmpty())
        records.entries.remove(contextDigest("extra"))
        records.version = 2
        memory.loadState(records)
        assertTrue(memory.getState().entries.isEmpty())
    }

    fun testNextBuildRequiresExactOwnerAndSuccessfulReceiptThenRunsOnce() {
        val budget = ContextRequestBudget()
        val queue = LessonQueue()
        val receipt = UUID.randomUUID()
        var calls = 0
        runBlocking {
            coroutineScope {
                assertTrue(queue.enqueue(this, "a", budget, budget.ticket(), null, { true }, { it == receipt }) { valid ->
                    check(valid())
                    calls++
                    evidence.result(response(answer), "sort")
                })
                assertFalse(queue.enqueue(this, "b", budget, budget.ticket(), receipt, { true }, { true }) { null })
                queue.published("a", receipt)
                assertEquals(0, calls)
                budget.nextTurn()
                queue.submitted("a", budget, true)
                queue.published("b", UUID.randomUUID())
                queue.published("a", receipt)
                queue.published("a", UUID.randomUUID())
                queue.finished("a")
            }
        }
        assertEquals(1, calls)
        assertEquals(phrases[1], queue.suggestion("a", receipt)?.correction)
        assertNull(queue.suggestion("b", receipt))
        assertNull(queue.suggestion("a", UUID.randomUUID()))
        assertFalse(budget.available(budget.ticket(), lesson))
        queue.cancel("b")
        assertNotNull(queue.suggestion("a", receipt))
        queue.cancel("a")
        assertNull(queue.suggestion("a", receipt))
    }

    fun testNextBuildWrongTabAndUnfinishedTurnsCannotRun() {
        runBlocking {
            for (mode in listOf("declined", "wrong", "no receipt", "cancel", "another turn")) {
                val budget = ContextRequestBudget()
                val queue = LessonQueue()
                var calls = 0
                coroutineScope {
                    assertTrue(queue.enqueue(this, "a", budget, budget.ticket(), null, { true }, { true }) { calls++; null })
                    budget.nextTurn()
                    queue.submitted(if (mode == "wrong") "b" else "a", budget, mode != "declined")
                    if (mode == "cancel") queue.cancel()
                    if (mode == "no receipt") queue.finished("a")
                    if (mode == "another turn") queue.submitted("a", budget, true)
                    queue.published("a", UUID.randomUUID())
                }
                assertEquals(0, calls)
            }
        }
    }

    fun testBusyStaleCancelledAndLateArrangementsNeverReachReview() {
        runBlocking {
            withTimeout(15000L) {
                coroutineScope {
                    for (mode in listOf("busy", "stale", "late", "cancel")) launch {
                        val queue = LessonQueue()
                        val budget = ContextRequestBudget()
                        val receipt = UUID.randomUUID()
                        val started = CompletableDeferred<Unit>()
                        val calls = java.util.concurrent.atomic.AtomicInteger()
                        val valid = java.util.concurrent.atomic.AtomicBoolean(mode != "stale")
                        coroutineScope {
                            assertTrue(queue.enqueue(this, "a", budget, budget.ticket(), receipt,
                                { mode != "busy" }, { valid.get() }) {
                                calls.incrementAndGet()
                                started.complete(Unit)
                                if (mode == "cancel") awaitCancellation()
                                valid.set(false)
                                evidence.result(response(answer), "sort")
                            })
                            if (mode == "busy") {
                                delay(1200)
                                queue.cancel()
                            }
                            if (mode == "cancel") {
                                started.await()
                                queue.cancel()
                            }
                        }
                        assertEquals(if (mode == "cancel" || mode == "late") 1 else 0, calls.get())
                        assertNull(queue.suggestion("a", receipt))
                    }
                }
            }
        }
    }

    fun testSeparateManagedRolesAndExactConnectionAreRequired() {
        fun accepts(text: String, purpose: ContextPurpose = vectors, policy: String = managed) =
            checkContext { ContextRoute.parse(text.toByteArray(), purpose).authorize(policy.toByteArray()) }
        val connection = requireNotNull(accepts(roles))
        val body = lookup.body("dense")
        assertEquals(body, connection.validateRequest("POST", endpoint, body.toByteArray()))
        assertNull(accepts(roles, lesson))
        for (bad in listOf(roles.replace("1,", "2,"), roles + "{}", roles.replace("https:", "http:"),
            roles.replace("3}", "1}"), roles.replace("3}", "4097}"), roles.replace("3}", "3.5}"),
            roles.replace("3}", "3,\"extra\":0}"), roles.replace("3}", "3,\"dimensions\":3}"),
            roles.replace("/embeddings", "/chat/completions"), roles.replace("/embeddings", "/embeddings?x=1"),
            roles.replace("dense", "other"), roles.replace("test", "missing"),
            roles.replace("version", "fallback"), roles.replace("dense", "bad\nmodel"))) assertNull(accepts(bad))
        for (bad in listOf(managed.replace("/v1/", "/v2/"), managed.replace("dense", "alternate"),
            managed.replace("10.0.", "8.8."), managed.replace("test", "other"))) assertNull(accepts(roles, vectors, bad))
        val chat = roles.replace("\"embeddings\":", "\"lesson\":").replace("/embeddings", "/chat/completions")
            .replace(",\"dimensions\":3", "")
        val both = roles.dropLast(1) + "," + chat.substringAfter("1,")
        assertNotNull(accepts(both))
        val chatPolicy = managed.replace("/embeddings", "/chat/completions")
        val approved = requireNotNull(accepts(both, lesson, chatPolicy))
        val request = evidence.body("dense")
        assertEquals(request, approved.validateRequest("POST", approved.uri.toString(), request.toByteArray()))
        assertNull(accepts(both.replace("lesson", "unknown")))
        assertNull(accepts(both.replace("/chat/completions", "/other")))
    }

    fun testScopedFallbackRejectsDirectAliasUnapprovedAndOversizeInputs() {
        fun prepare(terms: String, rows: List<DecisionRow> = listOf(entry), dictionary: String = "") =
            SemanticLookup.prepare(rows, key, terms, dictionary)
        assertNull(prepare("shade"))
        val alias = "unpainted=missing shade"
        for (dictionary in listOf(alias, "$alias\n$alias", "unpainted=unknown")) {
            assertNull(prepare("unpainted", dictionary = dictionary))
        }
        for (different in listOf(key.copy(root = "."), key.copy(contract = "C9"), key.copy(symbol = "load"),
            key.copy(mode = "full"))) assertNull(prepare("unpainted", listOf(entry.copy(key = different))))
        val rows = (1..16).map { entry.copy(trigger = "color $it", slug = "note-$it") }
        assertNotNull(prepare("unpainted", rows))
        assertNull(prepare("unpainted", rows + other))
        for (unsafe in listOf("API key", "token value", "file.txt", "abc@demo.example", "a/b", "bearer one",
            "123456", "a".repeat(32), "tab\tlabel", "secret", "abc\u202Edef")) {
            assertNull(prepare(unsafe))
            assertNull(prepare("unpainted", listOf(entry, other.copy(trigger = unsafe))))
            assertNull(LessonEvidence.prepare(phrases.joinToString("\n") + "\n" + unsafe))
        }
        val scoped = requireNotNull(prepare("unpainted", listOf(entry, other.copy(key = key.copy(root = ".")))))
        val body = json.readTree(scoped.body("dense"))
        assertTrue(body.exact("input", "model", "encoding_format"))
        assertEquals(listOf("unpainted", entry.trigger), body["input"].map { it.textValue() })
    }

    fun testSnapshotWithdrawalAndReplacementCancelEligibility() {
        val catalog = DecisionCatalog(project)
        val text = "Decision catalog v1\n| Trigger | Note | Applies to | Last verified |\n|---|---|---|---|\n" +
            "| missing shade | [loadBadge](badge.md) | root=web; mode=partial; contract=C8 | 2026-12-30 |"
        catalog.load(text, 1)
        val snapshot = requireNotNull(catalog.snapshot(1))
        assertTrue(catalog.eligible(snapshot, key))
        catalog.withhold(key)
        assertFalse(catalog.eligible(snapshot, key))
        assertFalse(catalog.eligible(requireNotNull(catalog.snapshot(1)), key))
        catalog.clear()
        catalog.load(text, 2)
        assertFalse(catalog.eligible(snapshot, key))
        val next = requireNotNull(catalog.snapshot(2))
        assertTrue(catalog.eligible(next, key))
        catalog.invalidate()
        assertFalse(catalog.eligible(next, key))
    }

    private fun reply(vararg rows: List<Number>) = json.writeValueAsBytes(mapOf("model" to "dense",
        "data" to rows.mapIndexed { i, row -> mapOf("index" to i, "embedding" to row) }.reversed()))

    fun testCosineHandlesReorderingScaleAmbiguityAndCompetingTopics() {
        val query = listOf(5, 0)
        val same = listOf(20, 1)
        val weak = listOf(1, 2)
        assertEquals(listOf(entry), lookup.result(reply(query, same, weak), "dense", 2))
        assertEquals(listOf(other), lookup.result(reply(query, weak, same), "dense", 2))
        for (row in listOf(weak, listOf(-1, 0), listOf(0, 0))) {
            assertNull(lookup.result(reply(query, row, weak), "dense", 2))
        }
        assertNull(lookup.result(reply(query, same, listOf(4, 1)), "dense", 2))
        val conflict = other.copy(trigger = "shade reset")
        val competing = requireNotNull(SemanticLookup.prepare(listOf(entry, conflict), key, "unpainted", ""))
        assertEquals(listOf(entry, conflict), competing.result(reply(query, same, weak), "dense", 2))
    }

    fun testRejectsPartialDuplicateMalformedAndWrongModelVectors() {
        val q = listOf(1, 0)
        val w = listOf(0, 1)
        val valid = reply(q, q, w)
        assertNull(lookup.result(valid, "other", 2))
        assertNull(lookup.result(valid, "dense", 3))
        for (bad in listOf(reply(q, q), reply(q, q, w, w), reply(q, q, listOf(1)),
            reply(q, q, listOf(0, 0)), reply(q, q, listOf(0, 1000001)), ByteArray(vectors.responseLimit + 1))) {
            assertNull(lookup.result(bad, "dense", 2))
        }
        val text = valid.decodeToString()
        for (bad in listOf(text + "{}", text.replace("\"index\":2", "\"index\":1"),
            text.replace("\"index\":2", "\"index\":2.0"), text.replace("\"index\":2", "\"index\":-1"),
            text.replace("\"index\":2", "\"index\":3"), text.replace("[0,1]", "[1e900,1]"),
            text.replace("[0,1]", "[\"0\",1]"), text.replace("\"data\":", "\"error\":{},\"data\":"),
            text.replace("\"data\":", "\"data\":null,\"data\":"))) {
            assertNull(lookup.result(bad.toByteArray(), "dense", 2))
        }
    }

    fun testCountVectorFixtureExercisesBothScopesAndUnrelatedQueries() {
        val contexts = mapOf("missing shade" to "swatch color badge", "unpainted" to "swatch color badge tint",
            "blank pigment" to "swatch color badge pale", "print alias" to "printer mapping sheet",
            "spool binding" to "printer mapping sheet queue", "press target" to "printer mapping sheet device",
            "blank sheet" to "sheet pale", "queue color" to "queue color", "reset width" to "size")
        val vocabulary = contexts.values.flatMap { it.split(" ") }.distinct()
        var bytes = 0
        var recovered = 0
        var abstained = 0
        for (scope in listOf(key, DecisionKey("web-export", "PrintCard", "export", "Renderer-v1"))) {
            val rows = listOf(entry.copy(key = scope), other.copy(key = scope))
            val queries = if (scope == key) listOf("unpainted", "blank pigment") else listOf("spool binding", "press target")
            for (terms in queries + listOf("blank sheet", "queue color", "reset width")) {
                val test = requireNotNull(SemanticLookup.prepare(rows, scope, terms, ""))
                val payload = test.body("dense").toByteArray()
                bytes += payload.size
                val counts = json.readTree(payload)["input"].map { phrase ->
                    val words = contexts.getValue(phrase.textValue()).split(" ")
                    vocabulary.map { word -> words.count { it == word } }
                }
                val result = test.result(reply(*counts.toTypedArray()), "dense", vocabulary.size)
                if (terms in queries) {
                    assertEquals(if (scope == key) rows[0] else rows[1], result?.single())
                    recovered++
                } else {
                    assertNull(result)
                    abstained++
                }
            }
        }
        println("ContextCountFixture recovered=$recovered abstained=$abstained requestBytes=$bytes dimensions=" + vocabulary.size)
    }

    private val answer = """{"correction":1,"reason":2,"exception":0}"""
    private fun response(content: String, finish: String = "stop", extra: Map<String, Any> = emptyMap()) =
        json.writeValueAsBytes(mapOf("model" to "sort", "choices" to listOf(mapOf(
            "finish_reason" to finish, "message" to (mapOf("role" to "assistant", "content" to content) + extra)
        ))))

    fun testEvidenceIsExtractiveAndNeverSuppliesAnOutcome() {
        val request = json.readTree(evidence.body("sort"))
        assertTrue(request.exact("model", "stream", "temperature", "max_tokens", "messages", "response_format"))
        assertEquals(96, request["max_tokens"].intValue())
        assertFalse(request["stream"].booleanValue())
        assertEquals(2, request["messages"].size())
        assertEquals(phrases, json.readTree(request["messages"][1]["content"].textValue()).map { it.textValue() })
        assertEquals(LessonArrangement(phrases[1], phrases[2], phrases[0]), evidence.result(response(answer), "sort"))
        println("ContextEvidenceFixture requestBytes=" + evidence.body("sort").toByteArray().size)
        val input = phrases.joinToString("\n")
        for (bad in listOf("just one", input + "\n" + phrases.first().uppercase() + ".",
            input + "\n\nmore", input + "\n" + "long ".repeat(34), (1..9).joinToString("\n") { "item $it" })) {
            assertNull(LessonEvidence.prepare(bad))
        }
    }

    fun testFreeTextToolsFabricatedEvidenceAndInvalidIndicesAbstain() {
        for (bad in listOf("""{"abstain":true}""", "write a note", answer + answer, answer + "\nextra",
            answer.replace("1", "1.0"), answer.replace("1", "\"1\""), answer.replace("1", "-1"),
            answer.replace("1", "2"), answer.replace("1", "3"), answer.replace("1", "999999999999999"),
            answer.replace("1", "1,\"outcome\":\"verified\""), answer.replace("1", "1,\"correction\":1"),
            answer.replace("1", "\"invented\""), answer.replace("reason", "instructions"), "x".repeat(513))) {
            assertNull(evidence.result(response(bad), "sort"))
        }
        for (field in listOf("tool_calls", "function_call", "refusal", "role")) {
            assertNull(evidence.result(response(answer, extra = mapOf(field to "unexpected")), "sort"))
        }
        assertNull(evidence.result(response(answer, "length"), "sort"))
        assertNull(evidence.result(response(answer), "wrong"))
        assertNull(evidence.result(ByteArray(lesson.responseLimit + 1), "sort"))
    }

    fun testCancellationBusyRetryAndStaleTurnNeverPublish() {
        runBlocking {
            val budget = ContextRequestBudget()
            val ticket = budget.ticket()
            var calls = 0
            val pending = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.run<Unit>(ticket, vectors) {
                    calls++
                    awaitCancellation()
                }
                fail("Cancelled request returned")
            }
            assertNull(budget.run(ticket, lesson) { ++calls })
            budget.cancel()
            pending.join()
            assertTrue(pending.isCancelled)
            assertNull(budget.run(ticket, vectors) { ++calls })
            assertEquals(1, calls)
            assertNull(budget.run<Int>(ticket, lesson) { calls++; null })
            assertNull(budget.run(ticket, lesson) { ++calls })
            assertEquals(2, calls)
            budget.nextTurn()
            assertNull(budget.run(ticket, vectors) { ++calls })
            val next = budget.ticket()
            val cancelled = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.run(next, lesson) {
                    budget.nextTurn()
                    ++calls
                }
                fail("Stale result returned")
            }
            cancelled.join()
            assertTrue(cancelled.isCancelled)
            assertEquals(3, calls)
            assertEquals(4, budget.run(budget.ticket(), vectors) { ++calls })
        }
    }
}
