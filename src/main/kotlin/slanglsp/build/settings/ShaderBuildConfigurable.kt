package slanglsp.build.settings

import com.intellij.openapi.components.service
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import java.awt.event.ItemEvent
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JComponent
import slanglsp.SlangBundle.message
import slanglsp.build.BuildOptions
import slanglsp.build.MatrixLayout
import slanglsp.build.ShaderBuildSettings
import slanglsp.build.ShaderVariant
import slanglsp.build.ValidationMode
import slanglsp.build.debugLevels
import slanglsp.build.optimizationLevels
import slanglsp.build.targets.ShaderOutput
import slanglsp.build.targets.shaderOutput

internal class ShaderBuildConfigurable(private val project: Project) : SearchableConfigurable {
    private var form: BuildForm? = null

    override fun getId() = "slanglsp.ShaderBuilds"

    override fun getDisplayName() = message("build.settings.title")

    override fun createComponent(): JComponent {
        val editor = form ?: BuildForm(project.service<ShaderBuildSettings>()).also { form = it }
        return editor.panel
    }

    override fun isModified() = form?.isModified() == true

    override fun reset() {
        form?.reset()
    }

    @Throws(ConfigurationException::class)
    override fun apply() {
        form?.apply()
    }

    override fun disposeUIResources() {
        form = null
    }
}

private val buildTargets = ShaderOutput.entries.map { it.id }
private val delayRange = 200..10000

private fun targetHelp(output: ShaderOutput) = when (output) {
    ShaderOutput.SPIRV -> message("build.settings.target.spirv")
    ShaderOutput.SPIRV_ASM -> message("build.settings.target.spirv.asm")
    ShaderOutput.DXIL, ShaderOutput.DXIL_ASM -> message("build.settings.target.dxil")
    ShaderOutput.DXBC, ShaderOutput.DXBC_ASM -> message("build.settings.target.dxbc")
    ShaderOutput.HLSL, ShaderOutput.GLSL, ShaderOutput.METAL, ShaderOutput.WGSL ->
        message("build.settings.target.source")
    ShaderOutput.CPP, ShaderOutput.CUDA -> message("build.settings.target.prelude")
    ShaderOutput.PTX -> message("build.settings.target.ptx")
    ShaderOutput.METALLIB, ShaderOutput.METALLIB_ASM -> message("build.settings.target.metallib")
    ShaderOutput.LLVM_SHADER_IR -> message("build.settings.target.llvm")
    ShaderOutput.SLANG_VM -> message("build.settings.target.vm")
    else -> message("build.check.frontend", output.id)
}

// Keep each item selectable even while two variants have identical, unfinished edits.
private class Draft(var variant: ShaderVariant)

private fun levels(values: List<String>) = ComboBox(values.toTypedArray()).apply {
    renderer = textListCellRenderer("") { it.ifEmpty { message("build.settings.compiler.default") } }
}

private class BuildForm(private val settings: ShaderBuildSettings) {
    private var original = settings.options
    private val active = ComboBox<Draft>().apply {
        renderer = textListCellRenderer("") { it.variant.name.ifBlank { message("build.settings.unnamed") } }
    }
    private val remove = JButton(message("build.settings.remove"))
    private val name = JBTextField()
    private val target = ComboBox(buildTargets.toTypedArray())
    private val profile = levels(ShaderOutput.SPIRV.profiles)
    private val optimization = levels(optimizationLevels)
    private val debug = levels(debugLevels)
    private val matrix = ComboBox(MatrixLayout.entries.toTypedArray()).apply {
        renderer = textListCellRenderer("") { it.flag.ifEmpty { message("build.settings.compiler.default") } }
    }
    private val direct = JBCheckBox(message("build.settings.direct"))
    private val inherit = JBCheckBox(message("build.settings.inherit"))
    private val origin = JBTextField().apply {
        isEditable = false
        emptyText.text = message("build.settings.manual")
    }
    private val defines = JBTextArea(3, 25)
    private val paths = JBTextArea(3, 25)
    private val trigger = ComboBox(ValidationMode.entries.toTypedArray()).apply {
        renderer = textListCellRenderer("") {
            when (it) {
                ValidationMode.OFF -> message("build.settings.off")
                ValidationMode.SAVE -> message("build.settings.save")
                ValidationMode.SAVE_ALL -> message("build.settings.save.all.variants")
                ValidationMode.TYPING -> message("build.settings.typing")
            }
        }
    }
    private val delay = JBTextField(6)

    val panel = panel {
        row(message("build.settings.active")) {
            cell(active).columns(20).align(AlignX.FILL).resizableColumn()
        }
        row {
            button(message("build.settings.add")) { add(ShaderVariant(), message("build.settings.new")) }
            button(message("build.settings.duplicate")) {
                val variant = readVariant()
                add(variant, message("build.settings.copy", variant.name))
            }
            cell(remove)
        }
        row(message("build.settings.name")) {
            cell(name).align(AlignX.FILL).onChanged {
                val draft = active.selectedItem as Draft
                draft.variant = draft.variant.copy(name = it.text.trim())
                active.repaint()
            }
        }
        row(message("build.settings.origin")) { cell(origin).columns(25).align(AlignX.FILL) }
        row(message("build.settings.target")) {
            val help = checkNotNull(cell(target).comment(targetHelp(ShaderOutput.SPIRV)).comment)
            cell(direct)
            target.addItemListener { event ->
                if (event.stateChange == ItemEvent.SELECTED) {
                    val output = checkNotNull(shaderOutput(event.item as String))
                    help.text = targetHelp(output)
                    profile.model = DefaultComboBoxModel(output.profiles.toTypedArray())
                    profile.isEnabled = output.profiles.size > 1
                    direct.isEnabled = output.supportsDirectSpirv
                    if (!direct.isEnabled) direct.isSelected = false
                }
            }
        }
        row(message("build.settings.profile")) { cell(profile) }
        row(message("build.settings.optimization")) { cell(optimization) }
        row(message("build.settings.debug")) { cell(debug) }
        row(message("build.settings.matrix")) { cell(matrix) }
        row { cell(inherit) }
        row(message("build.settings.defines")) {
            scrollCell(defines).align(AlignX.FILL).comment(message("build.settings.defines.help"))
        }
        row(message("build.settings.paths")) {
            scrollCell(paths).align(AlignX.FILL).comment(message("build.settings.paths.help"))
        }
        group(message("build.settings.validation")) {
            row(message("build.settings.trigger")) { cell(trigger) }
            row(message("build.settings.delay")) { cell(delay) }
        }
    }

