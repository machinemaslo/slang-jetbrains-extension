package slanglsp.editor.navigation.cpp

import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.ui.components.ActionLink
import java.awt.Dimension
import java.awt.event.KeyEvent
import javax.swing.JButton
import javax.swing.JLabel
import slanglsp.SlangBundle
import slanglsp.reflection.ReflectionMetadataLookup.Result.Unavailable
import slanglsp.reflection.ReflectionNavigation
import slanglsp.reflection.ReflectionNavigation.Lookup
import slanglsp.reflection.supportsCppReflection

/** Adds C++ View beside the native Show Usages title. */
internal object CppViewButton {
    private sealed interface Link {
        data object Switch : Link
        data class Setup(val reason: Unavailable) : Link
    }

    fun prepare(editor: Editor, target: PsiElement): ((JBPopup) -> Unit)? {
        if (!supportsCppReflection() || !editor.contentComponent.isShowing) {
            return null
        }

        val file = target.containingFile ?: return null
        val project = file.project
        val offset = target.textOffset
        val declaration = CppUsageSearch.captureDeclaration(file, editor, offset) ?: return null
        val navigation = project.service<ReflectionNavigation>()
        val stamp = editor.document.modificationStamp

        return attach@{ stock ->
            if (!file.isValid) {
                return@attach
            }

            val title = title(stock, declaration.name) ?: return@attach
            computeForUsagePopup(project, stock, { indicator ->
                val result = navigation.findCpp(declaration, indicator)
                val mapped = when (result) {
                    is Lookup.Mapped -> result.targets.isNotEmpty()
                    is Lookup.ChooseBuild -> result.choices.any { choice ->
                        navigation.findCpp(declaration, indicator, choice) is Lookup.Mapped
                    }
                    is Lookup.Rejected -> false
                }
                when {
                    mapped -> Link.Switch
                    ReflectionHeaderSetup.isHeaderMissing(project) ->
                        Link.Setup((result as? Lookup.Rejected)?.reason ?: Unavailable.MISSING_PACK)
                    else -> null
                }
            }) ready@{ link ->
                if (editor.isDisposed || editor.document.modificationStamp != stamp || !declaration.isCurrent()) {
                    return@ready
                }
                when (link) {
                    Link.Switch -> installSwitch(stock, title, editor, file, offset, stamp)
                    is Link.Setup -> show(stock, title) { button ->
                        button.setCppViewSearching(true)
                        ReflectionHeaderSetup.open(project, link.reason.message()) { button.setCppViewSearching(false) }
                    }
                    null -> Unit
                }
            }
        }
    }

    private fun installSwitch(
        stock: JBPopup,
        title: JLabel,
        editor: Editor,
        file: PsiFile,
        offset: Int,
        stamp: Long,
    ) {
        val project = file.project
        show(stock, title) { button ->
            if (editor.isDisposed || editor.document.modificationStamp != stamp) {
                notify(project, Unavailable.STALE.message())
                return@show
            }

            val position = stock.locationOnScreen
            button.setCppViewSearching(true)
            ReflectionHeaderSetup.checkVersion(project) { replaced ->
                if (replaced || editor.isDisposed || !editor.contentComponent.isShowing || !stock.isVisible) {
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
                            ReflectionHeaderSetup.open(project, reason.message()) {
                                button.setCppViewSearching(false)
                            }
                        } else {
                            notify(project, reason.message())
                        }
                    },
                    showUsages = { location, mapping, current ->
                        handingOff = true
                        CppQuickUsages.show(editor, stock, position, location, mapping, current) {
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

    fun title(stock: JBPopup, symbolName: String): JLabel? =
        findTitle(stock.content.labels().filter { it.isShowing }, symbolName)

    internal fun findTitle(labels: Sequence<JLabel>, symbolName: String): JLabel? {
        val symbolType = SlangBundle.message("symbol.description")
        val token = usageSymbolPattern(symbolName)
        var unnamedTitle: JLabel? = null
        for (label in labels) {
            val text = StringUtil.stripHtml(label.text.orEmpty(), false).replace("&nbsp;", " ").trim()
            if (text.equals(symbolType, ignoreCase = true)) {
                // The native PSI title can omit the name when the target is a lexer token.
                unnamedTitle = label
            } else if (text.startsWith("$symbolType ", ignoreCase = true) &&
                token.containsMatchIn(text.substring(symbolType.length))) {
                return label
            }
        }
        return unnamedTitle
    }

    fun show(stock: JBPopup, title: JLabel, activate: (JButton) -> Unit) {
        val button = ActionLink(SlangBundle.message("cpp.usages.quick.view"))
        button.name = "cpp.view"
        button.font = title.font
        button.isFocusable = true
        button.mnemonic = KeyEvent.VK_C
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
