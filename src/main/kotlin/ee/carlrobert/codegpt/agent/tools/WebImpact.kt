package ee.carlrobert.codegpt.agent.tools

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.*
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.Processor
import ee.carlrobert.codegpt.agent.tools.IntelliJSearchTool.Args
import ee.carlrobert.codegpt.agent.tools.IntelliJSearchTool.Limit
import ee.carlrobert.codegpt.agent.tools.IntelliJSearchTool.SearchMatch

private val scriptSrc = Regex("""(?i)<script\b[^>]{0,512}?\s+src\s*=\s*["'](/?[a-z0-9_./-]{1,180}\.js)(?:\?[^'"<>]{0,120})?["']""")
private val requestPath = Regex("""(?:\bfetch\s*\(|\baxios\.(?:get|post|put|delete)\s*\(|\burl\s*:)\s*["'](/[A-Za-z0-9_.-][A-Za-z0-9_./-]{0,160})(?:\?[^'"<>]{0,128})?["']""")
private val mappings = setOf("RequestMapping", "GetMapping", "PostMapping", "PutMapping", "DeleteMapping", "PatchMapping")

private fun mapping(owner: PsiModifierListOwner, optional: Boolean): String? {
    val annotations = owner.modifierList?.annotations.orEmpty().filter { it.nameReferenceElement?.referenceName in mappings }
    if (annotations.isEmpty()) return if (optional) "" else null
    val annotation = annotations.singleOrNull() ?: return null
    val attr = annotation.findDeclaredAttributeValue("path") ?: annotation.findDeclaredAttributeValue("value") ?: return ""
    val value = if (attr is PsiArrayInitializerMemberValue) attr.initializers.singleOrNull() else attr
    return ((value as? PsiLiteralExpression)?.value as? String)?.trim('/')
}

