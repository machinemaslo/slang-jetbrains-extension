package slanglsp.editor.inspections.contracts

import com.intellij.codeInspection.InspectionManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.editor.NativeServerSupport
import slanglsp.gpu.validation.CompiledBufferLayout
import slanglsp.gpu.validation.buffers.BufferRecord
import slanglsp.renderdoc.Binding
import slanglsp.renderdoc.BufferField
import slanglsp.replaceAllText

private val shader = """
    // @host-layout app::Vertex -> particles stride=16 position=4 age=0
    struct Particle { float age; float3 position; };
    StructuredBuffer<Particle, Std430DataLayout> particles;
""".trimIndent()

private val linked = shader.replace("stride=16 position=4 age=0", "header=../include/vertex.hpp")
private val header = """
    #pragma once
    #include <cstddef>
    namespace app { struct Vertex { float age; float position[3]; }; }
    static_assert(sizeof(app::Vertex) == 16);
    static_assert(offsetof(app::Vertex, position) == 4, "position");
""".trimIndent()

internal class LayoutContractTest {
    @Test
    fun currentCompiledRecordTakesPrecedenceOverCalculatedPacking() {
        val record = checkNotNull(BufferRecord.create(Binding(
            resourceKind = "Buffer", resourceType = "StructuredBuffer", stride = 16,
            fields = listOf(BufferField("age", 0, "Float"), BufferField("position", 4, "Float", columns = 3)),
        )))
        val issues = layoutMismatches(shader, emitted = { name, offset ->
            assertEquals("particles", name)
            assertEquals(shader.lastIndexOf(name), offset)
            CompiledBufferLayout("DXIL", record, null)
        })
        assertTrue(issues.isEmpty())
    }

    @Test
    fun comparesStrideAndNamedOffsetsAgainstTheExplicitBufferLayout() {
        val issues = layoutMismatches(shader)
        assertEquals(listOf("Particle", "position"), issues.map { it.declaration.text })
        assertEquals(listOf(16L, 4L), issues.map { it.expected })
        assertEquals(listOf(32L, 16L), issues.map { it.actual })
        assertEquals(listOf(shader.indexOf("16"), shader.indexOf("4")), issues.map { it.evidence })
        assertTrue(layoutMismatches(shader.replace("Std430", "Scalar")).isEmpty())
        assertTrue(layoutMismatches(shader.replace("stride=16 position=4", "stride=32 position=16")).isEmpty())
        val writable = shader.replace("StructuredBuffer", "RWStructuredBuffer").replace("Std430", "Std140")
        assertEquals(listOf(32L, 16L), layoutMismatches(writable).map { it.actual })
    }

    @Test
    fun requiresAnUnambiguousLinkAndPlainDeclarations() {
        for (source in listOf(
            shader.substringAfter('\n') + "\n// sizeof(Particle) == 16",
            shader.replace("-> particles", "-> other"),
            shader.replace("<Particle", "<Other"),
            shader.replace(", Std430DataLayout", ""),
            shader.replace("Std430", "Default"),
            shader.replace("age=0", "age=4"),
            shader.replace("age=0", "age="),
            shader.replace("age=0", "age=-1"),
            shader.replace("age=0", "age=00"),
            shader.replace("age=0", "age=0 age=8"),
            shader.replace("age=0", "missing=0"),
            shader.replace("position=4", "position=16"),
            shader.replace("stride=16", "stride=999999999999999"),
            shader.replace("float3", "float3x3"),
            shader.replace("float age", "[vk::offset(8)] float age"),
            shader.replace("age;", "age[1];"),
            shader.replace("float3", "Unknown"),
            "/* ${shader.substringBefore('\n')} */\n${shader.substringAfter('\n')}",
            "#if 0\n$shader\n#endif",
            "namespace N {\n$shader\n}",
            "$shader\nstruct Particle { int id; };",
            "$shader\nStructuredBuffer<Particle, ScalarDataLayout> particles;",
            shader.repeat(33),
            shader.padEnd(262145),
        )) {
            assertTrue(layoutMismatches(source).isEmpty(), source.take(200))
        }
    }

    @Test
    fun incompleteInlineEvidenceChecksOnlyStrideWhileMalformedEvidenceChecksNothing() {
        val partial = shader.replace(" age=0", "")
        val stride = layoutMismatches(partial).single()
        assertEquals(null, stride.member)
        assertEquals(32L, stride.actual)
        assertTrue(layoutMismatches(partial.replace("stride=16", "stride=32")).isEmpty())
        assertTrue(layoutMismatches(partial.replace("position=4", "position=?")).isEmpty())
        val added = shader.replace("position;", "position; float4 tint;")
        assertEquals(48L, layoutMismatches(added).single().actual)
    }

