package slanglsp.build.settings

import com.intellij.openapi.components.service
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.util.ui.UIUtil
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JEditorPane
import javax.swing.JLabel
import javax.swing.JTextArea
import javax.swing.JTextField
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.SlangBundle.message
import slanglsp.build.BuildOptions
import slanglsp.build.MatrixLayout
import slanglsp.build.ShaderBuildSettings
import slanglsp.build.ShaderVariant
import slanglsp.build.ValidationMode
import slanglsp.build.targets.ShaderOutput
import slanglsp.build.targets.shaderOutput
import slanglsp.editor.NativeServerSupport

internal class ShaderBuildConfigurableTest {
    @Test
    fun deviceProfilesFollowEditsAndVariantSelection() = withSettings {
        assertEquals(message("safety.unset"), preset.selectedItem)
        preset.selectedItem = message("safety.vulkan")
        add.doClick()
        preset.selectedItem = message("safety.webgpu")
        add.doClick()
        preset.selectedItem = message("safety.d3d")
        configurable.apply()
        assertEquals(listOf(
            listOf(128, 128, 64, 128, 16384),
            listOf(256, 256, 64, 256, 16384),
            listOf(1024, 1024, 64, 1024, 32768),
        ), settings.options.variants.map { it.limits() })
        configurable.reset()
        active.selectedIndex = 1
        assertEquals(message("safety.webgpu"), preset.selectedItem)
        invocations.text = "128"
        assertEquals(message("safety.custom"), preset.selectedItem)
        preset.selectedItem = message("safety.unset")
        assertEquals("", invocations.text)
        assertEquals("", shared.text)
    }

    @Test
    fun limitsAreOptionalAndBelongToEachVariant() = withSettings {
        shared.text = "-1"
        reject(message("safety.invalid"))
        shared.text = "32768"
        invocations.text = "256"
        add.doClick()
        assertEquals("", shared.text)
        invocations.text = "64"
        configurable.apply()
        assertEquals(listOf(32768, 0), settings.options.variants.map { it.maxSharedBytes })
        assertEquals(listOf(256, 64), settings.options.variants.map { it.maxInvocations })
        configurable.reset()
        active.selectedIndex = 0
        assertEquals("32768", shared.text)
        assertEquals("256", invocations.text)
    }

    @Test
    fun targetGuidanceFollowsSelectionAndReset() = withSettings {
        val comment = UIUtil.findComponentsOfType(panel, JEditorPane::class.java).single {
            it.plainText() == message("build.settings.target.spirv")
        }
        val guidance = mapOf(
            message("build.settings.target.spirv") to listOf("spirv"),
            message("build.settings.target.spirv.asm") to listOf("spirv-asm"),
            message("build.settings.target.dxil") to listOf("dxil", "dxil-asm"),
            message("build.settings.target.dxbc") to listOf("dxbc", "dxbc-asm"),
            message("build.settings.target.source") to listOf("hlsl", "glsl", "metal", "wgsl"),
            message("build.settings.target.prelude") to listOf("cpp", "cuda"),
            message("build.settings.target.header") to listOf("hpp", "cuh"),
            message("build.settings.target.ptx") to listOf("ptx"),
            message("build.settings.target.metallib") to listOf("metallib", "metallib-asm"),
            message("build.settings.target.llvm") to listOf("llvm-shader-ir"),
            message("build.settings.target.vm") to listOf("slangvm"),
        ) + ShaderOutput.entries.filter { it.frontendOnly }.associate { message("build.check.frontend", it.id) to listOf(it.id) }
        assertEquals(target.items().toSet(), guidance.values.flatten().toSet())
        for ((help, targets) in guidance) {
            for (id in targets) {
                target.selectedItem = id
                assertEquals(help, comment.plainText(), id)
            }
        }
        configurable.reset()
        assertEquals(message("build.settings.target.spirv"), comment.plainText())
        assertFalse(configurable.isModified)
    }

