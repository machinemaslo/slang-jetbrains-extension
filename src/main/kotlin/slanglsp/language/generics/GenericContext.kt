package slanglsp.language.generics

import com.intellij.openapi.progress.ProgressManager
import java.util.BitSet
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.mutate
import kotlinx.collections.immutable.persistentHashMapOf
import slanglsp.language.CodeToken
import slanglsp.language.SlangLexer
import slanglsp.language.isSlangIdentifierToken

internal fun genericSymbolKey(owner: String?, name: String?): String = "${owner.orEmpty()}:$name"

/**
 * Recognizes Slang generic syntax without treating every less-than operator as a bracket. Names come from declarations,
 * not the lexer's capitalization-based highlighting.
 */
internal class GenericContext {
    private val tokens: GenericTokens
    private val directives: DirectiveLines
    private val coordinates: TokenCoordinates?
    private val angleOpenings: IntArray
    private val angleClosings: IntArray
    private val rawClosers: BitSet
    private val parents: IntArray
    private val typeScopes: Map<String, Int>
    private val typeOwners: Lazy<Map<Int, String>>
    private val genericTypes: Set<String>
    private val parameterNames: BitSet
    private val genericModifiers: BitSet
    private val declarationNames: BitSet
    private val declarations: PersistentMap<Int, PersistentMap<String, Declarations>>
    private val imports: Set<String>
    private val statementBoundaries: IntArray
    private val statementsWithAngles: BitSet
    private val externalGeneric: (name: String, owner: String?) -> Boolean
    // A caller may reuse prefix results before an edit that leaves the token syntax unchanged.
    val prefixAngleRevision: Any
    private val bracketPairs by lazy { HashMap<Int, BracketPairs>() }
    private val emptyPairings by lazy { BitSet() }

    constructor(text: CharSequence, externalGeneric: (name: String, owner: String?) -> Boolean = { _, _ -> false }) :
        this(text, GenericTokens.lex(text), externalGeneric)

    constructor(
        text: CharSequence,
        tokens: List<CodeToken>,
        externalGeneric: (name: String, owner: String?) -> Boolean = { _, _ -> false },
    ) : this(text, GenericTokens(tokens), externalGeneric)

