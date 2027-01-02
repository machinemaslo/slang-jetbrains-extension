package slanglsp.build

import com.google.gson.JsonObject
import com.intellij.util.xmlb.XmlSerializer
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.editor.inspections.packing.PackingTarget
import slanglsp.editor.inspections.packing.packingDefaults
import slanglsp.gpu.runtime.compilation
import slanglsp.settings.project.ProjectSettings

internal class ShaderBuildSettingsTest {
    @Test
    fun defaultsToSaveAndPreservesExplicitOptOut() {
        val settings = ProjectSettings()
        assertEquals(ValidationMode.SAVE, settings.state.shaderBuilds.validation)
        val state = settings.state
        state.shaderBuilds.validation = ValidationMode.OFF
        settings.loadState(XmlSerializer.deserialize(XmlSerializer.serialize(state), ProjectSettings.State::class.java))
        assertEquals(ValidationMode.OFF, settings.state.shaderBuilds.validation)
    }

    @Test
    fun importsOnlyModeledFieldsWithoutRelaxingBinaryComparison() {
        val root = Path.of(".").toAbsolutePath().normalize()
        val cli = "slangc scene.slang -entry high -target dxil -profile sm_6_5 -I includes -D LEVEL=1 -O2 -o scene.dxil"
        fun record(command: String) = JsonObject().apply {
            addProperty("directory", root.toString())
            addProperty("file", "scene.slang")
            addProperty("command", command)
        }
        assertNull(compilation(record(cli)))
        val source = record("slangc scene.slang -entry high -target wgsl -O2 -o scene.wgsl")
        assertNull(compilation(source))
        val options = checkNotNull(compilation(source, settingsOnly = true)).options
        val wgsl = checkNotNull(recordedVariant("Web", options, emptyList()))
        assertEquals("wgsl", wgsl.target)
        assertEquals("", wgsl.profile)
        assertEquals("-O2", wgsl.optimization)
        val parsed = checkNotNull(compilation(record(cli), settingsOnly = true))
        val imported = recordedVariant("High", parsed.options, parsed.includePaths)
        assertEquals(
            ShaderVariant("High", "dxil", "sm_6_5", "-O2", listOf("LEVEL=1"),
                listOf(root.resolve("includes").toString().replace('\\', '/')),
                recordedFrom = "High", inheritProjectSettings = false),
            imported,
        )
        for (extra in listOf(" -I @response", " -o other", " && another", " -load-repro command", " @unsafe")) {
            assertNull(compilation(record(cli + extra), settingsOnly = true))
        }
        assertNull(recordedVariant("High", parsed.options + "-o", emptyList()))
    }

    @Test
    fun recordedAliasesUseCanonicalBuildSettings() {
        for ((alias, target) in mapOf("cu" to "cuda", "c++" to "cpp", "cxx" to "cpp")) {
            val options = listOf("-entry", "main", "-target", alias)
            assertEquals(target, checkNotNull(recordedVariant("Imported", options, emptyList())).target)
        }
        assertEquals("host-callable", recordedVariant("Host", listOf("-entry", "main", "-target", "callable"), emptyList())?.target)
        val assembly = listOf("-entry", "main", "-target", "spirv-assembly", "-profile", "spirv_1_5", "-emit-spirv-directly")
        val direct = checkNotNull(recordedVariant("Assembly", assembly, emptyList()))
        assertEquals("spirv-asm", direct.target)
        assertEquals(listOf("-emit-spirv-directly"), direct.codeGenerationFlags())
    }

