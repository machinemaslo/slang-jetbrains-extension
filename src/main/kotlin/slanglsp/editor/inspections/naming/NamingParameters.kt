package slanglsp.editor.inspections.naming

import slanglsp.language.DeclarationParameters
import slanglsp.settings.codestyle.NamingRule

internal object NamingParameters {
    fun collect(text: CharSequence, start: Int, end: Int, result: MutableMap<Int?, NamingAnnotator.Candidate?>) {
        DeclarationParameters.collect(text, start, end) { parameter ->
            val category = if (parameter.generic) NamingRule.Category.GENERIC_PARAMETERS else NamingRule.Category.PARAMETERS
            result[parameter.range.startOffset] = NamingAnnotator.Candidate(parameter.name, category, parameter.range)
        }
    }
}
