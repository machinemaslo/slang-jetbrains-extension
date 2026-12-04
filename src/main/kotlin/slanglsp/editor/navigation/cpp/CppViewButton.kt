package slanglsp.editor.navigation.cpp

import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.progress.ProgressIndicator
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
import slanglsp.reflection.CppTarget
import slanglsp.reflection.ReflectionMetadataLookup.Result.Unavailable
import slanglsp.reflection.ReflectionNavigation
import slanglsp.reflection.ReflectionNavigation.Lookup
import slanglsp.reflection.ReflectionRelationship
import slanglsp.reflection.supportsCppReflection

/** Adds C++ View beside the native Show Usages title. */
internal object CppViewButton {
    enum class Link { NAVIGATE, ADD_HEADER }

    fun prepare(editor: Editor, target: PsiElement): ((JBPopup) -> Unit)? {
        if (!supportsCppReflection() || !editor.contentComponent.isShowing) {
            return null
        }

        val file = target.containingFile ?: return null
        val project = file.project
        val offset = target.textOffset
        val declaration = CppUsageSearch.captureSource(file, editor, offset) ?: return null
        val name = target.text
        val navigation = project.service<ReflectionNavigation>()
        val stamp = editor.document.modificationStamp
        val source = file.virtualFile ?: return null

        fun current(): Boolean =
            !editor.isDisposed && file.isValid && editor.document.modificationStamp == stamp && declaration.isCurrent()

        fun lookupLink(indicator: ProgressIndicator): Link? {
            val result = navigation.findCpp(declaration, indicator)
            val results = if (result is Lookup.ChooseBuild) {
                result.choices.asSequence().map { choice -> navigation.findCpp(declaration, indicator, choice) }
            } else {
                sequenceOf(result)
            }
            return chooseLink(results) { ReflectionHeaderSetup.canOfferInstall(project, source) }
        }

        return attach@{ stock ->
            if (!current()) {
                return@attach
            }

            val title = title(stock, name) ?: return@attach
            computeForUsagePopup(project, stock, ::lookupLink) ready@{ link ->
                if (link == null || !current()) {
                    return@ready
                }
                show(stock, title) activate@{ button ->
                    if (editor.isDisposed || !editor.contentComponent.isShowing || !stock.isVisible) {
                        return@activate
                    }
                    if (!current()) {
                        notify(project, Unavailable.STALE.message())
                        return@activate
                    }
                    button.setCppViewSearching(true)
                    if (link == Link.NAVIGATE) {
                        openUsages(stock, editor, file, offset, button)
                        return@activate
                    }

                    computeForUsagePopup(project, stock, ::lookupLink) rechecked@{ fresh ->
                        if (!current() || fresh == null) {
                            button.setCppViewSearching(false)
                            return@rechecked
                        }
                        when (fresh) {
                            Link.NAVIGATE -> openUsages(stock, editor, file, offset, button)
                            Link.ADD_HEADER -> {
                                button.setCppViewSearching(false)
                                ReflectionHeaderSetup.offerInstall(project)
                            }
                        }
                    }
                }
            }
        }
    }

    internal fun chooseLink(results: Sequence<Lookup<CppTarget>>, canAddHeader: () -> Boolean): Link? {
        var allMissing = true
        var hasBuild = false
        for (result in results) {
            if (result is Lookup.Mapped && result.targets.any { it.relationship == ReflectionRelationship.DECLARATION }) {
                return Link.NAVIGATE
            }
            hasBuild = true
            allMissing = allMissing && result == Lookup.Rejected(Unavailable.MISSING_PACK)
        }
        return if (hasBuild && allMissing && canAddHeader()) Link.ADD_HEADER else null
    }

    private fun openUsages(
        stock: JBPopup,
        editor: Editor,
        file: PsiFile,
        offset: Int,
        button: JButton,
    ) {
        val position = stock.locationOnScreen
        var handingOff = false
        val started = CppUsageSearch.start(
            file, editor, offset,
            showUsages = { location, mapping, current ->
                handingOff = true
                CppQuickUsages.show(editor, stock, position, location, mapping, current) {
                    handingOff = false
                    button.setCppViewSearching(false)
                }
            },
            finished = {
                if (!handingOff) {
                    button.setCppViewSearching(false)
                }
            },
        )
        if (!started) {
            button.setCppViewSearching(false)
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
