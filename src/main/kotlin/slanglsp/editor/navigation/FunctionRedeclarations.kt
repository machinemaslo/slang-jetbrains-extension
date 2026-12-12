package slanglsp.editor.navigation

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.TextRange
import slanglsp.language.CodeToken
import slanglsp.language.DelimiterPairs
import slanglsp.language.SlangLexer
import slanglsp.language.directiveAwareTokens
import slanglsp.language.isSlangIdentifierToken
import slanglsp.language.shaderDeclarationModifiers

/** Reads declaration boundaries and the types reported by slangd. */
internal object FunctionRedeclarations {
    data class Signature(
        val name: String,
        val receiverModifiers: Set<String>,
        val generics: List<List<String>>,
        val parameters: List<List<String>>,
        val result: List<String>,
        val effects: List<String>,
    )

    data class Site(
        val signature: Signature,
        val offset: Int,
        val hasBody: Boolean,
        val genericNames: List<String>,
        val parameterOffsets: List<Int?>,
        val declarationRange: TextRange?,
        val parameterStarts: Map<Int, Int>,
    )

    /** The server has already identified the active declaration and its owner. Read just its header. */
    fun atSymbols(tokens: List<CodeToken>, offsets: Collection<Int>): Map<Int, Site> {
        if (offsets.isEmpty()) {
            return emptyMap()
        }
        val scanner = Scanner(tokens, indexHeaders = offsets.size > 1)
        return offsets.mapNotNull { offset -> scanner.at(offset)?.let { offset to it } }.toMap()
    }

    fun fromHover(markdown: String, name: String): Signature? {
        val code = hoverCode(markdown)
        val start = code.indexOf("func ")
        if (start < 0) {
            return null
        }
        val nameStart = code.indexOf("$name(", start + "func ".length)
        if (nameStart < 0) {
            return null // Generic declaration hovers omit their parameter list.
        }
        val open = nameStart + name.length
        val head = code.substring(start + "func ".length, open).trimEnd()
        if (head != name && !head.endsWith(".$name") && !head.endsWith("::$name")) {
            return null
        }
        return parseHoverSignature(code.substring(open))?.copy(name = head)
    }

    fun fromGenericHovers(site: Site, functionHover: String, parameters: List<String>): Signature? {
        val code = hoverCode(functionHover)
        val name = site.signature.name
        val declaration = code.substringBefore("->").removePrefix("func ").trimEnd()
        val nameStart = declaration.lastIndexOf("$name<")
        if (nameStart < 0) {
            return null
        }
        val head = declaration.take(nameStart + name.length)
        if (head != name && !head.endsWith(".$name") && !head.endsWith("::$name")) {
            return null
        }
        // The declaration hover omits the parameter list but still prints the result.
        val resultText = code.substringAfter("->", "void")
        val substitutions = genericSubstitutions(site.genericNames)
        val result = parseHoverSignature("() -> $resultText")?.result ?: return null
        val types = parameters.map { hover ->
            val parameter = hoverCode(hover).takeIf { it.startsWith("(parameter) ") }
                ?.removePrefix("(parameter) ") ?: return null
            val type = parseHoverSignature("($parameter)")?.parameters?.singleOrNull() ?: return null
            normalize(type, substitutions)
        }
        return site.signature.copy(name = head, parameters = types, result = normalize(result, substitutions))
    }

    private fun parseHoverSignature(suffix: String): Signature? {
        val prefix = "func "
        val site = Scanner(tokenize("${prefix}__hover_signature$suffix;"), indexHeaders = false).at(prefix.length)
        val signature = site?.signature ?: return null
        // Slang prints its unresolved/error type as the bare name "error".
        return signature.takeUnless { "error" in it.result || it.parameters.any { type -> "error" in type } }
    }

    private fun hoverCode(markdown: String): String = markdown.substringAfter("```", "").substringBefore("```").trim()

    private fun genericSubstitutions(names: List<String>): Map<String, String> =
        names.withIndex().associate { (position, name) -> name to "$$position" }

    fun tokenize(text: CharSequence): List<CodeToken> = directiveAwareTokens(text).toList()

