package slanglsp.build.validation

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.testFramework.runInEdtAndWait
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import slanglsp.build.ShaderResult
import slanglsp.build.ShaderTarget
import slanglsp.build.ShaderVariant
import slanglsp.build.engine.REQUIREMENTS_FILE
import slanglsp.build.ui.ValidationSnapshot

@Tag("platform")
@Timeout(45)
internal class ValidationRequirementsTest {
    @Test
    fun onlyRootRequirementsResetHistoryAndRejectLateResults(@TempDir temporary: Path) {
        val fixture = IdeaTestFixtureFactory.getFixtureFactory()
            .createFixtureBuilder("ValidationRequirements", temporary.toRealPath(), false).getFixture()
        runInEdtAndWait { fixture.setUp() }
        val project = fixture.project
        try {
            val root = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByPath(checkNotNull(project.basePath)))
            runInEdtAndWait {
                TrustedProjects.setProjectTrusted(project, true)
                val validation = project.service<ShaderValidation>()
                fun write(action: () -> Unit) = WriteCommandAction.runWriteCommandAction(project, Runnable(action))
                lateinit var source: VirtualFile
                lateinit var nested: VirtualFile
                write {
                    source = root.createChildData(this, "reader.slang")
                    nested = root.createChildDirectory(this, "nested")
                }
                val target = ShaderTarget(source, "read", "fragment", 0)
                val variant = ShaderVariant()
                val passed = ShaderResult(true, emptyList())
                fun resetBy(action: () -> Unit) {
                    val batch = ValidationSnapshot(project)
                    validation.finishExplicit(validation.beginExplicit(target, variant), passed)
                    val pending = validation.beginExplicit(target.copy(entry = "write"), variant)
                    assertEquals(2, validation.results().size)
                    write(action)
                    assertFalse(batch.current())
                    validation.finishExplicit(pending, passed)
                    assertTrue(validation.results().isEmpty())
                }
                lateinit var config: VirtualFile
                resetBy { config = root.createChildData(this, REQUIREMENTS_FILE) }
                resetBy { config.setBinaryContent("{}".toByteArray()) }
                resetBy { config.rename(this, "other.json") }
                resetBy { config.rename(this, REQUIREMENTS_FILE) }
                resetBy { config.move(this, nested) }
                validation.finishExplicit(validation.beginExplicit(target, variant), passed)
                write { config.setBinaryContent("{ }".toByteArray()) }
                assertEquals(ValidationState.PASSED, validation.results().single().state)
                resetBy { config.move(this, root) }
                val documents = FileDocumentManager.getInstance()
                val document = checkNotNull(documents.getDocument(config))
                resetBy { document.insertString(0, " ") }
                documents.saveDocument(document)
                resetBy { config.delete(this) }
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
