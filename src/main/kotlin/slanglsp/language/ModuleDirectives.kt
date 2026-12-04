package slanglsp.language

import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.TokenType

internal object ModuleDirectives {
    data class Header(val primary: Boolean, val name: String)
    data class Reference(val implementing: Boolean, val offset: Int)

    private data class Operand(val path: String, val quoted: Boolean) {
        fun fileNames(): List<String> {
            val paths = if (quoted) listOf(path) else listOf(path, path.replace('_', '-')).distinct()
            return paths.flatMap { name ->
                when {
                    name.endsWith(".slang.md") -> listOf(name)
                    name.endsWith(".slang") -> listOf(name, "$name.md")
                    else -> listOf("$name.slang", "$name.slang.md")
                }
            }
        }
    }

    fun header(text: CharSequence): Header? {
        val tokens = tokens(text).iterator()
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

    /** Positions for definition requests; slangd decides which conditional references are active. */
    fun references(text: CharSequence): List<Reference> {
        val tokens = locatedTokens(text).iterator()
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
                    val offset = if (quoted) first.offset + 1 else current.offset + current.text.lastIndex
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
            if (names.any { !identifier.matches(it) } || !tokens.hasNext()) {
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

    private data class Token(val text: String, val offset: Int)

    private fun tokens(text: CharSequence): Sequence<String> = locatedTokens(text).map(Token::text)

    private fun locatedTokens(text: CharSequence): Sequence<Token> = sequence {
        val lexer = SlangLexer()
        lexer.start(text)
        while (true) {
            ProgressManager.checkCanceled()
            when (lexer.tokenType) {
                null -> break
                TokenType.WHITE_SPACE, SlangLexer.COMMENT, SlangLexer.BLOCK_COMMENT -> Unit
                SlangLexer.DIRECTIVE -> {
                    yield(Token(lexer.tokenText, lexer.tokenStart))
                    lexer.start(text, afterPreprocessorDirective(text, lexer.tokenEnd), text.length, 0)
                    continue
                }
                else -> if (lexer.tokenText != "\uFEFF") yield(Token(lexer.tokenText, lexer.tokenStart))
            }
            lexer.advance()
        }
    }

    private val identifier = Regex("""[A-Za-z_]\w*""")
    private val quotedPath = Regex("""[A-Za-z0-9_./ -]+""")
}

private val headerDirectives = setOf("language", "pragma", "line", "define", "undef")

internal fun isModuleHeaderDirective(text: String): Boolean =
    text.startsWith('#') && text.drop(1).trim() in headerDirectives

internal fun afterPreprocessorDirective(text: CharSequence, start: Int): Int {
    var offset = start
    while (true) {
        val newline = text.indexOf('\n', offset)
        if (newline < 0) {
            return text.length
        }
        val lineEnd = if (text.getOrNull(newline - 1) == '\r') newline - 1 else newline
        offset = newline + 1
        if (text.getOrNull(lineEnd - 1) != '\\') {
            return offset
        }
    }
}
