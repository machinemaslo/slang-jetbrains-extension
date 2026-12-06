package slanglsp.editor.navigation

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.TokenType
import java.util.regex.Pattern
import org.eclipse.lsp4j.Range
import slanglsp.analysis.AnalysisDeadline
import slanglsp.language.SlangLexer
import slanglsp.language.adjacentCodeToken
import slanglsp.server.nativeclient.NativeNavigationRequests
import slanglsp.server.protocol.protocolOffset

/** Uses the server's selected signature, rather than reimplementing Slang overload resolution. */
internal object OverloadMatcher {
    private val CODE_BLOCK: Pattern = Pattern.compile("(?s)```[^\\r\\n]*\\R(.*?)```")
    private val FUNCTION_SIGNATURE: Pattern =
        Pattern.compile(
            "^(?:(?:public|private|internal|static|export|extern|inline|mutating|nonmutating|differentiable)\\s+)*func\\s+")

    /** Reuses declaration signatures across definition windows and candidate files in one search. */
    class VerifiedSignatures {
        private val byName = mutableMapOf<String, NativeNavigationRequests.HoverCache<String>>()

        fun declarations(
            file: PsiFile,
            document: Document,
            stamp: Long,
            offsets: List<Int>,
            name: String,
        ): List<String?>? {
            val virtualFile = file.virtualFile ?: return null
            val cache = byName.getOrPut(name) { NativeNavigationRequests.HoverCache { signature(it, name) } }
            val request = file.project.service<NativeNavigationRequests>()
                .verificationHovers(virtualFile, document, stamp, offsets, cache)
            return AnalysisDeadline.awaitOwned(request)
        }
    }

    /** Memoizes both matched and unfinished groups while checking one target snapshot. */
    class DeclarationDelimiters {
        private class Pairs(val open: String, val close: String) {
            val matches = mutableMapOf<PsiElement, PsiElement?>()
        }

        private val angles = Pairs("<", ">")
        private val parentheses = Pairs("(", ")")
        private val brackets = Pairs("[", "]")

        fun afterAngles(open: PsiElement): PsiElement? = closing(open, angles).adjacentCodeToken()

        fun afterParameters(open: PsiElement): PsiElement? = closing(open, parentheses).adjacentCodeToken()

        private fun closing(open: PsiElement, pairs: Pairs): PsiElement? {
            val matches = pairs.matches
            if (open in matches) return matches[open]

            val pending = ArrayDeque<PsiElement>()
            pending.addLast(open)
            var token = open.adjacentCodeToken()
            while (token != null) {
                when {
                    token.textMatches(pairs.open) -> {
                        if (token in matches) {
                            token = matches[token] ?: break
                        } else {
                            pending.addLast(token)
                        }
                    }
                    token.textMatches(pairs.close) -> {
                        matches[pending.removeLast()] = token
                        if (pending.isEmpty()) return token
                    }
                    pairs === angles -> {
                        // Comparisons inside a generic argument expression do not close its angle list.
                        token = when (token.node.elementType) {
                            SlangLexer.LPAREN -> closing(token, parentheses) ?: break
                            SlangLexer.LBRACKET -> closing(token, brackets) ?: break
                            SlangLexer.SEMICOLON, SlangLexer.LBRACE, SlangLexer.RBRACE,
                            SlangLexer.RPAREN, SlangLexer.RBRACKET, SlangLexer.DIRECTIVE -> break
                            else -> token
                        }
                    }
                }
                token = token.adjacentCodeToken()
            }
            for (opener in pending) {
                matches[opener] = null
            }
            return null
        }
    }

    fun isFunctionDeclaration(name: PsiElement, delimiters: DeclarationDelimiters = DeclarationDelimiters()): Boolean {
        val previous = name.adjacentCodeToken(forward = false)
        var next = name.adjacentCodeToken()

        if (previous == null || next == null) {
            return false
        }

        val kind = previous.node.elementType
        val returnType =
            kind === SlangLexer.BUILTIN_TYPE ||
                kind === SlangLexer.TYPE ||
                kind === SlangLexer.VARIABLE ||
                previous.textMatches("func") ||
                previous.textMatches("void") ||
                previous.textMatches(">")

        if (!returnType) {
            return false
        }

        // Skip generic parameters before the ordinary parameter list.
        if (next.textMatches("<")) {
            next = delimiters.afterAngles(next)
        }

        if (next == null || !next.textMatches("(")) {
            return false
        }

        val afterParameters = delimiters.afterParameters(next)

        return afterParameters != null &&
            (afterParameters.textMatches("{") ||
                afterParameters.textMatches(";") ||
                afterParameters.textMatches(":") ||
                afterParameters.textMatches("throws") ||
                previous.textMatches("func") && afterParameters.textMatches("-") &&
                    afterParameters.adjacentCodeToken()?.textMatches(">") == true)
    }

