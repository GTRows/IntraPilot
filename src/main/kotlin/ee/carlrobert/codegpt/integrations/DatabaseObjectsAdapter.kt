package ee.carlrobert.codegpt.integrations

import com.intellij.database.model.RawDataSource
import com.intellij.database.psi.DbPsiFacade
import com.intellij.database.util.DasUtil
import com.intellij.database.view.DatabaseView
import com.intellij.openapi.project.Project
import ee.carlrobert.codegpt.agent.context.contextDigest

private val storageScope = try {
    RawDataSource::class.java.getMethod("getStorageScope")
} catch (_: NoSuchMethodException) {
    RawDataSource::class.java.getMethod("isGlobal")
}

internal fun projectSource(source: RawDataSource): Boolean {
    return try {
        val scope = storageScope.invoke(source)
        if (storageScope.name == "isGlobal") scope == false
        else (scope as? Enum<*>)?.name == "DSSS_PROJECT"
    } catch (e: java.lang.reflect.InvocationTargetException) {
        throw e.targetException
    }
}

internal class DatabaseObjectsAdapter(private val project: Project) : NativeDatabase {
    override fun inspect(action: String, name: String): NativePreview? {
        val identifier = Regex("[A-Za-z0-9_.$-]{1,128}")
        if (name.isNotEmpty() && !identifier.matches(name)) return null
        val rows = mutableListOf<String>()
        var scanned = 0
        val sources = DbPsiFacade.getInstance(project).dataSources
        for (source in sources.take(24)) {
            if (!source.isValid || !projectSource(source.delegateDataSource)) continue
            for (table in DasUtil.getTables(source)) {
                if (++scanned > 4096 || rows.size >= 32) break
                val label = listOfNotNull(DasUtil.getCatalog(table), DasUtil.getSchema(table), table.name).filter { it.isNotEmpty() }.joinToString(".")
                if (!identifier.matches(label)) continue
                val key = contextDigest(listOf(source.uniqueId, DasUtil.getCatalog(table), DasUtil.getSchema(table),
                    table.name).joinToString("\n") { it.orEmpty() }).take(16)
                val row = "$key $label"
                if (action == "database_objects") {
                    if (label.contains(name, true)) rows.add(row)
                } else if (name == key) {
                    val obj = source.findElement(table)?.takeIf { it.isValid } ?: return null
                    if (action == "database_select") return NativePreview(row, obj) {
                        DatabaseView.select(obj, true)
                    }
                    val columns = DasUtil.getColumns(table).asSequence().take(65).map { it.name }.toList()
                    return NativePreview(row + "\n" + columns.take(64).filter(identifier::matches).joinToString("\n") +
                        if (columns.size > 64) "\nPartial column list." else "", obj)
                }
            }
        }
        if (action != "database_objects") return null
        val partial = scanned > 4096 || rows.size >= 32 || sources.size > 24
        return NativePreview("IDE metadata only. " + (if (partial) "Partial results. " else "") +
            "ID and table or view\n" + rows.joinToString("\n"), rows)
    }
}
