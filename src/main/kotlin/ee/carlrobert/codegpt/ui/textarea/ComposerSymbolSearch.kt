package ee.carlrobert.codegpt.ui.textarea

import com.intellij.codeInsight.lookup.LookupElement
import com.intellij.codeInsight.lookup.LookupElementPresentation
import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.PsiShortNamesCache
import com.intellij.psi.search.searches.MethodReferencesSearch
import com.intellij.psi.search.searches.ReferencesSearch
import ee.carlrobert.codegpt.settings.ToolPermissionPolicy
import ee.carlrobert.codegpt.settings.agents.AgentChoice
import ee.carlrobert.codegpt.settings.agents.AgentOperation
import ee.carlrobert.codegpt.settings.agents.AgentPreferences
import com.intellij.util.Processor
import com.intellij.util.concurrency.AppExecutorUtil
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.agent.context.IndexCoordinator
import ee.carlrobert.codegpt.agent.tools.ModelFileAccess
import ee.carlrobert.codegpt.ui.textarea.lookup.DynamicLookupGroupItem
import ee.carlrobert.codegpt.ui.textarea.lookup.group.AbstractLookupGroupItem
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.ui.textarea.header.tag.ComposerSymbolTagDetails
import ee.carlrobert.codegpt.ui.textarea.lookup.action.AbstractLookupActionItem

internal suspend fun findComposerSymbols(project: Project, query: String): List<ComposerSymbolActionItem> {
    val name = query.trim()
    if (!name.matches(Regex("[A-Za-z_$][A-Za-z0-9_$]{1,79}"))) return emptyList()
    return withTimeoutOrNull(4_000) {
        val read = ReadAction.nonBlocking<List<ComposerSymbolActionItem>> {
            val cache = PsiShortNamesCache.getInstance(project)
            val scope = GlobalSearchScope.projectScope(project)
            val pointers = SmartPointerManager.getInstance(project)
            val symbols = cache.getMethodsByName(name, scope).asSequence() +
                cache.getClassesByName(name, scope).asSequence()
            symbols.take(80).mapNotNull { symbol ->
                ProgressManager.checkCanceled()
                val file = symbol.containingFile?.virtualFile ?: return@mapNotNull null
                val path = visibleSymbolPath(project, file) ?: return@mapNotNull null
                val signature = when (symbol) {
                    is PsiMethod -> {
                        val owner = symbol.containingClass?.qualifiedName ?: file.nameWithoutExtension
                        val parameters = symbol.parameterList.parameters.joinToString(", ") { it.type.presentableText }
                        "$owner.${symbol.name}($parameters)"
                    }
                    is PsiClass -> symbol.qualifiedName ?: return@mapNotNull null
                    else -> return@mapNotNull null
                }
                ComposerSymbolActionItem(
                    name, signature, path, "$path:${symbol.textOffset}",
                    pointers.createSmartPsiElementPointer<PsiNamedElement>(symbol),
                    symbol is PsiMethod
                )
            }.distinctBy { it.symbolKey }.take(12).toList()
        }.inSmartMode(project).expireWith(project).submit(AppExecutorUtil.getAppExecutorService())

        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { read.cancel(true) }
            read.onSuccess { continuation.resume(it) }
            read.onError { continuation.resumeWithException(it) }
        }
    }.orEmpty()
}

internal class ComposerSymbolsGroup(private val project: Project) : AbstractLookupGroupItem(), DynamicLookupGroupItem {
    override val displayName = CodeGPTBundle.get("ui.context.javaSymbols")
    override val icon = AllIcons.Nodes.Method
    override val minimumSearchTextLength = 2

    override suspend fun getLookupItems(searchText: String): List<ComposerSymbolActionItem> =
        findComposerSymbols(project, searchText).flatMap { listOfNotNull(it, it.withCallers()) }
}

