package slanglsp.editor.navigation

import com.intellij.codeInsight.daemon.GutterMark
import com.intellij.codeInsight.daemon.RelatedItemLineMarkerInfo
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.runInEdtAndWait
import java.awt.event.MouseEvent
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import slanglsp.SlangBundle
import slanglsp.TestDependencies
import slanglsp.analysis.DocumentSymbolReply
import slanglsp.analysis.DocumentSymbolRequests
import slanglsp.editor.NativeServerSupport
import slanglsp.server.nativeclient.runningSlangClient

internal class ForwardDeclarationMarkersTest {
    @Test
    @Timeout(60)
    fun reusesTargetsAndSymbolsAcrossUnrelatedEdits(@TempDir outsideRoot: Path) {
        val fixture = NativeServerSupport.isolatedFixture("ForwardDeclarationsWithJava")
        val source = "float pair(float value);\nfloat pair(float input) { return input; }\n"
        withSlangd(fixture) {
            val outsidePath = Files.writeString(outsideRoot.resolve("unrelated.slang"), "float unrelated;\n")
            val outsideFile = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(outsidePath))
            val outsideDocument = checkNotNull(FileDocumentManager.getInstance().getDocument(outsideFile))
            lateinit var shader: PsiFile
            lateinit var java: PsiFile
            NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                shader = fixture.addFileToProject("local.slang", source)
                java = fixture.addFileToProject("Unrelated.java", "class Unrelated { int value = 0; }\n")
                shader.virtualFile.parent.path
            }

