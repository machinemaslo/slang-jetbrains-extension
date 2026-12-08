package slanglsp.compiler

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.editor.NativeServerSupport
import slanglsp.settings.project.ProjectSettings

internal class WorkspaceSearchPathsTest {
    @Test
    fun boundsSearchPathsByContentWhenTheFileHasNoModuleRoot() {
        val fixture = NativeServerSupport.isolatedFixture("CompilerWorkspaceContentRoots")
        runInEdtAndWait { fixture.setUp() }
        try {
            val project = fixture.project
            lateinit var source: VirtualFile
            lateinit var shaderRoot: VirtualFile
            runInEdtAndWait {
                source = fixture.addFileToProject("src/shader/page/common/bounds.slang", "module bounds;").virtualFile
                shaderRoot = source.parent.parent.parent
                ModuleRootModificationUtil.addContentRoot(fixture.module, shaderRoot)
            }
            runReadActionBlocking {
                val index = ProjectFileIndex.getInstance(project)
                assertTrue(index.isInContent(source))
                assertFalse(index.isInContent(shaderRoot.parent))
                assertEquals(shaderRoot, compilerContentRoot(source, { null }, index::isInContent))
                assertNull(compilerContentRoot(shaderRoot.parent, { null }, index::isInContent))

                val enclosingModule: (VirtualFile) -> VirtualFile? = { file -> shaderRoot.takeIf { file == it } }
                assertEquals(source.parent.parent, compilerContentRoot(source, enclosingModule, index::isInContent))
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun keepsTheOrderedDirectoriesAcrossUnrelatedFileChanges() {
        val fixture = NativeServerSupport.isolatedFixture("CompilerWorkspacePaths")
        lateinit var futureSource: VirtualFile
        runInEdtAndWait { fixture.setUp() }
        try {
            val project = fixture.project
            runInEdtAndWait {
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                fixture.addFileToProject("sources/main.slang", "int mainField;")
                fixture.addFileToProject("other/more.slang", "int more;")
                fixture.addFileToProject("headers/common.SLANGH", "int shared;")
                fixture.addFileToProject("assets/readme.txt", "Existing directory")
            }
            val settings = ProjectSettings.State(enableSearchingSubDirectoriesOfWorkspace = true)
            fun paths() = Compiler.workspaceSearchPaths(project, settings.sourceAnalysisSettings())
            fun expectedPaths() = runReadActionBlocking {
                val scope = GlobalSearchScope.projectScope(project)
                val leafDirectories = listOf("slang", "slangh").flatMap { FilenameIndex.getAllFilesByExt(project, it, scope) }
                    .filter { it.isInLocalFileSystem }.map { it.parent.path }.distinct()
                val root = FileUtil.toSystemIndependentName(fixture.tempDirPath)
                leafDirectories + listOfNotNull(root.takeUnless { it == project.basePath })
            }
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            val initial = paths()
            assertEquals(expectedPaths(), initial)

            runInEdtAndWait {
                futureSource = fixture.addFileToProject("assets/membership.txt", "int extra;").virtualFile
            }
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            assertSame(initial, paths())

            runInEdtAndWait { runWriteAction { futureSource.rename(this, "membership.SLANG") } }
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            val assets = futureSource.parent.path
            assertEquals(expectedPaths(), paths())
            assertEquals(initial.toSet() + assets, paths().toSet())

            runInEdtAndWait { runWriteAction { futureSource.delete(this) } }
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            assertFalse(assets in paths())
            assertEquals(expectedPaths(), paths())
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
