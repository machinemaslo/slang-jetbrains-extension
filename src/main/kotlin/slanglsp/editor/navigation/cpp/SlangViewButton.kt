package slanglsp.editor.navigation.cpp

import com.intellij.find.actions.ShowUsagesAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.util.ProgressIndicatorBase
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.ActionLink
import com.intellij.util.concurrency.AppExecutorUtil
import java.awt.Point
import java.io.IOException
import java.nio.file.Path
import javax.swing.JLabel
import slanglsp.SlangBundle
import slanglsp.editor.navigation.UsagePositionColumn
import slanglsp.editor.navigation.UsagePopup
import slanglsp.editor.navigation.cpp.ReflectionMetadataLookup.Result.Unavailable
import slanglsp.editor.navigation.cpp.ReflectionMetadataLookup.SlangTarget

internal object SlangViewButton {
    private val log = Logger.getInstance("#slanglsp.cpp.usage.timing")

    fun watch(editor: Editor, popup: JBPopup, cpp: CppLocation, configuration: ActiveCppConfiguration? = null) {
        val project = editor.project ?: return
        val document = FileDocumentManager.getInstance().getCachedDocument(cpp.file) ?: return
        val identifier = cppIdentifier(document.immutableCharSequence, cpp.offset) ?: return
        val title = title(popup, identifier) ?: return
        log.debug("Slang View: matching C++ usage popup found; checking the reflection pack")

        inPopup(project, popup, { indicator -> lookup(project, cpp, configuration, indicator) }) { prepared ->
            if (prepared == null || prepared.targets.isEmpty()) {
                log.debug("Slang View: no fresh Slang mapping for the C++ popup")
                return@inPopup
            }
            val button = ActionLink(SlangBundle.message("cpp.usages.slang.view"))
            button.name = "slang.view"
            button.font = title.font
            button.isFocusable = false
            button.autoHideOnDisable = false
            button.addActionListener {
                val position = popup.locationOnScreen
                button.isEnabled = false
                inPopup(project, popup, { indicator -> lookup(project, cpp, prepared.configuration, indicator) }) { fresh ->
                    if (fresh == null || prepared != fresh) {
                        button.isEnabled = true
                        notify(project, Unavailable.STALE.message())
                        return@inPopup
                    }
                    val target = fresh.targets.singleOrNull()
                    if (target != null) {
                        button.isEnabled = true
                        showUsages(editor, popup, position, target, cpp, fresh.configuration)
                    } else {
                        chooseTarget(editor, popup, position, cpp, fresh)
                    }
                }
            }
            if (installPopupHeaderLink(popup, title, button)) {
                log.debug("Slang View: attached to the C++ usage popup")
            }
        }
    }

    fun title(popup: JBPopup, identifier: String): JLabel? {
        val token = Regex("(?<![\\p{L}\\p{N}_])${Regex.escape(identifier)}(?![\\p{L}\\p{N}_])")
        return popup.content.labels()
            .filter { label -> label.isShowing && label.text?.let(token::containsMatchIn) == true }
            .minByOrNull { label -> if (label.text.startsWith("<html", ignoreCase = true)) 0 else 1 }
    }

    private data class Prepared(val configuration: ActiveCppConfiguration, val targets: List<SlangTarget>)

    private fun lookup(
        project: Project, cpp: CppLocation, hint: ActiveCppConfiguration?, indicator: ProgressIndicator,
    ): Prepared? {
        val root = Path.of(project.basePath ?: return null)
        val configuration = hint ?: if (isRiderForWindows()) {
            val choice = MsBuildReflectionConfiguration.choices(root, indicator).singleOrNull() ?: return null
            (MsBuildReflectionConfiguration.resolve(project, root, choice) as? MsBuildReflectionConfiguration.Association.Found)
                ?.configuration
        } else {
            ActiveCppConfiguration.readCMake(project)
        } ?: return null
        val matches = project.service<ReflectionMetadataLookup>().findSlangTargets(root, configuration, cpp, indicator)
        return Prepared(configuration, matches.filter { target ->
            runReadActionBlocking { declaration(project, target) != null }
        })
    }

