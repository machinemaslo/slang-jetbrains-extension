package slanglsp.analysis

import com.intellij.openapi.util.UserDataHolderBase
import org.eclipse.lsp4j.DocumentSymbol

/** Derived analyses share the source revision of the response that produced them. */
internal class DocumentSymbolReply(
    val nested: List<DocumentSymbol>,
    val allHierarchical: Boolean = true,
    // Verified replies have a strong cache owner; live replies are already softly held.
    val declarationFactsBudget: Long? = null,
) : UserDataHolderBase()
