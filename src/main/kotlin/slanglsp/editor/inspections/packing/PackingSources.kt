package slanglsp.editor.inspections.packing

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.Service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import slanglsp.analysis.ProjectSlangChanges
import slanglsp.analysis.SharedAnalysis
import slanglsp.analysis.WeightedCache
import slanglsp.editor.navigation.IndexedSourceFiles
import slanglsp.language.CodeToken
import slanglsp.language.isAsciiIdentifier
import slanglsp.language.sourceTokens

/** Retain declarations, not documents or token streams. Reparse only edited files. */
@Service(Service.Level.PROJECT)
internal class PackingSources(private val project: Project) {
    private data class Version(val file: VirtualFile, val stamp: Long, val unsaved: Boolean)

    private data class Key(val revision: ProjectSlangChanges.Revision, val target: PackingTarget, val rowMajor: Boolean)
    class Snapshot(val files: Map<VirtualFile, PackingFile>, val types: PackingTypes)

    private val files = WeightedCache<Version, PackingFile>(16L * 1024 * 1024, 4096)
    private val snapshots = SharedAnalysis<Key, Snapshot>(
        keepCompleted = true, singleRevision = true,
    )

    fun snapshot(revision: ProjectSlangChanges.Revision, target: PackingTarget, rowMajor: Boolean): Snapshot =
        snapshots.compute(Key(revision, target, rowMajor)) {
            val sources = IndexedSourceFiles.inProject(project).associateWith { file ->
                ProgressManager.checkCanceled()
                val (version, overlay) = runReadActionBlocking {
                    val manager = FileDocumentManager.getInstance()
                    val document = manager.getCachedDocument(file)?.takeIf(manager::isDocumentUnsaved)
                    Version(file, document?.modificationStamp ?: file.modificationStamp, document != null) to
                        document?.immutableCharSequence
                }
                files[version] ?: run {
                    val text = overlay ?: VfsUtilCore.loadText(file)
                    PackingFile(text).also { files.put(version, it, 256L + text.length * 4L) }
                }
            }
            Snapshot(sources, PackingTypes(sources.values, target, rowMajor))
        }
}

internal data class MemberType(
    val name: String,
    val dimensions: List<Int> = emptyList(),
    val rowMajor: Boolean? = null,
    val shape: String = "",
)

internal data class Member(val type: MemberType, val offset: Int, val declaration: TextRange)
internal data class Record(val name: CodeToken, val body: Int, val members: List<Member>, val movable: Boolean)
internal data class BufferUse(val name: String, val uniform: Boolean, val layout: String?)

/** Parse only complete, movable declarations. Unknown and duplicate names remain ambiguous. */
internal class PackingFile(source: CharSequence) {
    val records = mutableListOf<Record>()
    val aliases = mutableListOf<Pair<String, MemberType>>()
    val names = mutableListOf<String>()
    val buffers = mutableListOf<BufferUse>()