    class Scanner(
        private val tokens: List<CodeToken>,
        indexHeaders: Boolean = true,
        private val captureParameterStarts: Boolean = false,
    ) {
        private val delimiters = DelimiterPairs(tokens.size, { tokens[it].type })
        private val headers by lazy { if (indexHeaders) Headers() else null }
        private val angleEnds by lazy {
            // For each suffix, find the first '>' at its own angle depth. An opener skips its
            // matching closer, so unsuccessful lookahead in a comparison chain is shared too.
            IntArray(tokens.size + 1) { -1 }.also { ends ->
                for (index in tokens.indices.reversed()) {
                    ProgressManager.checkCanceled()
                    val next = ends[index + 1]
                    ends[index] = when (word(index)) {
                        ">" -> index + 1
                        "<" -> if (next < 0) -1 else ends[next]
                        "(", "[" -> afterGroup(index, tokens.size)?.let { ends[it] } ?: -1
                        "#", "{", "}", ";" -> -1
                        else -> next
                    }
                }
            }
        }

        fun closingToken(index: Int): Int? = delimiters.closing(index)

        fun hasPrototype(): Boolean = checkNotNull(headers).hasPrototype()

        fun at(offset: Int): Site? {
            val name = tokens.binarySearchBy(offset, selector = CodeToken::start)
            if (name < 0) {
                return null
            }
            val indexed = headers
            val site = if (indexed == null) scanHeader(name) else indexed.at(name)
            return site?.takeIf { it.offset == offset }
        }

        fun bindingDeclarationStarts(offsets: Set<Int>): Map<Int, Int> = buildMap {
            for (offset in offsets) {
                ProgressManager.checkCanceled()
                val site = at(offset)
                val name = tokens.binarySearchBy(offset, selector = CodeToken::start)
                val start = site?.declarationRange?.startOffset
                    ?: namespaceStart(name)
                    ?: variableStart(name)
                    ?: continue
                put(offset, start)
            }
            if (size == offsets.size) return@buildMap

            for (index in tokens.indices) {
                ProgressManager.checkCanceled()
                if (word(index + 1) != "(" && word(index + 1) != "<") continue

                val site = at(tokens[index].start) ?: continue
                for ((offset, start) in site.parameterStarts) {
                    if (offset in offsets) put(offset, start)
                }
            }
        }

        private fun namespaceStart(name: Int): Int? {
            if (word(name - 1) != "namespace" || word(name + 1) != "{") return null
            return tokens[name - 1].start
        }

        private fun variableStart(name: Int): Int? {
            if (name < 1 || word(name + 1) !in variableSuffixes) return null

            var start = name
            while (true) {
                ProgressManager.checkCanceled()
                val previous = previousHeaderToken(start)
                if (previous == start) break
                start = previous
            }
            // A switch label isn't part of the declaration. In particular __target_switch
            // often starts each backend's case with a local let or var.
            if (word(start) == "case" || word(start) == "default") {
                val colon = (name - 1 downTo start).firstOrNull {
                    word(it) == ":" && word(it - 1) != ":" && word(it + 1) != ":"
                } ?: return null
                start = colon + 1
            }
            var type = afterAttributes(start, name)
            while (type < name && word(type) in variableModifiers) {
                type = afterAttributes(type + 1, name)
            }
            val recognized = if (word(type) in inferredVariables) {
                type + 1 == name
            } else {
                typeEnd(type, name) == name
            }
            if (!recognized) return null

            // A declaration attribute could also mark siblings in a comma-separated declaration.
            var end = name + 1
            while (end < tokens.size) {
                ProgressManager.checkCanceled()
                when (word(end)) {
                    ";" -> return tokens[start].start
                    ",", "#", "}" -> return null
                    "(", "[", "{" -> end = closingToken(end) ?: return null
                }
                end++
            }
            return null
        }

        private fun scanHeader(name: Int): Site? {
            var start = name
            while (true) {
                val previous = previousHeaderToken(start)
                if (previous == start) break
                start = previous
            }
            var end = name + 1
            while (end >= 0 && end < tokens.size) {
                val next = nextHeaderToken(end)
                if (next == end) return function(start, end, hasBody = word(end) == "{")
                end = next
            }
            return null
        }

        private fun previousHeaderToken(index: Int): Int =
            if (index == 0 || word(index - 1) in headerBoundaries) index else delimiters.opening(index - 1) ?: (index - 1)

        private fun nextHeaderToken(index: Int): Int = when (word(index)) {
            ";", "{" -> index
            "#", "}" -> -1
            "(", "[" -> afterGroup(index, tokens.size) ?: -1
            else -> index + 1
        }

        private data class Header(val start: Int, val end: Int)

        private inner class Headers {
            private val starts = IntArray(tokens.size)
            private val ends = IntArray(tokens.size + 1) { -1 }
            private val parsed = mutableMapOf<Header, Site?>()

            init {
                for (index in tokens.indices) {
                    ProgressManager.checkCanceled()
                    val previous = previousHeaderToken(index)
                    starts[index] = if (previous == index) index else starts[previous]
                }
                for (index in tokens.indices.reversed()) {
                    ProgressManager.checkCanceled()
                    val next = nextHeaderToken(index)
                    ends[index] = when {
                        next == index -> index
                        next < 0 -> -1
                        else -> ends[next]
                    }
                }
            }

            fun at(name: Int): Site? {
                val end = ends[name + 1]
                if (end < 0) {
                    return null
                }
                val header = Header(starts[name], end)
                if (header !in parsed) {
                    parsed[header] = function(header.start, header.end, hasBody = word(end) == "{")
                }
                return parsed[header]
            }

            fun hasPrototype(): Boolean {
                for (index in tokens.indices) {
                    ProgressManager.checkCanceled()
                    val end = ends[index + 1]
                    if (end >= 0 && word(end) == ";" && at(index)?.offset == tokens[index].start) return true
                }
                return false
            }
        }

        private fun function(start: Int, end: Int, hasBody: Boolean): Site? {
            var index = afterAttributes(start, end)
            val modifiers = mutableSetOf<String>()
            while (word(index) in declarationModifiers) {
                modifiers.add(tokens[index++].text)
                index = afterAttributes(index, end)
            }

            val namedSyntax = word(index) == "func"
            val constructor = word(index) == "__init"
            val leadingResult = when {
                namedSyntax || constructor -> emptyList()
                else -> {
                    val afterType = typeEnd(index, end) ?: return null
                    words(index, afterType).also { index = afterType }
                }
            }
            if (namedSyntax) {
                index++
            }
            val name = functionName(index, end, constructor, namedSyntax) ?: return null
            index = name.next

            val genericParameters = if (word(index) == "<") {
                val close = afterAngles(index, end)?.minus(1) ?: return null
                val items = items(index + 1, close) ?: return null
                index = close + 1
                items
            } else {
                emptyList()
            }
            val genericNames = genericParameters.map { item ->
                val nameIndex = item.first + if (word(item.first) in genericIntroducers) 1 else 0
                tokens.getOrNull(nameIndex)?.takeIf { nameIndex in item && it.identifier }?.text ?: return null
            }
            if (genericNames.toSet().size != genericNames.size) {
                return null
            }
            val substitutions = genericSubstitutions(genericNames)
            val generics = genericParameters.map { item ->
                normalize(words(item.first, firstAtLevel(item, "=") ?: (item.last + 1)), substitutions)
            }.toMutableList()

            if (word(index) != "(") {
                return null
            }
            val afterParameters = afterGroup(index, end) ?: return null
            val parameterItems = items(index + 1, afterParameters - 1) ?: return null
            val parameterSites = parameterItems.map { item ->
                parameter(item, namedSyntax) ?: return null
            }.let { if (it.singleOrNull()?.type == listOf("void")) emptyList() else it }
            val parameters = parameterSites.map { normalize(it.type, substitutions) }

            var result = leadingResult.ifEmpty { listOf("void") }
            var effects = emptyList<String>()
            index = afterParameters
            if (word(index) == "const") {
                modifiers.add("const")
                index++
            }
            if (word(index) == "throws") {
                val afterType = typeEnd(index + 1, end) ?: return null
                effects = words(index, afterType)
                index = afterType
            }
            if (namedSyntax && word(index) == "-" && word(index + 1) == ">") {
                val afterType = typeEnd(index + 2, end) ?: return null
                result = words(index + 2, afterType)
                index = afterType
            }
            if (word(index) == ":") {
                index = semanticEnd(index, end) ?: return null
            }
            if (word(index) == "where") {
                val generic = genericNames.indexOf(word(index + 1))
                if (generic >= 0 && generics[generic].size == 1 && word(index + 2) == ":" &&
                    typeEnd(index + 3, end) == end) {
                    // The spelling of a single type constraint doesn't affect the overload.
                    generics[generic] = generics[generic] + normalize(words(index + 2, end), substitutions)
                } else {
                    effects = effects + words(index, end)
                }
                index = end
            }
            if (index != end) {
                return null
            }
            val signature = Signature(
                name.text, modifiers.intersect(receiverModifiers),
                generics, parameters, normalize(result, substitutions), normalize(effects, substitutions),
            )
            val last = (if (hasBody) closingToken(end) else end)?.let(tokens::getOrNull)
            val range = last?.let { TextRange(tokens[start].start, it.end) }
            val parameterStarts = if (captureParameterStarts) {
                parameterSites.mapIndexedNotNull { index, parameter ->
                    parameter.offset?.let { it to tokens[parameterItems[index].first].start }
                }.toMap()
            } else {
                emptyMap()
            }
            return Site(signature, name.offset, hasBody, genericNames, parameterSites.map(Parameter::offset), range, parameterStarts)
        }

        private data class Name(val text: String, val offset: Int, val next: Int)

        private fun functionName(start: Int, end: Int, constructor: Boolean, namedSyntax: Boolean): Name? {
            val token = tokens.getOrNull(start) ?: return null
            if (token.identifier || constructor) {
                return Name(token.text, token.start, start + 1)
            }
            if (namedSyntax || token.text != "operator") {
                return null
            }
            var next = start + 1
            if (word(next) == "(" && word(next + 1) == ")") {
                return Name("operator()", tokens[next].start, next + 2)
            }
            val operator = StringBuilder()
            var name: Name? = null
            while (next < end && word(next) != "(" && operator.length < 3) {
                if (operator.isNotEmpty() && tokens[next - 1].end != tokens[next].start) {
                    break
                }
                operator.append(tokens[next++].text)
                val symbol = operator.toString()
                if (symbol in overloadableOperators && (word(next) == "(" || word(next) == "<")) {
                    name = Name("operator$symbol", tokens[start + 1].start, next)
                }
            }
            return name
        }

        private data class Parameter(val type: List<String>, val offset: Int?)

        private fun parameter(item: IntRange, namedSyntax: Boolean): Parameter? {
            val end = firstAtLevel(item, "=") ?: (item.last + 1)
            val start = afterAttributes(item.first, end)
            var index = start
            while (index < end && word(index) in parameterModifiers) {
                index++
            }
            val modifiers = words(start, index).filterNot { it == "in" }.sorted()
            val namedParameter = namedSyntax && index + 1 < end && tokens[index].identifier &&
                word(index + 1) == ":" && word(index + 2) != ":"
            var nameOffset: Int? = null
            if (namedParameter) {
                nameOffset = tokens[index].start
                index += 2
            }
            val afterType = typeEnd(index, end) ?: return null
            val type = words(index, afterType)
            index = afterType
            if (!namedParameter && index < end && tokens[index].identifier) {
                nameOffset = tokens[index].start
                index++
            }
            val arrays = index
            while (index < end && word(index) == "[") {
                index = afterGroup(index, end) ?: return null
            }
            val dimensions = words(arrays, index)
            if (word(index) == ":") {
                index = semanticEnd(index, end) ?: return null
            }
            if (index != end) return null
            val fullType = buildList {
                addAll(modifiers)
                addAll(type)
                addAll(dimensions)
            }
            return Parameter(fullType, nameOffset)
        }

        private fun semanticEnd(colon: Int, end: Int): Int? {
            var index = colon + 1
            if (index >= end || tokens[index].identifier.not()) {
                return null
            }
            index++
            return if (word(index) == "(") afterGroup(index, end) else index
        }

        private fun typeEnd(start: Int, end: Int): Int? {
            var index = start
            while (index < end && word(index) in typeModifiers) {
                index++
            }
            while (index < end && tokens[index].typeName) {
                index++
                if (word(index) == "<") {
                    index = afterAngles(index, end) ?: return null
                }
                index = when {
                    word(index) == "." -> index + 1
                    word(index) == ":" && word(index + 1) == ":" -> index + 2
                    else -> {
                        while (index < end && word(index) in typeSuffixes) {
                            index = if (word(index) == "[") afterGroup(index, end) ?: return null else index + 1
                        }
                        return index
                    }
                }
            }
            return null
        }

        private fun items(start: Int, end: Int): List<IntRange>? {
            if (start == end) {
                return emptyList()
            }
            val result = mutableListOf<IntRange>()
            var first = start
            var index = start
            var inDefault = false
            while (index < end) {
                when (word(index)) {
                    "," -> {
                        if (index == first) {
                            return null
                        }
                        result.add(first until index)
                        first = index + 1
                        inDefault = false
                    }
                    "=" -> inDefault = true
                    "(", "[", "{" -> {
                        index = afterGroup(index, end) ?: return null
                        continue
                    }
                    "<" -> {
                        val after = afterAngles(index, end)
                        if (after != null) {
                            val contents = (index + 1) until (after - 1)
                            // In default expressions, a comparison must not swallow a parameter separator.
                            if (inDefault && firstAtLevel(contents, ",") != null &&
                                (word(after) !in genericExpressionFollowers || firstAtLevel(contents, "=") != null)) {
                                return null
                            }
                            index = after
                            continue
                        }
                    }
                }
                index++
            }
            if (first < end) {
                result.add(first until end)
            }
            return result
        }

        private fun firstAtLevel(range: IntRange, target: String): Int? {
            val end = range.last + 1
            var index = range.first
            while (index < end) {
                if (word(index) == target) {
                    return index
                }
                index = when (word(index)) {
                    "(", "[", "{" -> afterGroup(index, end) ?: return null
                    "<" -> afterAngles(index, end) ?: (index + 1)
                    else -> index + 1
                }
            }
            return null
        }

        private fun afterAngles(open: Int, end: Int): Int? =
            angleEnds[open + 1].takeIf { it in 0..end }

        private fun afterAttributes(start: Int, end: Int): Int {
            var index = start
            while (index < end && word(index) == "[") {
                index = afterGroup(index, end) ?: return index
            }
            return index
        }

        private fun afterGroup(open: Int, end: Int): Int? =
            closingToken(open)?.takeIf { it < end }?.plus(1)

        private fun word(index: Int): String? = tokens.getOrNull(index)?.headerWord

        private fun words(from: Int, until: Int): List<String> = tokens.subList(from, until).map(CodeToken::headerWord)
    }

