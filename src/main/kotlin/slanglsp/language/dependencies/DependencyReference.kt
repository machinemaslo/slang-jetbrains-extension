package slanglsp.language.dependencies

import slanglsp.language.Directive
import slanglsp.language.ModuleDirectives
import slanglsp.language.PreprocessorDirectives
import slanglsp.language.directiveAwareTokens
import slanglsp.language.isAsciiIdentifier
import slanglsp.language.literalInclude
import slanglsp.language.sourceTokens

internal enum class DependencyKind { IMPORT, PART, QUOTED_HEADER, SYSTEM_HEADER, MODULE, IMPLEMENTING }

internal data class DependencyReference(
    val kind: DependencyKind,
    val path: String,
    val offset: Int,
    val conditional: Boolean,
    val length: Int = path.length,
) {
    fun paths(): List<String> = when {
        kind == DependencyKind.QUOTED_HEADER || kind == DependencyKind.SYSTEM_HEADER -> listOf(path)
        path.endsWith(".slang.md") -> listOf(path)
        path.endsWith(".slang") -> listOf(path, "$path.md")
        else -> ModuleDirectives.sourceFileNames(path)
    }

    val key: String
        get() = when (kind) {
            DependencyKind.MODULE, DependencyKind.IMPLEMENTING -> MODULE_HEADER
            else -> dependencyKey(paths().first())
        }

    val moduleName: String
        get() = path.substringAfterLast('/').removeSuffix(".slang.md").removeSuffix(".slang")
}

// Module membership is a forward lookup. Only an active __include can join a fragment to a primary.
internal const val MODULE_HEADER = ""

/** Fold all source spellings into one posting. The resolver still checks the exact VFS identity. */
internal fun dependencyKey(path: String): String =
    path.substringAfterLast('/').lowercase().removeSuffix(".md").replace('_', '-')

internal fun dependencyReferences(text: CharSequence): Map<String, List<DependencyReference>> {
    val directives = PreprocessorDirectives.scan(text).directives
    val references = mutableListOf<DependencyReference>()
    // Unguarded imports must stay cheap even when an unrelated #if precedes them.
    val boundaries = mutableListOf<Int>()
    var depth = 0
    for (directive in directives) {
        when (directive.name) {
            "if", "ifdef", "ifndef" -> if (depth++ == 0) boundaries.add(directive.hash)
            "endif" -> if (depth > 0 && --depth == 0) boundaries.add(directive.hash)
            "include" -> headerReference(text, directive, depth > 0)?.let(references::add)
        }
    }

    if ("import" in text || "__include" in text || "module" in text || "implementing" in text) {
        var boundary = 0
        for (token in directiveAwareTokens(text)) {
            val kind = when (token.text) {
                "import", "__import" -> DependencyKind.IMPORT
                "__include" -> DependencyKind.PART
                "module" -> DependencyKind.MODULE
                "implementing" -> DependencyKind.IMPLEMENTING
                else -> continue
            }
            while (boundary < boundaries.size && boundaries[boundary] < token.start) boundary++
            moduleReference(text, token.end, kind, boundary % 2 != 0)?.let(references::add)
        }
    }
    return references.groupBy(DependencyReference::key)
}

private fun moduleReference(
    text: CharSequence,
    start: Int,
    kind: DependencyKind,
    conditional: Boolean,
): DependencyReference? {
    val tokens = sourceTokens(text, startOffset = start).iterator()
    if (!tokens.hasNext()) return null
    val first = tokens.next()
    if (first.text.startsWith('"')) {
        if (first.text.length < 3 || !first.text.endsWith('"') || !tokens.hasNext() || tokens.next().text != ";") return null
        val path = first.text.removeSurrounding("\"").replace('\\', '/')
        return DependencyReference(kind, path, first.start + 1, conditional)
    }

    val path = StringBuilder()
    var part = first
    while (part.text.isAsciiIdentifier() && tokens.hasNext()) {
        path.append(part.text)
        when (tokens.next().text) {
            ";" -> return DependencyReference(kind, path.toString(), first.start, conditional, part.end - first.start)
            "." -> if (tokens.hasNext()) {
                path.append('/')
                part = tokens.next()
            } else return null
            else -> return null
        }
    }
    return null
}

internal fun headerReference(text: CharSequence, directive: Directive, conditional: Boolean): DependencyReference? {
    val operand = text.subSequence(directive.operand, directive.end)
    val include = literalInclude(operand, allowPreprocessing = true) ?: return null
    val kind = if (include.quoted) DependencyKind.QUOTED_HEADER else DependencyKind.SYSTEM_HEADER
    val delimiter = sourceTokens(operand).firstOrNull { it.text != "\\" } ?: return null
    val start = delimiter.start + 1
    val end = operand.indexOf(if (include.quoted) '"' else '>', start)
    if (end <= start) return null
    return DependencyReference(kind, include.path.toString().replace('\\', '/'), directive.operand + start, conditional, end - start)
}