    init {
        val comments = mutableListOf<Int>()
        val tokens = sourceTokens(source, includeComments = true, skipDirectiveBodies = true).filterNot {
            if (it.isComment) comments.add(it.start)
            it.isComment
        }.toList()
        val cursor = Cursor(tokens)
        for ((i, token) in tokens.withIndex()) {
            ProgressManager.checkCanceled()
            cursor.index = i + 1
            when (token.text) {
                "struct", "enum", "typealias", "class", "interface" -> {
                    val name = tokens.getOrNull(i + 1) ?: continue
                    names.add(name.text)
                    cursor.index++
                    when (token.text) {
                        "struct" -> {
                            if (!cursor.take("{")) continue
                            val members = cursor.members() ?: continue
                            val body = tokens[i + 2].end
                            val firstComment = comments.binarySearch(body).let { if (it < 0) -it - 1 else it }
                            val end = tokens[cursor.index - 1].start
                            // Keep commented structs in the dependency graph but never detach a comment.
                            val movable = firstComment == comments.size || comments[firstComment] >= end
                            records.add(Record(name, body, members, movable))
                        }
                        "enum" -> {
                            val base = if (cursor.take(":")) cursor.type() ?: continue else MemberType("int")
                            if (cursor.take("{")) aliases.add(name.text to base)
                        }
                        "typealias" -> {
                            if (!cursor.take("=")) continue
                            val type = cursor.type() ?: continue
                            if (cursor.take(";")) aliases.add(name.text to type)
                        }
                    }
                }
                "typedef" -> {
                    val type = cursor.type() ?: continue
                    val name = cursor.identifier() ?: continue
                    names.add(name)
                    val dimensions = cursor.dimensions() ?: continue
                    if (cursor.take(";")) aliases.add(name to type.copy(dimensions = dimensions + type.dimensions))
                }
                in storageBuffers, "ConstantBuffer", "ParameterBlock" -> {
                    if (!cursor.take("<")) continue
                    val type = cursor.qualifiedName() ?: continue
                    val layout = if (cursor.take(",")) cursor.qualifiedName() ?: "" else null
                    val uniform = token.text !in storageBuffers && !hasPushConstant(tokens, i)
                    buffers.add(BufferUse(type, uniform, if (cursor.take(">")) layout else ""))
                }
            }
        }
    }

    private fun hasPushConstant(tokens: List<CodeToken>, start: Int): Boolean {
        for (i in start - 1 downTo 0) {
            when (tokens[i].text) {
                ";", "{", "}" -> return false
                "push_constant" -> return true
            }
        }
        return false
    }

    private class Cursor(val tokens: List<CodeToken>) {
        var index = 0
        private val word get() = tokens.getOrNull(index)?.text

        fun take(value: String): Boolean {
            if (word != value) return false
            index++
            return true
        }

        fun identifier(): String? {
            val name = word?.takeIf { it.isAsciiIdentifier() } ?: return null
            index++
            return name
        }

        fun qualifiedName(): String? {
            var name = identifier() ?: return null
            while (word == ":" && tokens.getOrNull(index + 1)?.text == ":") {
                index += 2
                name = identifier() ?: return null
            }
            return name
        }

        fun members(): List<Member>? {
            val members = mutableListOf<Member>()
            while (!take("}")) {
                val first = tokens.getOrNull(index) ?: return null
                if (word in visibility) index++
                val type = type() ?: return null
                val name = tokens.getOrNull(index) ?: return null
                identifier() ?: return null
                val dimensions = dimensions() ?: return null
                if (!take(";")) return null
                members.add(Member(
                    type.copy(dimensions = dimensions + type.dimensions), name.start,
                    TextRange(first.start, tokens[index - 1].end),
                ))
            }
            return members.takeIf { it.isNotEmpty() }
        }

        fun type(): MemberType? {
            if (word == "unorm" || word == "snorm") index++
            val major = when {
                take("row_major") -> true
                take("column_major") -> false
                else -> null
            }
            var name = qualifiedName() ?: return null
            var shape = ""
            if (name == "vector" || name == "matrix") {
                val matrix = name == "matrix"
                if (!take("<")) return null
                name = qualifiedName() ?: return null
                if (!take(",")) return null
                shape = (count() ?: return null).toString()
                if (matrix) {
                    if (!take(",")) return null
                    shape += "x" + (count() ?: return null)
                }
                if (!take(">")) return null
            }
            return MemberType(name, dimensions() ?: return null, major, shape)
        }

        private fun count(): Int? {
            val count = word?.trimEnd('u', 'U')?.toIntOrNull()?.takeIf { it > 0 } ?: return null
            index++
            return count
        }

        fun dimensions(): List<Int>? {
            if (word != "[") return emptyList()
            val dimensions = mutableListOf<Int>()
            while (take("[")) {
                dimensions.add(count() ?: return null)
                if (!take("]")) return null
            }
            return dimensions
        }
    }
}

private val visibility = setOf("public", "private", "internal")
private val storageBuffers = setOf(
    "StructuredBuffer", "RWStructuredBuffer", "RasterizerOrderedStructuredBuffer",
    "AppendStructuredBuffer", "ConsumeStructuredBuffer",
)
