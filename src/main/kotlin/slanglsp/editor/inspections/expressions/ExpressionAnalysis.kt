package slanglsp.editor.inspections.expressions

import com.intellij.openapi.progress.ProgressManager
import slanglsp.language.CodeToken
import slanglsp.language.PreprocessorDirectives
import slanglsp.language.SlangLexer
import slanglsp.language.SourceDeclarations
import slanglsp.language.isAsciiIdentifier

internal const val MAX_SOURCE_LENGTH = 512 * 1024
private const val MAX_TOKENS = 64_000
private const val MAX_STATEMENT = 128
private const val MAX_FINDINGS = 256
private val integerTypes = setOf("int", "uint")
private val floatTypes = setOf("float", "half", "double")
private val vectorType = Regex("(float|half|double)[234]")
private val decimal = Regex("(0|[1-9][0-9]{0,8})[uU]?")
private val real = Regex("((0|[1-9][0-9]{0,7})(\\.[0-9]{0,8})?|\\.[0-9]{1,8})[fF]?")
private val callPrefixes = setOf("=", "return", "(")
private val conversionTypes = setOf("float", "double")

internal data class ExpressionFinding(val issue: ExpressionIssue, val offset: Int)

internal fun expressionFindings(source: String): List<ExpressionFinding> {
    if (source.length > MAX_SOURCE_LENGTH || "\\\n" in source) return emptyList()
    val directives = PreprocessorDirectives.scan(source).completeDirectives ?: return emptyList()
    val tokens = SourceDeclarations(source, directives).tokens().take(MAX_TOKENS + 1).toList()
    if (tokens.size > MAX_TOKENS) return emptyList()
    // SourceDeclarations removes resolved branches. Remaining conditions and macros can
    // change statement boundaries, overloads and bindings even outside their own lines.
    if (tokens.any { it.type === SlangLexer.DIRECTIVE && it.text != "#pragma" }) return emptyList()
    return ExpressionScan(tokens).scan()
}

private typealias Statement = List<CodeToken>

private class ExpressionScan(private val tokens: Statement) {
    private val findings = mutableListOf<ExpressionFinding>()
    private val bindings = mutableMapOf<String, String>()
    private val locals = mutableSetOf<String>()
    private val initialized = mutableSetOf<String>()
    private var integerValues = mutableMapOf<String, Int?>()
    private var saturatedLocal: String? = null
    private var previousWrite: CodeToken? = null
    private var returnType: String? = null
    private val intrinsics = mutableSetOf("normalize", "saturate")

    fun scan(): List<ExpressionFinding> {
        for ((i, token) in tokens.withIndex()) {
            if (token.text == "import" || token.text == "__include") intrinsics.clear()
            if (token.text in intrinsics && tokens.getOrNull(i - 1)?.text !in callPrefixes) {
                intrinsics.remove(token.text)
            }
        }
        var start = 0
        var depth = 0
        var parentheses = 0
        for ((i, token) in tokens.withIndex()) {
            ProgressManager.checkCanceled()
            if (findings.size >= MAX_FINDINGS) break
            when (token.text) {
                "(" -> parentheses++
                ")" -> parentheses--
                "{", "}", ";" -> {
                    if (parentheses != 0) continue
                    val statement = if (i - start <= MAX_STATEMENT) tokens.subList(start, i) else emptyList()
                    start = i + 1
                    if (depth > 0 && returnType != null && token.text != "}") {
                        inspect(statement, terminated = token.text == ";", functionBody = depth == 1)
                    }
                    if (token.text == ";") continue
                    resetBindings()
                    if (token.text == "{") {
                        if (depth == 0) returnType = functionHeader(statement)
                        depth++
                    } else {
                        if (--depth == 0) returnType = null
                    }
                }
            }
        }
        return findings
    }

    private fun resetBindings() {
        previousWrite = null
        saturatedLocal = null
        initialized.clear()
        integerValues.clear()
        bindings.clear()
        locals.clear()
    }