    private fun chooseTarget(editor: Editor, popup: JBPopup, position: Point, cpp: CppLocation, prepared: Prepared) {
        val chooser = JBPopupFactory.getInstance().createPopupChooserBuilder(prepared.targets.map { TargetChoice(it) })
            .setTitle(SlangBundle.message("cpp.usages.slang.choose"))
            .setItemChosenCallback { choice ->
                showUsages(editor, null, position, choice.target, cpp, prepared.configuration)
            }
            .createPopup()
        popup.cancel()
        chooser.show(RelativePoint(position))
    }

    private data class TargetChoice(val target: SlangTarget) {
        override fun toString(): String =
            SlangBundle.message("cpp.usages.slang.target", target.name, target.file.presentableUrl)
    }

    private fun showUsages(
        editor: Editor,
        popup: JBPopup?,
        position: Point,
        target: SlangTarget,
        cpp: CppLocation,
        configuration: ActiveCppConfiguration,
    ) {
        val project = editor.project ?: return
        if (project.isDisposed || editor.isDisposed || !editor.contentComponent.isShowing) {
            return
        }
        val symbol = runReadActionBlocking { declaration(project, target) }
        if (symbol == null || !ActiveCppConfiguration.isCurrent(project, configuration)) {
            notify(project, Unavailable.STALE.message())
            return
        }

        val anchor = JBPopupFactory.getInstance().guessBestPopupLocation(editor)
        popup?.cancel()
        UsagePopup.watch(
            editor, anchor,
            onShown = { slangPopup ->
                slangPopup.setLocation(Point(position))
                slangPopup.moveToFitScreen()
                UsagePositionColumn.install(slangPopup)
                addReturnLink(editor, slangPopup, target, cpp, configuration)
            },
            clearHover = false,
            accepts = { candidate -> CppViewButton.title(candidate, target.name) != null },
        )
        // The visible editor supplies the anchor, not the search target. Don't open a Slang editor.
        ShowUsagesAction.startFindUsages(symbol, anchor, null)
    }

    private fun addReturnLink(
        editor: Editor,
        popup: JBPopup,
        target: SlangTarget,
        cpp: CppLocation,
        configuration: ActiveCppConfiguration,
    ) {
        val project = editor.project ?: return
        val header = CppViewButton.title(popup, target.name) ?: return
        CppViewButton.show(popup, header) { button ->
            val position = popup.locationOnScreen
            button.setCppViewSearching(true)
            inPopup(project, popup, { indicator ->
                lookup(project, cpp, configuration, indicator)?.targets?.contains(target) == true
            }) { verified ->
                if (verified != true) {
                    button.setCppViewSearching(false)
                    notify(project, Unavailable.STALE.message())
                    return@inPopup
                }
                CppQuickUsages.show(
                    editor, popup, position, cpp,
                    current = { ActiveCppConfiguration.isCurrent(project, configuration) },
                    configuration = configuration,
                ) { button.setCppViewSearching(false) }
            }
        }
        log.debug("Slang View: attached the C++ return link to the Slang usage popup")
    }

    private fun declaration(project: Project, target: SlangTarget): PsiElement? {
        if (!target.file.isValid || FileDocumentManager.getInstance().getDocument(target.file)?.modificationStamp != target.stamp) {
            return null
        }
        val file = PsiManager.getInstance(project).findFile(target.file) ?: return null
        return structDeclarationAt(file, target.offset)?.takeIf { it.textOffset == target.offset && it.text == target.name }
    }

    private fun <T> inPopup(project: Project, popup: JBPopup, compute: (ProgressIndicator) -> T?, complete: (T?) -> Unit) {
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
            } catch (_: IOException) {
                null
            } catch (_: InvalidReflectionMetadata) {
                null
            }
            ApplicationManager.getApplication().invokeLater({
                if (!project.isDisposed && !indicator.isCanceled && popup.isVisible) {
                    complete(result)
                }
            }, ModalityState.nonModal())
        }
    }
}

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