    constructor(
        text: CharSequence,
        tokens: GenericTokens,
        externalGeneric: (name: String, owner: String?) -> Boolean = { _, _ -> false },
    ) {
        this.externalGeneric = externalGeneric
        this.tokens = tokens
        prefixAngleRevision = Any()
        directives = DirectiveLines(text)
        coordinates = null
        val typeScopes = HashMap<String, Int>()
        val tokenCount = tokens.size
        parents = IntArray(tokenCount)
        parameterNames = BitSet()
        genericModifiers = BitSet()
        declarationNames = BitSet()
        val scopes = ArrayDeque<Int>()
        val parentheses = ArrayDeque<Int>()
        val angles = ArrayDeque<Int>()
        val parameterEnds = IntArray(tokenCount) { tokenCount - 1 }
        angleOpenings = IntArray(tokenCount) { -1 }
        angleClosings = IntArray(tokenCount) { -1 }
        rawClosers = BitSet()
        statementsWithAngles = BitSet()
        val imported = mutableSetOf<String>()
        val genericTypes = mutableSetOf<String>()
        val boundaries = mutableListOf(-1)
        for (i in tokens.indices) {
            ProgressManager.checkCanceled()
            val token = word(i)
            parents[i] = scopes.lastOrNull() ?: -1
            when (token) {
                "{" -> {
                    scopes.addLast(i)
                    boundaries.add(i)
                }
                "}" -> {
                    scopes.removeLastOrNull()
                    boundaries.add(i)
                }
                ";" -> boundaries.add(i)
                "(" -> parentheses.addLast(i)
                ")" -> parentheses.removeLastOrNull()?.let { parameterEnds[it] = i }
                "<" -> {
                    angles.addLast(i)
                    statementsWithAngles.set(boundaries.size)
                }
                ">" -> {
                    rawClosers.set(i)
                    angles.removeLastOrNull()?.let { opening ->
                        angleOpenings[i] = opening
                        angleClosings[opening] = i
                    }
                }
                "import" -> if (i + 1 < tokenCount) imported.add(tokens.text(i + 1))
                "struct", "class", "interface", "typealias" ->
                    if (word(i + 2) == "<") genericTypes.add(tokens.text(i + 1))
            }
        }
        this.genericTypes = genericTypes
        imports = imported.toSet()
        boundaries.add(tokenCount)
        statementBoundaries = boundaries.toIntArray()

        val nextBoundary = IntArray(tokenCount + 1)
        for (i in 1..<statementBoundaries.size) {
            ProgressManager.checkCanceled()
            val afterPrevious = statementBoundaries[i - 1] + 1
            val boundary = statementBoundaries[i]
            nextBoundary.fill(boundary, afterPrevious, boundary + 1)
        }

        val parameterScopes = ArrayDeque<ParameterScope>()
        val bindings = buildMap<Int, MutableMap<String, MutableList<Binding>>> {
            for (boundaryIndex in 1..<statementBoundaries.size) {
                val previousBoundary = statementBoundaries[boundaryIndex - 1]
                val end = statementBoundaries[boundaryIndex].coerceAtMost(tokenCount - 1)
                for (i in (previousBoundary + 1)..end) {
                    ProgressManager.checkCanceled()
                    val token = word(i)
                    while (parameterScopes.lastOrNull()?.let { i >= it.end } == true) {
                        parameterScopes.removeLast()
                    }
                    // Later (nested) parameter lists win. Recovered lists must keep lexical brace ancestry intact.
                    if (token != "{") {
                        parameterScopes.lastOrNull()?.let { parents[i] = it.scope }
                    }

                    if (token in TYPE_SCOPE_DECLARATIONS && i + 2 < tokenCount) {
                        val body = nextBoundary[i + 2]
                        if (word(body) == "{") {
                            typeScopes[tokens.text(i + 1)] = body
                        }
                    }

                    // The modifier applies after its own token through the statement delimiter.
                    if (token == "__generic" && !genericModifiers[i]) {
                        genericModifiers.set(i + 1, end + 1)
                    }
                    declarationKind(tokens, i, previousBoundary)?.let { kind ->
                        declarationNames.set(i)
                        getOrPut(enclosingScope(i), ::hashMapOf).getOrPut(token, ::mutableListOf).add(Binding(i, kind))
                    }
                    if (token == "(") {
                        val name = if (word(i - 1) == ">") angleOpenings[i - 1] - 1 else i - 1
                        if (name >= 0) parameterNames.set(name)
                        if (name >= 0 && declarationNames[name]) {
                            // With no closing parenthesis, recovery ends before the final token.
                            val parameterEnd = parameterEnds[i]
                            val body = nextBoundary[parameterEnd + 1]
                            val scope = if (word(body) == "{") body else i
                            parameterScopes.addLast(ParameterScope(parameterEnd, scope))
                        }
                    }
                }
            }
        }
        declarations = persistentHashMapOf<Int, PersistentMap<String, Declarations>>().mutate { scopes ->
            for ((scope, names) in bindings) {
                scopes[scope] = persistentHashMapOf<String, Declarations>().mutate { declarations ->
                    for ((name, sites) in names) {
                        ProgressManager.checkCanceled()
                        declarations[name] = Declarations(sites)
                    }
                }
            }
        }
        this.typeScopes = typeScopes
        typeOwners = lazy {
            buildMap {
                // Use the final name-to-scope map, including its overwrite behavior for repeated names.
                for ((name, scope) in typeScopes) {
                    ProgressManager.checkCanceled()
                    putIfAbsent(scope, name)
                }
            }
        }
    }

    private data class ParameterScope(val end: Int, val scope: Int)

    private enum class DeclarationKind { GENERIC, ORDINARY, VALUE }

    private data class Binding(val index: Int, val kind: DeclarationKind)

    private class Declarations(private val sites: List<Binding>) {
        private val lastGeneric: Int
        private val previousGeneric: Int
        private val lastOrdinary: Int
        private val previousOrdinary: Int
        private val values: List<Binding>?

        init {
            // Keep the latest two declarations of each kind and collect value bindings in one pass.
            @Suppress("CanBeVal")
            var generic = -1
            @Suppress("CanBeVal")
            var previousGeneric = -1
            @Suppress("CanBeVal")
            var ordinary = -1
            @Suppress("CanBeVal")
            var previousOrdinary = -1
            @Suppress("CanBeVal")
            var bindings: MutableList<Binding>? = null
            for (site in sites) {
                when (site.kind) {
                    DeclarationKind.GENERIC -> {
                        previousGeneric = generic
                        generic = site.index
                    }
                    DeclarationKind.ORDINARY -> {
                        previousOrdinary = ordinary
                        ordinary = site.index
                    }
                    DeclarationKind.VALUE -> {
                        val values = bindings ?: mutableListOf()
                        values.add(site)
                        bindings = values
                    }
                }
            }
            lastGeneric = generic
            this.previousGeneric = previousGeneric
            lastOrdinary = ordinary
            this.previousOrdinary = previousOrdinary
            values = bindings
        }