    private fun functionHeader(header: Statement): String? {
        val open = header.indexOfLast { it.text == "(" }
        if (open < 2 || !header[open - 1].text.isAsciiIdentifier()) return null
        val close = header.indexOfLast { it.text == ")" }
        if (close <= open) return null
        val prefix = header[open - 2].text
        val type = when {
            prefix == "func" && header.getOrNull(close + 1)?.text == "-" &&
                header.getOrNull(close + 2)?.text == ">" -> header.getOrNull(close + 3)?.text ?: return null
            close == header.lastIndex || header[close + 1].text == ":" -> prefix
            else -> return null
        }
        if (!type.isAsciiIdentifier()) return null
        var index = open + 1
        while (index < close) {
            val named = header.getOrNull(index + 1)?.text == ":"
            val end = index + if (named) 3 else 2
            if (end > close) return null
            val name = header[if (named) index else index + 1].text
            val parameterType = header[if (named) index + 2 else index].text
            if (!name.isAsciiIdentifier() || bindings.put(name, parameterType) != null) return null
            initialized.add(name)
            if (parameterType in integerTypes) integerValues[name] = null
            if (end < close && header[end].text != ",") return null
            index = end + 1
        }
        return type
    }

    private fun inspect(statement: Statement, terminated: Boolean, functionBody: Boolean) {
        val first = statement.firstOrNull()?.text ?: return resetBindings()
        if (first == "if" && statement.getOrNull(1)?.text == "(") {
            var depth = 1
            for (i in 2..statement.lastIndex) {
                if (statement[i].text == "(") depth++
                if (statement[i].text == ")" && --depth == 0) {
                    checkComparison(statement.subList(2, i))
                    break
                }
            }
            return resetBindings()
        }
        if (!terminated) return resetBindings()
        if (first == "return") {
            if (functionBody) checkValue(returnType, statement.drop(1))
            return resetBindings()
        }
        val declaration = first in integerTypes || first in floatTypes || first == "bool" || vectorType.matches(first)
        val nameIndex = if (declaration) 1 else 0
        val name = statement.getOrNull(nameIndex) ?: return resetBindings()
        if (!name.text.isAsciiIdentifier()) return resetBindings()
        if (declaration) {
            if (name.text in bindings) return resetBindings()
            if (statement.size == 2) {
                previousWrite = null
                saturatedLocal = null
                bindings[name.text] = first
                locals.add(name.text)
                return
            }
        }
        if (statement.getOrNull(nameIndex + 1)?.text != "=") return resetBindings()
        val value = statement.drop(nameIndex + 2)
        val type = if (declaration) first else bindings[name.text] ?: return resetBindings()
        checkValue(type, value)
        // A range fact lives for one statement only. In particular, no intervening
        // call, alias, reassignment or control-flow edge can preserve it.
        saturatedLocal = name.text.takeIf {
            type == "float" && (declaration || it in locals) && isSaturate(value)
        }
        if (declaration) {
            bindings[name.text] = type
            locals.add(name.text)
        }
        val literal = value.singleOrNull()?.text
        val integerSource = literal != null && isInteger(literal)
        val known = literal?.let(::integerValue)
        if (value.any { it.text == "(" || it.text == "=" || it.text == "&" || it.text == "+" || it.text == "-" }) {
            // A call may take an inout argument. Do not reuse pre-call integer facts.
            integerValues = mutableMapOf()
        }
        integerValues.remove(name.text)
        if (type in integerTypes && integerSource) integerValues[name.text] = known
        initialized.add(name.text)
        val prior = previousWrite
        previousWrite = null
        if (name.text !in locals) return
        // A call may have side effects. Only its stored result is unused; never
        // suggest deleting the call. The overwriting expression must be a literal.
        if (declaration && (type in integerTypes || type in floatTypes) && simpleCall(value, name.text)) {
            previousWrite = name
            return
        }
        if (literal == null) return
        val scalarStore = when (type) {
            in integerTypes -> decimal.matches(literal)
            in floatTypes -> real.matches(literal)
            else -> false
        }
        if (!scalarStore) return
        if (prior?.text == name.text) report(ExpressionIssue.OVERWRITE, prior)
        previousWrite = name
    }

