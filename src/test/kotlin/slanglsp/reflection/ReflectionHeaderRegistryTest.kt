package slanglsp.reflection

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.editor.NativeServerSupport

internal class ReflectionHeaderRegistryTest {
    @Test
    fun installsTheBundledHelperAndFindsItWithAFreshCacheAfterMovingIt() {
        val fixture = NativeServerSupport.isolatedFixture("SlangReflectionHeader")
        runInEdtAndWait { fixture.setUp() }
        try {
            lateinit var root: VirtualFile
            lateinit var initialFolder: VirtualFile
            lateinit var newFolder: VirtualFile
            lateinit var source: VirtualFile
            runInEdtAndWait {
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                initialFolder = fixture.addFileToProject("include/initial.txt", "").virtualFile.parent
                newFolder = fixture.addFileToProject("reflect/destination.txt", "").virtualFile.parent
                source = fixture.addFileToProject("demo.slang", "struct Demo {};\n").virtualFile
                root = initialFolder.parent
            }
            val project = fixture.project
            val registry = ReflectionHeaderRegistry(project)
            assertEquals(ReflectionHeaderRegistry.Lookup.Missing, runReadActionBlocking { registry.find(root) })
            assertTrue(runReadActionBlocking { registry.canOfferInstall(root, source) })

            lateinit var header: VirtualFile
            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(project) {
                    header = registry.create(root, initialFolder)
                }
            }
            val helper = header.contentsToByteArray().decodeToString()
            assertTrue(helper.startsWith("#ifndef JB_SLANGLSP_REFLECTION_META_HPP"))
            assertTrue(helper.contains("class ReflectionMetadata"))
            assertEquals(ReflectionHeaderRegistry.Lookup.Found(header), runReadActionBlocking { registry.find(root) })
            assertFalse(runReadActionBlocking { registry.canOfferInstall(root, source) })

            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(project) {
                    header.move(this, newFolder)
                }
            }
            DumbService.getInstance(project).waitForSmartMode()

            assertEquals(newFolder, header.parent)
            assertEquals(ReflectionHeaderRegistry.Lookup.Found(header), runReadActionBlocking { registry.find(root) })
            val freshRegistry = ReflectionHeaderRegistry(project)
            assertEquals(ReflectionHeaderRegistry.Lookup.Found(header), runReadActionBlocking { freshRegistry.find(root) })
            assertFalse(runReadActionBlocking { freshRegistry.canOfferInstall(root, source) })
            assertEquals(helper, header.contentsToByteArray().decodeToString())
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun preservesEmptyAndUnversionedProjectFiles() {
        val fixture = NativeServerSupport.isolatedFixture("SlangReflectionHeaderExisting")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                val project = fixture.project
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                val registry = ReflectionHeaderRegistry(project)
                val name = ReflectionHeaderRegistry.HEADER_NAME
                val empty = fixture.addFileToProject("a/$name", "").virtualFile
                val custom = fixture.addFileToProject("b/$name", "// project-owned helper\n").virtualFile
                val root = empty.parent.parent
                WriteCommandAction.runWriteCommandAction(project) {
                    assertEquals(empty, registry.create(root, empty.parent))
                    assertEquals(0L, empty.length)
                    assertNull(registry.outdated(root, empty))

                    assertEquals(custom, registry.create(root, custom.parent))
                    assertNull(registry.outdated(root, custom))
                    assertEquals("// project-owned helper\n", custom.contentsToByteArray().decodeToString())
                }
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun comparesVersionsAndOnlyReplacesTheConfirmedSavedRevision() {
        val fixture = NativeServerSupport.isolatedFixture("SlangReflectionHeaderVersion")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                val project = fixture.project
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                val registry = ReflectionHeaderRegistry(project)
                val name = ReflectionHeaderRegistry.HEADER_NAME
                val versionMarker = "#define JB_SLANGLSP_REFLECTION_META_VERSION "
                val bundledVersion = checkNotNull(javaClass.getResourceAsStream("/reflection/$name")).bufferedReader().useLines { lines ->
                    lines.first { it.startsWith(versionMarker) }.removePrefix(versionMarker).toInt()
                }
                val old = "${versionMarker}1\n"
                val file = fixture.addFileToProject("include/$name", old).virtualFile
                val current = fixture.addFileToProject("current/$name", "$versionMarker$bundledVersion\n").virtualFile
                val newer = fixture.addFileToProject("future/$name", "$versionMarker${bundledVersion + 1}\n").virtualFile
                val root = file.parent.parent

                assertNull(registry.outdated(root, current))
                assertNull(registry.outdated(root, newer))
                if (bundledVersion == 1) {
                    assertNull(registry.outdated(root, file))
                    return@runInEdtAndWait
                }

                val first = checkNotNull(registry.outdated(root, file))
                assertEquals(1, first.installedVersion)
                assertEquals(bundledVersion, first.bundledVersion)

                val modified = old + "// custom edit\n"
                WriteCommandAction.runWriteCommandAction(project) {
                    file.setBinaryContent(modified.encodeToByteArray())
                    assertFalse(registry.replaceOutdated(root, first))
                }
                assertEquals(modified, file.contentsToByteArray().decodeToString())
                val confirmed = checkNotNull(registry.outdated(root, file))
                val documents = FileDocumentManager.getInstance()
                val document = checkNotNull(documents.getDocument(file))
                WriteCommandAction.runWriteCommandAction(project) {
                    document.insertString(document.textLength, "// unsaved\n")
                    assertFalse(registry.replaceOutdated(root, confirmed))
                }
                assertEquals(modified, file.contentsToByteArray().decodeToString())
                documents.reloadFromDisk(document)

                WriteCommandAction.runWriteCommandAction(project) {
                    assertTrue(registry.replaceOutdated(root, confirmed))
                }
                assertTrue(file.contentsToByteArray().decodeToString()
                    .contains("#define JB_SLANGLSP_REFLECTION_META_VERSION ${confirmed.bundledVersion}"))
                assertNull(registry.outdated(root, file))
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
