package ee.carlrobert.codegpt.integrations

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.net.URI
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ConfluenceResearchTest {
    private val mapper = IntegrationPolicy.mapper
    private val options = WikiOptions(enabled = true, tree = true, links = true, index = true)
    private val grant = ApprovedIntegration(IntegrationProvider.CONFLUENCE, URI("https://docs.invalid/wiki"),
        "DOC", emptyList(), "binding", setOf("1","2","3","4","5"), "policy", research = WikiFeature.entries.toSet())
    private val index = WikiIndex()
    private val requests = mutableListOf<URI>()
    private val changed = mutableMapOf<String,String>()
    private fun node(id: String, space: String = "DOC") = mapOf("type" to "page", "id" to id,
        "space" to mapOf("key" to space), "title" to "Page $id", "version" to mapOf("number" to 1))
    private fun page(id: String): Map<String, Any> {
        val html = changed[id] ?: when (id) {
            "1" -> """<p>Policy 417</p><a href="/wiki/pages/viewpage.action?pageId=3">reference</a>
                <a href="https://evil.invalid/wiki/pages/viewpage.action?pageId=5">outside</a>
                <ri:page ri:space-key="OTHER" ri:content-title="private" />"""
            "2" -> """<a href="/wiki/pages/viewpage.action?pageId=1">cycle</a><p>Refund rollback</p>"""
            "3" -> "<p>Receipt rule</p>"
            else -> "<p>Nested result</p>"
        }
        return node(id) + mapOf("body" to mapOf("storage" to mapOf("value" to html)))
    }
    private fun result(vararg ids: String, more: Boolean = false) = mapOf("results" to ids.map { node(it) },
        "size" to ids.size, "_links" to if (more) mapOf("next" to "https://evil.invalid") else emptyMap<String,String>())

    @Test fun displayLinksRespectSearchSpaceAndIgnoreFragments() = runBlocking {
        val base = grant.base.toString()
        val connection = IntegrationConnection(true,base,"DOC",searchSpace = true)
        val link = "$base/display/DOC/Page+2"
        fun linksFor(c: IntegrationConnection) = IntegrationReader.links(
            "$link#criteria $base/display/OTHER/Page+2 https://other.invalid/wiki/display/DOC/Page+2",
            mapOf(grant.provider to c))
        assertEquals(link,linksFor(connection).single().url)
        assertTrue(linksFor(connection.copy(searchSpace = false)).isEmpty())
        val title = requireNotNull(IntegrationReader.wikiTitle(grant.base,grant.scope,link))
        assertEquals("Page 2",title)
        val report = WikiExplorer(grant,options,index,::load).explore(titles = listOf(title))
        assertTrue(requests.first().query.contains("title ="))
        assertTrue(report.pages.any { it.id == "2" })
        assertTrue(report.pages.none { it.id == "9" })
    }

    private suspend fun load(req: IntegrationGet): ByteArray {
        val url = req.uri
        requests.add(url)
        assertEquals("docs.invalid", url.host)
        val path = url.path.substringAfter("/rest/api/content/")
        val json: Any = when (path) {
            "search" -> result("2","9")
            "1/child/page" -> if ("start=0" in url.query) result("2", more = true) else result("4","9")
            "4/child/page" -> result("2")
            "2/child/page","3/child/page" -> result()
            "1","2","3","4" -> page(path)
            else -> error("Unexpected route: $path")
        }
        return mapper.writeValueAsBytes(json)
    }

    @Test fun cyclesPagingAndPermissionBoundaries() = runBlocking {
        val report = WikiExplorer(grant, options, index, ::load).explore(listOf("1"))
        assertEquals(setOf("1","2","3","4"), report.pages.map { it.id }.toSet())
        assertEquals(1, requests.count { it.path.endsWith("/1") })
        assertTrue(report.partial)
        assertTrue(report.render().contains("pageId=2"))
        assertFalse(report.render().contains("evil.invalid"))
        assertEquals(listOf("2"), index.lookup("refund rollback"))
        assertFalse(mapper.writeValueAsString(index).contains("Refund"))
    }

    @Test fun multiStepSearchRechecksLocalHitsAndNeverUsesStaleText() = runBlocking {
        val engine = WikiExplorer(grant, options.copy(tree=false,links=false), index, ::load)
        val report = engine.explore(query = "refund rollback policy")
        assertTrue(requests.count { it.path.endsWith("/search") } >= 2)
        assertTrue(report.render().contains("Refund rollback"))
        changed["2"] = "<p>Replacement</p>"
        val updated = WikiExplorer(grant, options.copy(tree=false,links=false), index, ::load).explore(query = "refund rollback")
        assertTrue(updated.render().contains("Replacement"))
        assertFalse(updated.render().contains("Refund rollback"))
        assertTrue(index.lookup("refund rollback").isEmpty())
    }

    @Test fun deniedOptionsAndUnapprovedSeedsDoNotIssueRequests() {
        assertThrows(IllegalArgumentException::class.java) {
            WikiExplorer(grant.copy(research = emptySet()), options, index, ::load)
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { WikiExplorer(grant, options, index, ::load).explore(listOf("99")) }
        }
        assertTrue(requests.isEmpty())
    }

    private fun zip(vararg parts: Pair<String,String>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { out ->
            for ((path, text) in parts) {
                out.putNextEntry(ZipEntry(path))
                out.write(text.toByteArray())
                out.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    @Test fun boundedOfficeExtraction() {
        val doc = "<w:p xmlns:w=\"urn:word\"><w:r><w:t>Confirm amount</w:t></w:r></w:p>"
        assertTrue(WikiFiles.text("a.docx",zip("word/document.xml" to doc)).contains("Confirm amount"))
        val strings = "<sst><si><t>Limit</t></si></sst>"
        val sheet = """<sheetData><row><c t="s"><v>0</v></c><c><v>417</v></c></row></sheetData>"""
        val value = WikiFiles.text("a.xlsx",zip("xl/sharedStrings.xml" to strings,"xl/worksheets/sheet1.xml" to sheet))
        assertTrue("Limit" in value && "417" in value)
        for (bad in listOf(zip("../word/document.xml" to doc),zip("word/document.xml" to "x".repeat(9000000)),
            zip("word/document.xml" to """<!DOCTYPE x [<!ENTITY y SYSTEM "file:///private">]><x>&y;</x>"""))) {
            assertTrue(runCatching { WikiFiles.text("bad.docx",bad) }.isFailure)
        }
    }

    @Test fun changedOrIncompleteSpecificationsPreventAutomaticDecisions() {
        val source = WikiPage("1",2,"Rules","https://docs.invalid/wiki/pages/viewpage.action?pageId=1",
            "Acceptance criteria\n- Reject empty amount")
        val report = WikiReport(listOf(source),emptySet(),"")
        val notes = linkedSetOf<String>()
        val spec = reviewSpec("Jira requirement",report,notes)
        assertTrue(notes.isEmpty())
        assertTrue(spec.contains("Reject empty amount"))
        assertTrue(reviewRequirements("",spec).contains("Reject empty amount"))
        for (bad in listOf(report.copy(warnings=setOf("incomplete")),report.copy(pages=emptyList()),
            report.copy(pages=listOf(source.copy(text="a".repeat(4000)))))) {
            notes.clear()
            reviewSpec("Jira requirement",bad,notes)
            assertTrue(notes.isNotEmpty())
        }
        assertNotEquals(report.signature(),report.copy(pages=listOf(source.copy(version=3))).signature())
        assertNotEquals(report.signature(),report.copy(pages=listOf(source.copy(text="new",origin="changed"))).signature())
    }

    @Test fun indexIsIsolatedAndForgettingFencesInFlightWrites() {
        val store = WikiLibrary()
        store.save("A",options)
        val rev = store.revision("A")
        index.remember("1",3,"Only synthetic invoice policy")
        store.remember("A",options,rev,index)
        val restored = WikiLibrary()
        restored.loadState(store.state)
        assertEquals(listOf("1"),restored.index("A",options).lookup("invoice"))
        assertTrue(restored.index("B",options).entries.isEmpty())
        assertTrue(restored.index("A",options.copy(binding="other")).entries.isEmpty())
        store.clear("A")
        assertThrows(IllegalStateException::class.java) { store.remember("A",options,rev,index) }
        assertTrue(store.index("A",options).entries.isEmpty())
    }

    @Test fun pdfAndImageProcessingUsesLocalBytes() {
        val bytes = ByteArrayOutputStream()
        org.apache.pdfbox.pdmodel.PDDocument().use { doc ->
            val page = org.apache.pdfbox.pdmodel.PDPage()
            doc.addPage(page)
            org.apache.pdfbox.pdmodel.PDPageContentStream(doc,page).use { stream ->
                stream.beginText()
                stream.setFont(org.apache.pdfbox.pdmodel.font.PDType1Font(
                    org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA),12f)
                stream.showText("Example 417")
                stream.endText()
            }
            doc.save(bytes)
        }
        assertTrue(WikiFiles.text("test.pdf",bytes.toByteArray()).contains("Example 417"))
        assertThrows(IllegalArgumentException::class.java) { WikiFiles.picture(bytes.toByteArray()) }
        bytes.reset()
        val image = java.awt.image.BufferedImage(30,20,java.awt.image.BufferedImage.TYPE_INT_RGB)
        javax.imageio.ImageIO.write(image,"jpeg",bytes)
        val normalized = WikiFiles.picture(bytes.toByteArray())
        assertEquals("PNG",normalized.copyOfRange(1,4).decodeToString())
    }

    @Test fun fileTargetsAreConstructedFromParentAndVersionNotRemoteUrls() = runBlocking {
        val data = zip("word/document.xml" to "<p><t>Expected amount</t></p>")
        val enabled = options.copy(tree=false,links=false,files=true)
        val file = mapOf("type" to "attachment","title" to "Review notes.docx","container" to mapOf("id" to "2"),
            "version" to mapOf("number" to 3),"_links" to mapOf("download" to "https://evil.invalid"))
        val downloaded = mutableListOf<String>()
        val engine = WikiExplorer(grant,enabled,index,{ req ->
            when {
                req.uri.path.endsWith("/attachment") -> mapper.writeValueAsBytes(mapOf("results" to listOf(
                    file, file + ("title" to "../other.docx"),file + ("container" to mapOf("id" to "1")))))
                req.uri.path.contains("/download/") -> {
                    downloaded.add(req.uri.toASCIIString())
                    data
                }
                else -> load(req)
            }
        })
        val report = engine.explore(listOf("2"))
        assertTrue("Expected amount" in report.render())
        assertEquals(listOf("https://docs.invalid/wiki/download/attachments/2/Review%20notes.docx?version=3"),downloaded)
        assertTrue(report.partial)
    }

    @Test fun managedScopeAndFeatureGrantsFailClosed() {
        val policy = """{"version":1,"integrations":[{"provider":"CONFLUENCE","baseUrl":"https://docs.invalid/wiki",
            "scope":"DOC","addresses":["10.20.30.40"],"credentialVersion":"synthetic-review-grant",
            "pageIds":["1","2"],"research":["RESEARCH","TREE","LINKS","INDEX"]}]}"""
        val connection = IntegrationConnection(true,"https://docs.invalid/wiki","DOC")
        fun parse(input: String) = IntegrationPolicy.parse(input.toByteArray(),grant.provider,connection)
        val approved = parse(policy)
        options.verify(approved)
        assertThrows(Exception::class.java) { options.copy(files=true).verify(approved) }
        assertThrows(Exception::class.java) { parse(policy.replace("TREE","INVALID")) }
        assertThrows(Exception::class.java) { parse(policy.replace("TREE","LINKS")) }
        assertThrows(Exception::class.java) { parse(policy.replace("CONFLUENCE","BITBUCKET")) }
        assertThrows(Exception::class.java) { options.verify(approved.copy(local=true)) }
    }

    @Test fun storageBulletsReachTheReviewAndIncompleteEvidenceIsFlagged() {
        val text = IntegrationReader.pageText("<h2>Acceptance criteria</h2><ul><li><p>Reject empty amount</p></li></ul>")
        val report = WikiReport(listOf(WikiPage("1",1,"Rules","https://docs.invalid/wiki/pages/viewpage.action?pageId=1",text)),
            emptySet(),"")
        assertEquals(listOf("Reject empty amount"),reviewRequirements("",reviewSpec("",report,linkedSetOf())))
    }

    @Test fun backgroundRefreshPreservesAttachmentTermsOnlyForSamePageContent() = runBlocking {
        val o = options.copy(tree=false,links=false)
        val page = WikiExplorer(grant,o,index,::load).explore(listOf("2")).pages.single()
        index.remember("2",1,page.text + " appendix")
        index.entries.getValue("2").digest = page.pageDigest
        WikiExplorer(grant,o,index,::load,refresh=true).explore(listOf("2"))
        assertEquals(listOf("2"),index.lookup("appendix"))
        changed["2"] = "<p>A different source</p>"
        WikiExplorer(grant,o,index,::load,refresh=true).explore(listOf("2"))
        assertTrue(index.lookup("appendix").isEmpty())
    }

    @Test fun revalidationUsesImageBytesWithoutGeneratingAnotherDescription() = runBlocking {
        val buffer = ByteArrayOutputStream()
        val image = java.awt.image.BufferedImage(30,20,java.awt.image.BufferedImage.TYPE_INT_RGB)
        javax.imageio.ImageIO.write(image,"png",buffer)
        var calls = 0
        suspend fun scan(check: Boolean) = WikiExplorer(grant,options.copy(tree=false,links=false,files=true,vision=true),
            index,{ req ->
                when {
                    req.uri.path.endsWith("/attachment") ->
                        """{"results":[{"type":"attachment","title":"Diagram.png","container":{"id":2},"version":{"number":3}}]}""".toByteArray()
                    req.uri.path.contains("/download/") -> buffer.toByteArray()
                    else -> load(req)
                }
            },{ _, _ -> calls++; "Diagram evidence $calls" },revalidate=check).explore(listOf("2"))
        val original = scan(false)
        assertTrue("Diagram evidence" in original.render())
        assertEquals(original.signature(),scan(true).signature())
        image.setRGB(1,1,0xffffff)
        buffer.reset()
        javax.imageio.ImageIO.write(image,"png",buffer)
        assertNotEquals(original.signature(),scan(true).signature())
        assertEquals(1,calls)
    }
}
