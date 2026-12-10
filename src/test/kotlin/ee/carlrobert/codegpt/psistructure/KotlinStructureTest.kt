package ee.carlrobert.codegpt.psistructure

import com.intellij.openapi.application.ApplicationManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.fixtures.TempDirTestFixture
import com.intellij.testFramework.fixtures.impl.TempDirTestFixtureImpl
import ee.carlrobert.codegpt.agent.tools.ModelFileAccess
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.jetbrains.kotlin.psi.KtFile
import java.util.concurrent.CompletableFuture

class KotlinStructureTest : BasePlatformTestCase() {
    override fun createTempDirTestFixture(): TempDirTestFixture = TempDirTestFixtureImpl()

    fun testKotlinAnalyzerLoadsAndResolvesAnInferredProperty() {
        val file = myFixture.addFileToProject(
            "Fixture.kt",
            "class Fixture { val answer = 42 }"
        )
        assertThat(file).isInstanceOf(KtFile::class.java)
        assertThat(ModelFileAccess.isAllowed(file.virtualFile)).isTrue()
        PsiTestUtil.addSourceRoot(myFixture.module, file.virtualFile.parent)

        assertThat(ApplicationManager.getApplication().hasComponent(KotlinFileAnalyzer::class.java))
            .describedAs("Kotlin analyzer registration")
            .isTrue()
        val structures = PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
            runBlocking { PsiStructureProvider().get(listOf(file), 0) }
        })

        val answer = structures.single { it.simpleName.value == "Fixture" }
            .fields.single { it.name == "answer" }
        assertThat(answer.type.value).isEqualTo("kotlin.Int")
    }
}
