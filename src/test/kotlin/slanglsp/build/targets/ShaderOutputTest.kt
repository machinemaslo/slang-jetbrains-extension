package slanglsp.build.targets

import com.intellij.util.xmlb.XmlSerializer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.build.ShaderVariant

internal class ShaderOutputTest {
    @Test
    fun recognizesConcreteSlangOutputsWithoutEnablingHostOrIntermediateTargets() {
        val ids = """
            hlsl dxbc dxbc-asm dxil dxil-asm glsl spirv spirv-asm c cpp hpp torch host-cpp exe
            shader-sharedlib sharedlib cuda cuh ptx cuobj host-callable object-code host-host-callable
            metal metallib metallib-asm wgsl wgsl-spirv-asm wgsl-spirv slangvm host-object-code llvm-host-ir llvm-shader-ir
        """.trimIndent().split(' ', '\n')
        assertEquals(ids.toSet(), ShaderOutput.entries.map { it.id }.toSet())
        for (output in ShaderOutput.entries) {
            for (id in output.aliases + output.id) {
                assertEquals(output, shaderOutput(id))
                if (output.profiles.isEmpty()) {
                    assertFalse(ShaderVariant(target = id, profile = "").isValid())
                    assertFalse(ShaderVariant(target = id).isValid())
                }
            }
        }
        assertEquals(ShaderOutput.CPP, shaderOutput("c++"))
        for (invalid in listOf("none", "unknown", "SPIRV", "hlsl ", "spirv -o file")) {
            assertNull(shaderOutput(invalid))
        }
    }

    @Test
    fun onlyMatchingProfilesRoundTripIncludingEmptySourceDefaults() {
        val outputs = ShaderOutput.entries.filter { it.profiles.isNotEmpty() }
        assertEquals(listOf("spv", "dxil", "dxbc", "hlsl", "glsl", "metal", "wgsl"), outputs.map { it.suffix })
        val profiles = outputs.flatMap { it.profiles }.toSet() + listOf("vs_6_0", "sm_6_5+raytracing", "-o")
        for (output in outputs) {
            for (profile in profiles) {
                val variant = ShaderVariant(target = output.id, profile = profile)
                if (profile !in output.profiles) {
                    assertFalse(variant.isValid(), variant.toString())
                    continue
                }
                assertTrue(variant.isValid(), variant.toString())
                assertEquals(output == ShaderOutput.SPIRV, variant.copy(emitSpirvDirectly = true).isValid())
                assertEquals(variant, XmlSerializer.deserialize(XmlSerializer.serialize(variant), ShaderVariant::class.java))
            }
        }
    }
}