    @Test
    fun addedFieldsStillAffectStrideAndOnlyProvenOffsetsAreCompared() {
        val added = linked.replace("position;", "position; float4 tint;")
        val issues = layoutMismatches(added) { path, host ->
            assertEquals("../include/vertex.hpp", path)
            hostAssertions(header, host)
        }
        assertEquals(listOf(null, "position"), issues.map { it.member })
        assertEquals(listOf(48L, 16L), issues.map { it.actual })
        assertEquals(listOf(header.indexOf("16"), header.indexOf("4,")), issues.map { it.evidence })
        val sizeOnly = header.substringBefore("static_assert(offsetof")
        assertEquals(48L, layoutMismatches(added) { _, host -> hostAssertions(sizeOnly, host) }.single().actual)
        assertEquals(48L, layoutMismatches(added.replace("header=../include/vertex.hpp", "stride=16")).single().actual)
        val offsetsOnly = header.substringAfter("== 16);")
        assertEquals("position", layoutMismatches(added) { _, host -> hostAssertions(offsetsOnly, host) }.single().member)
        val unknownOffset = header.replace("== 4,", "== OFFSET,")
        val stride = layoutMismatches(added) { _, host -> hostAssertions(unknownOffset, host) }.single()
        assertEquals(null, stride.member)
        assertEquals(48L, stride.actual)
    }

    @Test
    fun rejectsUnprovenOrConflictingAssertions() {
        val assertion = "static_assert(sizeof(app::Vertex) == 16);"
        for (source in listOf(
            "// $assertion", "/* $assertion */", "auto s = \"$assertion\";",
            "void f() { $assertion }", "namespace other { $assertion }",
            "#if 0\n$assertion\n#endif", "#define SIZE 16\n$assertion",
            assertion.replace("app::", "other::"), assertion.replace("16", "8 + 8"),
            assertion.replace("16", "016"), assertion.replace("16", "16u"),
            assertion.replace("==", "= ="), assertion.replace("::", ": :"),
            "$header\nstatic_assert(sizeof(app::Vertex) == 32);",
            "$header\nstatic_assert(offsetof(app::Vertex, position) == 12);",
            header.padEnd(MAX_HEADER_SIZE + 1),
        )) {
            assertTrue(layoutMismatches(linked) { _, host -> hostAssertions(source, host) }.isEmpty(), source.take(200))
        }
        assertTrue(layoutMismatches(linked).isEmpty())
    }

    @Test
    fun resolvesThePlaygroundGeneratorTableOnlyThroughAnAssertion() {
        val generated = """
            #pragma once
            #include <cstddef>
            struct alignas(4) Vertex {
                float age;
                float position;
                static constexpr std::size_t fieldOffsets[] = {
                    0, // age
                    4, // position
                };
            };
            static_assert(sizeof(Vertex) == 8);
            static_assert(offsetof(Vertex, position) == Vertex::fieldOffsets[1]);
        """.trimIndent()
        val layout = checkNotNull(hostAssertions(generated, "Vertex"))
        assertEquals(8L, layout.stride?.bytes)
        assertEquals(mapOf("position" to HostValue(4, generated.indexOf("4, //"))), layout.offsets)
        assertTrue(checkNotNull(hostAssertions(generated.replace("[1]", "[2]"), "Vertex")).offsets.isEmpty())
    }

    @Test
    fun readsUnsavedLocalHeadersAndNavigatesToTheAssertion() {
        val fixture = NativeServerSupport.isolatedFixture("LayoutHeader")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                val host = fixture.addFileToProject("include/vertex.hpp", header).virtualFile
                val file = fixture.addFileToProject("shaders/data.slang", linked)
                fixture.configureFromExistingVirtualFile(file.virtualFile)
                val project = fixture.project
                val manager = InspectionManager.getInstance(project)
                val inspection = LayoutContractInspection()
                fun inspect() = inspection.checkFile(file, manager, true)
                val position = inspect().last()
                assertTrue(position.descriptionTemplate.contains("../include/vertex.hpp:5"))
                val documents = FileDocumentManager.getInstance()
                val document = checkNotNull(documents.getDocument(host))
                val matching = header.replace("== 16", "== 32").replace("== 4", "== 16")
                WriteCommandAction.runWriteCommandAction(project) { document.replaceAllText(matching) }
                assertTrue(documents.isDocumentUnsaved(document))
                assertTrue(inspect().isEmpty())
                checkNotNull(position.fixes).single().applyFix(project, position)
                val editors = FileEditorManager.getInstance(project)
                assertEquals(file.virtualFile, editors.selectedTextEditor?.virtualFile)
                WriteCommandAction.runWriteCommandAction(project) { document.replaceAllText("\n$header") }
                val current = inspect().last()
                checkNotNull(current.fixes).single().applyFix(project, current)
                assertEquals(host, editors.selectedTextEditor?.virtualFile)
                assertEquals(header.indexOf("4,") + 1, editors.selectedTextEditor?.caretModel?.offset)
                val headers = ContractHeaders(project, file.virtualFile)
                for (invalid in listOf(host.path, "../../include/vertex.hpp", "vertex.hpp", "../include/vertex.cpp")) {
                    assertEquals(null, headers.snapshot(invalid))
                }
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun nativeInspectionNavigatesToTheHostOffset() {
        val fixture = NativeServerSupport.isolatedFixture("LayoutContract")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                val file = fixture.configureByText("particles.slang", shader)
                val manager = InspectionManager.getInstance(fixture.project)
                val problems = LayoutContractInspection().checkFile(file, manager, true)
                assertEquals(listOf("Particle", "position"), problems.map { it.psiElement.text })
                val position = problems.last()
                assertTrue(position.descriptionTemplate.contains("app::Vertex"))
                assertTrue(position.descriptionTemplate.contains("std430"))
                val action = checkNotNull(position.fixes).single()
                action.applyFix(fixture.project, position)
                assertEquals(shader.indexOf("4"), fixture.editor.caretModel.offset)
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
