package slanglsp.language.generics

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.text.Strings
import com.intellij.psi.tree.IElementType
import slanglsp.language.CodeToken
import slanglsp.language.SlangLexer
import slanglsp.language.forEachCodeToken

/** Immutable token chunks. Translating a suffix moves its subtrees without walking their tokens. */
internal class GenericTokens private constructor(private val root: Span?, private val source: CharSequence? = null) {
    constructor(tokens: List<CodeToken>) : this(pack(tokens))

    val size: Int = root?.size ?: 0
    val indices: IntRange get() = IntRange(0, size - 1)
    @Volatile private var recent: Chunk? = null

    fun type(index: Int): IElementType? {
        if (index !in indices) return null
        val chunk = chunkAt(index)
        return IElementType.find(chunk.leaf.types[index - chunk.index])
    }

    /** Spelling for syntax matching. Oversized literals and directives cannot be syntax words. */
    fun word(index: Int): String {
        if (index !in indices) return ""
        val chunk = chunkAt(index)
        return chunk.leaf.lexemes[index - chunk.index].orEmpty()
    }

    /** Exact spelling, including when a recovered declaration treats a literal as a name. */
    fun text(index: Int): String {
        if (index !in indices) return ""
        val chunk = chunkAt(index)
        val local = index - chunk.index
        chunk.leaf.lexemes[local]?.let { return it }
        val start = chunk.leaf.starts[local] + chunk.shift
        return checkNotNull(source).subSequence(start, start + chunk.leaf.length(local)).toString()
    }

    fun start(index: Int): Int {
        val chunk = chunkAt(index)
        return chunk.leaf.starts[index - chunk.index] + chunk.shift
    }

    fun end(index: Int): Int {
        val chunk = chunkAt(index)
        val local = index - chunk.index
        return chunk.leaf.starts[local] + chunk.leaf.length(local) + chunk.shift
    }

    fun sameSyntax(index: Int, other: GenericTokens, otherIndex: Int): Boolean =
        type(index) === other.type(otherIndex) && sameText(index, other, otherIndex)

    fun sameText(index: Int, other: GenericTokens, otherIndex: Int): Boolean {
        val left = chunkAt(index)
        val right = other.chunkAt(otherIndex)
        val local = index - left.index
        val otherLocal = otherIndex - right.index
        val old = left.leaf.lexemes[local]
        val new = right.leaf.lexemes[otherLocal]
        if (old != null && new != null) return old == new

        val length = left.leaf.length(local)
        if (length != right.leaf.length(otherLocal)) return false
        val oldText = old ?: checkNotNull(source)
        val newText = new ?: checkNotNull(other.source)
        val oldStart = if (old == null) left.leaf.starts[local] + left.shift else 0
        val newStart = if (new == null) right.leaf.starts[otherLocal] + right.shift else 0
        repeat(length) { i ->
            if (i and 1023 == 0) ProgressManager.checkCanceled()
            if (oldText[oldStart + i] != newText[newStart + i]) return false
        }
        return true
    }

    fun lowerBound(offset: Int): Int {
        if (root == null) return 0

        val chunk = chunkAtOffset(offset)
        val found = chunk.findStart(offset)
        return chunk.index + if (found >= 0) found else -found - 1
    }

    fun tokenAt(offset: Int): Int {
        if (root == null) return -1

        val chunk = chunkAtOffset(offset)
        val found = chunk.findStart(offset)
        if (found >= 0) return chunk.index + found

        val before = -found - 2
        return if (before >= 0 && offset < chunk.leaf.starts[before] + chunk.leaf.length(before) + chunk.shift) {
            chunk.index + before
        } else {
            -1
        }
    }

