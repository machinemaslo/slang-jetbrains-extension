package slanglsp.editor.documentation

import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.psi.TokenType
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import slanglsp.language.SlangLexer
import slanglsp.server.BuiltinFiles

/** Recovers standard-library comments when slangd only supplies a signature. */
internal object BuiltinHoverDocumentation {
    fun enrich(project: Project, markdown: String): String {
        val location = definitionFooter(markdown) ?: return markdown
        val prefix = markdown.substring(0, location.range.first)
        if (!Comments.lacksExplanation(prefix)) {
            return markdown
        }

        val module = builtinModuleAtLocation(location.groupValues[1]) ?: return markdown
        val line = location.groupValues[2].toIntOrNull() ?: return markdown
        val builtin = project.service<BuiltinFiles>().resolve("slang-synth://$module/$module.builtin")
            ?: return markdown
        val documentation = documentationAtLine(builtin.content, line)
        if (documentation.isBlank()) {
            return markdown
        }

        return "${prefix.trimEnd()}\n\n$documentation\n\n${markdown.substring(location.range.first)}"
    }

    internal fun builtinModuleAtLocation(location: String): String? {
        if (location == "core" || location == "glsl") {
            return location
        }

        // Slang can expand a synthetic module name into an absolute path that doesn't exist.
        val path = try {
            Path.of(location)
        } catch (_: InvalidPathException) {
            return null
        }
        // Hover text can include source comments. Do not probe UNC shares based on it.
        if (!path.isAbsolute || path.root?.toString()?.startsWith("\\\\") == true) {
            return null
        }
        val name = path.fileName?.toString()
        return name?.takeIf { (it == "core" || it == "glsl") && Files.notExists(path) }
    }

    fun documentationAtLine(source: CharSequence, line: Int): String {
        return Comments.atLine(source, line)
    }

    private object Comments {
        fun lacksExplanation(prefix: String): Boolean {
            // Keep documentation supplied by newer servers, including its formatting.
            return prefix
                .replaceFirst("(?s)\\A```[^\\n]*\\n.*?```".toRegex(), "")
                .replace("(?m)^(Forward|Backward) derivative:.*$".toRegex(), "")
                .isBlank()
        }

        fun atLine(source: CharSequence, line: Int): String {
            if (line < 1) {
                return ""
            }
            var offset = 0

            var current = 1
            while (current < line) {
                if (offset >= source.length) {
                    return ""
                }
                if (source[offset] == '\n') {
                    current++
                }
                offset++
            }

            if (offset >= source.length) {
                return ""
            }
            val lexer = SlangLexer()
            lexer.start(source)
            val comment = StringBuilder()
            var previousDocLine = false

            while (lexer.tokenType != null && lexer.tokenStart < offset) {
                ProgressManager.checkCanceled()
                val type = lexer.tokenType
                val token = lexer.tokenText
                if (type === SlangLexer.BLOCK_COMMENT && token.startsWith("/**")) {
                    comment.setLength(0)
                    comment.append(
                        token
                            .replaceFirst("^/\\*+".toRegex(), "")
                            .replaceFirst("\\*+/$".toRegex(), "")
                            .replace("(?m)^\\h*\\* ?".toRegex(), ""))
                    previousDocLine = false
                } else if (type === SlangLexer.COMMENT && token.startsWith("///")) {
                    if (!previousDocLine) {
                        comment.setLength(0)
                    }
                    comment.append(token.substring(3).trimStart()).append('\n')
                    previousDocLine = true
                } else if (type !== TokenType.WHITE_SPACE) {
                    previousDocLine = false

                    // Never borrow docs from a preceding declaration or enclosing type.
                    if (type === SlangLexer.SEMICOLON ||
                        type === SlangLexer.LBRACE ||
                        type === SlangLexer.RBRACE ||
                        type === SlangLexer.COMMENT ||
                        type === SlangLexer.BLOCK_COMMENT ||
                        type === SlangLexer.DIRECTIVE) {
                        comment.setLength(0)
                    }
                }

                lexer.advance()
            }

            // Keep the tags so built-ins use the same sections and parameter descriptions as source comments.
            return comment.toString().trim()
        }
    }
}

/** slangd appends the source location after the description. */
internal fun definitionFooter(text: String): MatchResult? = definitionLocation.find(text)

private val definitionLocation = Regex("""(?m)^Defined in (.+)\(([0-9]+)\)[ \t\r\n]*(?=(?:\+[0-9]+ overloads?[ \t\r\n]*)?\z)""")
