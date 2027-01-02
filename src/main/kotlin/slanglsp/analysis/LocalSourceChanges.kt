package slanglsp.analysis

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileDocumentManagerListener
import com.intellij.openapi.fileTypes.FileTypeEvent
import com.intellij.openapi.fileTypes.FileTypeListener
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.ModificationTracker
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.EventDispatcher
import com.intellij.util.messages.Topic
import java.util.EventListener
import java.util.concurrent.atomic.AtomicLong
import slanglsp.language.SlangFileType

/** Visit the live buffers of local Slang project files under the caller's read action. */
internal inline fun forEachUnsavedProjectSource(index: ProjectFileIndex, visit: (VirtualFile, Document) -> Unit) {
    val documents = FileDocumentManager.getInstance()
    for (document in documents.unsavedDocuments) {
        ProgressManager.checkCanceled()
        val file = documents.getFile(document) ?: continue
        if (file.isValid && file.isInLocalFileSystem && file.fileType === SlangFileType && index.isInContent(file)) {
            visit(file, document)
        }
    }
}

/** Changes to local Slang documents that need not update a PSI or VFS revision. */
@Service
internal class LocalSourceChanges : Disposable, ModificationTracker {
    fun interface Listener {
        /** A null file means the platform reported a bulk change without identifying the affected files. */
        fun changed(file: VirtualFile?)
    }

    fun interface BufferListener : EventListener {
        /** Before edits or after a save, discard, or unbind. Null means a bulk discard. */
        fun invalidated(file: VirtualFile?)
    }

    private val bus = ApplicationManager.getApplication().messageBus
    private val buffers = EventDispatcher.create(BufferListener::class.java)
    private val edits = EventDispatcher.create(BufferListener::class.java)
    private val changes = AtomicLong()
    private val fileTypes = AtomicLong()

    init {
        EditorFactory.getInstance().eventMulticaster.addDocumentListener(object : DocumentListener {
            override fun beforeDocumentChange(event: DocumentEvent) {
                if (buffers.hasListeners() || edits.hasListeners()) {
                    localFile(event.document)?.let(::invalidate)
                }
            }

            override fun documentChanged(event: DocumentEvent) {
                localFile(event.document)?.let(::sourceChanged)
            }
        }, this)
        val connection = bus.connect(this)
        connection.subscribe(FileDocumentManagerListener.TOPIC, object : FileDocumentManagerListener {
            override fun afterDocumentSaved(document: Document) {
                localFile(document)?.let { file ->
                    buffers.multicaster.invalidated(file)
                    sourceChanged(file)
                }
            }

            override fun unsavedDocumentDropped(document: Document) {
                localFile(document)?.let(::bufferChanged)
            }

            override fun unsavedDocumentsDropped() {
                invalidate(null)
                notifyChange(null)
            }

            override fun afterDocumentUnbound(file: VirtualFile, document: Document) {
                if (file.isInLocalFileSystem) bufferChanged(file)
            }
        })
        connection.subscribe(FileTypeManager.TOPIC, object : FileTypeListener {
            override fun fileTypesChanged(event: FileTypeEvent) {
                fileTypes.incrementAndGet()
                notifyChange(null)
            }
        })
    }

    override fun getModificationCount(): Long = changes.get()

    val fileTypeRevision: Long get() = fileTypes.get()

    fun onChange(parent: Disposable, listener: Listener) {
        bus.connect(parent).subscribe(localSourceChanged, listener)
    }

    /** Includes non-Slang local files that an analysis may be watching as dependencies. */
    fun onBufferInvalidation(parent: Disposable, listener: BufferListener) {
        buffers.addListener(listener, parent)
    }

    /** For clients that check the persisted representation separately on save. */
    fun onEditOrDiscard(parent: Disposable, listener: BufferListener) {
        edits.addListener(listener, parent)
    }

    override fun dispose() = Unit

    private fun localFile(document: Document): VirtualFile? =
        FileDocumentManager.getInstance().getFile(document)?.takeIf(VirtualFile::isInLocalFileSystem)

    private fun bufferChanged(file: VirtualFile) {
        invalidate(file)
        sourceChanged(file)
    }

    private fun invalidate(file: VirtualFile?) {
        edits.multicaster.invalidated(file)
        buffers.multicaster.invalidated(file)
    }

    private fun sourceChanged(file: VirtualFile) {
        if (file.fileType === SlangFileType) {
            notifyChange(file)
        }
    }

    private fun notifyChange(file: VirtualFile?) {
        changes.incrementAndGet()
        bus.syncPublisher(localSourceChanged).changed(file)
    }
}

private val localSourceChanged = Topic.create("Local Slang source changed", LocalSourceChanges.Listener::class.java)
