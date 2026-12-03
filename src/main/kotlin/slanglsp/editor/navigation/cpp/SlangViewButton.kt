package slanglsp.editor.navigation.cpp

import com.intellij.find.actions.ShowUsagesAction
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.JBPopupListener
import com.intellij.openapi.ui.popup.LightweightWindowEvent
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.ActionLink
import java.awt.Point
import java.awt.event.KeyEvent
import javax.swing.JLabel
import javax.swing.SwingUtilities
import slanglsp.SlangBundle
import slanglsp.editor.navigation.UsagePopup
import slanglsp.reflection.ReflectionLocation
import slanglsp.reflection.ReflectionMetadataLookup.Result.Unavailable
import slanglsp.reflection.ReflectionMetadataLookup.SlangTarget
import slanglsp.reflection.ReflectionNavigation
import slanglsp.reflection.ReflectionNavigation.BuildChoice
import slanglsp.reflection.ReflectionNavigation.Lookup
import slanglsp.reflection.ReflectionRelationship

internal object SlangViewButton {
    private val log = Logger.getInstance("#slanglsp.cpp.usage.timing")

    fun watch(editor: Editor, popup: JBPopup, cpp: ReflectionLocation, buildChoice: BuildChoice? = null) {
        val project = editor.project ?: return
        val document = FileDocumentManager.getInstance().getCachedDocument(cpp.file) ?: return
        val identifier = cppIdentifier(document.immutableCharSequence, cpp.offset) ?: return
        val title = title(popup, identifier) ?: return
        log.debug("Slang View: matching C++ usage popup found; checking the reflection pack")

        val navigation = project.service<ReflectionNavigation>()
        computeForUsagePopup(project, popup, { indicator ->
            prepareTargets(project, navigation.findSlang(cpp, indicator, buildChoice), indicator)
        }) apply@{ prepared ->
            val mapping = prepared?.result as? Lookup.Mapped ?: return@apply
            if (prepared.targets.isEmpty()) {
                log.debug("Slang View: no fresh Slang mapping for the C++ popup")
                return@apply
            }
            val button = ActionLink(SlangBundle.message("cpp.usages.slang.view"))
            button.name = "slang.view"
            button.font = title.font
            button.isFocusable = true
            button.mnemonic = KeyEvent.VK_S
            button.autoHideOnDisable = false
            button.addActionListener {
                button.isEnabled = false
                computeForUsagePopup(project, popup, { indicator ->
                    prepareTargets(project, navigation.findSlang(cpp, indicator, mapping.buildChoice), indicator)
                }) { preparedFresh ->
                    val fresh = preparedFresh?.result
                    val targets = preparedFresh?.targets.orEmpty()
                    when {
                        fresh !is Lookup.Mapped || targets.isEmpty() -> {
                            button.isEnabled = true
                            notify(project, (fresh as? Lookup.Rejected)?.reason?.message() ?: Unavailable.STALE.message())
                        }
                        targets.size == 1 -> showUsages(editor, popup, targets.single(), cpp, fresh) {
                            button.isEnabled = true
                        }
                        else -> chooseTarget(editor, popup, cpp, fresh, targets) {
                            button.isEnabled = true
                        }
                    }
                }
            }
            if (installPopupHeaderLink(popup, title, button)) {
                log.debug("Slang View: attached to the C++ usage popup")
            }
        }
    }

    fun title(popup: JBPopup, identifier: String): JLabel? {
        val token = usageSymbolPattern(identifier)
        return popup.content.labels()
            .filter { label -> label.isShowing && label.text?.let(token::containsMatchIn) == true }
            .minByOrNull { label -> if (label.text.startsWith("<html", ignoreCase = true)) 0 else 1 }
    }

    private data class Prepared(val result: Lookup<SlangTarget>, val targets: List<SlangTarget>)

    private fun prepareTargets(project: Project, result: Lookup<SlangTarget>, indicator: ProgressIndicator): Prepared {
        val targets = (result as? Lookup.Mapped)?.targets.orEmpty().filter { target ->
            indicator.checkCanceled()
            target.relationship == ReflectionRelationship.DECLARATION &&
                runReadActionBlocking { declaration(project, target) != null }
        }
        return Prepared(result, targets)
    }