    /** [changed] covers the relexed region of the new source. [sameSyntax] allows sharing its old lexemes and types. */
    fun replace(from: Int, until: Int, changed: GenericTokens, shift: Int, sameSyntax: Boolean = false): GenericTokens {
        val inserted = changed.root?.node
        if (root != null && (inserted == null || inserted is Leaf)) {
            val chunk = chunkAt(minOf(from, size - 1))
            val count = chunk.leaf.size - (until - from) + changed.size
            if (until <= chunk.index + chunk.leaf.size && count in 1..CHUNK_SIZE) {
                // Edits inside a chunk can keep it packed, rather than leaving new tiny leaves at each edit site.
                val leaf = chunk.leaf.replace(
                    from - chunk.index, until - chunk.index, inserted, chunk.shift, shift, sameSyntax,
                )
                return GenericTokens(replaceLeaf(root, chunk.index, leaf, shift), changed.source)
            }
        }
        val left = keep(root, from, prefix = true)
        val right = keep(root, until, prefix = false)
        return GenericTokens(join(join(left, changed.root), right?.translated(shift)), changed.source)
    }

    private fun chunkAt(index: Int): Chunk {
        val cached = recent
        if (cached != null && index in cached.index..<(cached.index + cached.leaf.size)) return cached
        return findChunk { branch, first, _ -> index - first < branch.left.size }
    }

    private fun chunkAtOffset(offset: Int): Chunk {
        val cached = recent
        if (cached != null && offset >= cached.start && offset < cached.end) return cached

        // The right subtree's first token separates both hits and gaps between chunks.
        return findChunk { branch, _, shift -> offset < branch.right.start + shift }
    }

    private inline fun findChunk(descendLeft: (Branch, Int, Int) -> Boolean): Chunk {
        var span = checkNotNull(root)
        var shift = span.shift
        var first = 0
        while (true) {
            when (val node = span.node) {
                is Leaf -> {
                    recent?.takeIf { it.index == first }?.let { return it }
                    return Chunk(node, first, shift).also { recent = it }
                }
                is Branch -> {
                    if (descendLeft(node, first, shift)) {
                        span = node.left
                    } else {
                        first += node.left.size
                        span = node.right
                    }
                    shift += span.shift
                }
            }
        }
    }

    private class Chunk(val leaf: Leaf, val index: Int, val shift: Int) {
        val start = leaf.start + shift
        private val lastStart = leaf.starts.last() + shift
        val end = lastStart + leaf.length(leaf.starts.lastIndex)

        fun findStart(offset: Int): Int {
            if (offset < start) return -1
            if (offset > lastStart) return -leaf.size - 1
            return leaf.starts.binarySearch(offset - shift)
        }
    }

    private sealed interface Node {
        val size: Int
        val start: Int
    }

    private class Leaf(
        val starts: IntArray,
        val types: ShortArray,
        val lexemes: Array<String?>,
        private val lengths: IntArray?,
    ) : Node {
        override val size: Int get() = starts.size
        override val start: Int get() = starts[0]

        fun length(index: Int): Int = lexemes[index]?.length ?: checkNotNull(lengths)[index]

        fun slice(from: Int, until: Int): Leaf = Leaf(
            starts.copyOfRange(from, until),
            types.copyOfRange(from, until),
            lexemes.copyOfRange(from, until),
            lengths?.copyOfRange(from, until),
        )

        fun replace(from: Int, until: Int, inserted: Leaf?, oldShift: Int, shift: Int, sameSyntax: Boolean): Leaf {
            val insertedSize = inserted?.size ?: 0
            val count = size - (until - from) + insertedSize
            val newLengths = when {
                sameSyntax -> lengths
                lengths != null || inserted?.lengths != null -> IntArray(count)
                else -> null
            }
            val result = Leaf(
                IntArray(count),
                if (sameSyntax) types else ShortArray(count),
                if (sameSyntax) lexemes else arrayOfNulls(count),
                newLengths,
            )
            copyInto(result, 0, from, 0, oldShift, !sameSyntax)
            inserted?.copyInto(result, 0, insertedSize, from, 0, !sameSyntax)
            copyInto(result, until, size, from + insertedSize, oldShift + shift, !sameSyntax)
            return result
        }

        private fun copyInto(target: Leaf, from: Int, until: Int, at: Int, shift: Int, copySyntax: Boolean) {
            starts.copyInto(target.starts, at, from, until)
            if (shift != 0) {
                for (i in at..<at + until - from) {
                    target.starts[i] += shift
                }
            }
            if (copySyntax) {
                types.copyInto(target.types, at, from, until)
                lexemes.copyInto(target.lexemes, at, from, until)
                lengths?.copyInto(checkNotNull(target.lengths), at, from, until)
            }
        }
    }

