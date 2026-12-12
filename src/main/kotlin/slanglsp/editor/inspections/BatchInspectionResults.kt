package slanglsp.editor.inspections

import com.intellij.codeInspection.CommonProblemDescriptor
import com.intellij.codeInspection.GlobalInspectionContext
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.codeInspection.ProblemDescriptionsProcessor
import com.intellij.codeInspection.ex.GlobalInspectionContextEx
import com.intellij.modcommand.ModCommandExecutor
import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.psi.PsiFile
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/** Resolves individual rows when the IDE's batch callback would resolve the entire selection. */
internal object BatchInspectionResults {
    private val presentations = WeakHashMap<CommonProblemDescriptor, WeakReference<ProblemDescriptionsProcessor>>()
    private val byFile = WeakHashMap<PsiFile, WeakHashMap<ProblemDescriptor, String>>()

    // The IDE reports SUCCESS as a warning synchronously when BatchQuickFix returns,
    // before our queued work is complete. Listen only for the rest of this dispatch.
    fun suppressPrematureSuccess(project: Project) {
        val connection = project.messageBus.connect()
        val success = HtmlChunk.text(ModCommandExecutor.Result.SUCCESS.message).toString()
        connection.subscribe(Notifications.TOPIC, object : Notifications {
            override fun notify(notification: Notification) {
                if (notification.groupId == "Batch quick fix" && notification.type == NotificationType.WARNING &&
                    notification.content == success
                ) {
                    notification.expire()
                    connection.disconnect()
                }
            }
        })
        ApplicationManager.getApplication().invokeLater(connection::disconnect, ModalityState.any())
    }

    fun track(
        context: GlobalInspectionContext,
        file: PsiFile,
        inspection: String,
        descriptors: Array<out CommonProblemDescriptor>,
    ) {
        if (descriptors.isEmpty() || context !is GlobalInspectionContextEx || context.currentScope == null) return

        val wrapper = context.tools[inspection]?.getEnabledTool(file) ?: return
        val presentation = WeakReference<ProblemDescriptionsProcessor>(context.getPresentation(wrapper))
        synchronized(presentations) {
            val rows = byFile.getOrPut(file) { WeakHashMap() }
            for (descriptor in descriptors) {
                presentations[descriptor] = presentation
                if (descriptor is ProblemDescriptor) rows[descriptor] = inspection
            }
        }
    }

    // Capture before the write: a rename or removal can invalidate the descriptor's PSI immediately.
    fun matching(file: PsiFile, inspection: String, offsets: Set<Int>): List<ProblemDescriptor> {
        val candidates = synchronized(presentations) {
            val rows = byFile[file] ?: return emptyList()
            rows.mapNotNull { (descriptor, id) ->
                descriptor.takeIf { id == inspection && presentations.containsKey(it) }
            }
        }
        return candidates.filter { it.psiElement?.textOffset in offsets }
    }

    fun resolve(descriptor: CommonProblemDescriptor) {
        val presentation = synchronized(presentations) { presentations.remove(descriptor)?.get() }
        // The PSI commit also schedules the native inspection tree refresh.
        presentation?.resolveProblem(descriptor)
    }
}