    private fun simpleCall(value: Statement, target: String): Boolean {
        if (value.size < 3 || !value.first().text.isAsciiIdentifier() ||
            value[1].text != "(" || value.last().text != ")" || value.any { it.text == target }) return false
        val arguments = value.subList(2, value.lastIndex)
        if (arguments.isEmpty()) return true
        if (arguments.size % 2 == 0) return false
        return arguments.indices.all { i ->
            val argument = arguments[i].text
            if (i % 2 == 1) argument == "," else argument.isAsciiIdentifier() || real.matches(argument)
        }
    }

    private fun checkValue(type: String?, value: Statement) {
        when {
            type in conversionTypes && value.size == 3 && value[1].text == "/" -> {
                val left = value[0].text
                val right = value[2].text
                if (!isInteger(left) || !isInteger(right)) return
                val numerator = integerValue(left)
                val divisor = integerValue(right)
                if (numerator == 0 || left == right || divisor == 0 || divisor == 1) return
                if (numerator != null && divisor != null && numerator % divisor == 0) return
                report(ExpressionIssue.DIVISION, value[1])
            }
            type == "bool" -> checkComparison(value)
            type != null && (type in conversionTypes || vectorType.matches(type) && !type.startsWith("half")) &&
                "normalize" in intrinsics && value.size == 4 && value[0].text == "normalize" &&
                value[1].text == "(" && value[3].text == ")" && real.matches(value[2].text) &&
                value[2].text.toFloatOrNull() == 0f -> report(ExpressionIssue.NORMALIZE, value.first())
            type != null && vectorType.matches(type) && "normalize" in intrinsics -> {
                if (value.size < 7 || value[0].text != "normalize" || value[1].text != "(" ||
                    value[2].text != type || value[3].text != "(" ||
                    value.takeLast(2).any { it.text != ")" }) return
                val components = value.subList(4, value.size - 2)
                if (components.size != 1 && components.size != type.last().digitToInt() * 2 - 1) return
                for ((i, component) in components.withIndex()) {
                    if (i % 2 == 1) {
                        if (component.text != ",") return
                    } else if (!real.matches(component.text) || component.text.toFloatOrNull() != 0f) return
                }
                report(ExpressionIssue.NORMALIZE, value.first())
            }
        }
    }

    private fun integerValue(text: String): Int? =
        if (decimal.matches(text)) text.trimEnd('u', 'U').toIntOrNull() else integerValues[text]

    private fun isInteger(text: String) = decimal.matches(text) || text in integerValues

    private fun isSaturate(value: Statement) =
        "saturate" in intrinsics && value.size == 4 && value[0].text == "saturate" &&
            value[1].text == "(" && value[2].text in initialized &&
            bindings[value[2].text] == "float" && value[3].text == ")"

    private fun checkComparison(value: Statement) {
        val operator = when (value.size) {
            in 3..4 if value.first().text == saturatedLocal -> 1
            in 6..7 if isSaturate(value.take(4)) -> 4
            else -> return
        }
        val limit = value.last().text
        if (!real.matches(limit)) return
        val number = limit.toFloatOrNull() ?: return
        val unsigned = value.size == operator + 2
        val impossible = when (value[operator].text) {
            "<" -> if (unsigned) number == 0f else value[operator + 1].text == "-" && number > 0f
            ">" -> unsigned && number >= 1f
            else -> false
        }
        if (impossible) report(ExpressionIssue.SATURATE, value[operator])
    }

    private fun report(issue: ExpressionIssue, token: CodeToken) {
        findings.add(ExpressionFinding(issue, token.start))
    }
}