    private class Branch(val left: Span, val right: Span) : Node {
        override val size = left.size + right.size
        val height = 1 + maxOf(left.height, right.height)
        override val start = left.start
    }

    private class Span(val node: Node, val shift: Int = 0) {
        val size: Int get() = node.size
        val height: Int get() = (node as? Branch)?.height ?: 1
        val start: Int get() = node.start + shift

        fun translated(by: Int): Span = if (by == 0) this else Span(node, shift + by)

        fun children(): Pair<Span, Span> {
            val branch = node as Branch
            return branch.left.translated(shift) to branch.right.translated(shift)
        }
    }

    private class Builder(initialCapacity: Int) {
        private val chunks = ArrayList<Span>()
        private var starts = IntArray(initialCapacity)
        private var types = ShortArray(initialCapacity)
        private var lexemes = arrayOfNulls<String>(initialCapacity)
        private var lengths: IntArray? = null
        private var used = 0

        fun add(type: IElementType, start: Int, length: Int, lexeme: String?) {
            if (used == starts.size) makeRoom()
            starts[used] = start
            types[used] = type.index
            lexemes[used] = lexeme
            if (lexeme == null) {
                val wideLengths = lengths ?: IntArray(starts.size).also { lengths = it }
                wideLengths[used] = length
            }
            used++
        }

        private fun makeRoom() {
            if (used < CHUNK_SIZE) {
                val capacity = minOf(used * 2, CHUNK_SIZE)
                starts = starts.copyOf(capacity)
                types = types.copyOf(capacity)
                lexemes = lexemes.copyOf(capacity)
                lengths = lengths?.copyOf(capacity)
            } else {
                chunks.add(Span(Leaf(starts, types, lexemes, lengths)))
                starts = IntArray(CHUNK_SIZE)
                types = ShortArray(CHUNK_SIZE)
                lexemes = arrayOfNulls(CHUNK_SIZE)
                lengths = null
                used = 0
            }
        }

        fun build(): Span? {
            if (used > 0) {
                val tail = Leaf(starts, types, lexemes, lengths)
                chunks.add(Span(if (used == starts.size) tail else tail.slice(0, used)))
            }
            return if (chunks.isEmpty()) null else tree(chunks, 0, chunks.size)
        }
    }

    /** Bounded scratch space for one lexer run. Only strings actually used in leaves survive. */
    private class Lexemes(private val source: CharSequence, private val capacity: Int) {
        private var recent: Array<String?>? = null

        fun at(start: Int, end: Int): String {
            val length = end - start
            if (length == 1) {
                asciiLexemes.getOrNull(source[start].code)?.let { return it }
            }
            if (length > MAX_SHARED_LENGTH) return source.subSequence(start, end).toString()

            val cache = recent ?: arrayOfNulls<String>(capacity).also { recent = it }
            val hash = Strings.stringHashCode(source, start, end)
            val slot = (hash xor (hash ushr 16)) and (cache.size - 1)
            val candidate = cache[slot]
            if (candidate != null && candidate.length == length && Strings.startsWith(source, start, candidate)) {
                return candidate
            }
            return source.subSequence(start, end).toString().also { cache[slot] = it }
        }
    }

    fun interface StopBefore {
        fun matches(offset: Int, type: IElementType): Boolean
    }

