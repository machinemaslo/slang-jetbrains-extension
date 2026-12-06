package slanglsp.editor.inspections.naming

import slanglsp.language.DeclarationParameters
import slanglsp.settings.codestyle.NamingRule

internal object NamingParameters {
    fun collect(parameters: List<DeclarationParameters.Parameter>, result: MutableMap<Int?, NamingAnnotator.Candidate?>) {
        for ((name, range, generic) in parameters) {
            val category = if (generic) NamingRule.Category.GENERIC_PARAMETERS else NamingRule.Category.PARAMETERS
            result[range.startOffset] = NamingAnnotator.Candidate(name, category, range)
        }
    }
}