    @Test
    fun aliasesDisplayCanonicalTargetsAndSurviveUnrelatedEdits() = withSettings {
        val variants = ShaderOutput.entries.flatMap { output ->
            output.aliases.map { alias ->
                ShaderVariant(name = alias, target = alias, profile = output.profiles.last())
            }
        }
        val first = variants.first()
        settings.options = BuildOptions(variants, first.name)
        configurable.reset()
        assertFalse(configurable.isModified)
        for ((index, variant) in variants.withIndex()) {
            active.selectedIndex = index
            assertEquals(checkNotNull(shaderOutput(variant.target)).id, target.selectedItem)
            assertEquals(variant.profile, profile.selectedItem)
        }
        active.selectedIndex = 0
        assertFalse(configurable.isModified)
        optimization.selectedItem = "-O3"
        configurable.apply()
        assertEquals(first.copy(optimization = "-O3"), settings.options.active)
        target.selectedItem = "ptx"
        configurable.apply()
        assertEquals("ptx", settings.options.active.target)
    }

    @Test
    fun sourceTargetsOfferCompilerDefaultsAndClearBinaryOptions() = withSettings {
        val outputs = ShaderOutput.entries
        assertEquals(outputs.map { it.id }, target.items())
        for (output in outputs) {
            target.selectedItem = output.id
            assertEquals(output.profiles, profile.items())
            assertEquals(output.profiles.size > 1, profile.isEnabled)
            assertEquals(output.supportsDirectSpirv, direct.isEnabled)
        }
        target.selectedItem = "dxbc"
        assertEquals(listOf("sm_5_0"), profile.items())
        assertFalse(direct.isEnabled)
        target.selectedItem = "spirv"
        direct.isSelected = true
        target.selectedItem = "spirv-asm"
        assertTrue(direct.isEnabled)
        assertTrue(direct.isSelected)
        target.selectedItem = "hlsl"
        assertFalse(direct.isSelected)
        assertFalse(direct.isEnabled)
        assertEquals(listOf("") + (0..9).map { "sm_6_$it" }, profile.items())
        profile.selectedItem = "sm_6_5"
        target.selectedItem = "glsl"
        assertEquals(listOf("", "glsl_450", "glsl_460"), profile.items())
        assertEquals("", profile.selectedItem)
        profile.selectedItem = "glsl_460"
        duplicate.doClick(0)
        for (source in listOf("metal", "wgsl")) {
            target.selectedItem = source
            assertEquals(listOf(""), profile.items())
            assertFalse(profile.isEnabled)
        }
        configurable.apply()
        target.selectedItem = "spirv"
        assertTrue(direct.isEnabled)
        assertTrue(profile.isEnabled)
        configurable.reset()
        assertEquals("wgsl", target.selectedItem)
        assertEquals("", profile.selectedItem)
        assertFalse(configurable.isModified)
        active.selectedIndex = 0
        assertTrue(profile.isEnabled)
        assertEquals("glsl_460", profile.selectedItem)
    }

    @Test
    fun editsRemainLocalAcrossVariantSwitchesUntilApplied() = withSettings {
        assertFalse(configurable.isModified)
        assertFalse(remove.isEnabled)
        assertEquals((0..6).map { "spirv_1_$it" }, profile.items())
        assertEquals(listOf("") + (0..3).map { "-O$it" }, optimization.items())

        add.doClick(0)
        name.text = "DirectX"
        target.selectedItem = "dxil"
        assertEquals((0..9).map { "sm_6_$it" }, profile.items())
        profile.selectedItem = "sm_6_9"
        optimization.selectedItem = "-O3"
        defines.text = " FEATURE \n\nLEVEL=+2.5"
        paths.text = "shader includes\n$directory"
        duplicate.doClick(0)
        assertEquals(3, active.itemCount)
        assertEquals("sm_6_9", profile.selectedItem)
        name.text = "Debug"
        optimization.selectedItem = "-O0"
        active.selectedIndex = 0
        assertEquals("spirv_1_5", profile.selectedItem)
        assertEquals("", defines.text)
        active.selectedIndex = 1
        assertEquals("-O3", optimization.selectedItem)
        assertTrue(configurable.isModified)
        assertEquals(BuildOptions(), settings.options)

        configurable.apply()
        val directX = ShaderVariant(
            "DirectX", "dxil", "sm_6_9", "-O3", listOf("FEATURE", "LEVEL=+2.5"), listOf("shader includes", directory),
        )
        val debug = directX.copy(name = "Debug", optimization = "-O0")
        val expected = BuildOptions(listOf(ShaderVariant(), directX, debug), "DirectX")
        assertEquals(expected, settings.options)
        assertFalse(configurable.isModified)

        remove.doClick(0)
        assertEquals(2, active.itemCount)
        configurable.reset()
        assertEquals(3, active.itemCount)
        assertEquals("DirectX", name.text)
        assertFalse(configurable.isModified)
        active.selectedIndex = 2
        configurable.apply()
        assertEquals(expected.copy(selected = "Debug"), settings.options)
        remove.doClick(0)
        remove.doClick(0)
        assertFalse(remove.isEnabled)
        configurable.apply()
        assertEquals(BuildOptions(), settings.options)
    }

