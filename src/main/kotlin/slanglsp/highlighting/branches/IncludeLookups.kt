package slanglsp.highlighting.branches

import com.intellij.openapi.progress.ProgressManager
import slanglsp.language.Directive
import slanglsp.language.IncludeOperand
import slanglsp.language.literalInclude

/** Literal include operands in source order. A nonliteral operand ends the usable prefix. */
internal class IncludeLookups(val includes: List<IncludeOperand>, val complete: Boolean) {
    companion object {
        fun scan(text: CharSequence, directives: List<Directive>): IncludeLookups {
            val includes = mutableListOf<IncludeOperand>()
            for (line in directives) {
                if (line.name != "include") continue
                ProgressManager.checkCanceled()
                val operand = text.subSequence(line.operand, line.end)
                val include = literalInclude(operand, allowPreprocessing = true) ?: return IncludeLookups(includes, complete = false)
                includes.add(include)
            }
            return IncludeLookups(includes, complete = true)
        }
    }
}