        val hasGeneric: Boolean get() = lastGeneric >= 0

        fun before(index: Int): Int? = sites.before(index)

        fun replace(index: Int, kind: DeclarationKind?): Declarations? {
            val at = sites.binarySearchBy(index, selector = Binding::index)
            val updated = sites.toMutableList()
            if (at >= 0) updated.removeAt(at)
            if (kind != null) updated.add(if (at >= 0) at else -at - 1, Binding(index, kind))
            return updated.takeIf(List<Binding>::isNotEmpty)?.let(::Declarations)
        }

        fun isGeneric(reference: Int): Boolean? {
            // A preceding value shadows earlier declarations. A later generic overload can still win.
            // Exclude the reference itself, including when it looks like a declaration.
            val shadow = values?.before(reference) ?: -1
            val generic = if (lastGeneric == reference) previousGeneric else lastGeneric
            if (generic > shadow) {
                return true
            }
            val ordinary = if (lastOrdinary == reference) previousOrdinary else lastOrdinary
            return if (shadow >= 0 || ordinary >= 0) false else null
        }

        private fun List<Binding>.before(index: Int): Int? {
            val match = binarySearchBy(index, selector = Binding::index)
            val insertion = if (match >= 0) match else -match - 1
            return getOrNull(insertion - 1)?.index
        }
    }

    fun withExternalLookup(lookup: (name: String, owner: String?) -> Boolean): GenericContext {
        return GenericContext(this, lookup)
    }

    /** Reindex only the declarations that can see the replacement. Scope-changing edits use the full parser. */
    fun withChangedTokens(
        text: CharSequence,
        replacement: GenericTokens,
        from: Int,
        until: Int,
        newUntil: Int,
    ): GenericContext? {
        if (from == until && until == newUntil) {
            return GenericContext(this, externalGeneric, replacement, DirectiveLines(text), angleRevision = prefixAngleRevision)
        }

        if (until != newUntil) {
            // A large deletion should not keep full-sized syntax arrays through later incremental edits.
            if (replacement.size < parents.size / 2) return null
            val moved = TokenCoordinates(coordinates, from, until, newUntil)
            if (moved.depth > MAX_COORDINATE_EDITS) return null

            if (isIndependentOpeningEdit(replacement, from, until, newUntil)) {
                return withLocalBindings(text, replacement, setOf(from - 1), moved)
            }
            if (isExpressionEdit(replacement, from, until, newUntil)) {
                return GenericContext(this, externalGeneric, replacement, DirectiveLines(text), coordinates = moved)
            }
            return null
        }

        val affected = sortedSetOf<Int>()
        for (index in from..<until) {
            ProgressManager.checkCanceled()
            val textChanged = !tokens.sameText(index, replacement, index)
            if (!textChanged && tokens.type(index) === replacement.type(index)) continue
            if (textChanged &&
                (word(index) in SYNTAX_ANCHORS || replacement.word(index) in SYNTAX_ANCHORS ||
                    word(index - 1) in ANCHORED_NAMES)) {
                return null
            }
            affected.add(index - 1)
            affected.add(index)
            affected.add(index + 1)
            // In `Type<...> name`, the declaration after the closing angle looks back at `Type`.
            if (word(index + 1) == "<") {
                val closing = angleClosings.getOrElse(syntaxIndex(index + 1)) { -1 }
                if (closing >= 0) affected.add(sourceIndex(closing) + 1)
            }
        }
        return withLocalBindings(text, replacement, affected, coordinates)
    }

