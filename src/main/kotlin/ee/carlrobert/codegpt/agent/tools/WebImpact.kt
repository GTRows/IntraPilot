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

private val predicate = Regex("""(?i)^\s*select\s+[\w.*,\s]{1,160}\s+from\s+([a-z_][a-z0-9_.]{0,95})\s+where\s+([a-z_][a-z0-9_.]{0,95})\s*=""")
private val createTable = Regex("""(?i)^\s*create\s+(?:temporary\s+)?table\s+(?:if\s+not\s+exists\s+)?([a-z_][a-z0-9_.]{0,95})\s*\(""")
private val requestFunction = Regex("""^\s*(?:async\s+)?function\s+([a-zA-Z_][a-zA-Z0-9_]{0,79})\s*\([^()]{0,160}\)\s*\{\s*(?:return\s+)?(?:await\s+)?$""")
private val listener = Regex("""(?m)^\h*(?:document\.querySelector\(["'][^"'\r\n]{1,96}["']\)|[a-zA-Z_]\w*)\.addEventListener\(\h*["'](?:click|submit|change)["']\h*,\h*([a-zA-Z_]\w{0,79})\h*\)\h*;?\h*$""")
private val propertyKey = Regex("""[a-zA-Z][a-zA-Z0-9_.-]{0,119}""")
private val assignment = Regex("""^\s*([a-zA-Z][a-zA-Z0-9_.-]{0,119})\s*[:=]""")
private val applicationFile = Regex("""application(?:-[\w.-]+)?\.properties""")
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
                       check: () -> Unit, limits: MutableSet<Limit>, inspectedResources: MutableSet<VirtualFile>,
                       snapshots: Map<VirtualFile, String>): Pair<List<SearchMatch>, String> {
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
    val source = (if (entry.startsWith("?")) {
        val term = entry.drop(1).lowercase()
        if (!term.matches(Regex("[a-z][a-z0-9_-]{2,59}"))) throw ImpactProblem("Specify a single screen name.")
        val found = linkedSetOf<VirtualFile>()
        for (suffix in listOf("", "s", "page", "view", "-view", "-page")) {
            for (type in listOf("js", "jsp")) {
                check()
                FilenameIndex.processFilesByName("$term$suffix.$type", false, scope, Processor<VirtualFile> { file ->
                    check()
                    if (scope.contains(file) && eligible(file)) found += file
                    found.size < 2
                })
                if (found.size > 1) throw ImpactProblem("Multiple screens match. Supply a project-relative JS or JSP path.")
            }
        }
        if (found.isEmpty()) throw ImpactProblem("No matching indexed screen. Supply a project-relative JS or JSP path.")
        found.single()
    } else local(root + entry))?.takeIf { it.extension in setOf("jsp", "js") }
        ?: throw ImpactProblem("Use web:relative/page.jsp or web:relative/app.js within the search scope.")
    val handlers = mutableMapOf<Triple<VirtualFile, Int, String>, String>()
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
            if (value.split('/').any { it == ".." || it == "." }) continue
            val line = doc.getLineNumber(hit.range.first)
            if (regex === requestPath && file.extension == "js") {
                val start = doc.getLineStartOffset(line)
                if (hit.range.first - start <= 384) {
                    val prefix = doc.charsSequence.subSequence(start, hit.range.first)
                    requestFunction.matchEntire(prefix)?.let { handlers[Triple(file, line + 1, value.trimEnd('/'))] = it.groupValues[1] }
                }
            }
            found(value, line + 1)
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
    val events = mutableMapOf<Pair<VirtualFile, String>, Int>()
    for (file in handlers.keys.map { it.first }.distinct()) {
        literals(file, listener) { name, line -> events.putIfAbsent(file to name, line) }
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
    val bindings = linkedSetOf<Pair<String, String>>()
    val keys = linkedSetOf<String>()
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
        method.containingClass?.qualifiedName?.let { owner -> bindings.add(owner to method.name) }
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
                    if (element.methodExpression.referenceName == "getProperty") {
                        val key = (element.argumentList.expressions.firstOrNull() as? PsiLiteralExpression)?.value as? String
                        if (key != null && propertyKey.matches(key)) keys.add(key)
                    }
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
                val handler = handlers[Triple(caller, line, path)]
                if (handler != null) events[caller to handler]?.let { event ->
                    out += SearchMatch(caller.path, event, null, "addEventListener -> $handler", "Inferred named handler in this script")
                }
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
    if (bindings.isNotEmpty() && out.size < limit) {
        val tables = mutableSetOf<String>()
        val selectors = mutableListOf<Pair<SearchMatch, String>>()
        val settings = mutableListOf<SearchMatch>()
        var visited = 0
        var documents = 0
        var bytes = 0L
        fun visit(file: VirtualFile): Boolean {
            check()
            if (++visited > 5000 || out.size >= limit) return false
            if (file.isDirectory || file.extension == "properties" && !applicationFile.matches(file.name) ||
                !scope.contains(file) || !eligible(file)) return true
            bytes += maxOf(file.length, snapshots[file]?.length?.toLong() ?: 0L)
            if (++documents > 48 || bytes > 1_000_000) return false
            val doc = docs.getDocument(file)
            if (doc == null || !manager.isCommitted(doc)) { partial = true; return true }
            inspectedResources += file
            if (file.extension == "xml") {
                val snapshot = snapshots[file]
                val xml = (if (snapshot == null) PsiManager.getInstance(project).findFile(file) else {
                    limits += Limit.DOCUMENT
                    PsiFileFactory.getInstance(project).createFileFromText(file.name, file.fileType, snapshot)
                }) as? com.intellij.psi.xml.XmlFile ?: return true
                val lines = xml.viewProvider.document ?: return true
                val mapper = xml.rootTag?.takeIf { it.name == "mapper" } ?: return true
                val owner = mapper.getAttributeValue("namespace") ?: return true
                for (statement in mapper.subTags) {
                    check()
                    if (statement.name !in setOf("select", "update", "insert", "delete")) continue
                    val id = statement.getAttributeValue("id") ?: continue
                    if ((owner to id) !in bindings) continue
                    val filter = if (statement.name != "select" || statement.textLength > 4096) "" else
                        predicate.find(statement.value.text)?.let {
                            tables += it.groupValues[1].lowercase()
                            " FROM " + it.groupValues[1] + " WHERE " + it.groupValues[2]
                        } ?: ""
                    out += SearchMatch(file.path, lines.getLineNumber(statement.textOffset) + 1, null,
                        "$owner#$id$filter", "Mapper candidate by namespace and statement id. Verify binding and overloads.")
                    if (out.size >= limit) return false
                }
            } else if (file.extension == "sql") {
                for (line in 0 until minOf(4096, doc.lineCount)) {
                    check()
                    val start = doc.getLineStartOffset(line)
                    val text = doc.charsSequence.subSequence(start, minOf(start + 240, doc.getLineEndOffset(line)))
                    val name = createTable.find(text)?.groupValues?.get(1) ?: continue
                    if (name.lowercase() !in tables) continue
                    out += SearchMatch(file.path, line + 1, null, "CREATE TABLE $name", "DDL candidate. Verify schema and migration order.")
                    if (out.size >= limit) return false
                }
                if (doc.lineCount > 4096) partial = true
            } else {
                for (line in 0 until minOf(4096, doc.lineCount)) {
                    check()
                    val start = doc.getLineStartOffset(line)
                    val text = doc.charsSequence.subSequence(start, minOf(start + 160, doc.getLineEndOffset(line)))
                    val key = assignment.find(text)?.groupValues?.get(1) ?: continue
                    if (key !in keys && key != "spring.profiles.active") continue
                    if (key == "spring.profiles.active") {
                        if (file.name != "application.properties" || doc.getLineEndOffset(line) - start > 160) continue
                        val value = text.toString().substringAfter('=').trim()
                        if (!value.matches(Regex("[A-Za-z0-9_-]{1,40}"))) continue
                        selectors += SearchMatch(file.path, line + 1, null, key,
                            "Profile selector. Possible override file: application-$value.properties. Verify precedence.") to
                            file.path.substringBeforeLast('/') + "/application-$value.properties"
                        if (selectors.size >= 96) return false
                    } else {
                        settings += SearchMatch(file.path, line + 1, null, key, "Configuration candidate. Verify profile and precedence.")
                        if (settings.size >= limit) return false
                    }
                }
                if (doc.lineCount > 4096) partial = true
            }
            return true
        }
        for (extension in listOf("properties", "xml", "sql")) {
            if (extension == "sql" && (tables.isEmpty() || out.size >= limit)) break
            if (extension == "properties" && keys.isEmpty()) continue
            check()
            visited = 0
            documents = 0
            bytes = 0L
            val files = FilenameIndex.getAllFilesByExt(project, extension, scope)
            for (file in files) {
                if (!visit(file)) { partial = true; break }
            }
            if (extension == "xml") {
                out.addAll(settings)
                for ((selector, overridePath) in selectors) {
                    if (settings.any { it.file == overridePath }) out += selector
                }
            }
        }
    }
    if (partial || words.size > 8) limits += Limit.TRAVERSAL
    return out.take(limit) to ("Static candidates only. Runtime dispatch and dynamic paths are unresolved." +
        if (partial || out.size >= limit || words.size > 8) " Partial coverage. Narrow the scope." else "")
}