            val prototype = source.indexOf("pair")
            val body = source.lastIndexOf("pair")
            assertEquals(setOf(prototype, body), semanticMarkers(fixture, shader).keys)
            val analysis = fixture.project.service<ForwardDeclarationAnalysis>()
            val targets = analysis.targets(shader)
            val documents = PsiDocumentManager.getInstance(fixture.project)
            val javaDocument = java.fileDocument
            val number = javaDocument.text.indexOf('0')
            val psiChanges = PsiModificationTracker.getInstance(fixture.project)
            for (value in 1..3) {
                val before = psiChanges.modificationCount
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    javaDocument.replaceString(number, number + 1, value.toString())
                    documents.commitDocument(javaDocument)
                }
                assertTrue(psiChanges.modificationCount > before)
                assertTrue(FileDocumentManager.getInstance().isDocumentUnsaved(javaDocument))
                assertSame(targets, analysis.targets(shader))
            }

            val shaderDocument = shader.fileDocument
            fun symbols() = DocumentSymbolRequests.get(shader, shaderDocument, shaderDocument.modificationStamp, batch = false)
            var warmedSymbols: DocumentSymbolReply? = null
            PlatformTestUtil.waitWithEventsDispatching(
                "The local symbol reply is cached",
                {
                    val reply = symbols().getNow(null)
                    warmedSymbols = reply?.takeIf { it.nested.isNotEmpty() && symbols().getNow(null) === it }
                    warmedSymbols != null
                },
                15,
            )
            val warmedTargets = analysis.targets(shader)
            assertEquals(setOf(prototype, body), warmedTargets.keys)
            WriteCommandAction.runWriteCommandAction(fixture.project) {
                outsideDocument.insertString(0, "// unsaved change outside the workspace\n")
            }
            assertTrue(FileDocumentManager.getInstance().isDocumentUnsaved(outsideDocument))
            assertSame(warmedTargets, analysis.targets(shader))
            assertSame(warmedSymbols, symbols().getNow(null))

            val prototypeLeaf = checkNotNull(shader.findElementAt(prototype))
            val subset = mutableListOf<RelatedItemLineMarkerInfo<*>>()
            ForwardDeclarationMarkers().collectNavigationMarkers(listOf(shader, prototypeLeaf), subset, true)
            assertEquals(prototype, subset.single().element?.textOffset)
            assertTarget(subset.single(), shader, body)
        }
    }

    @Test
    @Timeout(60)
    fun refreshesTargetsAfterAnEditToAnExternalModulePart(@TempDir temporary: Path) {
        // Use the same path for the external editor buffer and slangd's include result.
        val outsideRoot = temporary.toRealPath()
        val fixture = NativeServerSupport.isolatedFixture("ForwardDeclarationsExternalPart")
        val source = "module api;\n__include \"part.slang\";\nfloat pair(float value);\n"
        withSlangd(fixture) {
            val path = Files.writeString(
                outsideRoot.resolve("part.slang"),
                "implementing api;\nfloat pair(float value) { return value; }\n",
            )
            val part = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
            lateinit var shader: PsiFile
            NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                shader = fixture.addFileToProject("api.slang", source)
                FileDocumentManager.getInstance().saveAllDocuments()
                outsideRoot.toString()
            }

            val partDocument = checkNotNull(FileDocumentManager.getInstance().getDocument(part))
            val prototype = source.indexOf("pair")
            assertEquals(setOf(prototype), semanticMarkers(fixture, shader).keys)
            assertFalse(FileEditorManager.getInstance(fixture.project).isFileOpen(part))

            WriteCommandAction.runWriteCommandAction(fixture.project) {
                val type = partDocument.text.indexOf("float value")
                partDocument.replaceString(type, type + "float".length, "int")
            }
            assertTrue(FileDocumentManager.getInstance().isDocumentUnsaved(partDocument))
            assertTrue(fixture.project.service<ForwardDeclarationAnalysis>().targets(shader).isEmpty())
        }
    }

    @Test
    @Timeout(60)
    fun verifiesCompilerTypesAgainAfterAnUnsavedHeaderEdit() {
        val fixture = NativeServerSupport.isolatedFixture("ForwardDeclarationsWithHeader")
        val source = """
            #include "types.slangh"
            float pair(Scalar value);
            float pair(float input) { return input; }
            int stable(int value);
            int stable(int input) { return input; }
        """.trimIndent()
        withSlangd(fixture) {
            lateinit var shader: PsiFile
            lateinit var header: PsiFile
            NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                shader = fixture.addFileToProject("uses_header.slang", source)
                header = fixture.addFileToProject("types.slangh", "typealias Scalar = float;\n")
                shader.virtualFile.parent.path
            }

            val stable = setOf(source.indexOf("stable"), source.lastIndexOf("stable"))
            val pair = setOf(source.indexOf("pair"), source.lastIndexOf("pair"))
            assertEquals(stable + pair, semanticMarkers(fixture, shader).keys)
            val shaderDocument = shader.fileDocument
            val shaderStamp = shaderDocument.modificationStamp
            val headerDocument = header.fileDocument
            WriteCommandAction.runWriteCommandAction(fixture.project) {
                val type = headerDocument.text.indexOf("float")
                headerDocument.replaceString(type, type + "float".length, "half")
                PsiDocumentManager.getInstance(fixture.project).commitDocument(headerDocument)
            }

            assertTrue(FileDocumentManager.getInstance().isDocumentUnsaved(headerDocument))
            val analysis = fixture.project.service<ForwardDeclarationAnalysis>()
            assertTrue(analysis.targets(shader).isEmpty())
            PlatformTestUtil.waitWithEventsDispatching(
                "The header edit invalidates the alias-based pair",
                { analysis.targets(shader).keys == stable },
                15,
            )
            assertEquals(shaderStamp, shaderDocument.modificationStamp)
        }
    }

    @Test
    @Timeout(60)
    fun nativeMarkersNavigateBothWaysAcrossUnopenedModuleFiles() {
        val fixture = NativeServerSupport.isolatedFixture("ForwardDeclarationModule")
        withSlangd(fixture) {
            lateinit var primary: PsiFile
            lateinit var implementation: PsiFile
            NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                primary = fixture.addFileToProject(
                    "base-materials.slang",
                    """
                    #language slang 2026
                    module base_materials;
                    __include "parts/shared.slang";
                    namespace Color {
                        float gloss(float value = 0);
                        float gloss(int value);
                        float missing(float value);
                    }
                    """.trimIndent(),
                )
                fixture.addFileToProject(
                    "parts/shared.slang",
                    """
                    implementing "base_materials.slang";
                    __include surface;
                    """.trimIndent(),
                )
                implementation = fixture.addFileToProject(
                    "parts/surface.slang",
                    """
                    implementing base_materials;
                    namespace Color {
                        float gloss(int number) { return number; }
                        func gloss(input: float) -> float { return input; }
                    }
                    """.trimIndent(),
                )
                fixture.addFileToProject(
                    "unrelated.slang",
                    "module unrelated;\nnamespace Color { float missing(float value) { return value; } }",
                )
                fixture.addFileToProject(
                    "other/base-materials.slang",
                    "module base_materials;\nnamespace Color { float gloss(float value) { return value; } }",
                )
                fixture.addFileToProject(
                    "detached.slang",
                    "implementing base_materials;\nnamespace Color { float missing(float value) { return value; } }",
                )
                primary.virtualFile.parent.path
            }

            val editors = FileEditorManager.getInstance(fixture.project)
            assertTrue(!editors.isFileOpen(implementation.virtualFile))
            val forward = semanticMarkers(fixture, primary)
            val first = primary.text.indexOf("gloss(float")
            val second = primary.text.indexOf("gloss(int")
            val floatBody = implementation.text.indexOf("gloss(input")
            val intBody = implementation.text.indexOf("gloss(int")
            assertEquals(setOf(first, second), forward.keys)
            assertTarget(forward.getValue(first), implementation, floatBody)
            assertTarget(forward.getValue(second), implementation, intBody)
            assertEquals("gloss", forward.getValue(first).element?.text)
            click(fixture, forward.getValue(first))
            PlatformTestUtil.waitWithEventsDispatching(
                "Gutter click opens the function body",
                { editors.selectedFiles.firstOrNull() == implementation.virtualFile },
                5,
            )
            assertEquals(floatBody, editors.selectedTextEditor?.caretModel?.offset)

            val backward = semanticMarkers(fixture, implementation)
            assertEquals(setOf(floatBody, intBody), backward.keys)
            assertTarget(backward.getValue(floatBody), primary, first)
            assertTarget(backward.getValue(intBody), primary, second)
            click(fixture, backward.getValue(floatBody))
            PlatformTestUtil.waitWithEventsDispatching(
                "Gutter click opens the forward declaration",
                { editors.selectedFiles.firstOrNull() == primary.virtualFile },
                5,
            )
            assertEquals(first, editors.selectedTextEditor?.caretModel?.offset)

            val implementationDocument = implementation.fileDocument
            WriteCommandAction.runWriteCommandAction(fixture.project) {
                val type = implementation.text.indexOf("input: float") + "input: ".length
                implementationDocument.replaceString(type, type + "float".length, "half")
                PsiDocumentManager.getInstance(fixture.project).commitDocument(implementationDocument)
            }
            assertEquals(setOf(second), semanticMarkers(fixture, primary).keys)
        }
    }

    @Test
    @Timeout(60)
    fun pairsGenericAndMemberSignaturesWithoutLinkingUsesOrAmbiguousBodies() {
        val fixture = NativeServerSupport.isolatedFixture("ForwardDeclarationOverloads")
        withSlangd(fixture) {
            val source = """
                namespace Outer.Inner {
                    T convert<T>(T value, float weights[2]);
                }
                namespace Outer {
                    namespace Inner {
                        func convert<U>(input: U, array: float[2]) -> U { return input; }
                    }
                }
                struct State {
                    [mutating] float read(in float value);
                    [mutating] float read(float input) { return input; }
                }
                struct Unrelated {
                    [mutating] float read(float input);
                }
                float duplicate(float value);
                float duplicate(float input) { return input; }
                float duplicate(float another) { return another; }
                float repeated(float value);
                float repeated(float input);
                float repeated(float body) { return body; }
                void call(State state) {
                    state.read(1);
                }
            """.trimIndent()
            lateinit var file: PsiFile
            NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                file = fixture.addFileToProject("local.slang", source)
                file.virtualFile.parent.path
            }
            val links = semanticMarkers(fixture, file)
            val genericPrototype = source.indexOf("convert<T>")
            val genericBody = source.indexOf("convert<U>")
            val memberPrototype = source.indexOf("read(in")
            val memberBody = source.indexOf("read(float")
            val firstRepeated = source.indexOf("repeated(float value")
            val secondRepeated = source.indexOf("repeated(float input")
            val repeatedBody = source.indexOf("repeated(float body")
            assertEquals(
                setOf(genericPrototype, genericBody, memberPrototype, memberBody, firstRepeated, secondRepeated, repeatedBody),
                links.keys,
            )
            assertTarget(links.getValue(genericPrototype), file, genericBody)
            assertTarget(links.getValue(memberBody), file, memberPrototype)
            assertEquals(
                setOf(firstRepeated, secondRepeated),
                links.getValue(repeatedBody).createGotoRelatedItems().map { it.element?.textOffset }.toSet(),
            )
        }
    }

    @Test
    @Timeout(90)
    fun usesServerScopesAndCanonicalTypesInsteadOfSourceSpelling() {
        val fixture = NativeServerSupport.isolatedFixture("SemanticForwardDeclarations")
        val source = """
            typealias Scalar = float;
            Scalar aliasPair(Scalar value);
            float aliasPair(float input) { return input; }
            float vectorPair(float3 value);
            float vectorPair(vector<float, 3> input) { return input.x; }
            int integerPair(int32_t value);
            int integerPair(int input) { return input; }
            #define MY_TYPE float
            float macroPair(MY_TYPE value);
            float macroPair(float input) { return input; }
            interface IValue {}
            float constrained<T : IValue>(T value);
            float constrained<U>(U input) where U : IValue { return 1; }
            Scalar genericAlias<T>(T value, Scalar input);
            float genericAlias<U>(U value, float input) { return input; }
            namespace Tools.Color { float scopedPair(float value); }
            namespace Tools { namespace Color { float scopedPair(float input) { return input; } } }
            struct ColorValue { float value; };
            ColorValue operator+(ColorValue left, ColorValue right);
            ColorValue operator+(ColorValue first, ColorValue second) { return ColorValue(first.value + second.value); }
            float activePair(float value);
            #if 1
            float activePair(float input) { return input; }
            #endif
            #if 1
            namespace Hidden {
            #endif
            float unrelated(float value);
            #if 1
            }
            #endif
            float unrelated(float input) { return input; }
            float unresolved(MissingType value);
            float unresolved(MissingType input) { return 1; }
        """.trimIndent()

        withSlangd(fixture) {
            lateinit var file: PsiFile
            NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                file = fixture.addFileToProject("semantic.slang", source)
                file.virtualFile.parent.path
            }
            val links = semanticMarkers(fixture, file)
            val signatures = listOf(
                "aliasPair(Scalar value)" to "aliasPair(float input)",
                "vectorPair(float3 value)" to "vectorPair(vector<float, 3> input)",
                "integerPair(int32_t value)" to "integerPair(int input)",
                "macroPair(MY_TYPE value)" to "macroPair(float input)",
                "constrained<T" to "constrained<U",
                "genericAlias<T" to "genericAlias<U",
                "scopedPair(float value)" to "scopedPair(float input)",
                "+(ColorValue left" to "+(ColorValue first",
                "activePair(float value)" to "activePair(float input)",
            )
            assertEquals(signatures.size * 2, links.size)
            for ((prototype, implementation) in signatures) {
                val declarationOffset = source.indexOf(prototype)
                val bodyOffset = source.indexOf(implementation)
                assertTarget(links.getValue(declarationOffset), file, bodyOffset)
                assertTarget(links.getValue(bodyOffset), file, declarationOffset)
            }
        }
    }

    @Test
    @Timeout(90)
    fun followsActiveServerResolvedIncludesEvenWhenModuleAndFilenameDiffer() {
        val fixture = NativeServerSupport.isolatedFixture("SemanticModuleDeclarations")
        withSlangd(fixture) {
            lateinit var primary: PsiFile
            lateinit var body: PsiFile
            lateinit var declarations: PsiFile
            NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                primary = fixture.addFileToProject(
                    "entry.slang",
                    """
                    module atypical;
                    #if 0
                    __include inactive;
                    #endif
                    #if 1
                    __include body;
                    __include declarations;
                    #endif
                    float surface(float value);
                    """.trimIndent(),
                )
                body = fixture.addFileToProject(
                    "body.slang",
                    "implementing atypical;\nfloat surface(float input) { return input; }\n",
                )
                declarations = fixture.addFileToProject(
                    "declarations.slang",
                    "implementing atypical;\nfloat surface(float extra);\n",
                )
                fixture.addFileToProject(
                    "inactive.slang",
                    "implementing atypical;\nfloat surface(float input) { return input * 2; }\n",
                )
                primary.virtualFile.parent.path
            }
            val prototype = primary.text.indexOf("surface")
            val implementation = body.text.indexOf("surface")
            val forward = semanticMarkers(fixture, primary)
            assertTarget(forward.getValue(prototype), body, implementation)
            val secondary = declarations.text.indexOf("surface")
            val otherForward = semanticMarkers(fixture, declarations)
            assertTarget(otherForward.getValue(secondary), body, implementation)
            val analysis = fixture.project.service<ForwardDeclarationAnalysis>()
            FileEditorManager.getInstance(fixture.project).openFile(primary.virtualFile, false)
            PlatformTestUtil.waitWithEventsDispatching(
                "Both open files have verified forward declarations",
                { prototype in analysis.targets(primary) && secondary in analysis.targets(declarations) },
                15,
            )
            assertSame(
                analysis.targets(primary).getValue(prototype).locations,
                analysis.targets(declarations).getValue(secondary).locations,
            )
            val backward = semanticMarkers(fixture, body)
            assertEquals(
                setOf(primary.virtualFile to prototype, declarations.virtualFile to secondary),
                backward.getValue(implementation).createGotoRelatedItems().map { item ->
                    val target = checkNotNull(item.element)
                    target.containingFile.virtualFile to target.textOffset
                }.toSet(),
            )
        }
    }

    @Test
    fun doesNotShowGutterMarkersWithoutSlangd() {
        val fixture = NativeServerSupport.isolatedFixture("ForwardDeclarationsWithoutSlangd")
        withSlangd(fixture) {
            NativeServerSupport.disable(fixture.project)
            fixture.configureByText("local.slang", "float pair(float value);\nfloat pair(float input) { return input; }\n")
            assertNull(runningSlangClient(fixture.project))
            assertTrue(markers(fixture).isEmpty())
        }
    }

    @Test
    fun cachedLocationsAcceptReloadedSavedTextButRejectAnEditedBuffer() {
        val fixture = NativeServerSupport.isolatedFixture("ForwardDeclarationSourceVersion")
        withSlangd(fixture) {
            val source = fixture.addFileToProject("source.slang", "float pair(float value);\n")
            val file = source.virtualFile
            val documents = FileDocumentManager.getInstance()
            val document = checkNotNull(documents.getDocument(file))
            val previousStamp = document.modificationStamp - 1
            val saved = ForwardDeclarationAnalysis.SourceVersion(file, previousStamp, file.modificationStamp)
            assertFalse(documents.isDocumentUnsaved(document))
            assertTrue(saved.matches(document))
            assertFalse(saved.copy(savedStamp = null).matches(document))

            WriteCommandAction.runWriteCommandAction(fixture.project) {
                document.insertString(0, "\n")
            }
            assertTrue(documents.isDocumentUnsaved(document))
            assertFalse(saved.matches(document))
        }
    }

    private fun withSlangd(fixture: CodeInsightTestFixture, run: () -> Unit) {
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait(run)
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    private fun semanticMarkers(fixture: CodeInsightTestFixture, file: PsiFile): Map<Int?, RelatedItemLineMarkerInfo<*>> {
        fixture.configureFromExistingVirtualFile(file.virtualFile)
        FileEditorManager.getInstance(fixture.project).openFile(file.virtualFile, true)
        PlatformTestUtil.waitWithEventsDispatching("slangd starts", { runningSlangClient(fixture.project) != null }, 15)
        val analysis = fixture.project.service<ForwardDeclarationAnalysis>()
        var rendered = emptyList<RelatedItemLineMarkerInfo<*>>()
        PlatformTestUtil.waitWithEventsDispatching(
            "slangd verifies forward declarations in ${file.name}",
            {
                val targets = analysis.targets(file)
                if (targets.isEmpty()) return@waitWithEventsDispatching false

                val gutters = fixture.findGuttersWithAsyncRefresh()
                // Highlighting can load files into the VFS and invalidate the completed analysis.
                if (analysis.targets(file) !== targets) return@waitWithEventsDispatching false

                rendered = markers(fixture, gutters)
                true
            },
            15,
        )
        return rendered.associateBy { it.element?.textOffset }
    }

    private fun markers(
        fixture: CodeInsightTestFixture,
        rendered: List<GutterMark> = fixture.findGuttersWithAsyncRefresh(),
    ): List<RelatedItemLineMarkerInfo<*>> {
        val tooltips = setOf(
            SlangBundle.message("gutter.forward.declarations.to.declaration"),
            SlangBundle.message("gutter.forward.declarations.to.body"),
        )
        val gutters = rendered.filterIsInstance<GutterIconRenderer>()
            .filter { it.tooltipText in tooltips }
        val markers = mutableListOf<RelatedItemLineMarkerInfo<*>>()
        val leaves = PsiTreeUtil.collectElements(fixture.file) { it.firstChild == null }
        ForwardDeclarationMarkers().collectNavigationMarkers(leaves.toList(), markers, false)
        assertEquals(markers.mapNotNull { it.lineMarkerTooltip }.sorted(), gutters.mapNotNull { it.tooltipText }.sorted())
        return markers
    }

    private fun assertTarget(marker: RelatedItemLineMarkerInfo<*>, file: PsiFile, offset: Int) {
        val target = marker.createGotoRelatedItems().single().element
        assertNotNull(target)
        assertEquals(file.virtualFile, target?.containingFile?.virtualFile)
        assertEquals(offset, target?.textOffset)
    }

    private fun <T : PsiElement> click(fixture: CodeInsightTestFixture, marker: RelatedItemLineMarkerInfo<T>) {
        val event = MouseEvent(
            fixture.editor.contentComponent, MouseEvent.MOUSE_CLICKED, System.currentTimeMillis(),
            0, 0, 0, 1, false, MouseEvent.BUTTON1,
        )
        checkNotNull(marker.navigationHandler).navigate(event, checkNotNull(marker.element))
    }
}