    private fun withLocalBindings(
        text: CharSequence,
        replacement: GenericTokens,
        affected: Set<Int>,
        moved: TokenCoordinates?,
    ): GenericContext? {
        var updated = declarations
        var names = declarationNames
        for (index in affected) {
            ProgressManager.checkCanceled()
            if (index !in tokens.indices) continue
            val position = syntaxIndex(index)
            if (position < 0) {
                if (replacement.type(index)?.isSlangIdentifierToken() == true) return null
                continue
            }
            val boundary = sourceIndex(boundaryBefore(position))
            val before = declarationKind(tokens, index, boundary)
            val after = declarationKind(replacement, index, boundary)
            val wasDeclaration = before != null
            val isDeclaration = after != null
            if (wasDeclaration != isDeclaration) {
                if (parameterNames[position]) return null
                if (names === declarationNames) names = declarationNames.clone() as BitSet
                names.set(position, isDeclaration)
            }
            val oldName = word(index)
            val newName = replacement.word(index)
            if (before == after && (before == null || oldName == newName)) continue

            val scope = enclosingScope(index)
            var bindings = updated[scope] ?: persistentHashMapOf()
            if (before != null) {
                val remaining = bindings.getValue(oldName).replace(position, null)
                bindings = if (remaining == null) bindings.removing(oldName) else bindings.putting(oldName, remaining)
            }
            if (after != null) {
                val sites = bindings[newName]?.replace(position, after) ?: Declarations(listOf(Binding(position, after)))
                bindings = bindings.putting(newName, sites)
            }
            updated = if (bindings.isEmpty()) updated.removing(scope) else updated.putting(scope, bindings)
        }
        return GenericContext(this, externalGeneric, replacement, DirectiveLines(text), names, updated, moved)
    }

    private fun isIndependentOpeningEdit(
        replacement: GenericTokens,
        from: Int,
        until: Int,
        newUntil: Int,
    ): Boolean {
        val position = syntaxIndex(from - 1)
        if (position < 0 || tokens.type(from - 1)?.isSlangIdentifierToken() != true || word(from - 2) in ANCHORED_NAMES ||
            word(until) !in PARAMETER_LIST_END) return false

        val tape = when (from) {
            until if newUntil == from + 1 -> replacement
            newUntil if until == from + 1 -> tokens
            else -> return false
        }
        return tape.word(from) == "<" && tape.type(from) === SlangLexer.OPERATOR &&
            rawClosers.nextSetBit(position + 1) < 0
    }

    private fun isExpressionEdit(
        replacement: GenericTokens,
        from: Int,
        until: Int,
        newUntil: Int,
    ): Boolean {
        // An expression fragment surrounded by non-name tokens cannot move a name into or out of a declaration.
        // Keep the anchors and translate only the token coordinates that moved.
        return isExpressionToken(tokens, from - 1) &&
            (word(until) in EXPRESSION_ENDS || isExpressionToken(tokens, until)) &&
            (from..<until).all { isExpressionToken(tokens, it) } &&
            (from..<newUntil).all { isExpressionToken(replacement, it) }
    }

    private fun isExpressionToken(tape: GenericTokens, index: Int): Boolean {
        ProgressManager.checkCanceled()
        val type = tape.type(index) ?: return false
        return type === SlangLexer.NUMBER || type === SlangLexer.STRING || tape.word(index) in EXPRESSION_SEPARATORS
    }

    private fun boundaryBefore(index: Int): Int {
        val found = statementBoundaries.binarySearch(index)
        val insertion = if (found >= 0) found else -found - 1
        return statementBoundaries[insertion - 1]
    }

    private constructor(
        parsed: GenericContext,
        lookup: (name: String, owner: String?) -> Boolean,
        tokens: GenericTokens = parsed.tokens,
        directives: DirectiveLines = parsed.directives,
        names: BitSet = parsed.declarationNames,
        declarations: PersistentMap<Int, PersistentMap<String, Declarations>> = parsed.declarations,
        coordinates: TokenCoordinates? = parsed.coordinates,
        angleRevision: Any = Any(),
    ) {
        this.tokens = tokens
        this.directives = directives
        this.coordinates = coordinates
        prefixAngleRevision = angleRevision
        angleOpenings = parsed.angleOpenings
        angleClosings = parsed.angleClosings
        rawClosers = parsed.rawClosers
        parents = parsed.parents
        typeScopes = parsed.typeScopes
        typeOwners = parsed.typeOwners
        genericTypes = parsed.genericTypes
        parameterNames = parsed.parameterNames
        genericModifiers = parsed.genericModifiers
        declarationNames = names
        this.declarations = declarations
        imports = parsed.imports
        statementBoundaries = parsed.statementBoundaries
        statementsWithAngles = parsed.statementsWithAngles
        externalGeneric = lookup
    }

    fun tokenAt(offset: Int): Int = tokens.tokenAt(offset)

    fun tokenStart(index: Int): Int = tokens.start(index)