    companion object {
        private const val CHUNK_SIZE = 128
        private const val INITIAL_EDIT_CHUNK_SIZE = 16
        private const val FULL_LEXEME_CACHE_SIZE = 256
        private const val EDIT_LEXEME_CACHE_SIZE = 32
        private const val MAX_SHARED_LENGTH = 64

        fun lex(
            source: CharSequence,
            start: Int = 0,
            comment: ((IElementType, Int, Int) -> Unit)? = null,
            stopBefore: StopBefore? = null,
        ): GenericTokens {
            val builder = Builder(if (stopBefore == null) CHUNK_SIZE else INITIAL_EDIT_CHUNK_SIZE)
            val lexemes = Lexemes(source, if (stopBefore == null) FULL_LEXEME_CACHE_SIZE else EDIT_LEXEME_CACHE_SIZE)
            forEachCodeToken(source, start, includeComments = comment != null) { type, begin, end ->
                if (type === SlangLexer.COMMENT || type === SlangLexer.BLOCK_COMMENT) {
                    comment?.invoke(type, begin, end)
                    return@forEachCodeToken
                }
                if (stopBefore?.matches(begin, type) == true) return GenericTokens(builder.build(), source)
                val length = end - begin
                // Large opaque lexemes stay in the current source, not in a leaf that could retain an old snapshot.
                val spelling = if (length > MAX_SHARED_LENGTH &&
                    (type === SlangLexer.STRING || type === SlangLexer.NUMBER || type === SlangLexer.DIRECTIVE)) {
                    null
                } else {
                    lexemes.at(begin, end)
                }
                builder.add(type, begin, length, spelling)
            }
            return GenericTokens(builder.build(), source)
        }

        private fun pack(tokens: List<CodeToken>): Span? {
            if (tokens.isEmpty()) return null
            val builder = Builder(minOf(tokens.size, CHUNK_SIZE))
            for ((text, start, type) in tokens) {
                ProgressManager.checkCanceled()
                builder.add(type, start, text.length, text)
            }
            return builder.build()
        }

        private fun tree(chunks: List<Span>, from: Int, until: Int): Span {
            if (until - from == 1) return chunks[from]
            val middle = (from + until) ushr 1
            return branch(tree(chunks, from, middle), tree(chunks, middle, until))
        }

        private fun branch(left: Span, right: Span): Span = Span(Branch(left, right))

        private fun replaceLeaf(span: Span, index: Int, leaf: Leaf, shift: Int): Span {
            val node = span.node as? Branch ?: return Span(leaf)
            val left = node.left.translated(span.shift)
            val right = node.right.translated(span.shift)
            return if (index < left.size) {
                branch(replaceLeaf(left, index, leaf, shift), right.translated(shift))
            } else {
                branch(left, replaceLeaf(right, index - left.size, leaf, shift))
            }
        }

        private fun keep(span: Span?, index: Int, prefix: Boolean): Span? {
            if (span == null) return null
            if (index == 0) return if (prefix) null else span
            if (index == span.size) return if (prefix) span else null
            val node = span.node
            if (node is Leaf) {
                val kept = if (prefix) node.slice(0, index) else node.slice(index, node.size)
                return Span(kept, span.shift)
            }
            val branch = node as Branch
            if (index < branch.left.size) {
                val kept = keep(branch.left.translated(span.shift), index, prefix)
                return if (prefix) kept else join(kept, branch.right.translated(span.shift))
            }
            val kept = keep(branch.right.translated(span.shift), index - branch.left.size, prefix)
            return if (prefix) join(branch.left.translated(span.shift), kept) else kept
        }

        private fun join(left: Span?, right: Span?): Span? {
            if (left == null) return right
            if (right == null) return left
            if (left.height > right.height + 1) {
                val (outer, inner) = left.children()
                return balance(outer, checkNotNull(join(inner, right)))
            }
            if (right.height > left.height + 1) {
                val (inner, outer) = right.children()
                return balance(checkNotNull(join(left, inner)), outer)
            }
            return branch(left, right)
        }

        private fun balance(left: Span, right: Span): Span {
            if (left.height > right.height + 1) {
                val (outer, inner) = left.children()
                if (outer.height >= inner.height) return branch(outer, branch(inner, right))
                val (low, high) = inner.children()
                return branch(branch(outer, low), branch(high, right))
            }
            if (right.height > left.height + 1) {
                val (inner, outer) = right.children()
                if (outer.height >= inner.height) return branch(branch(left, inner), outer)
                val (low, high) = inner.children()
                return branch(branch(left, low), branch(high, outer))
            }
            return branch(left, right)
        }
    }
}

private val asciiLexemes = Array(128) { it.toChar().toString() }
