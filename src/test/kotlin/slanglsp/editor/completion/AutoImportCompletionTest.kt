package slanglsp.editor.completion

import com.intellij.codeInsight.completion.PlainPrefixMatcher
import com.intellij.codeInsight.completion.PrefixMatcher
import com.intellij.codeInsight.completion.impl.CamelHumpMatcher
import com.intellij.codeInsight.lookup.Lookup
import com.intellij.codeInsight.lookup.LookupElement
import com.intellij.codeInsight.lookup.LookupElementPresentation
import com.intellij.codeInsight.lookup.LookupManager
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.runInEdtAndWait
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.TestDependencies
import slanglsp.editor.NativeServerSupport
import slanglsp.server.nativeclient.NativeNavigationRequests
import slanglsp.settings.project.ProjectSettings

internal class AutoImportCompletionTest {
    @Test
    fun acceptsPublicFunctionFromAnotherFileAndKeepsTheCaretInsideTheCall() {
        val fixture = NativeServerSupport.isolatedFixture("SlangFunctionAutoImport")
        runInEdtAndWait { fixture.setUp() }
        try {
            lateinit var source: PsiFile
            lateinit var library: PsiFile
            lateinit var item: LookupElement
            lateinit var target: CompletionDocumentation.Target
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    library = fixture.addFileToProject(
                        "weights.slang",
                        """
                        module weights;
                        /** Calculates the material weight. */
                        public float materialWeight(float density) { return density; }
                        public int materialWeight(int density, int layers) { return density * layers; }
                        public func withWeight<T>(value : T, amount : float = max(0.0, 0.5)) -> T { return value; }
                        """.trimIndent(),
                    )
                    val exports = ModuleExports.inFile(library).map { checkNotNull(it.details(fixture.project)) }
                    assertEquals("Calculates the material weight.", exports.first().documentation)
                    assertEquals(
                        listOf(
                            "public float materialWeight(float density)",
                            "public int materialWeight(int density, int layers)",
                            "public func withWeight<T>(value : T, amount : float = max(0.0, 0.5)) -> T",
                        ),
                        exports.map(ModuleExports.Details::signature),
                    )
                    source = fixture.addFileToProject("main.slang", "module main;\nfloat useWeight() { return materialW<caret>; }\n")
                    source.virtualFile.parent.path
                }
                FileEditorManager.getInstance(fixture.project).openFile(source.virtualFile, true)
                fixture.configureFromExistingVirtualFile(source.virtualFile)
                item = fixture.completeBasic().orEmpty().single { it.lookupString == "materialWeight" }
                assertEquals(" (declared in module 'weights')", LookupElementPresentation.renderElement(item).tailText)
                target = runReadActionBlocking {
                    checkNotNull(CompletionDocumentation().documentationTarget(source, item, fixture.caretOffset))
                }
            }
            val html = runBlocking { checkNotNull(target.loadPage()).html }
            assertTrue("materialWeight" in html && "density" in html, html)
            assertTrue("Calculates the material weight." in html, html)
            runInEdtAndWait {
                assertFalse(fixture.editor.document.text.contains("import weights"))
                fixture.lookup.currentItem = item
                fixture.finishLookup(Lookup.NORMAL_SELECT_CHAR)
                fixture.checkResult("module main;\nimport weights;\nfloat useWeight() { return materialWeight(<caret>); }\n")
                val documents = PsiDocumentManager.getInstance(fixture.project)
                val document = checkNotNull(documents.getDocument(library))
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    document.insertString(0, "\n")
                    documents.commitDocument(document)
                }
            }
            assertNull(runBlocking { target.loadPage() }, "A completion item must not read documentation from a stale range")
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    fun showsImportOriginAndAddsImportWhenAccepted() {
        val fixture = NativeServerSupport.isolatedFixture("SlangAutoImport")
        runInEdtAndWait { fixture.setUp() }
        try {
            lateinit var source: PsiFile
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    fixture.addFileToProject(
                        "materials.slang",
                        """
                        module materials;
                        public struct MaterialConstants { float roughness; }
                        struct MaterialInternal { float roughness; }
                        """.trimIndent(),
                    )
                    fixture.addFileToProject("shading.slang", "module shading;\npublic struct MaterialAmbiguous {}")
                    fixture.addFileToProject("lighting.slang", "module lighting;\npublic struct MaterialAmbiguous {}")
                    source = fixture.addFileToProject("main.slang", "module main;\nMat<caret> material;\n")
                    source.virtualFile.parent.path
                }
                FileEditorManager.getInstance(fixture.project).openFile(source.virtualFile, true)
            }

            runInEdtAndWait {
                fixture.configureFromExistingVirtualFile(source.virtualFile)
                val items = fixture.completeBasic().orEmpty()
                val item = items.single { it.lookupString == "MaterialConstants" }
                val presentation = LookupElementPresentation.renderElement(item)
                assertEquals(" (declared in module 'materials')", presentation.tailText)
                assertTrue(presentation.tailFragments.single().isGrayed)
                assertTrue(items.none { it.lookupString == "MaterialInternal" })
                assertTrue(items.none { it.lookupString == "MaterialAmbiguous" })
                assertNull(CompletionDocumentation().documentationTarget(source, item, fixture.caretOffset))
                assertFalse(fixture.editor.document.text.contains("import materials"))

                LookupManager.getInstance(fixture.project).hideActiveLookup()
                val editor = fixture.editor
                val start = editor.caretModel.offset - "Mat".length
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    editor.document.replaceString(start, start + "Mat".length, "MC")
                    editor.caretModel.moveToOffset(start + "MC".length)
                }
                val camelHump = fixture.completeBasic().orEmpty().single { it.lookupString == "MaterialConstants" }
                fixture.lookup.currentItem = camelHump
                fixture.finishLookup(Lookup.NORMAL_SELECT_CHAR)
                fixture.checkResult("module main;\nimport materials;\nMaterialConstants material;\n")
            }
            val (document, offset) = runReadActionBlocking {
                val document = checkNotNull(PsiDocumentManager.getInstance(fixture.project).getDocument(source))
                document to document.text.indexOf("MaterialConstants")
            }
            val requests = fixture.project.service<NativeNavigationRequests>()
            assertNotNull(NativeServerSupport.awaitResult {
                requests.definitions(source.virtualFile, document, offset, verify = false).get()
                    ?.firstOrNull { it.uri.endsWith("/materials.slang") }
            })
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    fun matchesCamelHumpsAcrossCurrentScopesAndRefreshesChangedExports() {
        val fixture = NativeServerSupport.isolatedFixture("SlangAutoImportScopes")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                val project = fixture.project
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                val settings = ProjectSettings.getInstance(project)
                val state = settings.state
                state.enableSearchingSubDirectoriesOfWorkspace = false
                settings.loadState(state)
                val source = fixture.addFileToProject("app/main.slang", "module main;\n")
                fixture.addFileToProject("app/local.slang", "module local;\npublic struct MaterialCurrent {}")
                val library = fixture.addFileToProject("lib/materials.slang", "module materials;\npublic struct MaterialConstants {}")
                fixture.addFileToProject("lib/nested/cache.slang", "module cache;\npublic struct MeshCache {}")
                val index = project.service<ModuleExportIndex>()
                val matcher = CamelHumpMatcher("MC")
                fun names() = index.matching(source, matcher, emptySet()).mapTo(hashSetOf(), ModuleExports.Export::name)

                assertEquals(setOf("MaterialCurrent"), names())
                state.additionalIncludePaths = mutableListOf(library.virtualFile.parent.path)
                settings.loadState(state)
                assertEquals(setOf("MaterialCurrent", "MaterialConstants"), names())

                val documents = PsiDocumentManager.getInstance(project)
                val sourceDocument = checkNotNull(documents.getDocument(source))
                val libraryDocument = checkNotNull(documents.getDocument(library))
                WriteCommandAction.runWriteCommandAction(project) {
                    sourceDocument.insertString(sourceDocument.textLength, "import local;\n")
                    documents.commitDocument(sourceDocument)
                }
                assertEquals(setOf("MaterialConstants"), names())
                WriteCommandAction.runWriteCommandAction(project) {
                    val start = libraryDocument.text.indexOf("MaterialConstants")
                    libraryDocument.replaceString(start, start + "MaterialConstants".length, "MaterialConfig")
                    documents.commitDocument(libraryDocument)
                }
                assertEquals(setOf("MaterialConfig"), names())

                state.additionalIncludePaths.clear()
                settings.loadState(state)
                assertEquals(emptySet<String>(), names(), "Exports from a removed include directory are no longer reachable")

                state.enableSearchingSubDirectoriesOfWorkspace = true
                settings.loadState(state)
                assertEquals(setOf("MaterialConfig", "MeshCache"), names())
                val all = index.matching(source, PlainPrefixMatcher(""), emptySet())
                assertEquals(
                    listOf("MeshCache"),
                    index.matching(source, CamelHumpMatcher("MeshCache"), emptySet()).map(ModuleExports.Export::name),
                )
                for (prefix in listOf(
                    CamelHumpMatcher("MC"),
                    CamelHumpMatcher("MCo"),
                    CamelHumpMatcher("meshCache", false),
                    typoTolerantPrefixMatcher("MZ"),
                    CamelHumpMatcher("*Cache"),
                    PlainPrefixMatcher("Config"),
                    PlainPrefixMatcher("Config", true),
                    PlainPrefixMatcher("mAtErIaL", true),
                )) {
                    val expected = all.filter { prefix.prefixMatches(it.name) }
                    assertEquals(expected, index.matching(source, prefix, emptySet()), prefix.prefix)
                    assertEquals(expected.filterNot { it.name == "MaterialConfig" },
                        index.matching(source, prefix, setOf("MaterialConfig")), prefix.prefix)
                }
                val duplicate = fixture.addFileToProject("other/materials.slang", "float privateValue;")
                assertEquals(setOf("MeshCache"), names(), "Even a file with no exports can shadow a module filename")
                WriteCommandAction.runWriteCommandAction(project) {
                    duplicate.virtualFile.rename(this, "other.slang")
                }
                assertEquals(setOf("MaterialConfig", "MeshCache"), names())

                WriteCommandAction.runWriteCommandAction(project) {
                    library.virtualFile.rename(this, "renamed.slang")
                }
                assertEquals(setOf("MeshCache"), names(), "The filename must still agree with the module header")
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun matchesEachIndexedNameOnceAndReadsBroadAndNarrowResultsFromTheSameExports() {
        val fixture = NativeServerSupport.isolatedFixture("SlangAutoImportManyExports")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                val project = fixture.project
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                val source = fixture.addFileToProject("app/main.slang", "module main;\n")
                val expected = mutableSetOf<String>()
                repeat(3) { library ->
                    val content = buildString {
                        appendLine("module library$library;")
                        appendLine("public struct DrawAmbiguous {}")
                        repeat(96) { index ->
                            val name = "DrawLibrary${library}Item$index"
                            expected.add(name)
                            appendLine("public struct $name {}")
                        }
                    }
                    fixture.addFileToProject("lib/library$library.slang", content)
                }

                val index = project.service<ModuleExportIndex>()
                val calls = mutableMapOf<String, Int>()
                val broad = object : PrefixMatcher("Draw") {
                    override fun prefixMatches(name: String): Boolean {
                        calls.merge(name, 1, Int::plus)
                        return name.startsWith(prefix)
                    }

                    override fun cloneWithPrefix(prefix: String): PrefixMatcher = PlainPrefixMatcher(prefix, true)
                }
                val matches = index.matching(source, broad, emptySet())
                assertEquals(expected.sorted(), matches.map(ModuleExports.Export::name))
                assertEquals(1, calls["DrawAmbiguous"], "A name posted by several modules is matched once")
                assertTrue(calls.values.all { it == 1 })

                val narrow = PlainPrefixMatcher("DrawLibrary1Item24", true)
                assertEquals(matches.filter { narrow.prefixMatches(it.name) }, index.matching(source, narrow, emptySet()))

                val late = fixture.addFileToProject("extra/late.slang", "module late;\npublic struct DrawLate {}")
                fun lookup(name: String) =
                    index.matching(source, PlainPrefixMatcher(name, true), emptySet()).map(ModuleExports.Export::name)

                assertEquals(listOf("DrawLate"), lookup("DrawLate"))

                val documents = PsiDocumentManager.getInstance(project)
                val document = checkNotNull(documents.getDocument(late))
                WriteCommandAction.runWriteCommandAction(project) {
                    val start = document.text.indexOf("DrawLate")
                    document.replaceString(start, start + "DrawLate".length, "DrawRevised")
                    assertFalse(documents.isCommitted(document))
                }
                assertTrue(lookup("DrawLate").isEmpty())
                assertTrue(lookup("DrawRevised").isEmpty())

                documents.commitDocument(document)
                assertEquals(listOf("DrawRevised"), lookup("DrawRevised"))
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun doesNotAddDuplicateOrSelfImports() {
        assertFalse(checkNotNull(ModuleExports.importSite("module materials;\n")).canImport("materials"))
        assertFalse(checkNotNull(ModuleExports.importSite("import materials;\n")).canImport("materials"))
        assertFalse(checkNotNull(ModuleExports.importSite("import \"materials.slang\";\n")).canImport("materials"))
        assertNull(ModuleExports.importSite("implementing materials;\n"))
        val source = "// Module comment\nmodule main; // header comment\n/** docs */\nfloat value;\n"
        assertEquals(source.indexOf("/** docs */"), ModuleExports.importSite(source)?.offset)
    }

    @Test
    fun editorImportChecksFollowMultilineCommentsAndLateImports() {
        val fixture = NativeServerSupport.isolatedFixture("SlangEditorImports")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                val file = fixture.configureByText(
                    "main.slang",
                    "module main;\n/*\nimport ignored;\nimport alsoIgnored;\n*/\n// continued \\\nimport afterComment;\n" +
                        "float f() { return 1; }\nim_port \"late-module.slang\";\n",
                )
                val editor = fixture.editor
                val offsets = service<ImportKeywords>()
                fun keywordOffsets() = offsets.offsets(editor.document, editor.document.immutableCharSequence).imports
                fun ignoredOffset() = editor.document.text.indexOf("import ignored")
                val expected = checkNotNull(ModuleExports.importSite(editor.document.charsSequence))
                assertTrue(ignoredOffset() in keywordOffsets())
                assertEquals(expected, ModuleExports.importSite(file, editor))
                assertTrue(expected.canImport("ignored"))
                assertTrue(expected.canImport("alsoIgnored"))
                assertTrue(expected.canImport("afterComment"))
                assertTrue(expected.canImport("late_module"))

                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    val document = editor.document
                    val gap = document.text.indexOf("im_port") + 2
                    document.deleteString(gap, gap + 1)
                    val closing = document.text.indexOf("*/")
                    document.deleteString(closing, closing + 2)
                    val opening = document.text.indexOf("/*")
                    document.deleteString(opening, opening + 2)
                    val continuation = document.text.indexOf('\\')
                    document.deleteString(continuation, continuation + 1)
                    PsiDocumentManager.getInstance(fixture.project).commitDocument(document)
                }

                val updated = checkNotNull(ModuleExports.importSite(file, editor))
                assertTrue(ignoredOffset() in keywordOffsets())
                assertFalse(updated.canImport("ignored"))
                assertFalse(updated.canImport("alsoIgnored"))
                assertFalse(updated.canImport("afterComment"))
                assertFalse(updated.canImport("late_module"))
                assertEquals(ModuleExports.importSite(editor.document.charsSequence), updated)

                val keywordEnd = editor.document.text.indexOf("import ignored") + "import".length
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    editor.document.deleteString(keywordEnd - 1, keywordEnd)
                    PsiDocumentManager.getInstance(fixture.project).commitDocument(editor.document)
                }
                assertTrue(checkNotNull(ModuleExports.importSite(file, editor)).canImport("ignored"))
                assertFalse(keywordEnd - "import".length in keywordOffsets())
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    editor.document.insertString(keywordEnd - 1, "t")
                    PsiDocumentManager.getInstance(fixture.project).commitDocument(editor.document)
                }
                assertTrue(ignoredOffset() in keywordOffsets())
                assertFalse(checkNotNull(ModuleExports.importSite(file, editor)).canImport("ignored"))
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