    fun isOpening(index: Int): Boolean {
        if (index < 1 || word(index) != "<" || tokens.type(index) !== SlangLexer.OPERATOR ||
            directives.contains(tokens.start(index))) {
            return false
        }
        val name = word(index - 1)
        if (GENERIC_INTRODUCERS.contains(name) || name == "reinterpret") {
            return true
        }
        if (tokens.type(index - 1)?.isSlangIdentifierToken() != true) {
            return false
        }
        val namePosition = syntaxIndex(index - 1)
        if (namePosition >= 0 && declarationNames[namePosition] && word(index - 2) !in VALUE_DECLARATIONS) {
            return true
        }

        val qualified = word(index - 2) == "." || word(index - 2) == ":"
        val owner = if (qualified) {
            memberOwner(index - 1)?.takeIf(String::isNotEmpty) ?: return false
        } else {
            null
        }
        // The closest declaration shadows outer ones and built-ins. Sibling blocks are not searched.
        val declared = if (owner != null) {
            typeScopes[owner]?.let { declarations[it]?.get(name)?.isGeneric(namePosition) }
        } else {
            val scopeIndex = if (syntaxIndex(index) >= 0) index else index - 1
            enclosingScopes(scopeIndex).firstNotNullOfOrNull { declarations[it]?.get(name)?.isGeneric(namePosition) }
        }
        return declared ?: ((!qualified && name in BUILTIN_GENERICS) || externalGeneric(name, owner))
    }

    private fun memberOwner(nameIndex: Int): String? {
        val receiver = when (word(nameIndex - 1)) {
            ":" if word(nameIndex - 2) == ":" -> nameIndex - 3
            "." -> nameIndex - 2
            else -> return null
        }
        if (receiver < 0) {
            return null
        }
        val name = tokens.text(receiver)
        if (name == "this") {
            val owners = typeOwners.value
            for (scope in enclosingScopes(nameIndex)) {
                owners[scope]?.let { return it }
            }
            return ""
        }
        if (typeScopes.containsKey(name)) {
            return name
        }
        // Resolve a directly declared receiver, including generic receiver types.
        val declaration = enclosingScopes(nameIndex).mapNotNull { scope ->
            declarations[scope]?.get(name)?.before(syntaxIndex(receiver))
        }.maxOrNull() ?: return name
        val position = sourceIndex(declaration)
        val beforeName = position - 1
        val type = if (word(beforeName) == ">") angleOpening(beforeName) - 1 else beforeName
        if (word(type) == "let" || word(type) == "var") {
            return if (word(position + 1) == ":") tokens.text(position + 2) else ""
        }
        return tokens.text(type)
    }

    fun genericDeclarations(): Set<String> {
        val owners = HashMap<Int, String>()
        typeScopes.forEach { (name, scope) -> owners[scope] = name }
        val result = HashSet<String>()
        for ((scope, names) in declarations) {
            if (scope == -1 || scope in owners) {
                for ((name, candidates) in names) {
                    if (candidates.hasGeneric) {
                        result.add(genericSymbolKey(owners[scope], name))
                    }
                }
            }
        }
        return result
    }

    fun imports(): Set<String> {
        return imports
    }

    fun moduleName(): String? {
        var i = 0
        while (i + 1 < tokens.size) {
            if (word(i) == "module") {
                return tokens.text(i + 1)
            }
            i++
        }
        return null
    }

    private fun declarationKind(tape: GenericTokens, index: Int, boundary: Int): DeclarationKind? {
        if (index < 1 || tape.type(index)?.isSlangIdentifierToken() != true ||
            !recognizesDeclarationName(tape, index, boundary)) return null
        val next = word(index + 1, tape)
        return when {
            next == "<" || genericModifiers[syntaxIndex(index)] -> DeclarationKind.GENERIC
            word(index - 1, tape) in NAMED_DECLARATIONS || next == "(" -> DeclarationKind.ORDINARY
            else -> DeclarationKind.VALUE
        }
    }

    private fun recognizesDeclarationName(tape: GenericTokens, index: Int, boundary: Int): Boolean {
        val previous = word(index - 1, tape)
        if (NAMED_DECLARATIONS.contains(previous) || previous == "let" || previous == "var") {
            return true
        }
        val type = tape.type(index - 1)
        if (type === SlangLexer.BUILTIN_TYPE || previous == "void") {
            return true
        }
        if (type?.isSlangIdentifierToken() == true) {
            // Exclude language keywords not classified by older lexer keyword tables.
            return previous !in NON_TYPE_PREFIXES
        }
        val angle = angleOpening(index - 1)
        if (angle <= 0 || angle <= boundary) {
            return false
        }
        val name = word(angle - 1, tape)
        if (name in BUILTIN_GENERICS || name in genericTypes) return true
        return name.isEmpty() && genericTypes.isNotEmpty() && tape.text(angle - 1) in genericTypes
    }