internal fun webImpact(project: Project, args: Args, target: VirtualFile?, scope: GlobalSearchScope, limit: Int,
                       check: () -> Unit, limits: MutableSet<Limit>): Pair<List<SearchMatch>, String> {
    val root = requireNotNull(project.basePath).trimEnd('/') + "/"
    val access = SearchScopeAccess(project, args, scope)
    val docs = FileDocumentManager.getInstance()
    val manager = PsiDocumentManager.getInstance(project)
    val out = linkedSetOf<SearchMatch>()
    limits += Limit.UNSUPPORTED
    var partial = false
    fun eligible(file: VirtualFile): Boolean {
        check()
        if (!access.accepts(file) || file.fileType.isBinary || file.length > ProjectFileAccess.MAX_BYTES) return false
        val doc = docs.getCachedDocument(file) ?: return true
        if (doc.textLength <= ProjectFileAccess.MAX_BYTES && manager.isCommitted(doc)) return true
        limits += Limit.DOCUMENT
        return false
    }
    fun local(path: String): VirtualFile? {
        if (!path.startsWith(root) || path.removePrefix(root).split('/').any { it in setOf("", ".", "..") }) return null
        var found: VirtualFile? = null
        FilenameIndex.processFilesByName(path.substringAfterLast('/'), true, scope, Processor<VirtualFile> {
            check()
            if (it.path == path && eligible(it)) found = it
            found == null
        })
        return found
    }
    val entry = args.pattern.removePrefix("web:").replace('\\', '/')
    val source = local(root + entry)?.takeIf { it.extension in setOf("jsp", "js") }
        ?: throw ImpactProblem("Use web:relative/page.jsp or web:relative/app.js within the search scope.")
    fun literals(file: VirtualFile, regex: Regex, found: (String, Int) -> Unit) {
        check()
        val doc = docs.getDocument(file)
        if (doc == null || !manager.isCommitted(doc)) { limits += Limit.DOCUMENT; partial = true; return }
        val stop = minOf(doc.textLength, 65536)
        if (doc.textLength > stop) partial = true
        for ((index, hit) in regex.findAll(IntelliJSearchTool.GuardedLine(doc.charsSequence.subSequence(0, stop).toString(), check, 1_000_000)).withIndex()) {
            check()
            if (index == 12) { partial = true; break }
            val value = hit.groupValues[1]
            if (value.split('/').none { it == ".." || it == "." }) found(value, doc.getLineNumber(hit.range.first) + 1)
        }
    }
    val scripts = linkedSetOf(source)
    if (source.extension == "jsp") literals(source, scriptSrc) { path, line ->
        val base = when {
            !path.startsWith('/') -> source.path.substringBeforeLast('/') + "/"
            "/webapp/" in source.path -> source.path.substringBeforeLast("/webapp/") + "/webapp"
            else -> root.dropLast(1)
        }
        val js = local(base + path)
        if (js == null || scripts.size >= 5) partial = true else {
            scripts += js
            out += SearchMatch(source.path, line, null, "Script -> ${js.path.removePrefix(root)}", "Inferred literal src")
        }
    }
    if (out.size >= limit) return out.take(limit) to "Partial inferred links. Increase limit to follow requests."
    val routes = linkedMapOf<String, Pair<VirtualFile, Int>>()
    for (file in scripts) literals(file, requestPath) { path, line ->
        if (routes.size < 12) routes.putIfAbsent(path.trimEnd('/'), file to line) else partial = true
    }
    val candidates = java.util.concurrent.ConcurrentHashMap.newKeySet<VirtualFile>()
    val words = routes.keys.mapNotNull { Regex("[a-zA-Z0-9_]+").findAll(it).lastOrNull()?.value }.distinct()
    for (word in words.take(8)) {
        check()
        PsiSearchHelper.getInstance(project).processAllFilesWithWordInLiterals(word, scope, Processor<PsiFile> {
            check()
            it.virtualFile?.takeIf { vf -> vf.extension == "java" }?.let(candidates::add)
            candidates.size < 64
        })
        if (candidates.size >= 64) { partial = true; break }
    }
    val seen = mutableSetOf<PsiMethod>()
    var visits = 0
    var resolutions = 0
    fun emit(method: PsiMethod, via: String, depth: Int) {
        check()
        if (!seen.add(method)) return
        if (out.size >= limit) { partial = true; return }
        val file = method.containingFile?.virtualFile ?: return
        if (file.extension != "java" || !eligible(file)) return
        val doc = manager.getDocument(method.containingFile) ?: return
        if (!manager.isCommitted(doc)) return
        val params = method.parameterList.parameters.take(8).joinToString(",") { it.typeElement?.text?.take(32) ?: "?" }
        val label = "${method.containingClass?.qualifiedName}#${method.name}($params)"
        out += SearchMatch(file.path, doc.getLineNumber(method.textOffset) + 1, null, label.take(160), via)
        if (depth >= 2) {
            limits += Limit.DEPTH
            return
        }
        method.body?.accept(object : JavaRecursiveElementWalkingVisitor() {
            override fun visitElement(element: PsiElement) {
                check()
                if (++visits > 4096 || resolutions >= 64 || out.size >= limit) {
                    if (resolutions >= 64) limits += Limit.RESOLUTION
                    partial = true
                    stopWalking()
                    return
                }
                if (element is PsiMethodCallExpression &&
                    PsiTreeUtil.getParentOfType(element, PsiMethod::class.java) == method) {
                    resolutions++
                    val target = element.resolveMethodGenerics()
                    val next = target.element as? PsiMethod
                    if (target.isValidResult && next != null)
                        emit(next, "PSI-resolved call from ${method.name} at line ${doc.getLineNumber(element.textOffset) + 1}", depth + 1)
                    else limits += Limit.RESOLUTION
                }
                super.visitElement(element)
            }
        })
    }
    var inspected = 0
    fun inspect(file: VirtualFile) {
        if (inspected >= 64 || out.size >= limit) { partial = true; return }
        inspected++
        if (!eligible(file)) return
        val psi = PsiManager.getInstance(project).findFile(file) as? PsiJavaFile ?: return
        for (owner in psi.classes.take(10)) {
            val prefix = mapping(owner, true) ?: continue
            for (method in owner.methods.take(256)) {
                check()
                val suffix = mapping(method, false) ?: continue
                val path = listOf(prefix, suffix).filter(String::isNotBlank).joinToString("/", prefix = "/")
                val (caller, line) = routes[path] ?: continue
                out += SearchMatch(caller.path, line, null, "HTTP -> ${method.name}", "Inferred literal path")
                emit(method, "Inferred Spring mapping, verify dispatch", 0)
                if (out.size >= limit) return
            }
        }
    }
    if (routes.isNotEmpty()) {
        for (file in candidates.sortedBy { it.path }.take(64)) {
            inspect(file)
            if (out.size >= limit) break
        }
        if (seen.isEmpty() && inspected < 64 && target?.isDirectory != false) {
            var visited = 0
            val index = ProjectFileIndex.getInstance(project)
            fun visit(file: VirtualFile): Boolean {
                check()
                if (file.name.endsWith("Controller.java") && file !in candidates && scope.contains(file)) inspect(file)
                return ++visited < 5000 && inspected < 64 && out.size < limit
            }
            if (target == null) index.iterateContent(::visit) else index.iterateContentUnderDirectory(target, ::visit)
            partial = true
        }
    }
    if (partial || words.size > 8) limits += Limit.TRAVERSAL
    return out.take(limit) to ("Static candidates only. Runtime dispatch and dynamic paths are unresolved." +
        if (partial || out.size >= limit || words.size > 8) " Partial coverage. Narrow the scope." else "")
}
