package slanglsp.editor.inspections.unused

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.TextRange
import slanglsp.editor.inspections.DeclarationFacts
import slanglsp.language.CodeToken
import slanglsp.language.DeclarationParameters
import slanglsp.language.SlangLexer
import slanglsp.language.forEachCodeToken
import slanglsp.language.generics.GenericTokens
import slanglsp.language.isAsciiIdentifier

/** Conservative local declaration discovery; symbol identity is checked by the usage search. */
internal object UnusedDeclarations {
    private val MODIFIERS = setOf("const", "static", "volatile", "precise", "groupshared", "uniform")
    private val LOCAL_TYPES = setOf(SlangLexer.BUILTIN_TYPE, SlangLexer.TYPE, SlangLexer.VARIABLE, SlangLexer.TEXT)
    private val LOCAL_FOLLOWERS = setOf("=", ";", "[", ",", ":")
    private val BODY_BOUNDARIES = setOf("{", ";", "=", "}")

    /** Shares declaration facts for a function across inspections of the same source revision. */
    class Function(
        private val start: Int,
        private val end: Int,
        private val namedSyntax: Boolean,
        private val memo: DeclarationFacts.Memo? = null,
    ) {
        @Volatile
        private var cachedSyntax: DeclarationParameters.Syntax? = null

        @Volatile
        private var cachedLocals: List<UnusedSymbolsAnnotator.Candidate>? = null

        @Volatile
        private var cachedUnusedInputs: List<DeclarationParameters.Parameter>? = null

        fun parameterSyntax(text: CharSequence): DeclarationParameters.Syntax = cachedSyntax ?: synchronized(this) {
            cachedSyntax ?: DeclarationParameters.syntax(
                text, start, limit(text), namingEnd = end, namedSyntax = namedSyntax,
            ).also(::rememberSyntax)
        }

        fun localDeclarations(
            text: CharSequence,
            prepareUnusedInputs: Boolean = false,
            shared: Lazy<GenericTokens>? = null,
        ): List<UnusedSymbolsAnnotator.Candidate> {
            if (prepareUnusedInputs) {
                // Input analysis can fill both caches from one body scan.
                unusedInputs(text, shared)
            }
            return cachedLocals ?: synchronized(this) {
                cachedLocals ?: discoverLocals(tokens(text, start, limit(text), shared)).also(::rememberLocals)
            }
        }

        fun collectUnusedCandidates(
            text: CharSequence,
            result: MutableList<UnusedSymbolsAnnotator.Candidate>,
            includeParameters: Boolean,
            parameterOwner: Int?,
            shared: Lazy<GenericTokens>? = null,
        ) {
            // If usage analysis needs the body, use the same tokens to find local declarations.
            val inputs = if (includeParameters) unusedInputs(text, shared) else emptyList()
            result.addAll(localDeclarations(text, shared = shared))
            for ((name, range) in inputs) {
                result.add(UnusedSymbolsAnnotator.Candidate(name, "parameter", range, parameterOwner))
            }
        }

        private fun unusedInputs(text: CharSequence, shared: Lazy<GenericTokens>?): List<DeclarationParameters.Parameter> =
            cachedUnusedInputs ?: synchronized(this) {
                cachedUnusedInputs ?: analyzeInputs(text, shared).also {
                    // This list refers to parameter records already owned by cachedSyntax.
                    memo?.account { 64L + 16L * it.size }
                    cachedUnusedInputs = it
                }
            }

        private fun analyzeInputs(text: CharSequence, shared: Lazy<GenericTokens>?): List<DeclarationParameters.Parameter> {
            val existingSyntax = cachedSyntax
            if (existingSyntax != null && (existingSyntax.close == null || existingSyntax.inputs.isEmpty())) {
                return emptyList()
            }
            val code = tokens(text, start, limit(text), shared)
            if (cachedLocals == null) {
                rememberLocals(discoverLocals(code))
            }
            // Preprocessor text prevents local usage checks, but Naming can still read the signature.
            if (code == null) {
                return emptyList()
            }
            val syntax = existingSyntax ?: DeclarationParameters.syntax(
                code, namingEnd = end, namedSyntax = namedSyntax,
            ).also(::rememberSyntax)
            return findUnusedInputs(code, syntax)
        }

        private fun rememberSyntax(syntax: DeclarationParameters.Syntax) {
            memo?.account {
                160L + syntax.parameters.sumOf { 128L + 2L * it.name.length } +
                    syntax.inputs.sumOf { 128L + 2L * it.name.length }
            }
            cachedSyntax = syntax
        }

        private fun rememberLocals(locals: List<UnusedSymbolsAnnotator.Candidate>) {
            memo?.account { 64L + locals.sumOf { 128L + 2L * it.name.length } }
            cachedLocals = locals
        }

        private fun discoverLocals(code: List<CodeToken>?): List<UnusedSymbolsAnnotator.Candidate> {
            if (code == null) {
                return emptyList()
            }
            val localTokens = if (code.lastOrNull()?.start == end) code.subList(0, code.lastIndex) else code
            return locals(localTokens)
        }

        // slangd may point at the final delimiter rather than just past it.
        private fun limit(text: CharSequence): Int = when (text.getOrNull(end)) {
            ')', '}' -> end + 1
            else -> end
        }
    }

