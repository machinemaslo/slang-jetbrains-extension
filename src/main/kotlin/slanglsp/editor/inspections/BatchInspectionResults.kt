package slanglsp.editor.inspections

import com.intellij.codeInspection.CommonProblemDescriptor
import com.intellij.codeInspection.GlobalInspectionContext
import com.intellij.codeInspection.ProblemDescriptionsProcessor
import com.intellij.codeInspection.ex.GlobalInspectionContextEx
import com.intellij.psi.PsiFile
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/** Resolves individual rows when the IDE's batch callback would resolve the entire selection. */
internal object BatchInspectionResults {
    private val presentations = WeakHashMap<CommonProblemDescriptor, WeakReference<ProblemDescriptionsProcessor>>()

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
            for (descriptor in descriptors) {
                presentations[descriptor] = presentation
            }
        }
    }

    fun resolve(descriptor: CommonProblemDescriptor) {
        val presentation = synchronized(presentations) { presentations.remove(descriptor)?.get() }
        // The PSI commit also schedules the native inspection tree refresh.
        presentation?.resolveProblem(descriptor)
    }
}
