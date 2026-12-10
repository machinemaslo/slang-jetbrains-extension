package slanglsp.highlighting

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.analysis.projectIncludes
import slanglsp.editor.NativeServerSupport
import slanglsp.replaceAllText

internal class SemanticFileInputsTest {
    @Test
    fun keepsTheProjectScopeOnlyWhileTheQuotedIncludeChainIsKnown() = runInEdtAndWait {
        val fixture = NativeServerSupport.isolatedFixture("SemanticIncludeScope")
        fixture.setUp()
        try {
            ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
            val source = fixture.addFileToProject("shader.slang", "#include \"settings.slangh\"\nfloat value;\n")
            val header = fixture.addFileToProject("settings.slangh", "#include \"options.slangh\"\n")
            val options = fixture.addFileToProject("options.slangh", "#pragma once\n#define MODE 1\n")
            val index = ProjectFileIndex.getInstance(fixture.project)
            fun projectOnly() = projectIncludes(source.virtualFile, source.text, index) != null
            assertTrue(projectOnly())

            val document = checkNotNull(PsiDocumentManager.getInstance(fixture.project).getDocument(header))
            WriteCommandAction.runWriteCommandAction(fixture.project) {
                document.replaceAllText("#include <options.slangh>\n")
            }
            assertFalse(projectOnly(), "An unsaved change can redirect lookup outside the project")
            WriteCommandAction.runWriteCommandAction(fixture.project) {
                document.replaceAllText("#include \"options.slangh\"\n")
                options.virtualFile.delete(this)
            }
            assertFalse(projectOnly(), "A missing sibling can be supplied by another search path")
        } finally {
            fixture.tearDown()
        }
    }
}