    init {
        active.addItemListener { event ->
            val draft = event.item as Draft
            if (event.stateChange == ItemEvent.DESELECTED) {
                draft.variant = readVariant(draft)
            } else {
                showVariant(draft.variant)
            }
        }
        remove.addActionListener {
            active.removeItemAt(active.selectedIndex)
            remove.isEnabled = active.itemCount > 1
        }
        trigger.addActionListener {
            delay.isEnabled = trigger.selectedItem == ValidationMode.TYPING
            if (!delay.isEnabled && delay.text.toIntOrNull() !in delayRange) {
                delay.text = original.delayMillis.toString()
            }
        }
        load(original)
    }

    private fun add(template: ShaderVariant, baseName: String) {
        val names = variants().mapTo(hashSetOf()) { it.name.lowercase() }
        var candidate = baseName
        var suffix = 2
        while (candidate.lowercase() in names) {
            candidate = "$baseName ${suffix++}"
        }
        val draft = Draft(template.copy(name = candidate))
        active.addItem(draft)
        active.selectedItem = draft
        remove.isEnabled = true
        name.selectAll()
        name.requestFocusInWindow()
    }

    private fun showVariant(variant: ShaderVariant) {
        name.text = variant.name
        target.selectedItem = checkNotNull(shaderOutput(variant.target)).id
        profile.selectedItem = variant.profile
        optimization.selectedItem = variant.optimization
        debug.selectedItem = variant.debugInfo
        matrix.selectedItem = variant.matrixLayout
        direct.isSelected = variant.emitSpirvDirectly
        inherit.isSelected = variant.inheritProjectSettings
        origin.text = variant.recordedFrom
        origin.caretPosition = 0
        defines.text = variant.defines.joinToString("\n")
        paths.text = variant.includePaths.joinToString("\n")
    }

    private fun readVariant(draft: Draft = active.selectedItem as Draft) = ShaderVariant(
        name = name.text.trim(),
        target = draft.variant.target.takeIf { shaderOutput(it)?.id == target.selectedItem }
            ?: target.selectedItem as String,
        profile = profile.selectedItem as String,
        optimization = optimization.selectedItem as String,
        debugInfo = debug.selectedItem as String,
        matrixLayout = matrix.selectedItem as MatrixLayout,
        emitSpirvDirectly = direct.isSelected,
        inheritProjectSettings = inherit.isSelected,
        recordedFrom = origin.text,
        defines = defines.text.lineSequence().map(String::trim).filter(String::isNotEmpty).toList(),
        includePaths = paths.text.lines().filter(String::isNotBlank),
    )

    private fun variants(): List<ShaderVariant> {
        val selected = active.selectedIndex
        return List(active.itemCount) { index ->
            if (index == selected) readVariant() else active.getItemAt(index).variant
        }
    }

    private fun options(): BuildOptions {
        val variants = variants()
        return BuildOptions(
            variants = variants,
            selected = variants[active.selectedIndex].name,
            validation = trigger.selectedItem as ValidationMode,
            delayMillis = delay.text.toIntOrNull() ?: 0,
        )
    }

    fun isModified() = options() != original

    fun reset() {
        original = settings.options
        load(original)
    }

    private fun load(options: BuildOptions) {
        val drafts = options.variants.map(::Draft)
        val selected = drafts.first { it.variant.name == options.selected }
        active.model = DefaultComboBoxModel(drafts.toTypedArray()).apply { selectedItem = selected }
        showVariant(selected.variant)
        remove.isEnabled = drafts.size > 1
        delay.text = options.delayMillis.toString()
        trigger.selectedItem = options.validation
    }

    fun apply() {
        val value = options()
        if (value == original) return
        if (value.delayMillis !in delayRange) {
            delay.requestFocusInWindow()
            throw ConfigurationException(message("build.settings.invalid.delay"))
        }
        val names = hashSetOf<String>()
        for ((index, variant) in value.variants.withIndex()) {
            if (!names.add(variant.name.lowercase()) || !ShaderVariant(name = variant.name).isValid()) {
                active.selectedIndex = index
                name.requestFocusInWindow()
                throw ConfigurationException(message("build.settings.invalid.name"))
            }
            if (!variant.isValid()) {
                active.selectedIndex = index
                if (!ShaderVariant(defines = variant.defines).isValid()) {
                    defines.requestFocusInWindow()
                    throw ConfigurationException(message("build.settings.invalid.defines"))
                }
                paths.requestFocusInWindow()
                throw ConfigurationException(message("build.settings.invalid.paths"))
            }
        }
        settings.options = value
        original = value
    }
}
