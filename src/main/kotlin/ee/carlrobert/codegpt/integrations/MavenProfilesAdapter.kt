package ee.carlrobert.codegpt.integrations

import com.intellij.openapi.project.Project
import org.jetbrains.idea.maven.execution.MavenRunner
import org.jetbrains.idea.maven.project.MavenProjectsManager
import java.nio.file.Path

internal class MavenProfilesAdapter(private val project: Project) : NativeMaven {
    override fun profiles(pom: Path): MavenSelection? {
        val manager = MavenProjectsManager.getInstanceIfCreated(project) ?: return null
        val module = manager.projects.singleOrNull { it.file.isValid && it.file.toNioPath() == pom } ?: return null
        val explicit = manager.explicitProfiles
        return MavenSelection(module.profilesIds.sorted(), explicit.enabledProfiles.sorted(),
            explicit.disabledProfiles.sorted(), module.activatedProfilesIds.enabledProfiles.sorted(),
            MavenRunner.getInstance(project).settings.isDelegateBuildToMaven)
    }
}