    private fun enclosingScopes(index: Int): Sequence<Int> =
        generateSequence(enclosingScope(index)) { scope ->
            if (scope == -1) null else parents[scope]
        }

    private fun enclosingScope(index: Int): Int = parents.getOrElse(syntaxIndex(index)) { -1 }

    private fun angleOpening(index: Int): Int = sourceIndex(angleOpenings.getOrElse(syntaxIndex(index)) { -1 })

    private fun syntaxIndex(index: Int): Int = coordinates?.toSyntax(index) ?: index

    private fun sourceIndex(index: Int): Int = coordinates?.toSource(index) ?: index

    private inner class BracketPairs(val start: Int, val matches: IntArray, private val continuation: Continuation?) {
        private val unmatched = matches.indexOf(UNMATCHED_OPENING).let { if (it >= 0) start + it else Int.MAX_VALUE }
        private val recovered by lazy(LazyThreadSafetyMode.PUBLICATION) { continuation?.let(::resumePairing) }

        operator fun get(index: Int): Int = matches[index - start]

        fun recoveredClose(index: Int): Int = recovered?.matches?.get(index) ?: UNMATCHED_OPENING

        fun hasUnmatchedBefore(index: Int): Boolean {
            if (unmatched < index) {
                return true
            }
            val first = continuation?.openings?.firstOrNull() ?: return false
            return first.index < index && checkNotNull(recovered).firstUnmatched < index
        }
    }

    private data class OpenAngle(val index: Int, val parentheses: Int, val brackets: Int) {
        fun atDepth(parentheses: Int, brackets: Int): Boolean =
            this.parentheses == parentheses && this.brackets == brackets
    }

    private class AnglePairing(
        var parentheses: Int = 0,
        var brackets: Int = 0,
        val openings: ArrayDeque<OpenAngle> = ArrayDeque(),
    )

    private class Continuation(
        val boundary: Int,
        val parentheses: Int,
        val brackets: Int,
        val openings: List<OpenAngle>,
    )

    private class Recovery(val matches: Map<Int, Int>, val firstUnmatched: Int)

    private fun pairsAt(index: Int): BracketPairs? {
        val position = syntaxIndex(index).takeIf { it >= 0 } ?: syntaxIndex(index - 1)
        val nextBoundary = -statementBoundaries.binarySearch(position) - 1
        // Incremental contexts may have inserted an opening after building these syntax anchors.
        if (coordinates == null && !statementsWithAngles[nextBoundary]) return null

        val cache = bracketPairs
        synchronized(cache) {
            cache[nextBoundary]?.let { return it }
            if (emptyPairings[nextBoundary]) return null
        }
        val start = sourceIndex(statementBoundaries[nextBoundary - 1]) + 1
        // Opening recognition can query the project index, so do it outside the cache lock.
        val pairs = pairBrackets(start, sourceIndex(statementBoundaries[nextBoundary]))
        return synchronized(cache) {
            if (emptyPairings[nextBoundary]) return@synchronized null
            cache[nextBoundary] ?: pairs.also {
                if (it == null) emptyPairings.set(nextBoundary) else cache[nextBoundary] = it
            }
        }
    }

    private fun pairBrackets(start: Int, end: Int): BracketPairs? {
        var matches: IntArray? = null
        val pairing = AnglePairing()
        for (index in start until end) {
            pairToken(index, pairing, opened = { opening ->
                val offsets = matches ?: IntArray(end - start) { NOT_PAIRED }
                matches = offsets
                offsets[opening - start] = UNMATCHED_OPENING
            }) { opening, closing ->
                if (closing >= 0) {
                    val offsets = checkNotNull(matches)
                    offsets[opening - start] = closing
                    offsets[closing - start] = opening
                }
            }
        }
        val offsets = matches ?: return null
        val continuation = if (end < tokens.size && pairing.openings.isNotEmpty()) {
            // A statement boundary inside a parenthesized argument does not end its outer generic.
            val openings = pairing.openings.filterNot { it.atDepth(pairing.parentheses, pairing.brackets) }
            if (openings.isEmpty()) {
                null
            } else {
                for (opening in openings) {
                    offsets[opening.index - start] = CONTINUES_PAST_BOUNDARY
                }
                Continuation(end, pairing.parentheses, pairing.brackets, openings)
            }
        } else {
            null
        }
        return BracketPairs(start, offsets, continuation)
    }

