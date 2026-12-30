package slanglsp.editor.documentation

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.ui.ColorUtil
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.SlangBundle
import slanglsp.TestDependencies
import slanglsp.build.BuildOptions
import slanglsp.build.MatrixLayout
import slanglsp.build.ShaderVariant
import slanglsp.editor.NativeServerSupport
import slanglsp.highlighting.SyntaxColors
import slanglsp.settings.project.ProjectSettings

internal class ShaderInterfaceHoverTest {
    @Test
    fun payloadSkipsInactiveDefinitionsAndRefreshesAfterHeaderEdits() {
        val fixture = NativeServerSupport.isolatedFixture("GuardedLayout")
        runInEdtAndWait {
            fixture.setUp()
            try {
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                val header = fixture.addFileToProject("active.slangh", "struct Tile { float weight; };")
                fixture.addFileToProject("disabled.slangh", "struct Tile { float2 weight; };")
                val shader = fixture.configureByText("main.slang", """
                    #if 0
                    #include "disabled.slangh"
                    #else
                    #include "active.slangh"
                    #endif
                    StructuredBuffer<Tile> tiles;
                """.trimIndent())
                val definition = HoverDefinition("StructuredBuffer<Tile> tiles", storage = ShaderStorage("buffer", "Tile"))
                fun payload() = definition.withLayout(checkNotNull(shader.findElementAt(shader.text.indexOf("tiles")))).layout
                assertEquals(4L, payload()?.size)
                val documents = PsiDocumentManager.getInstance(shader.project)
                val document = checkNotNull(documents.getDocument(header))
                WriteCommandAction.runWriteCommandAction(shader.project) {
                    document.replaceString(0, document.textLength, "struct Tile { float4 weight; };")
                    documents.commitDocument(document)
                }
                assertEquals(16L, payload()?.size)
            } finally {
                fixture.tearDown()
            }
        }
    }

    @Test
    fun sharedStructAndFieldFollowVariantWithoutSourceEdits() {
        val fixture = NativeServerSupport.isolatedFixture("SharedLayout")
        runInEdtAndWait {
            fixture.setUp()
            try {
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                val header = fixture.addFileToProject("types.slangh", """
                    struct Tile { float scale; float4 tint; float weight; };
                    struct Basis { float2x3 axes; float tail; };
                    struct Unbound { float value; };
                """.trimIndent())
                val shader = fixture.configureByText("main.slang", """
                    #include "types.slangh"
                    StructuredBuffer<Tile> tiles;
                    StructuredBuffer<Basis> bases;
                """.trimIndent())
                val settings = ProjectSettings.getInstance(header.project)
                val original = settings.state
                fun select(variant: ShaderVariant) {
                    settings.setState(original.copy(shaderBuilds = BuildOptions(variants = listOf(variant))))
                }
                fun token(name: String) = checkNotNull(header.findElementAt(header.text.indexOf(name)))
                fun layout(name: String) = checkNotNull(structLayoutDetails(token(name)))
                fun tint() = HoverDefinition("float4 tint", structOwner = "Tile")
                    .withLayout(token("tint"), shader.virtualFile).field

                assertEquals(48L, layout("Tile").size)
                assertEquals(16L, tint()?.member?.offset)
                assertEquals("spirv · std430 · column_major", layout("Basis").context)
                assertEquals(24L, layout("Basis").members.first { it.name == "tail" }.offset)
                select(ShaderVariant(matrixLayout = MatrixLayout.ROW_MAJOR))
                assertEquals(32L, layout("Basis").members.first { it.name == "tail" }.offset)
                assertEquals("spirv · std430 · row_major", layout("Basis").context)
                // slangc spirv-asm: OpMemberDecorate Offset 0/16/32, ArrayStride 48.
                select(ShaderVariant(target = "spirv-assembly"))
                val tile = layout("Tile")
                assertEquals(48L, tile.size)
                assertEquals(listOf(0L, 16L, 32L), tile.members.filter { it.name != null }.map { it.offset })
                assertEquals("spirv-asm · std430", tint()?.context)
                assertTrue(tile.agreesWithOffsets(mapOf("tint" to 16L, "weight" to 32L)))
                assertFalse(tile.agreesWithOffsets(mapOf("tint" to 4L)))
                // DXC's dxil-asm buffer definition reports offsets 0/4/20 and an element size of 24.
                for (target in listOf("dxil", "dxil-asm", "dxbc", "dxbc-asm")) {
                    val profile = if (target.startsWith("dxil")) "sm_6_6" else "sm_5_0"
                    select(ShaderVariant(target = target, profile = profile))
                    val directX = layout("Tile")
                    assertEquals(24L, directX.size, target)
                    assertEquals(listOf(0L, 4L, 20L), directX.members.map { it.offset }, target)
                    assertEquals(4L, tint()?.member?.offset, target)
                    assertEquals("$target · ScalarDataLayout", tint()?.context)
                }
                for (target in listOf("metal", "metallib-asm", "cpp", "cuda", "ptx", "llvm-shader-ir")) {
                    select(ShaderVariant(target = target, profile = ""))
                    assertEquals(target, settings.activeShaderVariant().target)
                    assertNull(structLayoutDetails(token("Tile")), target)
                    assertNull(structLayoutDetails(token("Unbound")), target)
                    assertNull(tint(), target)
                }
                settings.setState(original)
                assertEquals(48L, layout("Tile").size)
            } finally {
                fixture.tearDown()
            }
        }
    }

