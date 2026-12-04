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
    fun inactiveRanges(output: String): List<TextRange>? {
        val begin = "${marker}_BEGIN"
        val start = output.lastIndexOf(begin)
        if (start < 0) return null
        val tokens = output.substring(start + begin.length).trim().split(WHITESPACE)
        if (tokens.last() != "${marker}_END") return null
        val active = BooleanArray(armCount)
        for (index in 0 until tokens.lastIndex) {
            val id = tokens[index].removePrefix("${marker}_ACTIVE_").toIntOrNull() ?: return null
            if (tokens[index] != "${marker}_ACTIVE_$id" || id !in active.indices || active[id]) return null
            active[id] = true
        }
        return bodies.mapNotNull { if (active[it.arm]) null else it.range }
    }

    private data class Body(val arm: Int, val range: TextRange)
    private data class Group(var arm: Int, var rewrittenElifs: Int = 0, var seenElse: Boolean = false)

    companion object {
        private val WHITESPACE = Regex("\\s+")
        private val CONDITIONAL = setOf("if", "ifdef", "ifndef", "elif", "else", "endif")

        fun create(text: String, path: Path, directives: List<Directive>): BranchProbe? {
            if (directives.none { it.name in CONDITIONAL } || directives.any { it.name == "line" }) return null
            val filename = path.toString().replace('\\', '/')
            if (filename.any { it == '"' || it == '\n' || it == '\r' }) return null
            val marker = "SLANG_IDE_${UUID.randomUUID().toString().replace("-", "")}"
            val probe = StringBuilder("#line 1 \"$filename\"\n")
            val bodies = mutableListOf<Body>()
            val groups = ArrayDeque<Group>()
            var armCount = 0
            var previous = 0
            for (directive in directives) {
                if (directive.name !in CONDITIONAL) continue
                probe.append(text, previous, directive.start)
                val group = groups.lastOrNull()
                if (group != null && previous < directive.start) {
                    bodies.add(Body(group.arm, TextRange(previous, directive.start)))
                }
                if (directive.name == "elif") {
                    // A #line inside a skipped arm has no effect. Evaluate the original
                    // expression inside a live #else at its original physical line.
                    probe.append(text, directive.start, directive.keyword).append("else\n")
                    probe.append("#line ${directive.keywordLine}\n#if")
                    probe.append(text, directive.operand, directive.end)
                } else {
                    probe.append(text, directive.start, directive.end)
                }
                probe.append('\n')
                if (directive.name == "endif") {
                    if (group == null) return null
                    groups.removeLast()
                    repeat(group.rewrittenElifs) { probe.append("#endif\n") }
                } else {
                    val id = armCount++
                    if (directive.name == "else" || directive.name == "elif") {
                        if (group == null || group.seenElse) return null
                        group.arm = id
                        if (directive.name == "elif") group.rewrittenElifs++ else group.seenElse = true
                    } else {
                        groups.addLast(Group(id))
                    }
                    probe.append("#define ${marker}_FLAG_$id 1\n")
                }
                probe.append("#line ${directive.nextLine}\n")
                previous = directive.end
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
