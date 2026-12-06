package slanglsp.server.nativeclient

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import java.io.IOException
import java.nio.file.Path
import java.util.TreeMap
import java.util.concurrent.CompletableFuture
import kotlin.io.path.isDirectory
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.await
import kotlinx.coroutines.future.future
import kotlinx.coroutines.launch
import org.eclipse.lsp4j.*
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.services.TextDocumentService
import slanglsp.SlangBundle
import slanglsp.analysis.DiskRevision
import slanglsp.server.ServerConnection
import slanglsp.server.protocol.DocumentUris
import slanglsp.server.protocol.ProtocolTextLines

/** Isolated LSP session: startup must not need the EDT, and style is fixed before initialization. */
@Service(Service.Level.PROJECT)
internal class NativeFormattingRequests(private val project: Project, private val scope: CoroutineScope) : Disposable {
    private data class Configuration(
        val executable: String,
        val binary: DiskRevision,
        val root: Path,
        val settings: Map<String?, Any?>,
    )

    private class IdleSession(val configuration: Configuration, val session: HeadlessSlangSession) {
        lateinit var expiration: Job
    }

    private val lock = Any()
    private var idle: IdleSession? = null
    private var disposed = false

    fun format(
        file: VirtualFile,
        source: String,
        ranges: List<TextRange>,
        indentSize: Int,
        insertSpaces: Boolean,
        settings: Map<String?, Any?>,
    ): CompletableFuture<String?> = scope.future(Dispatchers.IO) {
        val executable = checkNotNull(ServerConnection.findExecutable(project)) { SlangBundle.message("server.not.found") }
        val path = checkNotNull(file.takeIf { it.isValid }) { "Slang file is unavailable" }.toNioPath()
        val root = project.basePath?.let(Path::of)?.takeIf { it.isDirectory() } ?: path.parent
        val configuration = executableRevision(executable)?.let { Configuration(executable, it, root, settings) }
        val identifier = TextDocumentIdentifier(DocumentUris.fileUri(file).toASCIIString())
        val options = FormattingOptions(indentSize, insertSpaces)

        suspend fun formatWith(session: HeadlessSlangSession, retryOnDisconnect: Boolean = false): String? {
            var retained = false
            try {
                val service = session.server.textDocumentService
                service.didOpen(DidOpenTextDocumentParams(TextDocumentItem(identifier.uri, "slang", 1, source)))
                val formatted = formatSource(source, ranges, service, identifier, options, session.capabilities)
                currentCoroutineContext().ensureActive()

                if (configuration != null && session.isAlive) {
                    // Formatting reads only this opened snapshot. clang-format reads its config
                    // from disk on every invocation, so no config contents survive checkout.
                    service.didClose(DidCloseTextDocumentParams(identifier))
                    retained = retain(configuration, session)
                }
                if (!retained) session.shutdown()
                return formatted
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                if (!retryOnDisconnect || session.isAlive) throw failure
                return null
            } finally {
                if (!retained) session.close()
            }
        }

        val borrowed = takeIdle()
        if (borrowed != null) {
            val session = borrowed.session
            if (borrowed.configuration == configuration && session.isAlive) {
                formatWith(session, retryOnDisconnect = true)?.let { return@future it }
            } else {
                session.close()
            }
        }
        formatWith(HeadlessSlangSession.start(executable, root, project.name, settings))
    }

    private fun executableRevision(executable: String): DiskRevision? {
        val path = Path.of(executable)
        if (!path.isAbsolute || "unix" !in path.fileSystem.supportedFileAttributeViews()) return null

        return try {
            DiskRevision.read(path, followLinks = true)?.takeIf { it.regularFile && it.canReuseBytes }
        } catch (_: IOException) {
            null
        }
    }

    private fun takeIdle(): IdleSession? {
        val previous = synchronized(lock) {
            idle.also { idle = null }
        }
        previous?.expiration?.cancel()
        return previous
    }

    private fun retain(configuration: Configuration, session: HeadlessSlangSession): Boolean = synchronized(lock) {
        if (disposed || idle != null) return@synchronized false

        val entry = IdleSession(configuration, session)
        idle = entry
        entry.expiration = scope.launch(Dispatchers.IO) {
            delay(formattingIdleTimeout)
            val expired = synchronized(lock) {
                if (idle !== entry) return@launch
                idle = null
                entry.session
            }
            expired.close()
        }
        true
    }

    override fun dispose() {
        synchronized(lock) { disposed = true }
        takeIdle()?.session?.close()
    }