    @Test
    fun outputHoverFollowsEditorSemanticColors() {
        val fixture = NativeServerSupport.isolatedFixture("ShaderOutputColors")
        runInEdtAndWait {
            fixture.setUp()
            try {
                val code = "struct Output { float4 directEmission : SV_Target1; };"
                val file = fixture.configureByText("output.slang", code)
                val offset = code.indexOf("directEmission")
                val leaf = checkNotNull(file.findElementAt(offset))
                val declaration = checkNotNull(shaderInterfaceDeclaration(leaf))
                val original = declaration.html(file.project)
                assertTrue(original.startsWith("<div class=\"definition\"><pre>field<br>"), original)
                assertTrue(original.contains("Output"), original)
                assertFalse(original.contains("Shader interface"))
                assertTrue(original.contains(SlangBundle.message("documentation.shader.semantic.target")))
                val model = DocumentMarkupModel.forDocument(fixture.editor.document, file.project, true)
                val mark = model.addRangeHighlighter(
                    SyntaxColors.CONSTANT, offset, leaf.textRange.endOffset,
                    HighlighterLayer.ADDITIONAL_SYNTAX, HighlighterTargetArea.EXACT_RANGE,
                )
                try {
                    val html = declaration.html(file.project)
                    val color = fixture.editor.colorsScheme.getAttributes(SyntaxColors.CONSTANT).foregroundColor
                    val style = ColorUtil.toHtmlColor(checkNotNull(color))
                    assertTrue(Regex("""<span style="color:$style;[^"]*">directEmission</span>""").containsMatchIn(html), html)
                } finally {
                    model.removeHighlighter(mark)
                }
                assertEquals(original, declaration.html(file.project))
            } finally {
                fixture.tearDown()
            }
        }
    }