internal class ComposerSymbolActionItem(
    override val displayName: String,
    val signature: String,
    val relativePath: String,
    val symbolKey: String,
    private val pointer: SmartPsiElementPointer<PsiNamedElement>,
    private val isMethod: Boolean,
    val includesCallers: Boolean = false
) : AbstractLookupActionItem() {
    override val icon = if (isMethod) AllIcons.Nodes.Method else AllIcons.Nodes.Class

    override fun lookupIdentity(): Any = symbolKey

    override fun setPresentation(element: LookupElement, presentation: LookupElementPresentation) {
        super.setPresentation(element, presentation)
        presentation.itemText = if (includesCallers) "$signature + callers" else signature
        presentation.typeText = relativePath
        presentation.isTypeGrayed = true
    }

    override fun execute(project: Project, userInputPanel: UserInputPanel) {
        userInputPanel.addContextTag(ComposerSymbolTagDetails(signature, relativePath, pointer, includesCallers))
    }

    suspend fun relatedFiles(project: Project): List<RelatedSymbolFile> {
        val items = referenceFiles(project)
        if (items.size < 2 || project.isDisposed) return items
        val learned = withTimeoutOrNull(500L) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                if (project.isDisposed) emptyList()
                else project.service<IndexCoordinator>().rankReferences(relativePath, items.map { it.path })
            }
        }.orEmpty()
        if (learned.isEmpty()) return items
        return items.sortedBy { item -> learned.indexOf(item.path).takeIf { it >= 0 } ?: learned.size }
    }

    private suspend fun referenceFiles(project: Project): List<RelatedSymbolFile> = withTimeoutOrNull(3_000) {
        val read = ReadAction.nonBlocking<List<RelatedSymbolFile>> {
            val element = pointer.element ?: return@nonBlocking emptyList()
            val file = element.containingFile?.virtualFile ?: return@nonBlocking emptyList()
            if (visibleSymbolPath(project, file) != relativePath) return@nonBlocking emptyList()
            val found = linkedMapOf<String, RelatedSymbolFile>()
            val scope = GlobalSearchScope.projectScope(project)
            val references = if (element is PsiMethod) MethodReferencesSearch.search(element, scope, true)
                else ReferencesSearch.search(element, scope)
            var visited = 0
            references.forEach(Processor<com.intellij.psi.PsiReference> { reference ->
                ProgressManager.checkCanceled()
                if (++visited > 80) return@Processor false
                val other = reference.element.containingFile?.virtualFile ?: return@Processor true
                if (other == file || other.isDirectory || other.length !in 1L..131_072L) return@Processor true
                val path = visibleSymbolPath(project, other) ?: return@Processor true
                val entry = RelatedSymbolFile(other, path, other.modificationStamp, other.length,
                    if (element is PsiMethod) "References method" else "References class")
                if (path !in found && entry.current(project)) found[path] = entry
                found.size < 5
            })
            found.values.toList()
        }.inSmartMode(project).expireWith(project).submit(AppExecutorUtil.getAppExecutorService())
        suspendCancellableCoroutine<List<RelatedSymbolFile>> { continuation ->
            continuation.invokeOnCancellation { read.cancel(true) }
            read.onSuccess { continuation.resume(it) }
            read.onError { continuation.resumeWithException(it) }
        }
    }.orEmpty()

    fun withCallers(): ComposerSymbolActionItem? = if (isMethod) {
        ComposerSymbolActionItem(displayName, signature, relativePath, "$symbolKey:callers", pointer, true, true)
    } else null
}

internal fun renderComposerSymbol(project: Project, tag: ComposerSymbolTagDetails): String =
    ReadAction.compute<String, RuntimeException> {
        val element = tag.pointer.element ?: return@compute ""
        val psiFile = element.containingFile ?: return@compute ""
        val file = psiFile.virtualFile ?: return@compute ""
        val path = visibleSymbolPath(project, file) ?: return@compute ""
        val sourceDocument = PsiDocumentManager.getInstance(project).getDocument(psiFile) ?: return@compute ""
        if (sourceDocument.textLength > ee.carlrobert.codegpt.agent.tools.ProjectFileAccess.MAX_BYTES) return@compute ""
        val range = element.textRange
        val start = range.startOffset
        if (start >= sourceDocument.textLength) return@compute ""
        val end = minOf(start + 8_000, range.endOffset, sourceDocument.textLength)
        buildString {
            append("\n## Selected symbol\n").append(path).append('\n')
            append(sourceDocument.getText(com.intellij.openapi.util.TextRange(start, end))).append('\n')
            if (tag.withCallers && element is PsiMethod && !DumbService.isDumb(project)) {
                val locations = linkedSetOf<String>()
                MethodReferencesSearch.search(element, GlobalSearchScope.projectScope(project), true).forEach(Processor { reference ->
                    ProgressManager.checkCanceled()
                    val source = reference.element.containingFile ?: return@Processor true
                    val callerFile = source.virtualFile ?: return@Processor true
                    val callerPath = visibleSymbolPath(project, callerFile) ?: return@Processor true
                    val document = PsiDocumentManager.getInstance(project).getDocument(source) ?: return@Processor true
                    val line = document.getLineNumber(reference.element.textOffset) + 1
                    locations.add("$callerPath:$line")
                    locations.size < 20
                })
                if (locations.isNotEmpty()) append("Resolved callers:\n").append(locations.joinToString("\n")).append('\n')
            }
        }
    }

internal class RelatedSymbolFile(
    val file: VirtualFile,
    val path: String,
    private val stamp: Long,
    val bytes: Long,
    val reason: String
) {
    fun current(project: Project): Boolean {
        if (project.isDisposed || !com.intellij.ide.trustedProjects.TrustedProjects.isProjectTrusted(project) ||
            !file.isValid || file.isDirectory || !file.isInLocalFileSystem ||
            file.modificationStamp != stamp || file.length != bytes || bytes !in 1L..131_072L ||
            visibleSymbolPath(project, file) != path || file.fileType.isBinary ||
            com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().isFileModified(file)) return false
        val settings = project.getService(ProxyAISettingsService::class.java)
        val root = java.nio.file.Path.of(project.basePath ?: return false).toAbsolutePath().normalize()
        if (settings.isWritePathIgnored(file.toNioPath(), root) ||
            AgentPreferences(project).choice(AgentOperation.READ) == AgentChoice.DENY) return false
        val policy = settings.permissionFor("Read", file.path, path)
        return policy == ToolPermissionPolicy.Decision.ALLOW ||
            policy == ToolPermissionPolicy.Decision.NONE && !settings.hasAllowRulesForTool("Read")
    }
}

private fun visibleSymbolPath(project: Project, file: VirtualFile): String? {
    if (!file.isValid || !file.isInLocalFileSystem || file.length > ee.carlrobert.codegpt.agent.tools.ProjectFileAccess.MAX_BYTES ||
        !project.getService(ProxyAISettingsService::class.java).isVirtualFileVisible(file)
    ) return null
    val root = project.basePath ?: return null
    val resolved = ModelFileAccess.projectPath(project, file.path) ?: return null
    return java.nio.file.Path.of(root).toAbsolutePath().normalize().relativize(resolved).toString().replace('\\', '/')
}
