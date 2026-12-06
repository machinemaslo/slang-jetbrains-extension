package slanglsp.editor.initializers

import com.intellij.codeInsight.hints.declarative.HintColorKind
import com.intellij.codeInsight.hints.declarative.HintFontSize
import com.intellij.codeInsight.hints.declarative.HintFormat
import com.intellij.codeInsight.hints.declarative.InlayHintsProvider
import com.intellij.codeInsight.hints.declarative.InlayTreeSink
import com.intellij.codeInsight.hints.declarative.InlineInlayPosition
import com.intellij.codeInsight.hints.declarative.OwnBypassCollector
import com.intellij.openapi.editor.Editor
import com.intellij.psi.PsiFile
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import slanglsp.editor.inlay.shouldLabelArgument
import slanglsp.settings.project.ProjectSettings

internal class InitializerInlayHints : InlayHintsProvider {
    override fun createCollector(file: PsiFile, editor: Editor): OwnBypassCollector = object : OwnBypassCollector {
        override fun collectHintsForFile(file: PsiFile, sink: InlayTreeSink) {
            if (!ProjectSettings.getInstance(file.project).showInlaysAlways()) {
                return
            }
            for ((offset, name) in initializerHints(file)) {
                sink.addPresentation(
                    InlineInlayPosition(offset, relatedToPrevious = false),
                    hintFormat = HintFormat.default
                        .withColorKind(HintColorKind.Parameter)
                        .withFontSize(HintFontSize.ABitSmallerThanInEditor),
                ) {
                    text("$name:")
                }
            }
        }
    }
}

internal const val INITIALIZER_HINT_PROVIDER_ID = "slang.initializer.fields"

internal fun initializerHints(file: PsiFile): List<BraceInitializers.Hint> =
    CachedValuesManager.getCachedValue(file) {
        val source = file.viewProvider.contents
        val hints = BraceInitializers.hints(file).filter { shouldLabelArgument(source, it.offset, it.name) }
        CachedValueProvider.Result.create(hints, file)
    }