    @Test
    fun pushConstantDeclarationAndReferenceShareTheDefinition() {
        val source = """
            struct FillSettings { float scale; float weight; };
            /** Per-dispatch settings. */
            [[vk::push_constant]]
            ConstantBuffer<FillSettings> settings;
            float readScale() { return settings.scale; }
            struct Tile { float gain; float4 tint; float weight; };
            StructuredBuffer<Tile> tiles;
            float4 readTint() { return tiles[0].tint; }
            struct Exposure { float scale; };
            [shader("fragment")]
            float4 shade(uniform ConstantBuffer<Exposure> extra, uniform float factor) : SV_Target {
                return extra.scale * factor;
            }
        """.trimIndent()
        val fixture = NativeServerSupport.isolatedFixture("PushConstantDocumentation")
        runInEdtAndWait { fixture.setUp() }
        try {
            lateinit var file: PsiFile
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd())
                file = fixture.configureByText("push.slang", source)
            }
            NativeServerSupport.awaitLiveSymbols(file)
            val direct = runReadActionBlocking {
                val attribute = checkNotNull(file.findElementAt(source.indexOf("push_constant")))
                val attributeHtml = checkNotNull(HoverDocumentationProvider().generateDoc(attribute, attribute))
                assertTrue("<pre>attribute<br>" in attributeHtml && "Vulkan push constants" in attributeHtml, attributeHtml)
                val name = checkNotNull(file.findElementAt(source.indexOf("settings;")))
                checkNotNull(HoverDocumentationProvider().generateDoc(name, name))
            }
            val usage = checkNotNull(NativeServerSupport.awaitResult {
                NativeHoverDocumentation.html(file, source.indexOf("settings.scale"))
            })
            for (html in listOf(direct, usage)) {
                assertTrue(html.startsWith("<div class=\"definition\"><pre>global variable<br>"), html)
                assertEquals(1, Regex("push constant").findAll(html).count(), html)
                val plain = StringUtil.unescapeXmlEntities(html.replace(Regex("<[^>]+>"), "").replace("&#32;", " "))
                assertTrue("ConstantBuffer<FillSettings> settings" in plain, html)
                assertTrue("Storage: push constant" in plain, html)
                assertTrue("Size: 8" in plain && "Alignment: 4" in plain, html)
                assertTrue("Per-dispatch settings." in plain, html)
            }
            assertEquals(direct.substringBefore("</pre>"), usage.substringBefore("</pre>"))
            val parameterUse = checkNotNull(NativeServerSupport.awaitResult {
                NativeHoverDocumentation.html(file, source.indexOf("extra.scale"))
            })
            assertTrue("<pre>parameter<br>" in parameterUse, parameterUse)
            assertTrue("<b>Storage:</b> uniform buffer" in parameterUse, parameterUse)
            val use = source.lastIndexOf("factor")
            fun factorPage() = checkNotNull(NativeServerSupport.awaitResult {
                val page = NativeHoverDocumentation.page(file, use)
                page?.takeIf { it === NativeHoverDocumentation.page(file, use) }
            })
            val spirv = factorPage()
            assertTrue("push constant (SPIR-V default)" in spirv.html, spirv.html)
            val tint = source.lastIndexOf("tint")
            fun tintPage() = checkNotNull(NativeServerSupport.awaitResult {
                val page = NativeHoverDocumentation.page(file, tint)
                page?.takeIf { it === NativeHoverDocumentation.page(file, tint) }
            })
            val before = tintPage()
            assertTrue("spirv · std430" in before.html, before.html)
            runInEdtAndWait { selectDxil(file) }
            val after = tintPage()
            assertNotSame(before, after)
            assertTrue("dxil · ScalarDataLayout" in after.html, after.html)
            val settings = checkNotNull(NativeServerSupport.awaitResult {
                NativeHoverDocumentation.html(file, source.indexOf("settings.scale"))
            })
            assertTrue("<b>Storage:</b> uniform buffer" in settings, settings)
            assertTrue("dxil · DirectX cbuffer" in settings, settings)
            val dxil = factorPage()
            assertNotSame(spirv, dxil)
            assertTrue("<pre>parameter<br>" in dxil.html && "Storage:" !in dxil.html, dxil.html)
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    fun storageIsSeparateFromScopeAndTracksTheActiveTarget() {
        val source = """
            struct Settings { float gain; };
            ConstantBuffer<Settings> globals;
            [[vk::binding(3, 1)]] public ConstantBuffer<Settings> bound;
            [shader("fragment")]
            float4 shade(uniform Settings values, uniform ConstantBuffer<Settings> params,
                         uniform Texture2D<float4> image) : SV_Target { return values.gain; }
            float helper(uniform Settings ordinary) { return ordinary.gain; }
            float localCopy() { ConstantBuffer<Settings> local = globals; return local.gain; }
            [shader("fragment")]
            func modern(uniform named : ConstantBuffer<Settings>) -> float4 { return named.gain; }
        """.trimIndent()
        val fixture = NativeServerSupport.isolatedFixture("StorageDocumentation")
        runInEdtAndWait {
            fixture.setUp()
            try {
                val file = fixture.configureByText("storage.slang", source)
                fun declaration(name: String) = shaderInterfaceDeclaration(checkNotNull(file.findElementAt(source.indexOf(name))))
                fun html(name: String) = checkNotNull(declaration(name)) { name }.html(file.project)
                fun verify(name: String, heading: String, storage: String) {
                    val page = html(name)
                    assertTrue("<pre>$heading<br>" in page, page)
                    assertTrue("<b>Storage:</b> $storage" in page, page)
                }
                verify("globals;", "global variable", "uniform buffer")
                verify("bound;", "public global variable", "uniform buffer")
                assertBindingDetails(html("bound;"), "Vulkan", "3", "1")
                verify("params,", "parameter", "uniform buffer")
                verify("named :", "parameter", "uniform buffer")
                verify("values,", "parameter", "push constant (SPIR-V default)")
                assertNull(declaration("ordinary)"))
                assertNull(declaration("local ="))
                assertNull(declaration("image)"))
                val settings = ProjectSettings.getInstance(file.project)
                val original = settings.state
                val assembly = ShaderVariant(target = "spirv-asm", profile = "")
                settings.setState(original.copy(shaderBuilds = BuildOptions(variants = listOf(assembly))))
                verify("values,", "parameter", "push constant (SPIR-V default)")
                assertTrue("spirv-asm · std140" in html("globals;"))
                for (target in listOf("dxil", "dxil-asm", "hlsl", "glsl", "metal", "wgsl", "metallib-asm")) {
                    val directX = target.startsWith("dxil")
                    val variant = ShaderVariant(target = target, profile = if (directX) "sm_6_6" else "")
                    settings.setState(original.copy(shaderBuilds = BuildOptions(variants = listOf(variant))))
                    assertEquals(target, settings.activeShaderVariant().target)
                    assertFalse("Storage:" in html("values,"), target)
                    verify("params,", "parameter", "uniform buffer")
                    val globals = html("globals;")
                    if (directX) {
                        assertTrue("$target · DirectX cbuffer" in globals, globals)
                    } else {
                        assertFalse("Size:" in globals || "Alignment:" in globals, globals)
                    }
                    assertBindingDetails(html("bound;"), "Vulkan", "3", "1")
                }
                settings.setState(original)
                verify("values,", "parameter", "push constant (SPIR-V default)")
            } finally {
                fixture.tearDown()
            }
        }
    }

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
            [vk_binding(3)] Texture2D vulkanAlias;
            [gl_binding(4, 2)] Texture2D glAlias;
            [gl::binding(5, 3)] Texture2D glQualified;
            layout(set /* descriptor set */ = MATERIAL_SET, binding = BINDING_SLOT(3, 4))
            RWStructuredBuffer<uint> layoutBuffer;
            [vk::push_constant] ConstantBuffer<Material> pushData;
            layout(push_constant) ConstantBuffer<Material> layoutPushData;
            [SpecializationConstant] const int automaticValue = 2;
            [SpecializationConstant] [vk::constant_id(6)] const int explicitValue = 2;
            layout(constant_id = 7) const int layoutValue = 2;
            cbuffer Packed { float2 packedColor : packoffset(c1.z); }
            Sampler2D combinedSampler : register(t4) : register(s3);
            [shader("compute")]
            [numthreads(8, 8, 1)]
            void main(uint3 id : SV_DispatchThreadID) {
                uint2 value = lighting_tags[id.x];
            }
            [shader("compute")]
            [NumThreads(BINDING_SLOT(2, 2), 1, 1)]
            void parameterMain(
                [[vk::binding(2, 4)]] StructuredBuffer<uint, Std430DataLayout> firstBuffer,
                StructuredBuffer<uint> plainMiddle,
                [[vk::binding(7, 5)]] RWStructuredBuffer<uint> finalBuffer
            ) {}
            [[shader("compute"), numthreads(2, 1, 1)]]
            func namedMain(namedId : uint3 : SV_GroupThreadID,
                [[vk::binding(6, 9)]] namedBuffer : RWStructuredBuffer<uint>) -> void {}
            var namedGlobal : RWStructuredBuffer<uint> : register(u6);
            [shader("pixel")] float4 pixelMain([[vk::location(1)]] float2 uv : TEXCOORD0) : SV_Target1 { return 1; }
            [[Shader("compute"), WaveSize(32), NumThreads(8)]] void kernel() {}
            [earlydepthstencil] float conservativeDepth(nointerpolation float4 tint : COLOR2) : SV_DepthGreaterEqual { return tint.x; }
            [format("rgba8")] [[vk::binding(1, 0)]] RWTexture2D<float4> storageImage;
            layout(rgba32f, set = 2, binding = 3) RWTexture2D<float4> formattedImage;
            [[vk::location(0), vk::index(1)]] out float4 secondOutput;
            [vk_input_attachment_index(2)] SubpassInput<float4> inputAttachment;
            struct Record { [[vk::offset(16)]] row_major float4x4 transformation; };
            layout(std430) ConstantBuffer<Record> explicitLayout;
            [vk_shader_record] ConstantBuffer<Record> shaderRecord;
            [raypayload] struct Payload { float payloadColor : read(caller, anyhit) : write(caller); };
            struct StageIO { float clip : sv_ClipDistance3; float2 tex : CUSTOM_UV; };
            struct Derived : Base {};
            void helper(int plainOnly) {}
            func plainNamed(plainParameter : PlainType) -> void {}
            int numthreads(int x, int y, int z) { return x * y * z; }
            void nonSemantic() {
                int SV_Position = 0;
                int value = false ? 1 : SV_Position;
                values[numthreads(1, 1, 1)] = value;
                value = false ? 1 : local::COLOR2;
                value = false ? 1 : read(caller);
            }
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
                val declarations = mapOf(
                    "lighting_tags" to listOf(
                        "StructuredBuffer<uint2, Std430DataLayout> lighting_tags",
                        SlangBundle.message("documentation.shader.binding.vulkan"), "3", "3",
                    ),
                    "vulkanSampler" to listOf(SlangBundle.message("documentation.shader.binding.vulkan"), "0", "4"),
                    "textures" to listOf(
                        "Texture2D<float4> textures[4]",
                        SlangBundle.message("documentation.shader.binding.directx"), "t0", "1",
                    ),
                    "outputTexture" to listOf(SlangBundle.message("documentation.shader.binding.directx"), "u0", "0"),
                    "textureSampler" to listOf(SlangBundle.message("documentation.shader.binding.directx"), "s0", "0"),
                    "Globals" to listOf(
                        "cbuffer Globals",
                        SlangBundle.message("documentation.shader.binding.vulkan"), "1", "2",
                        SlangBundle.message("documentation.shader.binding.directx"), "b0", "2",
                    ),
                    "material :" to listOf(SlangBundle.message("documentation.shader.binding.directx.space"), "4"),
                    "materialTexture" to listOf(
                        SlangBundle.message("documentation.shader.binding.vulkan"), "MATERIAL_SET", "BINDING_SLOT(1, 2)",
                    ),
                    "vulkanAlias" to listOf(SlangBundle.message("documentation.shader.binding.vulkan"), "0", "3"),
                    "glAlias" to listOf(SlangBundle.message("documentation.shader.binding.descriptor"), "2", "4"),
                    "glQualified" to listOf(SlangBundle.message("documentation.shader.binding.descriptor"), "3", "5"),
                    "layoutBuffer" to listOf(
                        SlangBundle.message("documentation.shader.binding.descriptor"), "MATERIAL_SET", "BINDING_SLOT(3, 4)",
                    ),
                    "pushData" to listOf(SlangBundle.message("documentation.shader.push.constant")),
                    "layoutPushData" to listOf(SlangBundle.message("documentation.shader.push.constant")),
                    "automaticValue" to listOf(SlangBundle.message("documentation.shader.constant.automatic")),
                    "explicitValue" to listOf("const int explicitValue = 2", SlangBundle.message("documentation.shader.constant.id"), "6"),
                    "layoutValue" to listOf(SlangBundle.message("documentation.shader.constant.id"), "7"),
                    "packedColor" to listOf(SlangBundle.message("documentation.shader.packoffset"), "c1.z"),
                    "combinedSampler" to listOf(
                        SlangBundle.message("documentation.shader.binding.directx"), "t4", "0",
                        SlangBundle.message("documentation.shader.binding.directx"), "s3", "0",
                    ),
                    "main" to listOf(
                        "8 × 8 × 1", "64", "void main(uint3 id : SV_DispatchThreadID)",
                        SlangBundle.message("documentation.shader.threads"), "8", "8", "1",
                    ),
                    "firstBuffer" to listOf(SlangBundle.message("documentation.shader.binding.vulkan"), "4", "2"),
                    "finalBuffer" to listOf(SlangBundle.message("documentation.shader.binding.vulkan"), "5", "7"),
                    "namedMain" to listOf(SlangBundle.message("documentation.shader.threads"), "2", "1", "1"),
                    "numthreads(2, 1, 1)" to listOf(SlangBundle.message("documentation.shader.threads"), "2", "1", "1"),
                    "namedBuffer" to listOf(SlangBundle.message("documentation.shader.binding.vulkan"), "9", "6"),
                    "namedGlobal" to listOf(SlangBundle.message("documentation.shader.binding.directx"), "u6", "0"),
                    "pixelMain" to listOf("""[[vk::location(1)]] float2 uv : TEXCOORD0) : SV_Target1"""),
                    "uv : " to listOf(SlangBundle.message("documentation.shader.location"), "1"),
                    "SV_DispatchThreadID" to listOf(SlangBundle.message("documentation.shader.semantic.dispatch.thread")),
                    "SV_GroupThreadID" to listOf(SlangBundle.message("documentation.shader.semantic.group.thread")),
                    "TEXCOORD0" to listOf(SlangBundle.message("documentation.shader.semantic.texcoord")),
                    "SV_Target1" to listOf(SlangBundle.message("documentation.shader.semantic.target"), "1"),
                    "NumThreads" to listOf(SlangBundle.message("documentation.shader.threads"), "BINDING_SLOT(2, 2) × 1 × 1"),
                    "kernel" to listOf(
                        SlangBundle.message("documentation.shader.stage"), "\"compute\"",
                        SlangBundle.message("documentation.shader.threads"), "8", "1", "1",
                        SlangBundle.message("documentation.shader.wave.size"), "32",
                    ),
                    "WaveSize" to listOf(SlangBundle.message("documentation.shader.wave.size"), "32"),
                    "conservativeDepth" to listOf(
                        SlangBundle.message("documentation.shader.early.depth"),
                        SlangBundle.message("documentation.shader.semantic.depth.ge"),
                    ),
                    "tint :" to listOf(
                        SlangBundle.message("documentation.shader.interpolation.flat"),
                        SlangBundle.message("documentation.shader.semantic.user"),
                    ),
                    "nointerpolation" to listOf(SlangBundle.message("documentation.shader.interpolation.flat")),
                    "COLOR2)" to listOf(SlangBundle.message("documentation.shader.semantic.user")),
                    "storageImage" to listOf(
                        SlangBundle.message("documentation.shader.image.format"), "\"rgba8\"",
                        SlangBundle.message("documentation.shader.binding.vulkan"), "0", "1",
                    ),
                    "layout(rgba32f" to listOf(
                        SlangBundle.message("documentation.shader.image.format"), "rgba32f",
                    ),
                    "formattedImage" to listOf(SlangBundle.message("documentation.shader.binding.descriptor"), "2", "3"),
                    "explicitLayout" to listOf(SlangBundle.message("documentation.shader.memory.layout"), "std430"),
                    "secondOutput" to listOf(
                        SlangBundle.message("documentation.shader.location"), "0",
                        SlangBundle.message("documentation.shader.output.index"), "1",
                    ),
                    "index(1)" to listOf(SlangBundle.message("documentation.shader.output.index"), "1"),
                    "inputAttachment" to listOf(SlangBundle.message("documentation.shader.input.attachment"), "2"),
                    "transformation" to listOf(
                        SlangBundle.message("documentation.shader.matrix.row"),
                        SlangBundle.message("documentation.shader.member.offset"), "16",
                    ),
                    "shaderRecord" to listOf(SlangBundle.message("documentation.shader.record")),
                    "Payload {" to listOf(SlangBundle.message("documentation.shader.ray.payload")),
                    "payloadColor" to listOf(
                        SlangBundle.message("documentation.shader.payload.read"), "caller, anyhit",
                        SlangBundle.message("documentation.shader.payload.write"), "caller",
                    ),
                    "write(caller)" to listOf(SlangBundle.message("documentation.shader.payload.write"), "caller"),
                    "packoffset(c1" to listOf(SlangBundle.message("documentation.shader.packoffset"), "c1.z"),
                    "sv_ClipDistance3" to listOf(SlangBundle.message("documentation.shader.semantic.clip.distance")),
                    "CUSTOM_UV" to listOf(SlangBundle.message("documentation.shader.semantic.user")),
                )
                for ((symbol, description) in declarations) {
                    val offset = source.indexOf(symbol) + 1
                    assertEquals(1, provider.documentationTargets(file, offset).size, symbol)

                    val leaf = checkNotNull(file.findElementAt(offset))
                    val html = checkNotNull(hover.generateDoc(leaf, leaf))
                    val heading = when (symbol) {
                        "Globals" -> "buffer"
                        "pushData", "layoutPushData" -> "global variable"
                        "NumThreads", "numthreads(2, 1, 1)", "WaveSize" -> "attribute"
                        "textures", "lighting_tags" -> "global variable"
                        "automaticValue", "explicitValue" -> "global value"
                        "firstBuffer", "finalBuffer", "namedBuffer", "uv : " -> "parameter"
                        "main", "namedMain", "pixelMain" -> "function"
                        "SV_DispatchThreadID", "TEXCOORD0" -> "semantic"
                        "packedColor", "transformation", "clip : " -> "field"
                        else -> null
                    }
                    if (heading != null) assertTrue("<pre>$heading<br>" in html, "$symbol: $html")
                    if (symbol == "Globals") {
                        val rows = html.substringBefore("</pre>").split(Regex("<br\\s*/?>")).takeLast(2).map {
                            it.replace(Regex("<[^>]*>"), "")
                        }
                        assertEquals(listOf("Vulkan: Set 1, Binding 2", "DirectX: Register b0, Space 2"), rows)
                        assertBindingDetails(
                            html,
                            SlangBundle.message("documentation.shader.binding.vulkan"), "1", "2",
                            SlangBundle.message("documentation.shader.binding.directx"), "b0", "2",
                        )
                    }
                    if (symbol == "main" || symbol == "namedMain" || symbol == "lighting_tags") {
                        val signature = html.substringAfter("<pre>").substringBefore("</pre>")
                        assertTrue("<b>" in signature && !signature.startsWith("["), html)
                        assertFalse(html.contains("Shader resource binding"), html)
                    }
                    val text = StringUtil.unescapeXmlEntities(
                        html.replace(Regex("<[^>]*>"), "").replace("&#32;", " ").replace("&nbsp;", " "),
                    )
                    for (line in description) {
                        assertTrue(text.contains(line), text)
                    }
                    val parsed = checkNotNull(shaderInterfaceDeclaration(leaf))
                    assertSame(parsed, shaderInterfaceDeclaration(leaf))
                    assertSame(parsed.html(file.project), parsed.html(file.project))
                }

