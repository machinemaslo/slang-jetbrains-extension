package slanglsp.editor.navigation.cpp

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.psi.PsiElement
import com.intellij.ui.components.ActionLink
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JLabel
import slanglsp.SlangBundle
import slanglsp.editor.navigation.cpp.ReflectionMetadataLookup.Result.Unavailable

/** Adds C++ View beside the native Show Usages title. */
internal object CppViewButton {
    fun prepare(editor: Editor, target: PsiElement): ((JBPopup) -> Unit)? {
        if (!supportsCppReflection() || !editor.contentComponent.isShowing) {
            return null
        }

        val file = target.containingFile ?: return null
        val project = file.project
        val offset = target.textOffset
        if (file.virtualFile?.isInLocalFileSystem != true || structDeclarationAt(file, offset) == null) {
            return null
        }
        val symbolName = target.text
        val stamp = editor.document.modificationStamp

        return attach@{ stock ->
            if (!file.isValid) {
                return@attach
            }

            show(stock, symbolName) { button ->
                if (editor.isDisposed || editor.document.modificationStamp != stamp) {
                    notify(project, Unavailable.STALE.message())
                    return@show
                }

                val position = stock.locationOnScreen
                button.setCppViewSearching(true)
                ReflectionHeaderSetup.checkVersion(project) { replaced ->
                    if (replaced || editor.isDisposed || !editor.contentComponent.isShowing) {
                        button.setCppViewSearching(false)
                        return@checkVersion
                    }
                    if (editor.document.modificationStamp != stamp) {
                        button.setCppViewSearching(false)
                        notify(project, Unavailable.STALE.message())
                        return@checkVersion
                    }

                    var openingSetup = false
                    var handingOff = false
                    val started = CppUsageSearch.start(
                        file, editor, offset,
                        unavailable = { reason ->
                            if (stock.isVisible && (reason == Unavailable.MISSING_PACK || reason == Unavailable.NO_ACTIVE_BUILD)) {
                                openingSetup = true
                                button.setCppViewSearching(false)
                                ReflectionHeaderSetup.open(project, button, reason.message())
                            } else {
                                notify(project, reason.message())
                            }
                        },
                        showUsages = { location, current ->
                            handingOff = true
                            CppQuickUsages.show(editor, stock, position, location, current) {
                                handingOff = false
                                button.setCppViewSearching(false)
                            }
                        },
                        finished = {
                            if (!openingSetup && !handingOff) {
                                button.setCppViewSearching(false)
                            }
                        },
                    )
                    if (!started) {
                        button.setCppViewSearching(false)
                    }
                }
            }
        }
    }

    private fun show(stock: JBPopup, symbolName: String, activate: (JButton) -> Unit) {
        val symbolType = SlangBundle.message("symbol.description")
        val titles = stock.content.labels().filter { it.isShowing && it.text.orEmpty().contains(symbolType, ignoreCase = true) }.toList()
        val title = titles.firstOrNull { it.text.orEmpty().contains(symbolName) } ?: titles.firstOrNull() ?: return
        val button = ActionLink(SlangBundle.message("cpp.usages.quick.view"))
        button.font = title.font
        button.isFocusable = false
        button.autoHideOnDisable = false
        button.addActionListener { activate(button) }

        val readySize = button.preferredSize
        button.setCppViewSearching(true)
        val searchingSize = button.preferredSize
        button.setCppViewSearching(false)
        val reservedSize = Dimension(maxOf(readySize.width, searchingSize.width), maxOf(readySize.height, searchingSize.height))
        placeNextToTitle(title, button, reservedSize)

        val titleSize = title.preferredSize
        val width = (titleSize.width - title.width).coerceAtLeast(0)
        val height = (titleSize.height - title.height).coerceAtLeast(0)
        if (width > 0 || height > 0) {
            val size = stock.size
            stock.setSize(Dimension(size.width + width, size.height + height))
            stock.moveToFitScreen()
        }
        title.revalidate()
        title.repaint()
    }
}

internal fun JButton.setCppViewSearching(searching: Boolean) {
    text = SlangBundle.message(if (searching) "cpp.usages.quick.searching" else "cpp.usages.quick.view")
    isEnabled = !searching
    parent?.revalidate()
}

private fun Component.labels(): Sequence<JLabel> = when (this) {
    is JLabel -> sequenceOf(this)
    is Container -> components.asSequence().flatMap { it.labels() }
    else -> emptySequence()
}

/** Reserve room within the existing title cell without changing the IDE's header layout. */
internal fun placeNextToTitle(title: JLabel, button: JButton, reservedSize: Dimension = button.preferredSize) {
    val gap = JBUI.scale(8)
    val padding = title.insets
    val reserved = reservedSize.width + gap
    val extraHeight = (reservedSize.height + padding.top + padding.bottom - title.preferredSize.height).coerceAtLeast(0)
    title.border = BorderFactory.createCompoundBorder(
        title.border, BorderFactory.createEmptyBorder(extraHeight / 2, 0, extraHeight - extraHeight / 2, reserved),
    )
    title.layout = object : BorderLayout() {
        override fun layoutContainer(parent: Container) {
            val link = button.preferredSize
            val textEnd = title.preferredSize.width - reserved - padding.right
            val available = (parent.width - padding.left - padding.right).coerceAtLeast(0)
            val width = minOf(link.width, available)
            val height = minOf(link.height, parent.height)
            val limit = parent.width - padding.right - width
            if (limit < padding.left) {
                button.setBounds(0, 0, 0, 0)
            } else {
                val x = (textEnd + gap).coerceIn(padding.left, limit)
                button.setBounds(x, (parent.height - height) / 2, width, height)
            }
        }
    }
    title.add(button)
}
