// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.ui.textarea.header.tag

import com.intellij.openapi.application.runInEdt
import com.intellij.openapi.vfs.VirtualFile
import java.util.concurrent.CopyOnWriteArraySet

class TagManager {

    private val tags = mutableSetOf<TagDetails>()
    private val listeners = CopyOnWriteArraySet<TagManagerListener>()

    fun addListener(listener: TagManagerListener) {
        listeners.add(listener)
    }

    fun removeListener(listener: TagManagerListener) {
        listeners.remove(listener)
    }

    fun getTags(): Set<TagDetails> = synchronized(this) { tags.toSet() }

    fun getEffectiveTags(): Set<TagDetails> = synchronized(this) {
        tags
            .filterEffectiveFileTags()
            .toSet()
    }

    @Synchronized
    fun containsTag(file: VirtualFile): Boolean = tags.any { tag ->
        when (tag) {
            is SelectionTagDetails -> tag.virtualFile == file
            is FileTagDetails -> tag.virtualFile == file
            is EditorSelectionTagDetails -> tag.virtualFile == file
            is EditorTagDetails -> tag.virtualFile == file
            is FolderTagDetails -> tag.folder == file
            else -> false
        }
    }

    fun addTag(tagDetails: TagDetails) {
        val wasAdded = synchronized(this) {
            if (tagDetails is EditorSelectionTagDetails) {
                remove(tagDetails)
                if (alreadyPinned(tagDetails)) return
            }

            if (tagDetails is EditorTagDetails) {
                val unselectedEditorTags = tags
                    .filterIsInstance<EditorTagDetails>()
                    .filterNot { it.selected }
                    .sortedBy { it.createdOn }
                if (unselectedEditorTags.size == 2) {
                    remove(unselectedEditorTags.first())
                }
            }

            tags.add(tagDetails)
        }
        if (wasAdded) {
            listeners.forEach { it.onTagAdded(tagDetails) }
        }
    }

    private fun alreadyPinned(tag: EditorSelectionTagDetails): Boolean =
        tags.any { it is SelectionTagDetails && it.selected && it.virtualFile == tag.virtualFile &&
            it.lines == tag.lines && it.selectedText == tag.selectedText }

    internal fun pinSelection(tag: EditorSelectionTagDetails) {
        val current = getTags()
        if (tag.selectedText.isNullOrEmpty() || current.none { it === tag }) return
        val snapshot = tag.snapshot()
        val existing = current.firstOrNull { it == snapshot }
        if (existing != null) {
            existing.selected = true
            remove(tag)
            notifyTagUpdated(existing)
        } else {
            updateTag(tag, snapshot)
        }
    }

    fun updateSelectionTag(tag: EditorSelectionTagDetails) {
        val updated = synchronized(this) {
            val previous = tags.filterIsInstance<EditorSelectionTagDetails>().firstOrNull()
            if (alreadyPinned(tag)) {
                previous?.let(::remove)
                return
            }
            if (previous?.virtualFile == tag.virtualFile && previous.selectionModel === tag.selectionModel) {
                tags.remove(previous)
                tags.add(tag)
                true
            } else {
                false
            }
        }
        if (updated) {
            listeners.forEach { it.onTagSelectionChanged(tag, tag.selectionModel) }
        } else {
            addTag(tag)
        }
    }

    fun remove(tagDetails: TagDetails) {
        val wasRemoved = synchronized(this) { tags.remove(tagDetails) }
        if (wasRemoved) {
            listeners.forEach { it.onTagRemoved(tagDetails) }
        }
    }

    fun notifyTagUpdated(tagDetails: TagDetails) {
        val containsTag = synchronized(this) { tags.contains(tagDetails) }
        if (containsTag) {
            listeners.forEach { it.onTagUpdated(tagDetails) }
        }
    }

    fun updateTag(oldTag: TagDetails, newTag: TagDetails) {
        runInEdt {
            performTagUpdate(oldTag, newTag)
        }
    }

    private fun performTagUpdate(oldTag: TagDetails, newTag: TagDetails): Boolean {
        synchronized(this) {
            if (tags.remove(oldTag)) {
                tags.add(newTag)

                listeners.forEach { it.onTagRemoved(oldTag) }
                listeners.forEach { it.onTagAdded(newTag) }
                return true
            } else {
                return false
            }
        }
    }

    fun clear() {
        val removedTags = mutableListOf<TagDetails>()
        synchronized(this) {
            removedTags.addAll(tags)
            tags.clear()
        }
        removedTags.forEach { tag ->
            listeners.forEach { it.onTagRemoved(tag) }
        }
    }
}

private fun Collection<TagDetails>.filterEffectiveFileTags(): List<TagDetails> {
    val fileVirtualFiles = filterIsInstance<FileTagDetails>()
        .map { it.virtualFile }
        .toSet()

    val narrowed = filterIsInstance<SelectionTagDetails>().filter { it.exactRange && it.selected }.map { it.virtualFile }.toSet()
    return filter { tag ->
        (tag !is EditorTagDetails || tag.virtualFile !in fileVirtualFiles && tag.virtualFile !in narrowed) &&
            (tag !is FileTagDetails || tag.virtualFile !in narrowed)
    }
}
