package slanglsp.editor.documentation

import com.intellij.openapi.util.text.HtmlChunk
import org.eclipse.lsp4j.MarkupContent
import org.eclipse.lsp4j.jsonrpc.messages.Either

internal fun Either<String, MarkupContent>?.documentationText(): String =
    if (this?.isLeft == true) left.orEmpty() else this?.right.documentationText()

internal fun MarkupContent?.documentationText(): String = this?.value.orEmpty()

internal fun renderPlainDocumentation(text: String): String =
    text.lineSequence().joinToString("<br>") { HtmlChunk.text(it).toString() }
