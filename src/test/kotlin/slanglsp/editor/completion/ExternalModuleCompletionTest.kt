package slanglsp.editor.completion

import com.intellij.codeInsight.completion.PlainPrefixMatcher
import com.intellij.codeInsight.completion.PrefixMatcher
import com.intellij.codeInsight.completion.impl.CamelHumpMatcher
import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.codeStyle.NameUtil
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.runInEdtAndWait
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import slanglsp.editor.NativeServerSupport
import slanglsp.language.SlangFileType
import slanglsp.settings.project.ProjectSettings

internal class ExternalModuleCompletionTest {
    @Test
    fun keepsWarmCatalogsWhenTheSearchIncludesMoreExportsThanFit(@TempDir temporary: Path) {
        fun library(module: String, prefix: String): Path {
            val directory = Files.createDirectory(temporary.resolve(module))
            Files.writeString(directory.resolve("$module.slang"), buildString {
                appendLine("module $module;")
                for (id in 6000 downTo 1) {
                    appendLine("public struct $prefix${id.toString().padStart(4, '0')} {}")
                }
            })
            return directory
        }

        val first = library("first", "First")
        val second = library("second", "Second")
        val fixture = NativeServerSupport.isolatedFixture("SlangCompetingExternalExports")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                val project = fixture.project
                val source = fixture.addFileToProject("main.slang", "module main;\n")
                val fs = LocalFileSystem.getInstance()
                for (path in listOf(first, second)) {
                    checkNotNull(fs.refreshAndFindFileByNioFile(path)).refresh(false, true)
                }
                val settings = ProjectSettings.getInstance(project)
                fun search(vararg paths: Path) = settings.loadState(settings.state.copy(
                    additionalIncludePaths = paths.mapTo(mutableListOf(), Path::toString),
                    enableSearchingSubDirectoriesOfWorkspace = false,
                ))
                val index = project.service<ModuleExportIndex>()
                fun lookup(vararg expected: String): Set<String> {
                    val encountered = linkedMapOf<String, String>()
                    val matcher = object : PrefixMatcher("") {
                        override fun prefixMatches(name: String): Boolean {
                            encountered.putIfAbsent(name.takeWhile(Char::isLetter), name)
                            return name.endsWith("0001")
                        }

                        override fun cloneWithPrefix(prefix: String): PrefixMatcher = PlainPrefixMatcher(prefix)
                    }
                    assertEquals(expected.toList(), index.matching(source, matcher, emptySet()).map(ModuleExports.Export::name))
                    return encountered.values.toSet()
                }

                search(first, second)
                // A scan visits each file's declaration order; retained catalogs visit sorted names.
                assertEquals(setOf("First6000", "Second6000"), lookup("First0001", "Second0001"))
                repeat(2) {
                    assertEquals(setOf("First0001", "Second6000"), lookup("First0001", "Second0001"))
                }

                search(second)
                assertEquals(setOf("Second6000"), lookup("Second0001"))
                assertEquals(setOf("Second0001"), lookup("Second0001"))
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun updatesWarmExternalExportsAndKeepsPlatformMatching(@TempDir temporary: Path) {
        val folder = Files.createDirectory(temporary.resolve("library"))
        val libraryPath = Files.writeString(
            folder.resolve("assets.slang"),
            "module assets;\n/** Original documentation. */\npublic float MaterialColor(float value) { return value; }\n",
        )
        val otherFolder = Files.createDirectory(temporary.resolve("other"))
        val fixture = NativeServerSupport.isolatedFixture("SlangExternalExports")
        lateinit var source: PsiFile
        lateinit var library: VirtualFile
        lateinit var other: VirtualFile
        runInEdtAndWait { fixture.setUp() }
        try {
            val project = fixture.project
            runInEdtAndWait {
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                source = fixture.addFileToProject("main.slang", "module main;\npublic struct MaterialSelf {}\n")
                val fs = LocalFileSystem.getInstance()
                library = checkNotNull(fs.refreshAndFindFileByNioFile(libraryPath))
                val root = library.parent
                other = checkNotNull(fs.refreshAndFindFileByNioFile(otherFolder))
                ProjectSettings.getInstance(project).apply {
                    loadState(state.copy(additionalIncludePaths = mutableListOf(root.path, other.path)))
                }
                assertFalse(ProjectFileIndex.getInstance(project).isInContent(library))
            }
            IndexingTestUtil.waitUntilIndexesAreReady(project)

            runInEdtAndWait {
                val root = library.parent
                val index = project.service<ModuleExportIndex>()
                val psiDocuments = PsiDocumentManager.getInstance(project)
                val libraryPsi = checkNotNull(PsiManager.getInstance(project).findFile(library))
                val libraryDocument = checkNotNull(psiDocuments.getDocument(libraryPsi))
                val allNames = PlainPrefixMatcher("")
                fun lookup(matcher: PrefixMatcher = allNames, visible: Set<String> = emptySet()) =
                    index.matching(source, matcher, visible)

                val saved = lookup().single()
                assertEquals("MaterialColor", saved.name)
                assertEquals("Original documentation.", saved.details(project)?.documentation)
                val custom = object : PrefixMatcher("Zz") {
                    override fun prefixMatches(name: String): Boolean = name.endsWith("Color")

                    override fun cloneWithPrefix(prefix: String): PrefixMatcher = PlainPrefixMatcher(prefix)
                }
                val typo = typoTolerantPrefixMatcher("Mayerial")
                assertTrue(typo.prefixMatches(saved.name))
                for (matcher in listOf(
                    PlainPrefixMatcher("Material"),
                    PlainPrefixMatcher("mAtErIaL", true),
                    PlainPrefixMatcher("Color", true),
                    PlainPrefixMatcher("Color"),
                    CamelHumpMatcher("MC"),
                    CamelHumpMatcher("*Color"),
                    typo,
                    custom,
                )) {
                    val expected = listOf(saved).filter { matcher.prefixMatches(it.name) }
                    assertEquals(expected, lookup(matcher), matcher.prefix)
                    assertTrue(lookup(matcher, setOf(saved.name)).isEmpty(), matcher.prefix)
                }

                WriteCommandAction.runWriteCommandAction(project) {
                    library.setBinaryContent(
                        "module assets;\n/** Revised documentation. */\npublic int LayerColor(int value) { return value; }\n"
                            .encodeToByteArray(),
                    )
                }
                assertFalse(FileDocumentManager.getInstance().isDocumentUnsaved(libraryDocument))
                assertTrue(lookup(PlainPrefixMatcher("Material", true)).isEmpty())
                assertNull(saved.details(project))
                val changed = lookup(PlainPrefixMatcher("layer", true))
                assertEquals(listOf("LayerColor"), changed.map(ModuleExports.Export::name))
                val revised = changed.single()
                psiDocuments.commitAllDocuments()
                assertEquals("Revised documentation.", revised.details(project)?.documentation)

                WriteCommandAction.runWriteCommandAction(project) { library.move(this, other) }
                assertEquals(listOf("LayerColor"), lookup().map(ModuleExports.Export::name))
                val shadow = WriteCommandAction.writeCommandAction(project).compute<VirtualFile, Exception> {
                    root.createChildData(this, library.name)
                }
                assertTrue(lookup().isEmpty(), "A file without exports also shadows the import")
                WriteCommandAction.runWriteCommandAction(project) { shadow.rename(this, "shadow.slang") }
                assertEquals(listOf("LayerColor"), lookup().map(ModuleExports.Export::name))
                WriteCommandAction.runWriteCommandAction(project) { library.delete(this) }
                assertTrue(lookup().isEmpty())

                val created = WriteCommandAction.writeCommandAction(project).compute<VirtualFile, Exception> {
                    val retained = root.createChildData(this, "retained.slang")
                    retained.setBinaryContent("module retained;\npublic struct RetainedAssets {}\n".encodeToByteArray())
                    val created = root.createChildData(this, "new-assets.slang")
                    created.setBinaryContent("module new_assets;\npublic struct NewAssets {}\n".encodeToByteArray())
                    created
                }
                assertEquals(listOf("NewAssets", "RetainedAssets"), lookup().map(ModuleExports.Export::name))

                fun save(text: String) = WriteCommandAction.runWriteCommandAction(project) {
                    created.setBinaryContent("module new_assets;\n$text".encodeToByteArray())
                }

                save("public struct ChangedAssets {}\n")
                assertEquals(listOf("ChangedAssets", "RetainedAssets"), lookup(PlainPrefixMatcher("Assets")).map(ModuleExports.Export::name))
                assertEquals(listOf("ChangedAssets"), lookup(CamelHumpMatcher("CA")).map(ModuleExports.Export::name))

                // This replacement outgrows the small overlay and is compacted into the base catalog.
                save((1..800).joinToString("\n") { "public struct GeneratedAsset$it {}" })
                assertEquals(listOf("GeneratedAsset800"), lookup(PlainPrefixMatcher("GeneratedAsset800", true)).map(ModuleExports.Export::name))
                assertEquals(listOf("RetainedAssets"), lookup(PlainPrefixMatcher("Assets")).map(ModuleExports.Export::name))

                save("")
                assertTrue(lookup(PlainPrefixMatcher("GeneratedAsset")).isEmpty())
                assertEquals(listOf("RetainedAssets"), lookup().map(ModuleExports.Export::name))
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun refreshesOmittedOverlaysAndFileTypeAssociations(@TempDir temporary: Path) {
        val libraryPath = Files.writeString(temporary.resolve("assets.slang"), "module assets;\npublic struct SavedAssets {}\n")
        Files.writeString(
            temporary.resolve("extra.slangCompletionFixture"),
            "module extra;\npublic struct ExtraAssets {}\n",
        )
        val fixture = NativeServerSupport.isolatedFixture("SlangExternalOverlays")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                val project = fixture.project
                val source = fixture.addFileToProject("main.slang", "module main;\n")
                val library = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(libraryPath))
                library.parent.refresh(false, true)
                ProjectSettings.getInstance(project).apply {
                    loadState(state.copy(
                        additionalIncludePaths = mutableListOf(library.parent.path),
                        enableSearchingSubDirectoriesOfWorkspace = false,
                    ))
                }
                val documents = FileDocumentManager.getInstance()
                val committed = PsiDocumentManager.getInstance(project)
                val libraryPsi = checkNotNull(PsiManager.getInstance(project).findFile(library))
                val document = checkNotNull(committed.getDocument(libraryPsi))
                val index = project.service<ModuleExportIndex>()
                fun names() = index.matching(source, PlainPrefixMatcher(""), emptySet()).map(ModuleExports.Export::name)

                WriteCommandAction.runWriteCommandAction(project) {
                    val offset = document.text.indexOf("SavedAssets")
                    document.replaceString(offset, offset + "SavedAssets".length, "EditedAssets")
                }
                assertFalse(committed.isCommitted(document))
                assertTrue(names().isEmpty(), "Uncommitted edits hide the saved file")
                committed.commitDocument(document)
                assertEquals(listOf("EditedAssets"), names())

                documents.reloadFromDisk(document, project)
                committed.commitDocument(document)
                assertEquals(listOf("SavedAssets"), names(), "A discarded edit must restore the omitted saved exports")

                val types = FileTypeManager.getInstance()
                try {
                    runWriteAction { types.associateExtension(SlangFileType, "slangCompletionFixture") }
                    assertEquals(listOf("ExtraAssets", "SavedAssets"), names())
                } finally {
                    runWriteAction { types.removeAssociatedExtension(SlangFileType, "slangCompletionFixture") }
                }
                assertEquals(listOf("SavedAssets"), names())
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}

internal fun typoTolerantPrefixMatcher(prefix: String): PrefixMatcher = object : PrefixMatcher(prefix) {
    private val matcher = NameUtil.buildMatcher(prefix).typoTolerant().build()

    override fun prefixMatches(name: String): Boolean = matcher.matches(name)

    override fun cloneWithPrefix(prefix: String): PrefixMatcher = typoTolerantPrefixMatcher(prefix)
}
