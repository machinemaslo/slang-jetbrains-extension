package slanglsp.editor.documentation

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.runInEdtAndWait
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import slanglsp.TestDependencies
import slanglsp.build.ShaderCompiler
import slanglsp.build.ShaderTarget
import slanglsp.build.ShaderVariant
import slanglsp.build.ValidationMode
import slanglsp.build.engine.validatorStarts
import slanglsp.build.validation.ShaderValidation
import slanglsp.build.engine.compilerRequests
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.inspections.contracts.layoutMismatches
import slanglsp.gpu.model.Address
import slanglsp.gpu.validation.CompiledBufferLayout
import slanglsp.gpu.validation.PipelineArtifact
import slanglsp.gpu.validation.record
import slanglsp.settings.project.ProjectSettings

internal class EmittedLayoutTest {
    @Test
    @Timeout(60)
    fun explicitOffsetSurvivesValidationAndAllHoverPathsUntilEdit() {
        val fixture = NativeServerSupport.isolatedFixture("EmittedTile")
        runInEdtAndWait { fixture.setUp() }
        val project = fixture.project
        try {
            lateinit var file: PsiFile
            lateinit var shared: PsiFile
            val text = """
                #include "shared.slang"
                struct Tile {
                    float scale;
                    [[vk::offset(64)]] float4 tint;
                    float weight;
                };
                [[vk::binding(2, 2)]] RWStructuredBuffer<Tile> tiles;
                [shader("compute")] [numthreads(1, 1, 1)]
                void main() {
                    tiles[0].scale = 1;
                    tiles[0].tint = float4(1);
                    tiles[0].weight = 1;
                }
            """.trimIndent()
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    shared = fixture.addFileToProject("shared.slang", "#pragma once\n")
                    file = fixture.addFileToProject("tile.slang", text)
                    fixture.tempDirPath
                }
                val settings = ProjectSettings.getInstance(project)
                val state = settings.state
                settings.setState(state.copy(shaderBuilds = state.shaderBuilds.copy(validation = ValidationMode.OFF)))
                FileDocumentManager.getInstance().saveAllDocuments()
            }
            val compiler = project.service<ShaderCompiler>()
            val validation = project.service<ShaderValidation>()
            val target = ShaderTarget(file.virtualFile, "main", "compute", text.indexOf("main"))
            val variant = ShaderVariant()
            fun build(validate: Boolean, recipe: ShaderVariant = variant) = runBlocking(Dispatchers.IO) {
                val request = validation.beginExplicit(target, recipe)
                val result = compiler.compile(target, recipe, validation = validate)
                assertTrue(result.success, result.log)
                validation.finishExplicit(request, result)
                result
            }
            val first = build(false)
            val record = checkNotNull(first.shaderInterface?.record("tiles"))
            assertEquals(84L, record.occupiedExtent)
            assertEquals(2, first.inputs.size)
            assertEquals(mapOf("scale" to 0L, "tint" to 64L, "weight" to 80L), record.offsets())
            assertEquals(96L, record.stride)
            val address = (first.shaderInterface as PipelineArtifact.Spirv).module.bufferAddress("tiles")
            assertEquals(Address.Vulkan(2, 2, 0), address)
            val contract = "// @host-layout Tile -> tiles stride=48 scale=0 tint=16 weight=32\n" + text.substringAfter('\n')
            assertTrue(layoutMismatches(contract).isEmpty())
            val issues = layoutMismatches(contract, emitted = { _, _ -> CompiledBufferLayout("SPIR-V", record, address) })
            assertEquals(listOf(96L, 64L, 80L), issues.map { it.actual })
            val cached = build(true)
            assertEquals(first.evidenceId, cached.evidenceId)
            val repeated = build(false)
            assertEquals(first.evidenceId, repeated.evidenceId)
            assertNotNull(compiler.currentEvidence(target, variant, first))
            validation.finishExplicit(validation.beginExplicit(target, variant), cancelled = true)
            assertEquals(1, validation.coverage(target.file).passed)
            val report = checkNotNull(validation.results().single().result)
            assertNull(report.shaderInterface)
            assertNotNull(compiler.currentEvidence(target, variant, report))
            val starts = compilerRequests
            val validators = validatorStarts
            fun hover(name: String, signature: String, owner: String? = null) = runReadActionBlocking {
                val element = checkNotNull(file.findElementAt(file.text.indexOf(name)))
                HoverDefinition(signature, structOwner = owner).withLayout(element)
            }
            val pending = validation.beginExplicit(target, variant)
            assertEquals(1, validation.coverage(target.file).running)
            assertEquals(96L, hover("Tile", "struct Tile").layout?.stride)
            validation.finishExplicit(pending, cancelled = true)
            repeat(10) {
                val buffer = hover("tiles", "RWStructuredBuffer<Tile> tiles")
                assertEquals("96", buffer.details.single().value)
                val layout = checkNotNull(hover("Tile", "struct Tile").layout)
                assertEquals(layout, buffer.layout)
                assertEquals(84L, layout.size)
                assertEquals(96L, layout.stride)
                assertNull(layout.alignment)
                assertEquals(listOf(4L, 60L, 16L, 4L, 12L), layout.members.map { it.size })
                val tint = checkNotNull(hover("tint", "float4 tint", "Tile").field)
                assertEquals(64L, tint.member.offset)
                assertEquals(16L, tint.member.size)
                assertEquals(60L, hover("scale", "float scale", "Tile").field?.padding)
                assertEquals(12L, hover("weight", "float weight", "Tile").field?.padding)
            }
            assertEquals(starts, compilerRequests)
            assertEquals(validators, validatorStarts)
            compiler.trimTo(0)
            assertNull(compiler.currentEvidence(target, variant, report))
            assertEquals(1, validation.coverage(target.file).passed)
            assertNull(hover("Tile", "struct Tile").layout)
            assertEquals(starts, compilerRequests)
            assertEquals(validators, validatorStarts)
            runBlocking(Dispatchers.IO) {
                val restored = ShaderCompiler(project, this)
                try {
                    restored.awaitDependencies()
                    assertTrue(restored.dependencyRevision > 0)
                    assertNull(restored.currentEvidence(target, variant, report))
                    val fresh = restored.compile(target, variant, validation = true)
                    assertEquals(96L, restored.currentEvidence(target, variant, fresh)?.artifact?.record("tiles")?.stride)
                    assertNull(restored.currentEvidence(target, variant, report))
                } finally {
                    Disposer.dispose(restored)
                }
            }
            val rebuilt = build(true)
            assertNotNull(compiler.currentEvidence(target, variant, rebuilt))
            assertNull(compiler.currentEvidence(target, variant, first))
            assertEquals(96L, hover("Tile", "struct Tile").layout?.stride)
            val cpp = ShaderVariant(name = "CPU", target = "cpp", profile = "")
            val native = build(false, cpp)
            if (!native.checkSkipped) {
                val cpu = checkNotNull(native.shaderInterface?.record("tiles")) { native.log }
                assertEquals(24L, cpu.stride)
                assertEquals(4, cpu.fieldOffset("tint"))
                val values = hover("tiles", "RWStructuredBuffer<Tile> tiles").details.map { it.value }
                assertEquals(listOf("96", "24", "64", "4", "80", "20"), values)
                val rechecked = build(true, cpp)
                assertEquals(24L, compiler.currentEvidence(target, cpp, rechecked)?.artifact?.record("tiles")?.stride)
            }
            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(project) {
                    checkNotNull(FileDocumentManager.getInstance().getDocument(target.file)).insertString(text.length, "\n")
                }
            }
            assertNull(compiler.currentEvidence(target, variant, rebuilt))
            assertNull(hover("Tile", "struct Tile").layout)
            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(project) {
                    val document = checkNotNull(FileDocumentManager.getInstance().getDocument(target.file))
                    document.insertString(document.textLength, "ConstantBuffer<Tile> constants;\n")
                    PsiDocumentManager.getInstance(project).commitDocument(document)
                }
            }
            build(true)
            assertEquals(96L, hover("tiles", "RWStructuredBuffer<Tile> tiles").layout?.stride)
            assertNull(hover("Tile", "struct Tile").layout)
            assertNull(hover("tint", "float4 tint", "Tile").field)
            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(project) {
                    val document = checkNotNull(FileDocumentManager.getInstance().getDocument(target.file))
                    document.replaceString(0, document.textLength, """
                        struct Inner { float amount; };
                        struct Tile { row_major float2x3 basis; float3 samples[2]; Inner data[2]; };
                        RWStructuredBuffer<Tile> tiles;
                        [shader("compute")] [numthreads(1,1,1)]
                        void main() { tiles[0].samples[0] = tiles[1].basis[0]; }
                    """.trimIndent())
                    PsiDocumentManager.getInstance(project).commitDocument(document)
                }
            }
            build(true)
            val matrix = checkNotNull(hover("basis", "float2x3 basis", "Tile").field).member
            assertEquals(true, matrix.rowMajor)
            assertEquals(16, matrix.step)
            assertEquals(24L, matrix.size)
            assertEquals(28L, matrix.span)
            val array = checkNotNull(hover("samples", "float3 samples[2]", "Tile").field).member
            assertEquals(16, array.step)
            assertEquals(24L, array.size)
            assertEquals(28L, array.span)
            val nested = checkNotNull(hover("Tile", "struct Tile").layout)
            assertEquals(listOf("basis", "samples", "data[0].amount", "data[1].amount"), nested.members.mapNotNull { it.name })
            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(project) {
                    val documents = PsiDocumentManager.getInstance(project)
                    val header = checkNotNull(documents.getDocument(shared))
                    header.insertString(header.textLength, text.substringAfter('\n').substringBefore("[shader"))
                    documents.commitDocument(header)
                    val main = checkNotNull(documents.getDocument(file))
                    main.replaceString(0, main.textLength, "#include \"shared.slang\"\n[shader" + text.substringAfter("[shader"))
                    documents.commitDocument(main)
                }
            }
            build(true)
            runReadActionBlocking {
                val element = checkNotNull(shared.findElementAt(shared.text.indexOf("Tile")))
                assertEquals(96L, HoverDefinition("struct Tile").withLayout(element, target.file).layout?.stride)
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