    private fun normalize(words: List<String>, substitutions: Map<String, String>): List<String> =
        words.mapIndexed { index, word ->
            val qualified = when (words.getOrNull(index - 1)) {
                "." -> true
                ":" -> words.getOrNull(index - 2) == ":"
                else -> false
            }
            if (qualified) word else substitutions[word] ?: word
        }

    private val headerBoundaries = setOf("#", ";", "{", "}")
    private val variableSuffixes = setOf(";", "=", "[", ":")
    private val inferredVariables = setOf("let", "var")
    private val explicitReceiverModifiers = setOf("static", "mutating", "nonmutating", "constref", "ref", "__prefix", "__postfix")
    private val receiverModifiers = explicitReceiverModifiers + "const"
    private val declarationModifiers = explicitReceiverModifiers + setOf(
        "public", "private", "internal", "inline", "extern", "export", "__exported", "differentiable",
        "precise", "constexpr", "no_diff",
    )
    private val variableModifiers = declarationModifiers + shaderDeclarationModifiers
    private val parameterModifiers = setOf(
        "in", "out", "inout", "const", "uniform", "ref", "constref", "__ref", "__constref",
        "no_diff", "precise", "linear", "sample", "centroid", "nointerpolation", "noperspective",
    )
    private val genericIntroducers = setOf("let", "typename", "class", "each")
    private val genericExpressionFollowers = setOf("(", ".", "[")
    private val typeModifiers = setOf(
        "const", "volatile", "dyn", "each", "expand", "some", "row_major", "column_major", "snorm", "unorm",
    )
    private val typeSuffixes = setOf("*", "&", "[")
    private val overloadableOperators = setOf(
        "+", "-", "*", "/", "%", "!", "~", "<<", ">>", "==", "!=", ">", "<", ">=", "<=", "&&", "||",
        "^", "&", "|", "++", "--", "+=", "-=", "*=", "/=", "%=", "<<=", ">>=", "|=", "&=", "^=", ",", "=", "?:",
    )
}

private val CodeToken.identifier: Boolean get() = type.isSlangIdentifierToken()

private val CodeToken.headerWord: String get() = if (type === SlangLexer.DIRECTIVE) "#" else text

private val CodeToken.typeName: Boolean
    get() = identifier || type === SlangLexer.BUILTIN_TYPE || text == "void" || text == "This"
