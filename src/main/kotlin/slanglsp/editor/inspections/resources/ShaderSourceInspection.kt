package slanglsp.editor.inspections.resources

import com.intellij.codeInspection.InspectionManager
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.LocalQuickFix
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiFile
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import slanglsp.language.CodeToken
import slanglsp.language.SlangLexer
import slanglsp.language.directiveAwareTokens
import slanglsp.language.isOpeningDelimiter
import slanglsp.language.matchingOpener

internal const val MAX_SOURCE_LENGTH = 512 * 1024
internal const val MAX_TOKENS = 64_000

internal data class ShaderFindings(
    val textureLoads: Map<CodeToken, String> = emptyMap(),
    val stageOutputs: Map<CodeToken, OutputConflict> = emptyMap(),
)

internal abstract class ShaderSourceInspection : LocalInspectionTool() {
    protected abstract fun select(findings: ShaderFindings): Map<CodeToken, String>
    protected abstract fun description(argument: String): String
    protected open fun navigation(file: PsiFile, findings: ShaderFindings, token: CodeToken): LocalQuickFix? = null

    override fun checkFile(
        file: PsiFile,
        manager: InspectionManager,
        isOnTheFly: Boolean,
    ): Array<ProblemDescriptor>? {
        if (file.textLength > MAX_SOURCE_LENGTH) return null
        val findings = shaderFindings(file)
        val issues = select(findings)
        if (issues.isEmpty()) return null
        val holder = ProblemsHolder(manager, file, isOnTheFly)
        for ((token, argument) in issues) {
            ProgressManager.checkCanceled()
            val element = file.findElementAt(token.start) ?: continue
            if (element.textRange.startOffset == token.start && element.textMatches(token.text)) {
                val action = navigation(file, findings, token)
                if (action == null) holder.registerProblem(element, description(argument))
                else holder.registerProblem(element, description(argument), action)
            }
        }
        return holder.resultsArray
    }
}

internal class ShaderDeclaration(val header: List<CodeToken>, val body: List<CodeToken>?)

internal fun shaderFindings(file: PsiFile): ShaderFindings = CachedValuesManager.getCachedValue(file) {
    CachedValueProvider.Result.create(shaderFindings(file.viewProvider.contents), file)
}

internal fun shaderFindings(text: CharSequence): ShaderFindings {
    if (text.length > MAX_SOURCE_LENGTH) return ShaderFindings()
    val loads = "Texture" in text && ("Load" in text || "mips" in text)
    val outputs = "shader" in text && text.contains("SV_", ignoreCase = true)
    if (!loads && !outputs) return ShaderFindings()
    val tokens = shaderTokens(text)
    if (tokens.isEmpty()) return ShaderFindings()
    val declarations = tokens.declarations()
    return ShaderFindings(
        if (loads) textureLoads(tokens, declarations) else emptyMap(),
        if (outputs) stageOutputs(declarations) else emptyMap(),
    )
}

/** Only inspect complete top-level declarations in a single, unambiguous preprocessing context. */
private fun shaderTokens(text: CharSequence): List<CodeToken> {
    if (text.length > MAX_SOURCE_LENGTH || "\\\n" in text) return emptyList()
    val tokens = mutableListOf<CodeToken>()
    val stack = ArrayDeque<CodeToken>()
    for (token in directiveAwareTokens(text)) {
        if (tokens.size == MAX_TOKENS || token.type === SlangLexer.DIRECTIVE) return emptyList()
        if (token.type.isOpeningDelimiter()) {
            stack.addLast(token)
        } else {
            val opener = token.type.matchingOpener()
            if (opener != null && stack.removeLastOrNull()?.type !== opener) return emptyList()
        }
        tokens.add(token)
    }
    return if (stack.isEmpty()) tokens else emptyList()
}

internal fun List<CodeToken>.word(index: Int) = getOrNull(index)?.text.orEmpty()

private fun List<CodeToken>.declarations(): List<ShaderDeclaration> {
    val declarations = mutableListOf<ShaderDeclaration>()
    var start = 0
    var open = 0
    var depth = 0
    for (i in indices) {
        ProgressManager.checkCanceled()
        when (this[i].text) {
            "{" -> if (depth++ == 0) open = i
            "}" -> if (--depth == 0) {
                declarations.add(ShaderDeclaration(subList(start, open), subList(open + 1, i)))
                start = i + 1
            }
            ";" -> if (depth == 0) {
                if (start < i) declarations.add(ShaderDeclaration(subList(start, i), null))
                start = i + 1
            }
        }
    }
    return declarations
}