    private fun resumePairing(continuation: Continuation): Recovery {
        val pairing = AnglePairing(continuation.parentheses, continuation.brackets, ArrayDeque(continuation.openings))
        val matches = mutableMapOf<Int, Int>()
        var remaining = continuation.openings.size
        var firstUnmatched = Int.MAX_VALUE
        for (index in continuation.boundary + 1..<tokens.size) {
            pairToken(index, pairing, recovering = true, opened = {}) { opening, closing ->
                if (opening < continuation.boundary) {
                    remaining--
                    if (closing >= 0) {
                        matches[opening] = closing
                    } else {
                        firstUnmatched = minOf(firstUnmatched, opening)
                    }
                }
            }
            if (remaining == 0) {
                break
            }
        }
        if (remaining > 0) {
            firstUnmatched = minOf(firstUnmatched, pairing.openings.first().index)
        }
        return Recovery(matches, firstUnmatched)
    }

    private inline fun pairToken(
        index: Int,
        pairing: AnglePairing,
        recovering: Boolean = false,
        opened: (Int) -> Unit,
        finished: (opening: Int, closing: Int) -> Unit,
    ) {
        ProgressManager.checkCanceled()
        val openings = pairing.openings
        when (word(index)) {
            "(" -> pairing.parentheses++
            ")" -> pairing.parentheses--
            "[" -> pairing.brackets++
            "]" -> pairing.brackets--
            "<" -> {
                // Recovery only counts nested angles at a depth where an original opening is still waiting.
                val active = !recovering || openings.lastOrNull()?.atDepth(pairing.parentheses, pairing.brackets) == true
                if (active && isOpening(index)) {
                    openings.addLast(OpenAngle(index, pairing.parentheses, pairing.brackets))
                    opened(index)
                }
            }
            ">" -> if (openings.lastOrNull()?.atDepth(pairing.parentheses, pairing.brackets) == true) {
                finished(openings.removeLast().index, index)
            }
            ";", "{", "}" -> while (openings.lastOrNull()?.atDepth(pairing.parentheses, pairing.brackets) == true) {
                finished(openings.removeLast().index, UNMATCHED_OPENING)
            }
        }
        // A closer in an enclosing expression cannot complete an angle inside that expression.
        while (openings.lastOrNull()?.let { it.parentheses > pairing.parentheses || it.brackets > pairing.brackets } == true) {
            finished(openings.removeLast().index, UNMATCHED_OPENING)
        }
    }

    fun closingIndex(opening: Int): Int {
        if (word(opening) != "<") {
            return scanClosing(opening)
        }
        val pairs = pairsAt(opening) ?: return scanClosing(opening)
        return if (pairs[opening] == NOT_PAIRED) scanClosing(opening) else closingIndex(opening, pairs).coerceAtLeast(-1)
    }

    private fun closingIndex(opening: Int, pairs: BracketPairs): Int {
        val match = pairs[opening]
        return if (match == CONTINUES_PAST_BOUNDARY) {
            // This lookup can look through a statement inside a nested argument, unlike isClosing.
            pairs.recoveredClose(opening)
        } else {
            match
        }
    }

    private fun scanClosing(opening: Int): Int {
        var depth = 1
        var parentheses = 0
        var brackets = 0
        for (i in opening + 1..<tokens.size) {
            ProgressManager.checkCanceled()
            val word = word(i)
            if (word == "(") {
                parentheses++
            } else if (word == ")") {
                if (--parentheses < 0) {
                    return -1
                }
            } else if (word == "[") {
                brackets++
            } else if (word == "]") {
                if (--brackets < 0) {
                    return -1
                }
            } else if (parentheses == 0 && brackets == 0) {
                when (word) {
                    "<" if isOpening(i) -> {
                        depth++
                    }
                    ">" if --depth == 0 -> {
                        return i
                    }
                    ";",
                    "{",
                    "}" -> {
                        return -1
                    }
                }
            }
        }
        return -1
    }

    fun isClosing(index: Int): Boolean {
        if (index < 0 || word(index) != ">") {
            return false
        }
        val pairs = pairsAt(index) ?: return false
        return pairs[index] >= 0
    }

    fun needsClosing(opening: Int): Boolean {
        if (word(opening) != "<") {
            return true
        }
        val pairs = pairsAt(opening) ?: return true
        // A closer belonging to an outer generic must not be stolen by a newly typed inner one.
        return closingIndex(opening, pairs) < 0 || pairs.hasUnmatchedBefore(opening)
    }

    private fun word(index: Int, tape: GenericTokens = tokens): String {
        return tape.word(index)
    }

