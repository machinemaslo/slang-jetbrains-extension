package slanglsp.editor.documentation

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.SlangBundle
import slanglsp.TestDependencies
import slanglsp.editor.NativeServerSupport

internal class ShaderInterfaceHoverTest {
    @Test
    fun hoverShowsShaderInterfaceDeclarationsWithoutWaitingForSlangd() {
        val source = """
            [[vk::binding(3, 3)]]
            StructuredBuffer<uint2, Std430DataLayout> lighting_tags;
            [vk :: binding(4)] SamplerState vulkanSampler;
            Texture2D<float4> textures[4] : register(t0, space1);
            RWTexture2D<float4> outputTexture : register(u0);
            SamplerState textureSampler : register(s0);
            [[vk::binding(2, 1)]] cbuffer Globals : register(space2, b0) { float gain; }
            ParameterBlock<Material> material : register(space4);
            #define BINDING_SLOT(a, b) ((a) + (b))
            [[vk::binding(BINDING_SLOT(1, 2), MATERIAL_SET)]] Texture2D materialTexture;
            [shader("compute")]
            [numthreads(8, 8, 1)]
            void main(uint3 id : SV_DispatchThreadID) {
                uint2 value = lighting_tags[id.x];
            }
            [shader("pixel")] float4 pixelMain() : SV_Target { return 1; }
            void helper() {}
        """.trimIndent()

        val fixture = NativeServerSupport.isolatedFixture("ShaderInterfaceHover")
        runInEdtAndWait { fixture.setUp() }
        try {
            lateinit var file: PsiFile
            runInEdtAndWait {
                file = fixture.addFileToProject("lighting.slang", source)
            }
            runReadActionBlocking {
                val provider = NativeDocumentationTargetProvider()
                val hover = HoverDocumentationProvider()
                val resourceBinding = SlangBundle.message("documentation.shader.resource.binding")
                val entryPoint = SlangBundle.message("documentation.shader.entry.point")
                val declarations = mapOf(
                    "lighting_tags" to listOf(
                        resourceBinding,
                        "[[vk::binding(3, 3)]]",
                        "StructuredBuffer<uint2, Std430DataLayout> lighting_tags",
                        SlangBundle.message("documentation.shader.binding.vulkan", "3", "3"),
                    ),
                    "vulkanSampler" to listOf(SlangBundle.message("documentation.shader.binding.vulkan", "0", "4")),
                    "textures" to listOf(
                        resourceBinding,
                        "Texture2D<float4> textures[4] : register(t0, space1)",
                        SlangBundle.message("documentation.shader.binding.directx", "t0", "1"),
                    ),
                    "outputTexture" to listOf(SlangBundle.message("documentation.shader.binding.directx", "u0", "0")),
                    "textureSampler" to listOf(SlangBundle.message("documentation.shader.binding.directx", "s0", "0")),
                    "Globals" to listOf(
                        "[[vk::binding(2, 1)]] cbuffer Globals : register(space2, b0)",
                        SlangBundle.message("documentation.shader.binding.vulkan", "1", "2"),
                        SlangBundle.message("documentation.shader.binding.directx", "b0", "2"),
                    ),
                    "material :" to listOf(SlangBundle.message("documentation.shader.binding.directx.space", "4")),
                    "materialTexture" to listOf(
                        SlangBundle.message("documentation.shader.binding.vulkan", "MATERIAL_SET", "BINDING_SLOT(1, 2)"),
                    ),
                    "main" to listOf(
                        entryPoint, """[shader("compute")]""", "[numthreads(8, 8, 1)]", "void main(uint3 id : SV_DispatchThreadID)",
                    ),
                    "pixelMain" to listOf(entryPoint, """[shader("pixel")] float4 pixelMain() : SV_Target"""),
                )
                for ((symbol, description) in declarations) {
                    val offset = source.indexOf(symbol) + 1
                    assertEquals(1, provider.documentationTargets(file, offset).size, symbol)

                    val leaf = checkNotNull(file.findElementAt(offset))
                    val html = checkNotNull(hover.generateDoc(leaf, leaf))
                    if (symbol == "Globals") {
                        assertBindingDetails(
                            html,
                            SlangBundle.message("documentation.shader.binding.vulkan", "1", "2"),
                            SlangBundle.message("documentation.shader.binding.directx", "b0", "2"),
                        )
                    }
                    val text = StringUtil.unescapeXmlEntities(
                        html.replace(Regex("<[^>]*>"), "").replace("&#32;", " ").replace("&nbsp;", " "),
                    )
                    for (line in description) {
                        assertTrue(text.contains(line), text)
                    }
                }

                val offsets = listOf(
                    source.indexOf("helper"), source.lastIndexOf("lighting_tags"), source.indexOf("StructuredBuffer"),
                )
                for (offset in offsets) {
                    assertTrue(
                        provider.documentationTargets(file, offset).isNotEmpty(),
                        "Expected a documentation target at $offset",
                    )
                }
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun hoverShowsBindingDetailsAtTheResolvedResourceUsage() {
        val resources = """
            module resources;

            /** Output buffer shared by both targets. */
            [[vk::binding(3, 1)]]
            public RWStructuredBuffer<uint> outputValues : register(u0, space2);
        """.trimIndent()
        val source = """
            import resources;

            StructuredBuffer<uint> inputValues : register(t1, space3);

            [shader("compute")]
            [numthreads(1, 1, 1)]
            void copyValues(uint3 id : SV_DispatchThreadID)
            {
                outputValues[id.x] = inputValues[id.x];
            }

            uint echo(uint outputValues)
            {
                return outputValues;
            }
        """.trimIndent()

        val fixture = NativeServerSupport.isolatedFixture("ResourceBindingUsageHover")
        runInEdtAndWait { fixture.setUp() }
        try {
            lateinit var file: PsiFile
            lateinit var resourceFile: PsiFile
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    resourceFile = fixture.addFileToProject("resources.slang", resources)
                    file = fixture.addFileToProject("copy.slang", source)
                    fixture.tempDirPath
                }
                fixture.openFileInEditor(file.virtualFile)
            }
            NativeServerSupport.awaitLiveSymbols(file)

            val use = source.indexOf("outputValues[id.x]")
            val outputPage = checkNotNull(NativeHoverDocumentation.page(file, use))
            assertBindingDetails(
                outputPage.html,
                SlangBundle.message("documentation.shader.binding.vulkan", "1", "3"),
                SlangBundle.message("documentation.shader.binding.directx", "u0", "2"),
            )
            assertTrue(outputPage.html.contains("Output buffer shared by both targets."), outputPage.html)
            assertSame(outputPage, NativeHoverDocumentation.page(file, use + 2))

            runInEdtAndWait {
                // Edits can notify listeners without replacing the active scheme.
                ApplicationManager.getApplication().messageBus.syncPublisher(EditorColorsManager.TOPIC)
                    .globalSchemeChange(EditorColorsManager.getInstance().globalScheme)
            }
            val refreshed = checkNotNull(NativeHoverDocumentation.page(file, use))
            assertNotSame(outputPage, refreshed)
            assertEquals(outputPage.html, refreshed.html)
            assertSame(refreshed, NativeHoverDocumentation.page(file, use))

            runInEdtAndWait {
                val documents = PsiDocumentManager.getInstance(fixture.project)
                val document = checkNotNull(documents.getDocument(resourceFile))
                val binding = resources.indexOf("3, 1")
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    document.replaceString(binding, binding + 1, "7")
                }
                documents.commitDocument(document)
            }
            val updated = checkNotNull(NativeHoverDocumentation.html(file, use))
            assertBindingDetails(updated, SlangBundle.message("documentation.shader.binding.vulkan", "1", "7"))

            val input = checkNotNull(NativeHoverDocumentation.html(file, source.indexOf("inputValues[id.x]")))
            assertBindingDetails(input, SlangBundle.message("documentation.shader.binding.directx", "t1", "3"))

            val shadow = checkNotNull(NativeHoverDocumentation.html(file, source.lastIndexOf("outputValues")))
            assertFalse(shadow.contains(SlangBundle.message("documentation.shader.resource.binding")), shadow)
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    private fun assertBindingDetails(html: String, vararg details: String) {
        val definition = html.substringAfter("<pre>", "").substringBefore("</pre>")
        val spacing = definition.indexOf("<br><br>${details.first()}")
        assertTrue(spacing >= 0, html)
        assertFalse(html.contains("border-top:") || html.contains("<hr"), html)
        for (detail in details) {
            assertTrue(definition.indexOf(detail) > spacing, html)
        }
    }
}
