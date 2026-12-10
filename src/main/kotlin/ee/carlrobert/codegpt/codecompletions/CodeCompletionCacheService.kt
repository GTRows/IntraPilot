// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.codecompletions

import ee.carlrobert.codegpt.agent.tools.ModelFileAccess
import com.google.common.cache.Cache
import com.google.common.cache.CacheBuilder
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.editor.Editor
import java.util.concurrent.atomic.AtomicInteger

@Service(Service.Level.PROJECT)
class CodeCompletionCacheService() {
    private var targetDocument: com.intellij.openapi.editor.Document? = null
    private var targetPath: String? = null
    private class CachedCompletion(val text: String) {
        val reuseCount = AtomicInteger()
    }

    private val cache: Cache<String, CachedCompletion> = CacheBuilder.newBuilder()
        .maximumSize(10)
        .recordStats()
        .build()

    fun clear() {
        cache.invalidateAll()
    }

    fun set(key: String, value: String) {
        cache.put(key, CachedCompletion(value))
    }

    fun getKey(prefix: String, suffix: String): String = "${prefix.length}:$prefix$suffix"

    @Synchronized
    fun getCache(editor: Editor): String? {
        if (runCatching { ModelFileAccess.requireAllowed(editor.document) }.isFailure) {
            clear()
            targetDocument = null
            return null
        }
        val path = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getFile(editor.document)?.path
        if (targetDocument !== editor.document || targetPath != path) {
            clear()
            targetDocument = editor.document
            targetPath = path
        }
        val caretOffset = runReadAction { editor.caretModel.offset }
        val prefix = editor.document.text.substring(0, caretOffset)
        val suffix = editor.document.text.substring(caretOffset)
        return getCache(prefix, suffix)
    }

    fun getCache(prefix: String, suffix: String): String? {
        val key = getKey(prefix, suffix)
        val cached = cache.getIfPresent(key) ?: return null
        if (cached.reuseCount.incrementAndGet() > 3) {
            cache.asMap().remove(key, cached)
            return null
        }
        return cached.text
    }

    @Synchronized
    fun setCache(editor: Editor, prefix: String, suffix: String, completion: String) {
        val path = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getFile(editor.document)?.path
        if (targetDocument !== editor.document || targetPath != path || runCatching { ModelFileAccess.requireAllowed(editor.document) }.isFailure) {
            clear()
            return
        }
        val key = getKey(prefix, suffix)
        set(key, completion)
    }
}