    suspend fun formatSource(
        source: String,
        ranges: List<TextRange>,
        service: TextDocumentService,
        document: TextDocumentIdentifier,
        options: FormattingOptions,
        capabilities: ServerCapabilities,
    ): String {
        val full = enabled(capabilities.documentFormattingProvider)
        val partial = enabled(capabilities.documentRangeFormattingProvider)
        val lines by lazy(LazyThreadSafetyMode.NONE) { ProtocolTextLines(source) }

        fun convert(reply: List<TextEdit>?): List<Edit> = reply.orEmpty().map { edit ->
            val start = lines.offsetOrNull(edit.range.start)
            val end = lines.offsetOrNull(edit.range.end)
            check(start != null && end != null && start <= end) {
                SlangBundle.message("formatting.invalid.edit")
            }
            Edit(start, end, edit.newText)
        }

        var fullEdits: List<Edit>? = null
        var fullEditsByStart: TreeMap<Int, MutableList<Edit>>? = null
        val replacements = linkedSetOf<Edit>()
        val insertions = mutableMapOf<Int, MutableSet<List<String>>>()
        val context = currentCoroutineContext()
        for (range in ranges) {
            context.ensureActive()
            val selection = range.takeUnless { it.startOffset == 0 && it.endOffset == source.length }
            val protocolRange = selection?.let {
                val start = lines.position(it.startOffset)
                val end = lines.position(it.endOffset)
                require(start != null && end != null && it.startOffset <= it.endOffset) {
                    SlangBundle.message("formatting.invalid.range")
                }
                Range(start, end)
            }
            val result = if (protocolRange != null && partial) {
                val params = DocumentRangeFormattingParams(document, options, protocolRange)
                convert(service.rangeFormatting(params).await()).asSequence()
            } else {
                check(full) { "Slang language server does not support formatting this range" }
                val reply = fullEdits ?: convert(service.formatting(DocumentFormattingParams(document, options)).await()).also {
                    fullEdits = it
                }
                if (selection == null) {
                    reply.asSequence()
                } else {
                    // Keep the reply order within each start offset for tied insertions.
                    val index = fullEditsByStart ?: reply.groupByTo(TreeMap(), Edit::start).also {
                        fullEditsByStart = it
                    }
                    index.subMap(selection.startOffset, selection.endOffset).values.asSequence().flatten()
                }
            }

            val replyReplacements = mutableSetOf<Edit>()
            val replyInsertions = mutableMapOf<Int, MutableList<String>>()
            for (edit in result) {
                if (selection == null ||
                    edit.start in selection.startOffset..<selection.endOffset && edit.end <= selection.endOffset) {
                    if (edit.start == edit.end) {
                        replyInsertions.getOrPut(edit.start, ::mutableListOf).add(edit.text)
                    } else {
                        check(replyReplacements.add(edit)) { SlangBundle.message("formatting.overlapping.edits") }
                    }
                }
            }

            replacements.addAll(replyReplacements)
            for ((offset, texts) in replyInsertions) {
                insertions.getOrPut(offset, ::linkedSetOf).add(texts)
            }
        }

        val edits = replacements.toMutableList()
        for ((offset, replies) in insertions) {
            edits.add(Edit(offset, offset, mergeInsertions(replies)))
        }
        return applyEdits(source, edits)
    }

    private fun mergeInsertions(replies: Set<List<String>>): String {
        val longest = replies.maxBy { it.size }
        if (replies.all { it === longest || it.isSubsequenceOf(longest) }) {
            return longest.joinToString("")
        }

        // A contained reply is already represented by a longer reply. For the remaining replies,
        // disjoint texts can be applied in request order; a partial overlap has no established merge order.
        val seen = hashSetOf<String>()
        return buildString {
            for (reply in replies) {
                if (replies.any { it.size > reply.size && reply.isSubsequenceOf(it) }) continue

                check(reply.none(seen::contains)) { SlangBundle.message("formatting.overlapping.edits") }
                seen.addAll(reply)
                reply.joinTo(this, separator = "")
            }
        }
    }

    private fun List<String>.isSubsequenceOf(other: List<String>): Boolean {
        var next = 0
        for (text in other) {
            if (getOrNull(next) == text) next++
        }
        return next == size
    }

    private fun applyEdits(source: String, edits: List<Edit>): String {
        if (edits.isEmpty()) {
            return source
        }

        // Apply the merged insertion before a replacement at the same offset.
        val ordered = edits.sortedWith(compareBy<Edit> { it.start }.thenBy { it.end })
        val formatted = StringBuilder(source.length)
        var cursor = 0
        for ((start, end, text) in ordered) {
            check(start >= cursor) { SlangBundle.message("formatting.overlapping.edits") }
            formatted.append(source, cursor, start).append(text)
            cursor = end
        }
        return formatted.append(source, cursor, source.length).toString()
    }

    private fun enabled(capability: Either<Boolean, *>?): Boolean {
        return capability != null && (capability.isRight || capability.left == true)
    }

    private data class Edit(val start: Int, val end: Int, val text: String)
}

private val formattingIdleTimeout = 3.seconds
