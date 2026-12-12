package ee.carlrobert.codegpt.settings.models

class SessionModelChoice(@Volatile var selectionId: String? = null) {
    internal fun <T> resolve(default: () -> T?, selected: (String) -> T?): T? {
        val id = selectionId
        return if (id == null) default() else selected(id)
    }
}
