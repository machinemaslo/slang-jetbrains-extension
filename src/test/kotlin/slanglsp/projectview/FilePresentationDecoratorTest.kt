package slanglsp.projectview

import com.intellij.icons.AllIcons
import com.intellij.ide.projectView.ViewSettings
import com.intellij.ide.projectView.impl.nodes.PsiFileNode
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.IconLoader
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.icons.RowIcon
import com.intellij.util.IconUtil
import com.intellij.util.ui.JBUI
import java.awt.image.BufferedImage
import javax.swing.Icon
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import slanglsp.SlangBundle
import slanglsp.language.NodeIcons
import slanglsp.language.SlangFileType
import slanglsp.replaceAllText

internal class FilePresentationDecoratorTest {
    @BeforeEach
    fun enableIconLoading() {
        // The platform returns a 1px placeholder when icon loading is disabled in headless mode.
        IconLoader.activate()
    }

    @Test
    fun registeredDecoratorAddsABoldBracketedSuffixAndUpdatesAfterEditing() {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val fixture = factory.createCodeInsightFixture(factory.createLightFixtureBuilder("EntryPointView").fixture)
        runInEdtAndWait { fixture.setUp() }

        try {
            lateinit var file: PsiFile
            runInEdtAndWait {
                file = fixture.addFileToProject("lighting.slang", """[shader("compute")] void main() {}""")
            }
            val node = runReadActionBlocking { PsiFileNode(fixture.project, file, ViewSettings.DEFAULT) }

            fun labels(): List<Pair<String, SimpleTextAttributes>> = runReadActionBlocking {
                node.update()
                assertEquals("lighting.slang", node.presentation.presentableText)
                node.presentation.coloredText.map { it.text to it.attributes }
            }

            fun edit(text: String) = runInEdtAndWait {
                val manager = PsiDocumentManager.getInstance(fixture.project)
                val document = checkNotNull(manager.getDocument(file))
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    document.replaceAllText(text)
                }
                manager.commitDocument(document)
            }

            assertEquals(
                listOf(
                    "lighting.slang" to SimpleTextAttributes.REGULAR_ATTRIBUTES,
                    " [compute]" to SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES,
                ),
                labels(),
            )
            assertEquals(SlangBundle.message("project.view.shader.entry.points"), node.presentation.tooltip)
            assertBadgedSourceIcon(file, NodeIcons.entryPointFile)

            edit("""module lighting; [shader("vertex")] float4 main() : SV_Position { return 0; }""")
            assertEquals(" [vertex]" to SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES, labels().last())
            assertEquals(SlangBundle.message("project.view.primary.module"), node.presentation.tooltip)
            assertBadgedSourceIcon(file, NodeIcons.entryPointFile)

            edit(
                """
                implementing lighting;
                [shader("vertex")] float4 vs() : SV_Position { return 0; }
                [shader("fragment")] float4 ps() : SV_Target { return 0; }
                """.trimIndent(),
            )
            assertEquals(" [vertex, fragment]" to SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES, labels().last())
            assertEquals(SlangBundle.message("project.view.module.implementation"), node.presentation.tooltip)
            assertBadgedSourceIcon(file, NodeIcons.entryPointFile)

            edit("void main() {}")
            assertTrue(labels().isEmpty(), "Unannotated files should retain their normal presentation")
            assertNull(node.presentation.tooltip)
            assertPlainSourceIcon(file)
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun nativeFileIconsFollowDeclarationsAndKeepMixedSourcesAndHeadersDistinct() {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val fixture = factory.createCodeInsightFixture(factory.createLightFixtureBuilder("SlangFileIcons").fixture)
        runInEdtAndWait { fixture.setUp() }

        try {
            val plainFiles = listOf(
                "implementing/same_file.slang" to "struct Payload {}; void helper() {}",
                "implementing/surfaces.slang" to """module surfaces; __include "surface-implementation.slang";""",
                "implementing/surface-implementation.slang" to
                    "implementing surfaces; namespace Preview { float3 tint(float3 color) { return color; } }",
                "conditional.slang" to "#if USE_A\nmodule a;\n#endif",
                "helpers.slang" to "import lighting; public func square(x: float) -> float { return x * x; }",
                "library.slang" to "float length() {} void helper() {}",
                "globals.slang" to "float value = sin(1);",
                "buffers.slang" to "cbuffer Globals : register(b0) { float value; }",
                "internal.slang" to "internal struct Data {}; internal void helper() {}",
                "mixedInternal.slang" to "module mixedInternal; struct Data {}; internal void helper() {}",
                "mixedPublic.slang" to "module mixedPublic; public struct Data {}; public void helper() {}",
            )
            for ((name, text) in plainFiles) {
                lateinit var file: PsiFile
                runInEdtAndWait { file = fixture.addFileToProject(name, text) }
                assertPlainSourceIcon(file)
            }

            val badgedFiles = listOf(
                Triple("main.slang", """[shader("compute")] void main() {} void helper() {}""", NodeIcons.entryPointFile),
                Triple("material.slang", "module material; public struct Material<T> : ISurface<T> {};", NodeIcons.structFile),
                Triple("surface.slang", "implementing surfaces; public interface ISurface {}", NodeIcons.interfaceFile),
                Triple("mode.slang", "enum class TonemapMode : uint { Linear, Filmic }", NodeIcons.enumFile),
                Triple("renderer.slang", "public class Renderer {}", NodeIcons.classFile),
                Triple("payloadA.slang", "module payloadA; public struct Payload {}; void helper() {}", NodeIcons.structFile),
                Triple(
                    "payloadB.slang",
                    "module payloadB; public struct Payload {}; internal void helper() {}",
                    NodeIcons.structFile,
                ),
                Triple(
                    "payload.slang",
                    """
                    typealias Scalar = float;
                    internal void helper() {}
                    public struct Payload { float value; };
                    internal struct Details {};
                    typedef float Sample;
                    """.trimIndent(),
                    NodeIcons.structFile,
                ),
                Triple(
                    "data.slang",
                    """
                    #if 0
                    [shader("compute")] void disabled() {}
                    #else
                    internal struct Data {};
                    #endif
                    """.trimIndent(),
                    NodeIcons.structFile,
                ),
            )
            for ((name, text, expected) in badgedFiles) {
                lateinit var file: PsiFile
                runInEdtAndWait { file = fixture.addFileToProject(name, text) }
                assertBadgedSourceIcon(file, expected)
            }

            runInEdtAndWait {
                val header = fixture.addFileToProject("options.slangh", "struct Options {}")
                assertSame(AllIcons.FileTypes.H, fileIcon(header))
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    private fun fileIcon(file: PsiFile): Icon = IconUtil.computeFileIcon(file.virtualFile, 0, file.project)

    private fun assertPlainSourceIcon(file: PsiFile) = runReadActionBlocking {
        assertSame(SlangFileType.icon, fileIcon(file), file.name)
        assertSame(SlangFileType.icon, projectNodeIcon(file), file.name)
    }

    private fun assertBadgedSourceIcon(file: PsiFile, expected: Icon) = runReadActionBlocking {
        val icon = fileIcon(file)
        assertSame(expected, icon, file.name)
        assertEquals(JBUI.scale(16), icon.iconWidth, file.name)
        assertEquals(JBUI.scale(16), icon.iconHeight, file.name)
        assertSame(icon, projectNodeIcon(file), file.name)
    }

    private fun projectNodeIcon(file: PsiFile): Icon {
        val node = PsiFileNode(file.project, file, ViewSettings.DEFAULT)
        node.update()
        // The headless fixture uses a non-painting row icon around the real node icon.
        val row = node.presentation.getIcon(false) as RowIcon
        return checkNotNull(row.getIcon(0))
    }

    @Test
    fun projectNodePaintsBothBadgeColorsOverTheCenteredGlyphInEachTheme() {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val fixture = factory.createCodeInsightFixture(factory.createLightFixtureBuilder("SlangIconPainting").fixture)
        runInEdtAndWait { fixture.setUp() }

        try {
            lateinit var file: PsiFile
            runInEdtAndWait { file = fixture.addFileToProject("payload.slang", "struct Payload {};") }
            val icon = runReadActionBlocking { projectNodeIcon(file) }

            runInEdtAndWait {
                val badgeColors = listOf(0xFFE58B5B.toInt(), 0xFF42B9C4.toInt())
                val variants = listOf(
                    icon to NodeIcons.struct,
                    IconLoader.getDarkIcon(icon, true) to IconLoader.getDarkIcon(NodeIcons.struct, true),
                )
                for ((variant, base) in variants) {
                    val image = render(variant)
                    val baseImage = render(base)
                    for (y in 0 until image.height) {
                        val width = if (y < JBUI.scale(8)) image.width else JBUI.scale(7)
                        for (x in 0 until width) {
                            assertEquals(baseImage.getRGB(x, y), image.getRGB(x, y), "Original glyph at ($x, $y)")
                        }
                    }

                    val badgePixels = JBUI.scale(8) until JBUI.scale(16)
                    val colors = buildSet {
                        for (y in badgePixels) {
                            for (x in badgePixels) {
                                add(image.getRGB(x, y))
                            }
                        }
                    }
                    assertTrue(colors.containsAll(badgeColors), "Both badge colors must be visible in $variant")
                }
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    private fun render(icon: Icon): BufferedImage {
        val image = BufferedImage(icon.iconWidth, icon.iconHeight, BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        try {
            icon.paintIcon(null, graphics, 0, 0)
        } finally {
            graphics.dispose()
        }
        return image
    }

    @Test
    fun projectViewActionJumpsToTheDeclaredShaderFunction() {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val fixture = factory.createCodeInsightFixture(factory.createLightFixtureBuilder("ShaderEntryPointNavigation").fixture)
        runInEdtAndWait { fixture.setUp() }

        try {
            val text = """void helper() {} [shader("compute")] void dispatch() {}"""
            runInEdtAndWait {
                val file = fixture.configureByText("main.slang", text)
                val context = SimpleDataContext.builder()
                    .add(CommonDataKeys.PROJECT, fixture.project)
                    .add(CommonDataKeys.PSI_ELEMENT, file)
                    .build()
                val action = checkNotNull(ActionManager.getInstance().getAction("Slang.GotoShaderEntryPoint"))
                val event = AnActionEvent.createEvent(action, context, null, ActionPlaces.PROJECT_VIEW_POPUP, ActionUiKind.POPUP, null)
                ActionUtil.updateAction(action, event)
                assertTrue(event.presentation.isEnabledAndVisible)
                assertFalse(ActionUtil.performAction(action, event).isIgnored)
                assertEquals(text.indexOf("dispatch("), fixture.editor.caretModel.offset)
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
