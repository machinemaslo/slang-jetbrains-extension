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
import slanglsp.editor.inlay.shouldLabelArgument
import slanglsp.settings.project.ProjectSettings

internal class InitializerInlayHints : InlayHintsProvider {
    override fun createCollector(file: PsiFile, editor: Editor): OwnBypassCollector = object : OwnBypassCollector {
        override fun collectHintsForFile(file: PsiFile, sink: InlayTreeSink) {
            if (!ProjectSettings.getInstance(file.project).showInlaysAlways()) {
                return
            }
            for (hint in initializerHints(file)) {
                sink.addPresentation(
                    InlineInlayPosition(hint.offset, relatedToPrevious = false),
                    hintFormat = HintFormat.default
                        .withColorKind(HintColorKind.Parameter)
                        .withFontSize(HintFontSize.ABitSmallerThanInEditor),
                ) {
                    text("${hint.name}:")
                }
            }
        }
    }
}

internal const val INITIALIZER_HINT_PROVIDER_ID = "slang.initializer.fields"

internal fun initializerHints(file: PsiFile): List<BraceInitializers.Hint> =
    BraceInitializers.hints(file).filter { shouldLabelArgument(file.viewProvider.contents, it.offset, it.name) }