    companion object {
        private const val NOT_PAIRED = -1
        private const val UNMATCHED_OPENING = -2
        private const val CONTINUES_PAST_BOUNDARY = -3
        private val PARAMETER_LIST_END = setOf("{", "}", ";")
        private val GENERIC_INTRODUCERS = mutableSetOf<String?>("__generic", "extension", "__init", "__subscript")
        private val NAMED_DECLARATIONS =
            mutableSetOf<String?>("struct", "interface", "class", "enum", "typealias", "func")
        private val BUILTIN_GENERICS =
            mutableSetOf<String?>(
                "vector",
                "matrix",
                "Ptr",
                "Optional",
                "Tuple",
                "IFunc",
                "bit_cast",
                "DifferentialPair",
                "DifferentialPtrPair",
                "CoopVec",
                "Buffer",
                "RWBuffer",
                "RasterizerOrderedBuffer",
                "StructuredBuffer",
                "RWStructuredBuffer",
                "RasterizerOrderedStructuredBuffer",
                "AppendStructuredBuffer",
                "ConsumeStructuredBuffer",
                "ConstantBuffer",
                "ParameterBlock",
                "Texture1D",
                "Texture1DArray",
                "Texture2D",
                "Texture2DArray",
                "Texture2DMS",
                "Texture2DMSArray",
                "Texture3D",
                "TextureCube",
                "TextureCubeArray",
                "RWTexture1D",
                "RWTexture1DArray",
                "RWTexture2D",
                "RWTexture2DArray",
                "RWTexture3D",
                "RasterizerOrderedTexture1D",
                "RasterizerOrderedTexture1DArray",
                "RasterizerOrderedTexture2D",
                "RasterizerOrderedTexture2DArray",
                "RasterizerOrderedTexture3D",
                "InputPatch",
                "OutputPatch",
                "PointStream",
                "LineStream",
                "TriangleStream")
    }
}

/** Replaced expression tokens have no syntax entries. Unchanged anchors retain their original indices. */
private class TokenCoordinates(
    private val previous: TokenCoordinates?,
    private val from: Int,
    private val until: Int,
    private val newUntil: Int,
) {
    val depth: Int = (previous?.depth ?: 0) + 1

    fun toSyntax(index: Int): Int {
        val old = translate(index, newUntil, until)
        return previous?.toSyntax(old) ?: old
    }

    fun toSource(index: Int): Int = translate(previous?.toSource(index) ?: index, until, newUntil)

    private fun translate(index: Int, end: Int, movedEnd: Int): Int = when {
        index < from -> index
        index < end -> -1
        else -> index + movedEnd - end
    }
}

/** Classify physical lines only when an angle is queried, reusing the last checked prefix. */
private class DirectiveLines(private val text: CharSequence) {
    private data class Line(val start: Int, val through: Int, val directive: Boolean)

    @Volatile private var last: Line? = null

    fun contains(offset: Int): Boolean {
        val line = last
        if (line != null && offset in line.start..line.through) return line.directive
        val previous = line?.takeIf { it.through < offset }
        val limit = previous?.through ?: 0
        var start = offset
        while (start > limit && text[start - 1] != '\n') {
            if (start and 1023 == 0) ProgressManager.checkCanceled()
            start--
        }
        if (previous != null && start == limit) {
            last = previous.copy(through = offset)
            return previous.directive
        }

        var first = start
        while (first < offset && (text[first] == ' ' || text[first] == '\t')) {
            if (first and 1023 == 0) ProgressManager.checkCanceled()
            first++
        }
        val directive = text[first] == '#'
        last = Line(start, offset, directive)
        return directive
    }
}

private val TYPE_SCOPE_DECLARATIONS = setOf("struct", "class", "interface", "namespace")
private val ANCHORED_NAMES = TYPE_SCOPE_DECLARATIONS + setOf("typealias", "import")
private val SYNTAX_ANCHORS = ANCHORED_NAMES + setOf("{", "}", ";", "(", ")", "<", ">", "__generic")
private val EXPRESSION_SEPARATORS = setOf("=", ",", "+", "-", "*", "/", "%", "&", "|", "^", "!", "~", "?", ":")
private val EXPRESSION_ENDS = setOf(";", ")", "]", "}")
private const val MAX_COORDINATE_EDITS = 16
private val VALUE_DECLARATIONS = setOf("let", "var", "each", "typename")
private val NON_TYPE_PREFIXES =
    setOf("return", "throw", "case", "import", "module", "where", "new", "else", "yield", "discard", "break", "continue")