    @Test
    fun recordedSettingsSurviveSwitchesAndRemainEditable() = withSettings {
        val recorded = ShaderVariant(
            name = "Imported", optimization = "", debugInfo = "-g2", matrixLayout = MatrixLayout.ROW_MAJOR,
            emitSpirvDirectly = true, recordedFrom = "scene.slang · draw", inheritProjectSettings = false,
        )
        settings.options = BuildOptions(listOf(ShaderVariant(), recorded), recorded.name, ValidationMode.OFF)
        configurable.reset()
        assertFalse(configurable.isModified)
        assertEquals("-g2", debug.selectedItem)
        assertEquals(MatrixLayout.ROW_MAJOR, matrix.selectedItem)
        assertTrue(direct.isSelected)
        assertFalse(inherit.isSelected)
        name.text = "Renamed"
        matrix.selectedItem = MatrixLayout.COLUMN_MAJOR
        debug.selectedItem = "-g0"
        active.selectedIndex = 0
        assertFalse(direct.isSelected)
        assertTrue(inherit.isSelected)
        active.selectedIndex = 1
        configurable.apply()
        assertEquals(recorded.copy(name = "Renamed", debugInfo = "-g0", matrixLayout = MatrixLayout.COLUMN_MAJOR),
            settings.options.active)
        assertEquals(ValidationMode.OFF, settings.options.validation)
        target.selectedItem = "dxil"
        assertFalse(direct.isEnabled)
        assertFalse(direct.isSelected)
        inherit.isSelected = true
        optimization.selectedItem = "-O3"
        trigger.selectedItem = ValidationMode.TYPING
        active.selectedIndex = 0
        configurable.reset()
        assertFalse(configurable.isModified)
        assertEquals("spirv", target.selectedItem)
        assertTrue(direct.isEnabled)
        assertTrue(direct.isSelected)
        assertFalse(inherit.isSelected)
        assertEquals("", optimization.selectedItem)
        assertEquals(ValidationMode.OFF, trigger.selectedItem)
        name.text = "After reset"
        configurable.apply()
        val restored = recorded.copy(name = "After reset", debugInfo = "-g0", matrixLayout = MatrixLayout.COLUMN_MAJOR)
        assertEquals(BuildOptions(listOf(ShaderVariant(), restored), restored.name, ValidationMode.OFF), settings.options)
    }

    @Test
    fun invalidDraftsPreventAllChangesAndRevealTheAffectedVariant() = withSettings {
        duplicate.doClick(0)
        name.text = "  "
        reject(message("build.settings.invalid.name"))
        name.text = "default"
        reject(message("build.settings.invalid.name"))
        name.text = "Release"
        defines.text = "FOO=1\nFOO"
        reject(message("build.settings.invalid.defines"))
        defines.text = "FOO=a b"
        active.selectedIndex = 0
        reject(message("build.settings.invalid.defines"))
        assertEquals("Release", name.text)
        defines.text = "FOO=1"
        paths.text = "@file"
        reject(message("build.settings.invalid.paths"))
        configurable.reset()
        assertEquals(1, active.itemCount)
        assertFalse(configurable.isModified)
    }

    @Test
    fun allVariantsOnSaveIsOptInAndSurvivesApplyAndReset() = withSettings {
        trigger.selectedItem = ValidationMode.SAVE_ALL
        assertFalse(delay.isEnabled)
        assertTrue(configurable.isModified)
        assertEquals(BuildOptions(), settings.options)
        configurable.apply()
        assertEquals(BuildOptions(validation = ValidationMode.SAVE_ALL), settings.options)
        trigger.selectedItem = ValidationMode.TYPING
        configurable.reset()
        assertEquals(ValidationMode.SAVE_ALL, trigger.selectedItem)
        assertFalse(delay.isEnabled)
        assertFalse(configurable.isModified)
    }