    private fun chooseTarget(
        editor: Editor,
        popup: JBPopup,
        cpp: ReflectionLocation,
        mapping: Lookup.Mapped<SlangTarget>,
        targets: List<SlangTarget>,
        finished: () -> Unit,
    ) {
        val chooser = JBPopupFactory.getInstance().createPopupChooserBuilder(targets.map(::TargetChoice))
            .setTitle(SlangBundle.message("cpp.usages.slang.choose"))
            .setItemChosenCallback { choice ->
                showUsages(editor, popup, choice.target, cpp, mapping, finished)
            }
            .addListener(object : JBPopupListener {
                override fun onClosed(event: LightweightWindowEvent) {
                    if (!event.isOk) {
                        finished()
                    }
                }
            })
            .createPopup()
        chooser.showInScreenCoordinates(popup.content, popup.locationOnScreen)
    }

    private data class TargetChoice(val target: SlangTarget) {
        override fun toString(): String =
            target.label()
    }

    private fun showUsages(
        editor: Editor,
        popup: JBPopup,
        target: SlangTarget,
        cpp: ReflectionLocation,
        mapping: Lookup.Mapped<SlangTarget>,
        finished: () -> Unit,
    ) {
        val project = editor.project
        if (project == null || project.isDisposed || editor.isDisposed) {
            finished()
            return
        }
        withCurrentReflection(project, mapping, { reason ->
            finished()
            reason?.let { notify(project, it.message()) }
        }) navigate@{
            if (editor.isDisposed || !editor.contentComponent.isShowing || !popup.isVisible) {
                finished()
                return@navigate
            }
            val symbol = runReadActionBlocking { declaration(project, target) }
            if (symbol == null) {
                finished()
                notify(project, Unavailable.STALE.message())
                return@navigate
            }

            val position = popup.locationOnScreen
            val component = editor.contentComponent
            val point = Point(position)
            SwingUtilities.convertPointFromScreen(point, component)
            val anchor = RelativePoint(component, point)
            UsagePopup.watch(
                editor, anchor,
                onShown = { slangPopup ->
                    slangPopup.setLocation(position)
                    slangPopup.moveToFitScreen()
                    addReturnLink(editor, slangPopup, target, cpp, mapping.buildChoice)
                    finished()
                },
                clearHover = false,
                accepts = { candidate -> CppViewButton.title(candidate, target.name) != null },
                onAbandoned = finished,
            )
            popup.cancel()
            // The source editor owns the native popup; native Show Usages may navigate directly instead.
            ShowUsagesAction.startFindUsages(symbol, anchor, editor)
        }
    }

    private fun addReturnLink(
        editor: Editor,
        popup: JBPopup,
        target: SlangTarget,
        cpp: ReflectionLocation,
        buildChoice: BuildChoice?,
    ) {
        val project = editor.project ?: return
        val header = CppViewButton.title(popup, target.name) ?: return
        val navigation = project.service<ReflectionNavigation>()
        CppViewButton.show(popup, header) { button ->
            val position = popup.locationOnScreen
            button.setCppViewSearching(true)
            computeForUsagePopup(project, popup, { indicator ->
                navigation.findSlang(cpp, indicator, buildChoice)
            }) apply@{ fresh ->
                if (fresh !is Lookup.Mapped || target !in fresh.targets) {
                    button.setCppViewSearching(false)
                    notify(project, (fresh as? Lookup.Rejected)?.reason?.message() ?: Unavailable.STALE.message())
                    return@apply
                }
                CppQuickUsages.show(
                    editor, popup, position, cpp, fresh, current = { popup.isVisible },
                ) { button.setCppViewSearching(false) }
            }
        }
        log.debug("Slang View: attached the C++ return link to the Slang usage popup")
    }

    private fun declaration(project: Project, target: SlangTarget): PsiElement? {
        if (!target.file.isValid ||
            FileDocumentManager.getInstance().getDocument(target.file)?.modificationStamp != target.location.stamp) {
            return null
        }
        val file = PsiManager.getInstance(project).findFile(target.file) ?: return null
        return slangIdentifierAt(file, target.offset)?.takeIf {
            it.textOffset == target.offset && it.textRange.endOffset == target.location.endOffset && it.text == target.name
        }
    }
}

internal fun SlangTarget.label(): String =
    SlangBundle.message("cpp.usages.slang.target", name, "${file.presentableUrl}:${location.line}")

internal fun cppIdentifier(text: CharSequence, offset: Int): String? {
    fun Char.identifierPart(): Boolean = this == '_' || isLetterOrDigit()

    if (offset !in text.indices || !text[offset].identifierPart()) {
        return null
    }
    var start = offset
    var end = offset + 1
    while (start > 0 && text[start - 1].identifierPart()) {
        start--
    }
    while (end < text.length && text[end].identifierPart()) {
        end++
    }
    return text.subSequence(start, end).toString()
}
