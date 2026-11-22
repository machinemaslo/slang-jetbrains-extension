package slanglsp.editor.navigation.cpp

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.psi.PsiElement
import com.intellij.ui.components.ActionLink
import java.awt.Dimension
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

            val title = title(stock, symbolName) ?: return@attach
            show(stock, title) { button ->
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
                        showUsages = { location, configuration, current ->
                            handingOff = true
                            CppQuickUsages.show(editor, stock, position, location, current, configuration) {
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

    fun title(stock: JBPopup, symbolName: String): JLabel? =
        findTitle(stock.content.labels().filter { it.isShowing }, symbolName)

    internal fun findTitle(labels: Sequence<JLabel>, symbolName: String): JLabel? {
        val symbolType = SlangBundle.message("symbol.description")
        val titles = labels.filter { it.text.orEmpty().contains(symbolType, ignoreCase = true) }.toList()
        return titles.firstOrNull { it.text.orEmpty().contains(symbolName) } ?: titles.firstOrNull()
    }

    fun show(stock: JBPopup, title: JLabel, activate: (JButton) -> Unit) {
        val button = ActionLink(SlangBundle.message("cpp.usages.quick.view"))
        button.name = "cpp.view"
        button.font = title.font
        button.isFocusable = false
        button.autoHideOnDisable = false
        button.addActionListener { activate(button) }

        val readySize = button.preferredSize
        button.setCppViewSearching(true)
        val searchingSize = button.preferredSize
        button.setCppViewSearching(false)
        val reservedSize = Dimension(maxOf(readySize.width, searchingSize.width), maxOf(readySize.height, searchingSize.height))
        installPopupHeaderLink(stock, title, button, reservedSize)
    }
}

internal fun JButton.setCppViewSearching(searching: Boolean) {
    text = SlangBundle.message(if (searching) "cpp.usages.quick.searching" else "cpp.usages.quick.view")
    isEnabled = !searching
    parent?.revalidate()
}
