package ee.carlrobert.codegpt.util

import com.intellij.execution.configurations.PathEnvironmentVariableUtil
import com.intellij.util.EnvironmentUtil
import java.io.File

object CommandRuntimeHelper {

    fun resolveCommand(
        command: String,
        extraEnvironment: Map<String, String> = emptyMap()
    ): String? {
        val commandFile = File(command)
        if (commandFile.isAbsolute && commandFile.isFile && commandFile.canExecute()) {
            return commandFile.absolutePath
        }

        val environment = createEnvironment(
            extraEnvironment = extraEnvironment,
            resolvedCommand = null,
            includeResolvedCommandParent = false
        )
        if (command.isBlank() || commandFile.name != command || command in setOf(".", "..")) return null
        val suffixes = if (com.intellij.openapi.util.SystemInfo.isWindows && commandFile.extension.isEmpty())
            PathEnvironmentVariableUtil.getWindowsExecutableFileExtensions() else listOf("")
        val directories = environment["PATH"]?.let(PathEnvironmentVariableUtil::getPathDirs).orEmpty()
        for (dir in directories) {
            if (!File(dir).isAbsolute) continue
            for (suffix in suffixes) {
                val candidate = File(dir, command + suffix)
                if (candidate.isFile && candidate.canExecute()) return candidate.absolutePath
            }
        }
        return null
    }

    fun createEnvironment(
        extraEnvironment: Map<String, String>,
        resolvedCommand: String? = null,
        includeResolvedCommandParent: Boolean = true
    ): MutableMap<String, String> {
        val parentEnvironment = EnvironmentUtil.getEnvironmentMap().ifEmpty { System.getenv() }
        val environment = parentEnvironment.toMutableMap()
        environment.putAll(extraEnvironment)
        EnvironmentUtil.inlineParentOccurrences(environment, parentEnvironment)

        if (includeResolvedCommandParent) {
            resolvedCommand
                ?.let(::File)
                ?.parentFile
                ?.takeIf { it.isDirectory }
                ?.absolutePath
                ?.let { appendPathEntry(environment, it) }
        }

        return environment
    }

    private fun appendPathEntry(
        environment: MutableMap<String, String>,
        pathEntry: String
    ) {
        val pathEntries = linkedSetOf<String>()
        val currentPath = environment["PATH"]
        if (!currentPath.isNullOrBlank()) {
            PathEnvironmentVariableUtil.getPathDirs(currentPath).forEach(pathEntries::add)
        }
        pathEntries.add(pathEntry)
        environment["PATH"] = pathEntries.joinToString(File.pathSeparator)
    }
}
