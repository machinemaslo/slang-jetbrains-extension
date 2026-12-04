package slanglsp.editor.navigation.cpp

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.util.ProgressIndicatorBase
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.util.Disposer
import com.intellij.ui.dsl.gridLayout.GridLayout
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GridBagLayout
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel

internal fun Component.labels(): Sequence<JLabel> = when (this) {
    is JLabel -> sequenceOf(this)
    is Container -> components.asSequence().flatMap { it.labels() }
    else -> emptySequence()
}

internal fun usageSymbolPattern(name: String): Regex =
    Regex("(?<![\\p{L}\\p{N}_])${Regex.escape(name)}(?![\\p{L}\\p{N}_])")

internal fun <T> computeForUsagePopup(
    project: Project,
    popup: JBPopup,
    compute: (ProgressIndicator) -> T?,
    complete: (T?) -> Unit,
) {
    if (project.isDisposed || popup.isDisposed) {
        return
    }

    val indicator = ProgressIndicatorBase()
    Disposer.register(popup) { indicator.cancel() }
    AppExecutorUtil.getAppExecutorService().submit {
        val result = try {
            ProgressManager.getInstance().runProcess<T?>({
                indicator.checkCanceled()
                if (project.isDisposed || DumbService.isDumb(project)) null else compute(indicator)
            }, indicator)
        } catch (_: IndexNotReadyException) {
            null
        }
        ApplicationManager.getApplication().invokeLater({
            if (!project.isDisposed && !indicator.isCanceled && popup.isVisible) {
                complete(result)
            }
        }, ModalityState.nonModal())
    }
}

internal fun installPopupHeaderLink(
    popup: JBPopup,
    title: JLabel,
    button: JButton,
    reservedSize: Dimension = button.preferredSize,
): Boolean {
    val before = title.size
    val cell = placeNextToTitle(title, button, reservedSize) ?: return false
    val preferred = cell.preferredSize
    val extraWidth = (preferred.width - before.width).coerceAtLeast(0)
    val extraHeight = (preferred.height - before.height).coerceAtLeast(0)
    if (extraWidth > 0 || extraHeight > 0) {
        // Grow only where the header needs room; packing the whole popup can resize the usage list or preview.
        val current = popup.size
        popup.setSize(Dimension(current.width + extraWidth, current.height + extraHeight))
        popup.moveToFitScreen()
    }
    return true
}

/** Keep the native title and link in separate paint bounds, even on a narrow screen. */
@Suppress("UnstableApiUsage") // Native popup headers can use the platform's experimental grid.
internal fun placeNextToTitle(title: JLabel, button: JButton, reservedSize: Dimension = button.preferredSize): JPanel? {
    val parent = title.parent ?: return null
    if (parent is PopupHeaderCell) {
        return null
    }
    val constraints = when (val layout = parent.layout) {
        is GridLayout -> layout.getConstraints(title) ?: return null
        is GridBagLayout -> layout.getConstraints(title)
        is BorderLayout -> layout.getConstraints(title) ?: return null
        is BoxLayout, is FlowLayout, is java.awt.GridLayout -> null
        else -> return null
    }
    val index = parent.getComponentZOrder(title)
    parent.remove(index)
    val cell = PopupHeaderCell(title, button, reservedSize)
    parent.add(cell, constraints, index)
    parent.revalidate()
    parent.repaint()
    return cell
}

private class PopupHeaderCell(
    private val title: JLabel,
    private val link: JButton,
    private val reserved: Dimension,
) : JPanel(null) {
    private val gap = JBUI.scale(8)

    init {
        isOpaque = false
        add(title)
        add(link)
    }

    override fun getPreferredSize(): Dimension = title.preferredSize.let {
        Dimension(it.width + gap + reserved.width, maxOf(it.height, reserved.height))
    }

    override fun getMinimumSize(): Dimension = Dimension(reserved.width, preferredSize.height)

    private fun titleWidth(width: Int): Int = (width - gap - reserved.width).coerceIn(0, title.preferredSize.width)

    override fun getBaseline(width: Int, height: Int): Int = title.getBaseline(titleWidth(width), height)

    override fun doLayout() {
        val titleWidth = titleWidth(width)
        title.setBounds(0, 0, titleWidth, height)

        val linkSize = link.preferredSize
        val linkX = minOf(titleWidth + gap, (width - reserved.width).coerceAtLeast(0))
        val linkHeight = minOf(height, linkSize.height)
        link.setBounds(linkX, (height - linkHeight) / 2, minOf(linkSize.width, width - linkX), linkHeight)
    }
}