    @Test
    fun validationDelayIsEditableOnlyAfterTypingAndEnforcesBothBounds() = withSettings {
        assertEquals(ValidationMode.SAVE, trigger.selectedItem)
        assertFalse(delay.isEnabled)
        trigger.selectedItem = ValidationMode.TYPING
        assertTrue(delay.isEnabled)
        for (invalid in listOf("", "bad", "199", "10001")) {
            delay.text = invalid
            reject(message("build.settings.invalid.delay"))
        }
        for (valid in listOf(200, 10000)) {
            delay.text = valid.toString()
            configurable.apply()
            assertEquals(BuildOptions(validation = ValidationMode.TYPING, delayMillis = valid), settings.options)
            assertFalse(configurable.isModified)
        }
        delay.text = ""
        trigger.selectedItem = ValidationMode.SAVE
        assertFalse(delay.isEnabled)
        configurable.apply()
        assertEquals(BuildOptions(validation = ValidationMode.SAVE, delayMillis = 10000), settings.options)
    }

    private fun JComboBox<*>.items() = List(itemCount) { getItemAt(it) }

    private fun JEditorPane.plainText() = document.run { getText(0, length).trim() }

    private class Form(
        val configurable: ShaderBuildConfigurable,
        val settings: ShaderBuildSettings,
        val directory: String,
    ) {
        val panel = configurable.createComponent()
        private val labels = UIUtil.findComponentsOfType(panel, JLabel::class.java)
        private val buttons = UIUtil.findComponentsOfType(panel, JButton::class.java)
        private val checks = UIUtil.findComponentsOfType(panel, JCheckBox::class.java)

        private fun field(label: String) = labels.single { it.text == label }.labelFor

        val active = field(message("build.settings.active")) as JComboBox<*>
        val name = field(message("build.settings.name")) as JTextField
        val target = field(message("build.settings.target")) as JComboBox<*>
        val profile = field(message("build.settings.profile")) as JComboBox<*>
        val optimization = field(message("build.settings.optimization")) as JComboBox<*>
        val debug = field(message("build.settings.debug")) as JComboBox<*>
        val matrix = field(message("build.settings.matrix")) as JComboBox<*>
        val direct: JCheckBox = checks.single { it.text == message("build.settings.direct") }
        val inherit: JCheckBox = checks.single { it.text == message("build.settings.inherit") }
        val defines = field(message("build.settings.defines")) as JTextArea
        val paths = field(message("build.settings.paths")) as JTextArea
        val trigger = field(message("build.settings.trigger")) as JComboBox<*>
        val delay = field(message("build.settings.delay")) as JTextField
        val shared = field(message("safety.shared")) as JTextField
        val preset = field(message("safety.profile")) as JComboBox<*>
        val invocations = field(message("safety.invocations")) as JTextField
        val add: JButton = buttons.single { it.text == message("build.settings.add") }
        val duplicate: JButton = buttons.single { it.text == message("build.settings.duplicate") }
        val remove: JButton = buttons.single { it.text == message("build.settings.remove") }

        fun reject(expected: String) {
            assertTrue(configurable.isModified)
            val error = assertThrows(ConfigurationException::class.java) { configurable.apply() }
            assertEquals(HtmlChunk.text(expected).toString(), error.messageHtml.toString())
            assertEquals(BuildOptions(), settings.options)
        }
    }

    private fun withSettings(test: Form.() -> Unit) {
        val fixture = NativeServerSupport.isolatedFixture("ShaderBuildSettings")
        runInEdtAndWait {
            fixture.setUp()
            try {
                val configurable = ShaderBuildConfigurable(fixture.project)
                try {
                    val form = Form(configurable, fixture.project.service(), fixture.tempDirPath)
                    configurable.reset()
                    form.test()
                } finally {
                    configurable.disposeUIResources()
                }
            } finally {
                fixture.tearDown()
            }
        }
    }
}