    @Test
    fun importedRecipePreservesFlagsAndProvenanceWithoutProjectDefaults() {
        val flags = listOf("-entry", "draw", "-target", "spirv", "-profile", "spirv_1_5",
            "-g3", "-matrix-layout-row-major", "-emit-spirv-directly", "-DUSE=1")
        val variant = checkNotNull(recordedVariant("Original", flags, listOf("includes"))).copy(name = "Renamed")
        val options = BuildOptions(listOf(variant), variant.name, ValidationMode.OFF)
        val state = ProjectSettings.State(
            additionalIncludePaths = mutableListOf("base"),
            predefinedMacros = mutableListOf("EXTRA=1"),
            shaderBuilds = options,
        )
        val restored = XmlSerializer.deserialize(XmlSerializer.serialize(state), ProjectSettings.State::class.java)
        assertEquals(state, restored)
        val recipe = restored.shaderBuilds.active
        assertEquals("Original", recipe.recordedFrom)
        assertEquals(listOf("-g3", "-emit-spirv-directly"), recipe.codeGenerationFlags())
        assertEquals(MatrixLayout.ROW_MAJOR, restored.sourceAnalysisSettings().matrixLayout)
        val server = restored.createServerSettings()
        assertEquals(listOf("includes"), server["slang.additionalSearchPaths"])
        assertEquals(listOf("USE=1"), server["slang.predefinedMacros"])
        assertEquals(false, server["slang.searchInAllWorkspaceDirectories"])
        val packing = recipe.packingDefaults(PackingTarget.AUTO, rowMajor = false)
        assertEquals(setOf(PackingTarget.VULKAN), packing.targets)
        assertEquals(true, packing.rowMajor)
        val column = recipe.copy(matrixLayout = MatrixLayout.COLUMN_MAJOR)
        assertEquals(false, column.packingDefaults(PackingTarget.AUTO, rowMajor = true).rowMajor)
        assertNull(recordedVariant("Bad", flags + "-matrix-layout-column-major", emptyList()))
        assertNull(recordedVariant("Bad", flags + "-g0", emptyList()))
        assertNull(recordedVariant("Bad", flags + listOf("-O0", "-O3"), emptyList()))
        assertFalse(recipe.copy(target = "dxil", profile = "sm_6_5").isValid())
        assertFalse(recipe.copy(debugInfo = "-dump-intermediates").isValid())
    }

    @Test
    fun roundTripsNamedVariantsAndMergesOnlySelectedOverrides() {
        val release = ShaderVariant(
            "Release", "dxil", "sm_6_5", "-O3", listOf("QUALITY=2", "DYNAMIC"), listOf("release"),
        )
        val options = BuildOptions(listOf(ShaderVariant(), release), "Release", ValidationMode.SAVE_ALL, 350)
        val original = ProjectSettings.State(
            additionalIncludePaths = mutableListOf("base"),
            predefinedMacros = mutableListOf("KEEP=1", "QUALITY=0"),
            shaderBuilds = options,
        )
        val restored = XmlSerializer.deserialize(XmlSerializer.serialize(original), ProjectSettings.State::class.java)
        assertEquals(original, restored)
        val settings = ProjectSettings()
        settings.loadState(restored)
        restored.shaderBuilds.active.defines = emptyList()
        settings.state.shaderBuilds.active.includePaths = emptyList()
        val analysis = settings.sourceAnalysisSettings()
        assertEquals(listOf("KEEP=1", "QUALITY=2", "DYNAMIC"), analysis.predefinedMacros)
        assertEquals(listOf("release", "base"), analysis.additionalIncludePaths)
        val server = settings.state.createServerSettings()
        assertEquals(analysis.predefinedMacros, server["slang.predefinedMacros"])
        assertEquals(analysis.additionalIncludePaths, server["slang.additionalSearchPaths"])
        val override = settings.state.sourceAnalysisSettings(ShaderVariant())
        assertEquals(original.predefinedMacros, override.predefinedMacros)
        assertEquals(original.additionalIncludePaths, override.additionalIncludePaths)
    }

    @Test
    fun malformedVariantsCannotEnableValidationOrPassCompilerOptions() {
        val variant = ShaderVariant()
        assertTrue(variant.isValid())
        assertFalse(variant.copy(profile = "sm_6_6").isValid())
        assertFalse(variant.copy(target = "spirv -o file").isValid())
        assertFalse(variant.copy(optimization = "@response").isValid())
        assertFalse(variant.copy(defines = listOf("A=1", "A=2")).isValid())
        assertFalse(variant.copy(defines = listOf("FLAG -o bad")).isValid())
        assertFalse(variant.copy(includePaths = listOf("@commands")).isValid())
        val settings = ProjectSettings()
        val malformed = BuildOptions(selected = "Unknown", validation = ValidationMode.TYPING)
        settings.loadState(ProjectSettings.State(shaderBuilds = malformed))
        assertEquals(BuildOptions(validation = ValidationMode.OFF), settings.state.shaderBuilds)
    }
}
