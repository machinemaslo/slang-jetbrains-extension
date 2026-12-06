package slanglsp.language.generics

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import java.lang.ref.SoftReference
import slanglsp.analysis.AnalysisTiming
import slanglsp.language.SourceEdit

/** Shares the lexical context between the live document and PSI at the same revision. */
@Service
internal class GenericDocuments : Disposable {
    private val parsedDocument = Key.create<Slot>("slang.generics.parsed")

    init {
        EditorFactory.getInstance().eventMulticaster.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                event.document.getUserData(parsedDocument)?.changed(event)
            }
        }, this)
    }

    override fun dispose() = Unit

    fun parsed(document: Document): GenericContext = snapshot(document).source.context

    fun cachedTokens(document: Document, stamp: Long): GenericTokens? =
        document.getUserData(parsedDocument)?.state?.parsed?.takeIf { it.stamp == stamp }?.source?.tokens

    fun snapshot(document: Document): Snapshot {
        val slot = document.getUserData(parsedDocument) ?: synchronized(parsedDocument) {
            document.getUserData(parsedDocument) ?: Slot().also { document.putUserData(parsedDocument, it) }
        }
        return slot.snapshot(document)
    }

    fun committed(file: PsiFile): GenericContext {
        val documents = PsiDocumentManager.getInstance(file.project)
        val document = if (file.isPhysical) documents.getDocument(file) else null
        if (document != null) {
            val stamp = documents.getLastCommittedStamp(document)
            if (file.viewProvider.modificationStamp == stamp) {
                document.getUserData(parsedDocument)?.state?.parsed?.takeIf { it.stamp == stamp }?.let {
                    return it.source.context
                }
                if (documents.isCommitted(document)) return parsed(document)
            }
        }
        return CachedValuesManager.getCachedValue(file) {
            CachedValueProvider.Result.create(GenericContext(file.viewProvider.contents), file)
        }
    }

    fun speculative(document: Document, text: CharSequence, edit: SourceEdit): GenericContext {
        val previous = document.getUserData(parsedDocument)?.state?.parsed
        if (previous?.stamp == document.modificationStamp) return previous.source.edited(text, edit).context
        return GenericContext(text)
    }

    class Snapshot(val stamp: Long, val source: GenericSource) : UserDataHolderBase()

    private data class Pending(val stamp: Long, val edit: SourceEdit)

    private data class State(
        private val retained: Snapshot? = null,
        private val large: SoftReference<Snapshot>? = null,
        val pending: Pending? = null,
    ) {
        val parsed: Snapshot? get() = retained ?: large?.get()
    }

    private class Slot {
        @Volatile var state = State()
            private set

        @Synchronized
        fun snapshot(document: Document): Snapshot {
            val stamp = document.modificationStamp
            val previous = state.parsed
            if (previous?.stamp == stamp) return previous

            val pending = state.pending
            val text = document.immutableCharSequence
            val source = AnalysisTiming.start("generic parse", "").use {
                when {
                    previous == null -> GenericSource(text)
                    pending?.stamp == stamp -> previous.source.edited(text, pending.edit)
                    else -> previous.source.edited(text)
                }
            }
            val snapshot = Snapshot(stamp, source)
            if (document.modificationStamp == stamp) {
                // Large files can still reuse the previous parse after edits, but do not pin it under memory pressure.
                state = if (source.isLarge) State(large = SoftReference(snapshot)) else State(retained = snapshot)
            }
            return snapshot
        }

        @Synchronized
        fun changed(event: DocumentEvent) {
            val parsed = state.parsed ?: return
            val stamp = event.document.modificationStamp
            if (parsed.stamp == stamp) return

            val edit = SourceEdit(event)
            val pending = state.pending
            val combined = when {
                parsed.stamp == event.oldTimeStamp -> edit
                pending?.stamp == event.oldTimeStamp -> pending.edit.then(edit)
                else -> null
            }
            state = state.copy(pending = combined?.let { Pending(stamp, it) })
        }
    }
}