                val finalParameter = checkNotNull(file.findElementAt(source.indexOf("finalBuffer")))
                assertEquals("RWStructuredBuffer<uint> finalBuffer",
                    shaderInterfaceDeclaration(finalParameter)?.definition?.signature)
                val specialization = checkNotNull(file.findElementAt(source.indexOf("explicitValue")))
                assertEquals(
                    listOf(ShaderProperty(SlangBundle.message("documentation.shader.constant.id"), "6")),
                    shaderInterfaceDeclaration(specialization)?.definition?.details,
                )
                val ordinary = listOf(
                    source.indexOf("plainMiddle"), source.indexOf("plainOnly"),
                    source.lastIndexOf("SV_Position"), source.lastIndexOf("numthreads"),
                    source.indexOf("PlainType"), source.indexOf("Base"),
                    source.lastIndexOf("COLOR2"), source.lastIndexOf("read"),
                )
                for (offset in ordinary) {
                    val leaf = checkNotNull(file.findElementAt(offset))
                    assertNull(shaderInterfaceDeclaration(leaf), leaf.text)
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
            [[vk::binding(3, 1), format("r32ui")]]
            public RWTexture1D<uint> outputValues : register(u0, space2);
        """.trimIndent()
        val source = """
            import resources;

            StructuredBuffer<uint> inputValues : register(t1, space3);

            [shader("compute")]
            [numthreads(1, 1, 1)]
            func copyValues(id : uint3 : SV_DispatchThreadID,
                [[vk::binding(7, 2)]] parameterOutput : RWStructuredBuffer<uint>) -> void
            {
                outputValues[id.x] = inputValues[id.x];
                parameterOutput[id.x] = outputValues[id.x];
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

            fun warmPageAt(offset: Int): NativeHoverDocumentation.Page = checkNotNull(NativeServerSupport.awaitResult {
                // Startup indexing or a pending PSI commit can invalidate the first page legitimately.
                val page = NativeHoverDocumentation.page(file, offset) ?: return@awaitResult null
                page.takeIf { it === NativeHoverDocumentation.page(file, offset + 1) }
            }) { "Expected a cached hover page at $offset" }

            val use = source.indexOf("outputValues[id.x]")
            val outputPage = warmPageAt(use)
            assertBindingDetails(
                outputPage.html,
                SlangBundle.message("documentation.shader.binding.vulkan"), "1", "3",
                SlangBundle.message("documentation.shader.binding.directx"), "u0", "2",
            )
            assertTrue(outputPage.html.contains("Output buffer shared by both targets."), outputPage.html)
            assertTrue(outputPage.html.contains("r32ui"), outputPage.html)

            runInEdtAndWait {
                // Edits can notify listeners without replacing the active scheme.
                ApplicationManager.getApplication().messageBus.syncPublisher(EditorColorsManager.TOPIC)
                    .globalSchemeChange(EditorColorsManager.getInstance().globalScheme)
            }
            val refreshed = warmPageAt(use)
            assertNotSame(outputPage, refreshed)
            assertEquals(outputPage.html, refreshed.html)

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
            assertBindingDetails(updated, SlangBundle.message("documentation.shader.binding.vulkan"), "1", "7")

            val input = checkNotNull(NativeHoverDocumentation.html(file, source.indexOf("inputValues[id.x]")))
            assertBindingDetails(input, SlangBundle.message("documentation.shader.binding.directx"), "t1", "3")

            val parameterOffset = source.indexOf("parameterOutput[id.x]")
            val parameter = warmPageAt(parameterOffset)
            assertBindingDetails(parameter.html, SlangBundle.message("documentation.shader.binding.vulkan"), "2", "7")

            val shadow = checkNotNull(NativeHoverDocumentation.html(file, source.lastIndexOf("outputValues")))
            assertFalse("Vulkan:" in shadow || "DirectX:" in shadow, shadow)
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    private fun selectDxil(file: PsiFile) {
        val settings = ProjectSettings.getInstance(file.project)
        val dxil = ShaderVariant(target = "dxil", profile = "sm_6_6")
        settings.setState(settings.state.copy(shaderBuilds = BuildOptions(variants = listOf(dxil))))
    }

    private fun assertBindingDetails(html: String, vararg details: String) {
        val bindings = html.substringAfter("<pre>").substringBefore("</pre>").substringAfter("<br><br>")
        assertTrue("<code>" !in bindings && "<b>" in bindings, html)
        assertFalse("register(" in html || "vk::binding" in html, html)
        for (detail in details) {
            assertTrue(bindings.contains(detail), html)
        }
    }
}
