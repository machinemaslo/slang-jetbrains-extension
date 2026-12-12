package slanglsp.language

internal object ModuleDirectives {
    data class Header(val primary: Boolean, val name: String)
    data class Reference(val implementing: Boolean, val offset: Int)
    data class FileLookup(val names: List<String>, val identifiers: List<String>)

    private data class Operand(val path: String, val quoted: Boolean) {
        fun fileNames(): List<String> = when {
            !quoted -> sourceFileNames(path)
            path.endsWith(".slang.md") -> listOf(path)
            path.endsWith(".slang") -> sourceSpellings(path)
            else -> sourceSpellings("$path.slang")
        }
    }

    fun sourceFileNames(module: String): List<String> = moduleSourcePaths(module).flatMap(::sourceSpellings)

    private fun moduleSourcePaths(module: String): List<String> {
        val hyphenated = module.replace('_', '-')
        return if (hyphenated == module) listOf("$module.slang") else listOf("$module.slang", "$hyphenated.slang")
    }

    private fun sourceSpellings(path: String): List<String> = listOf(path, "$path.md")

    fun header(text: CharSequence): Header? = header(directiveAwareTokens(text).iterator())

    fun header(source: Iterator<CodeToken>): Header? {
        val tokens = source.asSequence().map(CodeToken::text).filter { it != "\uFEFF" }.iterator()
        var command = if (tokens.hasNext()) tokens.next() else return null
        while (isModuleHeaderDirective(command)) {
            command = if (tokens.hasNext()) tokens.next() else return null
        }
        if (command != "module" && command != "implementing") {
            return null
        }
        val name = operand(tokens)?.path?.substringAfterLast('/')?.removeSuffix(".slang.md")?.removeSuffix(".slang")
            ?: return null
        return Header(command == "module", name)
    }

    /** Candidate filenames; preprocessing and path resolution are checked by the compiler. */
    fun includeFileNames(text: CharSequence): List<List<String>>? {
        if ("__include" !in text) return emptyList()

        val tokens = tokens(text).iterator()
        val includes = mutableListOf<List<String>>()
        var depth = 0
        while (tokens.hasNext()) {
            when (tokens.next()) {
                "{" -> depth++
                "}" -> depth--
                "__include" -> {
                    if (depth != 0) {
                        return null
                    }
                    includes.add(operand(tokens)?.fileNames() ?: return null)
                }
            }
        }
        return includes
    }

    /** Possible file spellings for literal module requests, including precompiled import candidates. */
    fun fileLookups(text: CharSequence): List<FileLookup>? = fileLookups(tokens(text).iterator())

    fun fileLookups(tokens: Iterator<String>): List<FileLookup>? {
        return buildList {
            while (tokens.hasNext()) {
                val command = tokens.next()
                if (command !in fileLookupCommands) continue
                val operand = operand(tokens) ?: return null
                val path = operand.path
                // Literal Markdown operands can load fenced code and use a different binary-module spelling.
                if (path.endsWith(".md", ignoreCase = true)) return null

                val explicit = path.endsWith(".slang", ignoreCase = true)
                val sourceNames = if (explicit) listOf(path) else moduleSourcePaths(path)
                val names = sourceNames.flatMap { source ->
                    val spellings = sourceSpellings(source)
                    if (command == "__include") {
                        spellings
                    } else {
                        spellings + "${source.dropLast(".slang".length)}.slang-module"
                    }
                }
                add(FileLookup(names, if (operand.quoted) emptyList() else path.split('/')))
            }
        }
    }

    /** Positions for definition requests; slangd decides which conditional references are active. */
    fun references(tokens: Iterator<CodeToken>): List<Reference> {
        val result = mutableListOf<Reference>()
        var current = if (tokens.hasNext()) tokens.next() else return result
        while (tokens.hasNext()) {
            val command = current.text
            current = tokens.next()
            if (command != "__include" && command != "implementing") {
                continue
            }
            val quoted = current.text.startsWith('"')
            val first = current
            while (tokens.hasNext()) {
                val next = tokens.next()
                if (!quoted && next.text == "." && tokens.hasNext()) {
                    current = tokens.next()
                    continue
                }
                if (next.text == ";") {
                    val offset = if (quoted) first.start + 1 else current.start + current.text.lastIndex
                    result.add(Reference(command == "implementing", offset))
                }
                current = next
                break
            }
        }
        return result
    }

    private fun operand(tokens: Iterator<String>): Operand? {
        val first = if (tokens.hasNext()) tokens.next() else return null
        if (first.startsWith('"') && first.endsWith('"')) {
            val name = first.removeSurrounding("\"")
            return if (quotedPath.matches(name) && tokens.hasNext() && tokens.next() == ";") {
                Operand(name, quoted = true)
            } else {
                null
            }
        }

        val components = mutableListOf<String>()
        var part = first
        while (true) {
            val names = part.split('.')
            if (names.any { !it.isAsciiIdentifier() } || !tokens.hasNext()) {
                return null
            }
            components.addAll(names)
            when (tokens.next()) {
                ";" -> break
                "." -> part = if (tokens.hasNext()) tokens.next() else return null
                else -> return null
            }
        }
        return Operand(components.joinToString("/"), quoted = false)
    }

    private fun tokens(text: CharSequence): Sequence<String> = directiveAwareTokens(text).map(CodeToken::text)

    private val quotedPath = Regex("""[A-Za-z0-9_./ -]+""")
    private val fileLookupCommands = setOf("import", "__import", "__include")
}

private val headerDirectives = setOf("language", "pragma", "line", "define", "undef")

internal fun isModuleHeaderDirective(text: String): Boolean =
    text.startsWith('#') && text.drop(1).trim() in headerDirectives

internal fun afterPreprocessorDirective(text: CharSequence, start: Int): Int =
    preprocessorDirectiveEnd(text, start).let { end -> if (end < text.length) end + 1 else end }

/** End of the logical directive, excluding its final newline. */
internal fun preprocessorDirectiveEnd(text: CharSequence, start: Int): Int {
    var offset = start
    while (true) {
        val newline = text.indexOf('\n', offset)
        if (newline < 0) {
            return text.length
        }
        val lineEnd = if (text.getOrNull(newline - 1) == '\r') newline - 1 else newline
        if (text.getOrNull(lineEnd - 1) != '\\') {
            return newline
        }
        offset = newline + 1
    }
}
