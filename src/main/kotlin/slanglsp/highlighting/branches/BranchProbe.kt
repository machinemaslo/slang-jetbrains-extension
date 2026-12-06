package slanglsp.highlighting.branches

import com.intellij.openapi.util.TextRange
import java.nio.file.Path
import java.util.UUID
import slanglsp.language.Directive

/** A single -E input and a map from its private branch markers to original editor ranges. */
internal class BranchProbe private constructor(
    val source: String,
    private val marker: String,
    private val armCount: Int,
    private val bodies: List<Body>,
) {
    fun output(): Output = Output()

    inner class Output {
        private val begin = "${marker}_BEGIN"
        private val overlap = begin.length - 1
        private var previousEnd = ""
        private var trailer: Trailer? = null

        fun accept(chunk: String) {
            val last = chunk.lastIndexOf(begin)
            val trailerStart = if (last >= 0) {
                last + begin.length
            } else {
                // A process event can split the marker at any character.
                val boundary = (previousEnd + chunk.take(overlap)).lastIndexOf(begin)
                if (boundary < 0) -1 else boundary + begin.length - previousEnd.length
            }
            if (trailerStart >= 0) {
                trailer = Trailer()
            }
            trailer?.accept(chunk, maxOf(0, trailerStart))
            previousEnd = if (chunk.length >= overlap) chunk.takeLast(overlap) else (previousEnd + chunk).takeLast(overlap)
        }

        fun inactiveRanges(): List<TextRange>? {
            val active = trailer?.finish() ?: return null
            return bodies.mapNotNull { if (active[it.arm]) null else it.range }
        }
    }

    private inner class Trailer {
        private val activePrefix = "${marker}_ACTIVE_"
        private val end = "${marker}_END"
        private val maxTokenLength = activePrefix.length + armCount.toString().length
        private val active = BooleanArray(armCount)
        private val token = StringBuilder(maxTokenLength)
        private var started = false
        private var ended = false
        private var invalid = false

        fun accept(chunk: String, start: Int) {
            for (index in start until chunk.length) {
                if (invalid) return

                val char = chunk[index]
                when {
                    // The original trailer parser trimmed all whitespace at the ends, but
                    // only ASCII whitespace separated tokens inside the trailer.
                    ended -> invalid = !char.isWhitespace()
                    char in " \t\n\r\u000b\u000c" -> finishToken()
                    char.isWhitespace() -> {
                        if (end.contentEquals(token)) finishToken()
                        else if (started) invalid = true
                    }
                    token.length == maxTokenLength -> invalid = true
                    else -> {
                        started = true
                        token.append(char)
                    }
                }
            }
        }

        fun finish(): BooleanArray? {
            if (!invalid) finishToken()
            return active.takeIf { ended && !invalid }
        }

        private fun finishToken() {
            if (token.isEmpty()) return
            val value = token.toString()
            token.setLength(0)
            if (value == end) {
                ended = true
                return
            }
            val id = value.removePrefix(activePrefix).toIntOrNull()
            if (id == null || id !in active.indices || active[id] || value != "$activePrefix$id") {
                invalid = true
            } else {
                active[id] = true
            }
        }
    }

    private data class Body(val arm: Int, val range: TextRange)
    private data class Group(var arm: Int, var rewrittenElifs: Int = 0, var seenElse: Boolean = false)

    companion object {
        private val CONDITIONAL = setOf("if", "ifdef", "ifndef", "elif", "else", "endif")

        fun create(text: CharSequence, path: Path, directives: List<Directive>): BranchProbe? {
            if (directives.none { it.name in CONDITIONAL } || directives.any { it.name == "line" }) return null
            val filename = path.toString().replace('\\', '/')
            if (filename.any { it == '"' || it == '\n' || it == '\r' }) return null
            val marker = "SLANG_IDE_${UUID.randomUUID().toString().replace("-", "")}"
            val probe = StringBuilder("#line 1 \"$filename\"\n")
            val bodies = mutableListOf<Body>()
            val groups = ArrayDeque<Group>()
            var armCount = 0
            var previous = 0
            for ((name, start, _, keyword, operand, end, keywordLine, nextLine) in directives) {
                if (name !in CONDITIONAL) continue
                probe.append(text, previous, start)
                val group = groups.lastOrNull()
                if (group != null && previous < start) {
                    bodies.add(Body(group.arm, TextRange(previous, start)))
                }
                if (name == "elif") {
                    // A #line inside a skipped arm has no effect. Evaluate the original
                    // expression inside a live #else at its original physical line.
                    probe.append(text, start, keyword).append("else\n")
                    probe.append("#line $keywordLine\n#if")
                    probe.append(text, operand, end)
                } else {
                    probe.append(text, start, end)
                }
                probe.append('\n')
                if (name == "endif") {
                    if (group == null) return null
                    groups.removeLast()
                    repeat(group.rewrittenElifs) { probe.append("#endif\n") }
                } else {
                    val id = armCount++
                    if (name == "else" || name == "elif") {
                        if (group == null || group.seenElse) return null
                        group.arm = id
                        if (name == "elif") group.rewrittenElifs++ else group.seenElse = true
                    } else {
                        groups.addLast(Group(id))
                    }
                    probe.append("#define ${marker}_FLAG_$id 1\n")
                }
                probe.append("#line $nextLine\n")
                previous = end
            }
            if (groups.isNotEmpty()) return null
            probe.append(text, previous, text.length).append("\n${marker}_BEGIN\n")
            for (id in 0 until armCount) {
                probe.append("#ifdef ${marker}_FLAG_$id\n${marker}_ACTIVE_$id\n#endif\n")
            }
            probe.append("${marker}_END\n")
            return BranchProbe(probe.toString(), marker, armCount, bodies)
        }
    }
}
