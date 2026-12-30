package slanglsp.language.dependencies

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.vfs.VirtualFile
import slanglsp.language.PreprocessorDirectives
import slanglsp.language.dependencies.BranchState.ACTIVE
import slanglsp.language.dependencies.BranchState.INACTIVE
import slanglsp.language.dependencies.BranchState.UNKNOWN
import slanglsp.language.isAsciiIdentifier
import slanglsp.language.sourceTokens

internal enum class BranchState { ACTIVE, INACTIVE, UNKNOWN }

/** Evaluate guards only for candidate files containing conditionals, using their current editor snapshots. */
internal class DependencyBranches(
    predefined: List<String?>,
    private val paths: DependencyPaths,
    private val budget: DependencyBudget? = null,
) {
    private val initial = buildMap {
        put("__SLANG__", "1")
        for (definition in predefined.filterNotNull()) {
            val name = definition.substringBefore('=').trim()
            if (name.isAsciiIdentifier()) put(name, definition.substringAfter('=', "").trim())
        }
    }

    private data class Boundary(val offset: Int, val state: BranchState)

    private val boundaries = mutableMapOf<VirtualFile, List<Boundary>>()

    fun active(source: VirtualFile, offset: Int): Boolean = state(source, offset) == ACTIVE

    fun state(file: VirtualFile, offset: Int): BranchState {
        val changes = boundaries.getOrPut(file) { Evaluation().changes(file) }
        val index = changes.binarySearchBy(offset, selector = Boundary::offset)
        return changes.getOrNull(if (index < 0) -index - 2 else index)?.state ?: ACTIVE
    }

    private class Group(val parent: BranchState, var remaining: BranchState = parent)

    private inner class Evaluation {
        private val macros = Macros(initial)
        private val once = mutableMapOf<VirtualFile, BranchState>()
        private val visiting = mutableSetOf<VirtualFile>()
        private var includes = 0
        private var remainingHeaderChars = 2 * 1024 * 1024

        fun changes(source: VirtualFile): List<Boundary> {
            val changes = mutableListOf<Boundary>()
            if (!scan(source, ACTIVE, changes)) return listOf(Boundary(0, UNKNOWN))
            return changes
        }

        private fun scan(source: VirtualFile, inherited: BranchState, changes: MutableList<Boundary>?): Boolean {
            if (once[source] == ACTIVE) return true
            if (source in visiting) return false
            if (budget?.accept(source) == false) return false
            if (changes == null && (visiting.size >= 32 || ++includes > 128 || source.length > remainingHeaderChars * 4L)) {
                return false
            }
            val document = FileDocumentManager.getInstance().getDocument(source) ?: return false
            val text = document.immutableCharSequence
            if (changes == null) {
                remainingHeaderChars -= text.length
                if (remainingHeaderChars < 0) return false
            }
            val directives = PreprocessorDirectives.scan(document, document.modificationStamp, text).directives
            val lastCondition = if (changes == null) text.length else directives.lastOrNull {
                it.name.startsWith("if") || it.name.startsWith("elif")
            }?.hash ?: 0
            val groups = ArrayDeque<Group>()
            visiting.add(source)
            var active = if (once[source] == UNKNOWN) UNKNOWN else inherited
            for (directive in directives) {
                ProgressManager.checkCanceled()
                if (budget?.exceeded == true) return false
                val previous = active
                val name = directive.name
                fun operand() = text.substring(directive.operand, directive.end).replace("\\\n", "")
                when (name) {
                    "if", "ifdef", "ifndef", "elif", "elifdef", "elifndef", "else" -> {
                        if (name.startsWith("if")) groups.addLast(Group(active))
                        val group = groups.lastOrNull() ?: continue
                        val condition = when {
                            group.remaining == INACTIVE -> false
                            name == "else" -> true
                            name.endsWith("def") -> sourceTokens(operand()).singleOrNull()?.let { token ->
                                macros.defined(token.text)?.let { it != name.endsWith("ndef") }
                            }
                            else -> Condition(macros).evaluate(operand())
                        }
                        active = when (condition) {
                            true -> group.remaining
                            false -> INACTIVE
                            null -> UNKNOWN
                        }
                        if (condition == true) group.remaining = INACTIVE
                        if (condition == null) group.remaining = UNKNOWN
                    }
                    "endif" -> active = groups.removeLastOrNull()?.parent ?: continue
                    "define" -> if (active != INACTIVE) {
                        val value = operand()
                        val identifier = sourceTokens(value).firstOrNull() ?: continue
                        // Function-like macros are defined, but their invocation needs the compiler.
                        val body = if (value.getOrNull(identifier.end) == '(') "" else value.substring(identifier.end).trim()
                        macros.update(identifier.text, body, active)
                    }
                    "undef" -> if (active != INACTIVE) {
                        sourceTokens(operand()).firstOrNull()?.let { macros.update(it.text, null, active) }
                    }
                    "pragma" -> if (active != INACTIVE && operand().trim() == "once") once[source] = active
                    "include" -> if (active != INACTIVE && directive.hash < lastCondition) {
                        val reference = headerReference(text, directive, conditional = false)
                        val header = reference?.let { paths.resolve(source, it) }
                        if (header == null || !scan(header, active, null)) macros.invalidate()
                    }
                }
                if (active != previous) changes?.add(Boundary(directive.end, active))
            }
            visiting.remove(source)
            return true
        }
    }
}

