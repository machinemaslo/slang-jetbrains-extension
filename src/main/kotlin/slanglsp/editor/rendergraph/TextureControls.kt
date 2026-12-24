package slanglsp.editor.rendergraph

import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.WrapLayout
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.JPanel
import javax.swing.JSlider
import javax.swing.JSpinner
import javax.swing.SpinnerNumberModel
import slanglsp.SlangBundle.message

/** Only the standalone texture editor needs display mapping and comparison controls. */
internal class TextureControls(
    history: ActionLink,
    zoom: (Double) -> Unit,
    onReset: () -> Unit,
    refresh: () -> Unit,
    moveWipe: (Int) -> Unit,
) : JPanel(WrapLayout(FlowLayout.LEADING, JBUI.scale(5), JBUI.scale(2))) {
    private val stats = JBCheckBox(message("graph.stats"))
    private val invalid = JBCheckBox("NaN/Inf")
    private val channels = "RGBA".mapIndexed { i, c -> JBCheckBox("$c", i != 3) }
    private val exposure = JSpinner(SpinnerNumberModel(0.0, -32.0, 32.0, 0.5))
    private val low = JSpinner(SpinnerNumberModel(0.0, null, null, 0.1))
    private val high = JSpinner(SpinnerNumberModel(1.0, null, null, 0.1))
    private val comparison = ComboBox(CompareMode.entries.map { message("graph.${it.name}") }.toTypedArray())
    private val wipe = JSlider(0, 100, 50)
    private var updating = false
    val histogram get() = stats.isSelected
    val comparing get() = comparison.selectedIndex != CompareMode.CURRENT.ordinal
    val mapping get() = Mapping(
        channels.indices.sumOf { if (channels[it].isSelected) 1 shl it else 0 },
        exposure.value as Double, low.value as Double, high.value as Double, invalid.isSelected,
        CompareMode.entries[comparison.selectedIndex],
    )

    init {
        fun changed() {
            if (updating) return
            wipe.isVisible = comparison.selectedIndex == CompareMode.WIPE.ordinal
            refresh()
        }

        comparison.accessibleContext.accessibleName = message("graph.CURRENT")
        wipe.accessibleContext.accessibleName = message("graph.WIPE")
        wipe.preferredSize = JBUI.size(90, 22)
        wipe.addChangeListener { moveWipe(wipe.value) }
        add(ActionLink(message("graph.fitImage")) { zoom(0.0) })
        add(ActionLink("1:1") { zoom(1.0) })
        for (check in channels + listOf(invalid, stats)) {
            add(check)
            check.addActionListener { changed() }
        }
        val ranges = listOf("EV" to exposure, message("graph.low") to low, message("graph.high") to high)
        for ((label, spinner) in ranges) {
            spinner.preferredSize = JBUI.size(72, 26)
            spinner.addChangeListener { changed() }
            add(JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
                add(JBLabel(label).apply { labelFor = spinner }, BorderLayout.WEST)
                add(spinner)
            })
        }
        add(comparison)
        comparison.addActionListener { changed() }
        add(wipe)
        add(history)
        add(ActionLink(message("graph.reset")) { onReset() })
    }

    fun compare() {
        if (comparison.isEnabled) comparison.selectedIndex = CompareMode.WIPE.ordinal
    }

    fun disableComparison() {
        updating = true
        comparison.selectedIndex = CompareMode.CURRENT.ordinal
        comparison.isEnabled = false
        wipe.isVisible = false
        updating = false
    }

    fun reset(comparable: Boolean = comparison.isEnabled) {
        updating = true
        comparison.isEnabled = comparable
        channels.forEachIndexed { i, control -> control.isSelected = i != 3 }
        invalid.isSelected = false
        stats.isSelected = false
        exposure.value = 0.0
        low.value = 0.0
        high.value = 1.0
        comparison.selectedIndex = 0
        wipe.isVisible = false
        wipe.value = 50
        updating = false
    }
}