    private fun findUnusedInputs(
        tokens: List<CodeToken>,
        syntax: DeclarationParameters.Syntax,
    ): List<DeclarationParameters.Parameter> {
        val close = syntax.close ?: return emptyList()
        val parameters = syntax.inputs
        if (parameters.isEmpty()) {
            return emptyList()
        }
        // Count references in defaults, constraints, and the body. Unresolved or shadowed names
        // conservatively count as uses rather than risking a false unused warning.
        val uses = parameters.associateTo(hashMapOf()) { it.name to 0 }
        var depth = 0
        for ((word, start) in tokens) {
            ProgressManager.checkCanceled()
            if (depth > 0) {
                when (word) {
                    "{" -> depth++
                    "}" -> if (--depth == 0) return parameters.filter { uses[it.name] == 1 }
                }
            } else if (start >= close && word in BODY_BOUNDARIES) {
                if (word != "{") {
                    return emptyList()
                }
                depth = 1
            }
            val count = uses[word]
            if (count != null && count < 2) {
                uses[word] = count + 1
            }
        }
        return emptyList()
    }

    @JvmStatic
    fun locals(text: CharSequence, start: Int, end: Int): List<UnusedSymbolsAnnotator.Candidate> =
        locals(tokens(text, start, end).orEmpty())

    private fun locals(tokens: List<CodeToken>): MutableList<UnusedSymbolsAnnotator.Candidate> {
        val result = ArrayList<UnusedSymbolsAnnotator.Candidate>()
        var inBody = false

        var i = 0
        while (i + 2 < tokens.size) {
            val boundary = tokens[i].text
            if (boundary == "{") {
                inBody = true
            }
            if (!inBody ||
                !(boundary == "{" ||
                    boundary == ";" ||
                    boundary == "}" ||
                    boundary == "(" && i > 0 && tokens[i - 1].text == "for")) {
                i++
                continue
            }
            var j = i + 1

            while (j < tokens.size && MODIFIERS.contains(tokens[j].text)) {
                j++
            }

            if (j >= tokens.size) {
                i++
                continue
            }

            val type = tokens[j++]
            if (type.type !in LOCAL_TYPES && type.text != "let" && type.text != "var") {
                i++
                continue
            }
            // Generic resource/vector types. Reject expressions with unbalanced angle brackets.
            if (j < tokens.size && tokens[j].text == "<") {
                var depth = 0
                do {
                    val token = tokens[j++].text
                    if (token == "<") {
                        depth++
                    }
                    if (token == ">") {
                        depth--
                    }
                    if (token == ";" || token == "{") {
                        break
                    }
                } while (j < tokens.size && depth > 0)

                if (depth != 0) {
                    i++
                    continue
                }
            }

            if (j + 1 >= tokens.size) {
                i++
                continue
            }

            val name = tokens[j]
            if (!name.text.isAsciiIdentifier()) {
                i++
                continue
            }

            val next = tokens[j + 1].text
            if (next !in LOCAL_FOLLOWERS) {
                i++
                continue
            }

            result.add(
                UnusedSymbolsAnnotator.Candidate(
                    name.text, "variable", TextRange(name.start, name.start + name.text.length)))
            i++
        }

        return result
    }

    private fun tokens(text: CharSequence, start: Int, end: Int, shared: Lazy<GenericTokens>? = null): List<CodeToken>? {
        if (end <= start) return emptyList()
        if ((start until end).any { text[it] == '#' }) return null

        if (shared != null) {
            val tape = shared.value
            val first = tape.lowerBound(start)
            val until = tape.lowerBound(end)
            // Recovered server ranges can cut through a token; retain the bounded lexer for those ranges.
            if ((first == 0 || tape.end(first - 1) <= start) && (until == first || tape.end(until - 1) <= end)) {
                return List(until - first) { offset ->
                    ProgressManager.checkCanceled()
                    val index = first + offset
                    CodeToken(tape.text(index), tape.start(index), checkNotNull(tape.type(index)))
                }
            }
        }
        return buildList {
            forEachCodeToken(text, start, end) { type, from, to ->
                add(CodeToken(text.subSequence(from, to).toString(), from, type))
            }
        }
    }
}
