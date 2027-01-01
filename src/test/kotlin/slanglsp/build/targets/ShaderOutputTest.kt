package slanglsp.build.targets

import com.intellij.util.xmlb.XmlSerializer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.build.ShaderVariant
import slanglsp.build.recordedVariant

internal class ShaderOutputTest {
    @Test
    fun recognizesConcreteSlangOutputsAndRejectsDisabledVariants() {
        val ids = """
            hlsl dxbc dxbc-asm dxil dxil-asm glsl spirv spirv-asm c cpp hpp torch host-cpp exe
            shader-sharedlib sharedlib cuda cuh ptx cuobj host-callable object-code host-host-callable
            metal metallib metallib-asm wgsl wgsl-spirv-asm wgsl-spirv slangvm host-object-code llvm-host-ir llvm-shader-ir
        """.trimIndent().split(' ', '\n')
        assertEquals(33, ShaderOutput.entries.size)
        assertEquals(ids.toSet(), ShaderOutput.entries.map { it.id }.toSet())
        for (output in ShaderOutput.entries) {
            for (id in output.aliases + output.id) {
                assertEquals(output, shaderOutput(id))
                val options = listOf("-entry", "main", "-target", id)
                val profiles = output.profiles.ifEmpty { listOf("", "spirv_1_5", "sm_6_6") }
                for (profile in profiles) {
                    val flags = if (profile.isEmpty()) options else options + listOf("-profile", profile)
                    val imported = recordedVariant("Recorded", flags, emptyList())
                    val variant = ShaderVariant(target = id, profile = profile)
                    if (output.profiles.isEmpty()) {
                        assertFalse(variant.isValid(), variant.toString())
                        assertNull(imported, flags.toString())
                    } else {
                        assertTrue(variant.isValid(), variant.toString())
                        assertEquals(output.id, imported?.target, flags.toString())
                        assertEquals(profile, imported?.profile, flags.toString())
                    }
                }
            }
        }
        assertEquals(ShaderOutput.CPP, shaderOutput("c++"))
        for (invalid in listOf("none", "unknown", "SPIRV", "hlsl ", "spirv -o file")) {
            assertNull(shaderOutput(invalid))
        }
    }

    @Test
    fun selectableTargetsUseVerifiedArtifactSuffixesAndDownstreamCompilers() {
        val outputs = ShaderOutput.entries.filter { it.profiles.isNotEmpty() }
        assertEquals(16, outputs.size)
        assertEquals(
            mapOf(
                "spirv" to "spv", "dxil" to "dxil", "dxbc" to "dxbc", "hlsl" to "hlsl",
                "glsl" to "glsl", "metal" to "metal", "wgsl" to "wgsl",
                "dxbc-asm" to "dxbc-asm", "dxil-asm" to "dxil-asm", "spirv-asm" to "spirv-asm",
                "cpp" to "cpp", "cuda" to "cu", "ptx" to "ptx", "llvm-shader-ir" to "ll",
                "metallib" to "metallib", "metallib-asm" to "metallib-asm",
            ),
            outputs.associate { it.id to it.suffix },
        )
        assertEquals(
            mapOf(
                "dxil" to "dxc", "dxbc" to "fxc", "dxil-asm" to "dxc", "dxbc-asm" to "fxc",
                "spirv-asm" to "spirv-dis", "ptx" to "nvrtc", "llvm-shader-ir" to "llvm",
                "metallib" to "metal", "metallib-asm" to "metal",
            ),
            outputs.associate { it.id to it.downstream }.filterValues { it != null },
        )
    }

    @Test
    fun selectableTargetsAcceptOnlyVerifiedProfiles() {
        val models = (0..9).map { "sm_6_$it" }
        val defaults = listOf("")
        assertEquals(
            mapOf(
                "spirv" to (0..6).map { "spirv_1_$it" },
                "spirv-asm" to listOf("", "spirv_1_3", "spirv_1_4", "spirv_1_5", "spirv_1_6"),
                "dxil" to models, "dxil-asm" to models, "hlsl" to defaults + models,
                "dxbc" to listOf("sm_5_0"), "dxbc-asm" to listOf("sm_5_0"),
                "glsl" to listOf("", "glsl_450", "glsl_460"),
                "metal" to defaults, "wgsl" to defaults, "cpp" to defaults, "cuda" to defaults,
                "ptx" to defaults, "llvm-shader-ir" to defaults, "metallib" to defaults, "metallib-asm" to defaults,
            ),
            ShaderOutput.entries.associate { it.id to it.profiles }.filterValues { it.isNotEmpty() },
        )
    }

    @Test
    fun onlyMatchingProfilesRoundTripIncludingEmptySourceDefaults() {
        val outputs = ShaderOutput.entries.filter { it.profiles.isNotEmpty() }
        val profiles = outputs.flatMap { it.profiles }.toSet() + listOf("vs_6_0", "sm_6_5+raytracing", "-o")
        for (output in outputs) {
            for (profile in profiles) {
                val variant = ShaderVariant(target = output.id, profile = profile)
                if (profile !in output.profiles) {
                    assertFalse(variant.isValid(), variant.toString())
                    continue
                }
                assertTrue(variant.isValid(), variant.toString())
                val spirv = output == ShaderOutput.SPIRV || output == ShaderOutput.SPIRV_ASM
                assertEquals(spirv, variant.copy(emitSpirvDirectly = true).isValid())
                assertEquals(variant, XmlSerializer.deserialize(XmlSerializer.serialize(variant), ShaderVariant::class.java))
            }
        }
    }
}
