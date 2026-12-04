package slanglsp.editor.completion

import com.intellij.codeInsight.lookup.Lookup
import com.intellij.codeInsight.lookup.LookupElement
import com.intellij.codeInsight.lookup.LookupElementPresentation
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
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

internal class AutoImportCompletionTest {
    @Test
    fun acceptsPublicFunctionFromAnotherFileAndKeepsTheCaretInsideTheCall() {
        val fixture = NativeServerSupport.isolatedFixture("SlangFunctionAutoImport")
        runInEdtAndWait { fixture.setUp() }
        try {
            lateinit var source: PsiFile
            lateinit var item: LookupElement
            lateinit var target: CompletionDocumentation.Target
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    val library = fixture.addFileToProject(
                        "weights.slang",
                        """
                        module weights;
                        /** Calculates the material weight. */
                        public float materialWeight(float density) { return density; }
                        public int materialWeight(int density, int layers) { return density * layers; }
                        """.trimIndent(),
                    )
                    assertEquals("Calculates the material weight.", ModuleExports.inFile(library).first().documentation)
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
                fixture.lookup.setCurrentItem(item)
                fixture.finishLookup(Lookup.NORMAL_SELECT_CHAR)
                fixture.checkResult("module main;\nimport weights;\nfloat useWeight() { return materialWeight(<caret>); }\n")
            }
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

                fixture.lookup.setCurrentItem(item)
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
    fun doesNotAddDuplicateOrSelfImports() {
        assertFalse(checkNotNull(ModuleExports.importSite("module materials;\n")).canImport("materials"))
        assertFalse(checkNotNull(ModuleExports.importSite("import materials;\n")).canImport("materials"))
        assertFalse(checkNotNull(ModuleExports.importSite("import \"materials.slang\";\n")).canImport("materials"))
        assertNull(ModuleExports.importSite("implementing materials;\n"))
        val source = "// Module comment\nmodule main; // header comment\n/** docs */\nfloat value;\n"
        assertEquals(source.indexOf("/** docs */"), ModuleExports.importSite(source)?.offset)
    }
}