    class SelectedSignature(val document: Document, val stamp: Long, val value: String) {
        fun checkCurrent() {
            if (document.modificationStamp != stamp) throw ProcessCanceledException()
        }
    }

    fun selectedSignature(file: PsiFile, offset: Int, name: String, verify: Boolean): SelectedSignature? {
        val (document, stamp) = runReadActionBlocking {
            val document = PsiDocumentManager.getInstance(file.project).getDocument(file) ?: return@runReadActionBlocking null
            document to document.modificationStamp
        } ?: return null
        val signature = signatureAt(file, document, offset, name, verify) ?: return null
        return SelectedSignature(document, stamp, signature)
    }

    fun resolve(
        selectedSignature: Lazy<SelectedSignature?>,
        target: PsiFile,
        name: String,
        declarations: List<Range>,
        verify: Boolean,
        signatures: VerifiedSignatures,
    ): Range? {
        val (targetDocument, targetStamp) = runReadActionBlocking {
            val document = PsiDocumentManager.getInstance(target.project).getDocument(target) ?: return@runReadActionBlocking null
            document to document.modificationStamp
        } ?: return null
        val selected = selectedSignature.value ?: return null
        selected.checkCurrent()
        val declarationOffsets = runReadActionBlocking {
            if (targetDocument.modificationStamp != targetStamp) {
                throw ProcessCanceledException()
            }
            declarations.map { targetDocument.protocolOffset(it.start) }
        }
        val verified = if (verify) {
            signatures.declarations(target, targetDocument, targetStamp, declarationOffsets, name)
                ?: return null
        } else {
            null
        }

        var match: Range? = null

        for ((index, declaration) in declarations.withIndex()) {
            ProgressManager.checkCanceled()
            val signature = if (verified == null) {
                signatureAt(target, targetDocument, declarationOffsets[index], name, verify = false)
            } else {
                verified[index]
            }
            // An unknown candidate might have the same signature as the apparent match.
            if (signature == null) {
                return null
            }

            if (selected.value == signature) {
                if (match != null) {
                    return null
                }

                match = declaration
            }
        }

        selected.checkCurrent()
        if (targetStamp != targetDocument.modificationStamp) {
            throw ProcessCanceledException()
        }

        return match
    }

    @JvmStatic
    fun signature(markdown: String, name: String): String? {
        val blocks = CODE_BLOCK.matcher(markdown)
        var result: String? = null

        while (blocks.find()) {
            val candidate = canonicalSignature(blocks.group(1), name)

            if (candidate != null) {
                if (result != null) {
                    return null
                }

                result = candidate
            }
        }

        return result ?: canonicalSignature(markdown, name)
    }

    private fun canonicalSignature(text: String, name: String): String? {
        val code = text.trim()

        if (!FUNCTION_SIGNATURE.matcher(code).find() ||
            !Pattern.compile("\\b" + Pattern.quote(name) + "\\s*[(<]").matcher(code).find()) {
            return null
        }

        val lexer = SlangLexer()
        lexer.start(code)
        val tokens = StringBuilder()
        var functions = 0

        while (lexer.tokenType != null) {
            val type = lexer.tokenType
            val token = code.substring(lexer.tokenStart, lexer.tokenEnd)

            if (token == "func") {
                functions++
            }

            if (type !== TokenType.WHITE_SPACE && type !== SlangLexer.COMMENT && type !== SlangLexer.BLOCK_COMMENT) {
                tokens.append(token).append('\u0000')
            }

            lexer.advance()
        }

        return if (functions == 1) tokens.toString() else null
    }

    private fun signatureAt(
        file: PsiFile,
        document: Document,
        offset: Int,
        name: String,
        verify: Boolean,
    ): String? {
        val virtualFile = file.virtualFile ?: return null
        val request = file.project.service<NativeNavigationRequests>().hover(virtualFile, document, offset, verify)
        val text = AnalysisDeadline.awaitOwned(request)?.value ?: return null
        return signature(text, name)
    }
}
