package slanglsp.editor.navigation

import java.nio.file.Path
import slanglsp.compiler.normalizedCompilerText
import slanglsp.language.PreprocessorDirectives
import slanglsp.language.SlangLexer
import slanglsp.language.sourceTokens

/** A source can be omitted as a compiler root while still being staged for other roots. */
internal class ConformanceSourceProof private constructor(
    val constantHeader: Path? = null,
    val definesOnlyConstants: Boolean = false,
) {
    companion object {
        private val standalone = ConformanceSourceProof()
        private val constants = ConformanceSourceProof(definesOnlyConstants = true)

        fun scan(path: Path, source: CharSequence): ConformanceSourceProof? {
            val name = path.fileName.toString()
            if (!name.endsWith(".slang", ignoreCase = true) && !name.endsWith(".slangh", ignoreCase = true)) return null
            if (source.length > MAX_PROOF_CHARS || unsupportedSpelling.containsMatchIn(source)) return null

            val text = source.normalizedCompilerText()
            val directives = PreprocessorDirectives.scan(text).completeDirectives ?: return null
            var nextDirective = 0
            var directiveEnd = 0
            var typeHeader = false
            var hasCode = false
            var hasDefine = false
            var hasConditional = false
            var include: Path? = null

            for ((spelling, offset, type) in sourceTokens(text)) {
                if (offset < directiveEnd) continue

                if (type === SlangLexer.DIRECTIVE) {
                    // A conditional can join a type header from one branch to code outside it.
                    if (typeHeader) return null

                    val directive = directives.getOrNull(nextDirective++) ?: return null
                    if (directive.hash != offset) return null
                    directiveEnd = directive.end
                    val operand = text.subSequence(directive.operand, directive.end).trim()
                    when (directive.name) {
                        "if", "ifdef", "ifndef", "elif", "else", "endif" -> hasConditional = true
                        "pragma" -> if (!"once".contentEquals(operand)) return null
                        "define" -> {
                            if (!constantDefinition.matches(operand)) return null
                            hasDefine = true
                        }
                        "include" -> {
                            if (hasCode || hasConditional || include != null) return null
                            val nameMatch = siblingHeader.matchEntire(operand) ?: return null
                            include = path.resolveSibling(nameMatch.groupValues[1])
                        }
                        else -> return null
                    }
                    continue
                }

                hasCode = true
                when (spelling) {
                    "interface", "extension", "syntax", "import", "__import", "__include", "implementing", "__file_decl" -> return null
                    "struct", "class", "enum" -> typeHeader = true
                    ":", "(", "[", "<", "=" -> if (typeHeader) return null
                    "{", ";" -> typeHeader = false
                }
            }
            if (nextDirective != directives.size) return null

            if (hasDefine) {
                if (hasCode || hasConditional || include != null) return null
                return constants
            }
            return include?.let { ConformanceSourceProof(constantHeader = it) } ?: standalone
        }
    }
}

private val unsupportedSpelling = Regex("""[\\\u0000\u000B\u000C]|%:|\?\?""")
private val constantDefinition = Regex("""[A-Za-z_][A-Za-z_0-9]*[ \t]+[0-9]+""")
private val siblingHeader = Regex(""""([A-Za-z0-9_][A-Za-z0-9_.-]*\.slangh)"""")
private const val MAX_PROOF_CHARS = 128 * 1024
