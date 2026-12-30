package ee.carlrobert.codegpt.agent.tools

import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.*
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.PsiShortNamesCache
import com.intellij.psi.search.searches.MethodReferencesSearch
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.Processor
import ee.carlrobert.codegpt.agent.tools.IntelliJSearchTool.Args
import ee.carlrobert.codegpt.agent.tools.IntelliJSearchTool.Limit
import ee.carlrobert.codegpt.agent.tools.IntelliJSearchTool.SearchMatch

internal class ImpactProblem(val reason: String) : IllegalArgumentException(reason)

internal fun javaImpact(project: Project, args: Args, scope: GlobalSearchScope, limit: Int,
                        check: () -> Unit, limits: MutableSet<Limit>): Pair<List<SearchMatch>, String> {
    val access = SearchScopeAccess(project, args, scope)
    val index = ProjectFileIndex.getInstance(project)
    val documents = PsiDocumentManager.getInstance(project)
    val query = args.pattern.trim()
    val owner = query.substringBefore('#', "")
    val method = query.substringAfter('#').substringBefore(':')
    val line = query.substringAfter(':', "").toIntOrNull()
    if (method.isBlank() || '#' in method || '#' in query && owner.isBlank() ||
        ':' in query && (line == null || line < 1)) {
        throw ImpactProblem("Use package.Class#method or package.Class#method:declarationLine.")
    }
    fun qualified(m: PsiMethod) = "${m.containingClass?.qualifiedName ?: "<local>"}#${m.name}".take(160)
    fun eligible(file: VirtualFile) = access.accepts(file) && file.length <= ProjectFileAccess.MAX_BYTES
    val candidates = if (owner.isNotEmpty()) {
        JavaPsiFacade.getInstance(project).findClasses(owner, scope).asSequence()
            .filter { it.qualifiedName == owner }
            .flatMap { it.findMethodsByName(method, false).asSequence() }
    } else {
        PsiShortNamesCache.getInstance(project).getMethodsByName(method, scope).asSequence()
    }
    val roots = candidates.filter { m ->
        check()
        val file = m.containingFile
        val vf = file?.virtualFile ?: return@filter false
        if (owner.isNotEmpty() && m.containingClass?.qualifiedName != owner || !eligible(vf)) return@filter false
        val doc = documents.getDocument(file) ?: return@filter false
        documents.isCommitted(doc) && (line == null || doc.getLineNumber(m.textOffset) + 1 == line)
    }.take(2).toList()
    if (roots.size > 1) throw ImpactProblem("Ambiguous method. Specify package.Class#method:declarationLine or narrow the path.")
    val root = roots.singleOrNull() ?: throw ImpactProblem("No unique indexed Java declaration here. Check class, line and scope.")
    val seen = mutableSetOf(root)
    val queue = ArrayDeque<Pair<PsiMethod, Int>>()
    queue.add(root to 1)
    val results = linkedMapOf<Pair<String, Int>, SearchMatch>()
    var visited = 0
    var expanded = 0
    while (queue.isNotEmpty() && expanded < 16 && results.size < limit && visited < 256) {
        check()
        val (target, depth) = queue.removeFirst()
        expanded++
        MethodReferencesSearch.search(target, scope, true).forEach(Processor<PsiReference> { reference ->
            check()
            if (++visited > 256) return@Processor false
            val element = reference.element
            val file = element.containingFile ?: return@Processor true
            val vf = file.virtualFile ?: return@Processor true
            if (!eligible(vf) || !reference.isReferenceTo(target)) return@Processor true
            val doc = documents.getDocument(file)
            if (doc == null || !documents.isCommitted(doc)) {
                limits += Limit.DOCUMENT
                return@Processor true
            }
            val offset = element.textRange.startOffset + reference.rangeInElement.startOffset
            if (offset !in 0..doc.textLength) return@Processor true
            val row = doc.getLineNumber(offset)
            val caller = PsiTreeUtil.getParentOfType(element, PsiMethod::class.java)
            val label = caller?.let(::qualified) ?: "Reference"
            val kind = if (index.isInTestSourceContent(vf)) "test" else "source"
            results[vf.path to offset] = SearchMatch(vf.path, row + 1, offset - doc.getLineStartOffset(row),
                "$label -> ${qualified(target)}", "Resolved reference, hop $depth, $kind")
            if (caller != null && seen.add(caller)) {
                if (depth < 3) queue.add(caller to depth + 1) else limits += Limit.DEPTH
            }
            results.size < limit && visited < 256
        })
    }
    if (queue.isNotEmpty() || visited >= 256) limits += Limit.TRAVERSAL
    val note = "Resolved references up to 3 hops in scope. Runtime and inferred dispatch excluded." +
        if (queue.isNotEmpty() || results.size >= limit || visited >= 256) " Partial: traversal limit reached." else ""
    return results.values.toList() to note
}

