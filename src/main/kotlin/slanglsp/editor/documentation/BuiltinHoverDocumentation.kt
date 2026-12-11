package slanglsp.editor.documentation

import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.psi.TokenType
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import slanglsp.language.SlangLexer
import slanglsp.server.BuiltinFiles

/** Recovers standard-library comments when slangd only supplies a signature. */
internal object BuiltinHoverDocumentation {
    fun enrich(project: Project, markdown: String, timeoutMillis: Int? = null): String {
        val location = definitionFooter(markdown) ?: return markdown
        val prefix = markdown.substring(0, location.range.first)
        val documentation = recover(project, location, prefix, timeoutMillis) ?: return markdown
        return "${prefix.trimEnd()}\n\n$documentation\n\n${markdown.substring(location.range.first)}"
    }

    fun recover(project: Project, location: MatchResult, prefix: String, timeoutMillis: Int? = null): String? {
        if (!lacksExplanation(prefix)) return null

        val module = builtinModuleAtLocation(location.groupValues[1]) ?: return null
        val line = location.groupValues[2].toIntOrNull() ?: return null
        val builtin = project.service<BuiltinFiles>().resolve("slang-synth://$module/$module.builtin", timeoutMillis)
            ?: return null
        val index = builtin.getUserData(builtinComments) ?: builtin.putUserDataIfAbsent(
            builtinComments, BuiltinCommentIndex(builtin),
        )
        return index.comments.atLine(line).takeUnless(String::isBlank)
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

    // Keep documentation supplied by newer servers, including its formatting.
    private fun lacksExplanation(prefix: String): Boolean =
        prefix.replaceFirst(signatureFence, "").replace(derivativeNote, "").isBlank()

    internal class CommentIndex(private val source: CharSequence) {
        /** Consecutive line comments share their earlier spans instead of storing a copy for each line. */
        private class Span(val start: Int, val end: Int, val block: Boolean, val preceding: Span? = null)

        private val lines = buildList {
            val lexer = SlangLexer()
            lexer.start(source)
            // Carry the current line and documentation across lexer tokens.
            @Suppress("CanBeVal")
            var lineStart = 0
            @Suppress("CanBeVal")
            var comment: Span? = null
            @Suppress("CanBeVal")
            var previousDocLine = false

            fun advanceLine(start: Int, precedingComment: Span?): Int {
                ProgressManager.checkCanceled()
                add(precedingComment)
                val newline = source.indexOf('\n', start)
                return if (newline < 0) source.length else newline + 1
            }

            while (true) {
                ProgressManager.checkCanceled()
                val type = lexer.tokenType ?: break
                val start = lexer.tokenStart
                // A token at the start of the queried line has not been consumed yet.
                while (lineStart <= start) {
                    lineStart = advanceLine(lineStart, comment)
                }
                if (type === SlangLexer.BLOCK_COMMENT && source.startsWith("/**", start)) {
                    comment = Span(start, lexer.tokenEnd, block = true)
                    previousDocLine = false
                } else if (type === SlangLexer.COMMENT && source.startsWith("///", start)) {
                    comment = Span(start + 3, lexer.tokenEnd, block = false, preceding = comment.takeIf { previousDocLine })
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
                        comment = null
                    }
                }
                lexer.advance()
            }
            while (lineStart < source.length) {
                lineStart = advanceLine(lineStart, comment)
            }
        }

        fun atLine(line: Int): String {
            if (line < 1) {
                return ""
            }
            val comment = lines.getOrNull(line - 1) ?: return ""
            if (comment.block) {
                return source.subSequence(comment.start, comment.end).toString()
                    .replaceFirst(blockOpening, "")
                    .replaceFirst(blockClosing, "")
                    .replace(blockMargin, "")
                    .trim()
            }
            val spans = ArrayDeque<Span>()
            var span: Span? = comment
            while (span != null) {
                ProgressManager.checkCanceled()
                spans.addFirst(span)
                span = span.preceding
            }
            return buildString {
                for (lineSpan in spans) {
                    append(source.subSequence(lineSpan.start, lineSpan.end).trimStart()).append('\n')
                }
            }.trim()
        }
    }
}

private class BuiltinCommentIndex(file: BuiltinFiles.BuiltinFile) {
    val comments by lazy { BuiltinHoverDocumentation.CommentIndex(file.content) }
}

private val builtinComments = Key.create<BuiltinCommentIndex>("slang.builtin.comments")
private val signatureFence = Regex("(?s)\\A```[^\\n]*\\n.*?```")
private val derivativeNote = Regex("(?m)^(Forward|Backward) derivative:.*$")
private val blockOpening = Regex("^/\\*+")
private val blockClosing = Regex("\\*+/$")
private val blockMargin = Regex("(?m)^\\h*\\* ?")

/** slangd appends the source location after the description. */
internal fun definitionFooter(text: String): MatchResult? = definitionLocation.find(text)

private val definitionLocation = Regex("""(?m)^Defined in (.+)\(([0-9]+)\)[ \t\r\n]*(?=(?:\+[0-9]+ overloads?[ \t\r\n]*)?\z)""")