/** Missing headers may change any definition. Later unconditional writes restore individual facts. */
private class Macros(initial: Map<String, String>) {
    private val values = initial.toMutableMap()
    private val undefined = mutableSetOf<String>()
    private val uncertain = mutableSetOf<String>()
    private var partial = false

    fun invalidate() {
        values.clear()
        undefined.clear()
        uncertain.clear()
        partial = true
    }

    fun defined(name: String): Boolean? = when {
        !name.isAsciiIdentifier() -> null
        name in values -> true
        name in undefined -> false
        partial || name in uncertain || name.startsWith("__") -> null
        else -> false
    }

    fun value(name: String): String? = values[name]

    fun update(name: String, value: String?, state: BranchState) {
        values.remove(name)
        undefined.remove(name)
        uncertain.remove(name)
        when {
            state == UNKNOWN -> uncertain.add(name)
            value == null -> undefined.add(name)
            else -> values[name] = value
        }
    }
}

/** Common integer guards. Leave compiler-only expressions unresolved. */
private class Condition(private val macros: Macros) {
    private val tokens = mutableListOf<String>()
    private var remainingTokens = 4096
    private var position = 0

    fun evaluate(operand: String): Boolean? {
        if (!expand(operand, 0)) return null
        return expression(0, 0)?.takeIf { position == tokens.size }?.let { it != 0L }
    }

    // Substitute object-like macros before parsing so their operators retain preprocessor precedence.
    private fun expand(text: String, depth: Int): Boolean {
        if (depth > 32) return false
        for (token in sourceTokens(text)) {
            if (--remainingTokens < 0) return false
            val name = token.text
            val definedOperand = tokens.lastOrNull() == "defined" ||
                tokens.lastOrNull() == "(" && tokens.getOrNull(tokens.lastIndex - 1) == "defined"
            val replacement = if (definedOperand || name == "defined") null else macros.value(name)
            if (replacement == null) {
                tokens.add(name)
            } else if (replacement.isEmpty() || !expand(replacement, depth + 1)) {
                return false
            }
        }
        return true
    }

    private fun expression(minimum: Int, depth: Int): Long? {
        if (depth > 64) return null
        var value = when (val token = tokens.getOrNull(position++) ?: return null) {
            "(" -> expression(0, depth + 1)?.takeIf { take(")") } ?: return null
            "!" -> boolean((expression(9, depth + 1) ?: return null) == 0L)
            "~" -> (expression(9, depth + 1) ?: return null).inv()
            "-" -> {
                val operand = expression(9, depth + 1) ?: return null
                if (operand == Int.MIN_VALUE.toLong()) return null
                -operand
            }
            "defined" -> {
                val parentheses = take("(")
                val name = tokens.getOrNull(position++) ?: return null
                if (!name.isAsciiIdentifier() || parentheses && !take(")")) return null
                boolean(macros.defined(name) ?: return null)
            }
            else -> integer(token) ?: return null
        }
        while (position < tokens.size) {
            val first = tokens[position]
            val pair = first + tokens.getOrNull(position + 1).orEmpty()
            val operator = if (pair in precedence) pair else first
            val priority = precedence[operator] ?: break
            if (priority < minimum) break
            position += if (operator == first) 1 else 2
            val right = expression(priority + 1, depth + 1) ?: return null
            value = when (operator) {
                "||" -> boolean(value != 0L || right != 0L)
                "&&" -> boolean(value != 0L && right != 0L)
                "==" -> boolean(value == right)
                "!=" -> boolean(value != right)
                "<" -> boolean(value < right)
                ">" -> boolean(value > right)
                "<=" -> boolean(value <= right)
                ">=" -> boolean(value >= right)
                "&" -> value and right
                "|" -> value or right
                "^" -> value xor right
                "<<" -> if (right in 0L..31L && value >= 0) value shl right.toInt() else return null
                ">>" -> if (right in 0L..31L && value >= 0) value shr right.toInt() else return null
                else -> return null
            }
            if (value !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) return null
        }
        return value
    }

    private fun take(token: String): Boolean {
        if (tokens.getOrNull(position) != token) return false
        position++
        return true
    }

    private fun integer(token: String): Long? {
        if (token.isAsciiIdentifier()) return if (macros.defined(token) == false) 0L else null
        // Keep only values shared by signed and unsigned 32-bit evaluation.
        val number = if (token.endsWith('u', ignoreCase = true)) token.dropLast(1) else token
        val value = when {
            number.startsWith("0x", ignoreCase = true) -> number.drop(2).toLongOrNull(16)
            number.startsWith("0b", ignoreCase = true) -> number.drop(2).toLongOrNull(2)
            // slangc 2026.22 warns about octal but can evaluate the guard as decimal.
            number.startsWith('0') -> number.toLongOrNull(8)?.takeIf { it == number.toLongOrNull() }
            else -> number.toLongOrNull()
        }
        return value?.takeIf { it in 0L..Int.MAX_VALUE.toLong() }
    }

    private fun boolean(value: Boolean): Long = if (value) 1 else 0
}

private val precedence = mapOf(
    "||" to 1, "&&" to 2, "|" to 3, "^" to 4, "&" to 5,
    "==" to 6, "!=" to 6, "<" to 7, ">" to 7, "<=" to 7, ">=" to 7,
    "<<" to 8, ">>" to 8,
)
