package slanglsp.editor.navigation

import com.intellij.codeInsight.daemon.RelatedItemLineMarkerInfo
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.runInEdtAndWait
import java.awt.event.MouseEvent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import slanglsp.SlangBundle
import slanglsp.TestDependencies
import slanglsp.editor.NativeServerSupport
import slanglsp.server.nativeclient.runningSlangClient

internal class ForwardDeclarationMarkersTest {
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
                    #endif
                    float surface(float value);
                    """.trimIndent(),
                )
                body = fixture.addFileToProject(
                    "body.slang",
                    "implementing atypical;\nfloat surface(float input) { return input; }\n",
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
            val backward = semanticMarkers(fixture, body)
            assertTarget(backward.getValue(implementation), primary, prototype)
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
        PlatformTestUtil.waitWithEventsDispatching(
            "slangd verifies forward declarations in ${file.name}",
            { analysis.targets(file).isNotEmpty() },
            15,
        )
        return markers(fixture).associateBy { it.element?.textOffset }
    }

    private fun markers(fixture: CodeInsightTestFixture): List<RelatedItemLineMarkerInfo<*>> {
        val tooltips = setOf(
            SlangBundle.message("gutter.forward.declarations.to.declaration"),
            SlangBundle.message("gutter.forward.declarations.to.body"),
        )
        val gutters = fixture.findAllGutters().filterIsInstance<GutterIconRenderer>()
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
