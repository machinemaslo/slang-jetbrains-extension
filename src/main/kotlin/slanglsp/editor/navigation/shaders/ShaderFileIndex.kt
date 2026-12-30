package slanglsp.editor.navigation.shaders

import com.intellij.openapi.progress.ProgressManager
import com.intellij.util.indexing.DataIndexer
import com.intellij.util.indexing.DefaultFileTypeSpecificInputFilter
import com.intellij.util.indexing.FileBasedIndex
import com.intellij.util.indexing.FileBasedIndexExtension
import com.intellij.util.indexing.FileContent
import com.intellij.util.indexing.ID
import com.intellij.util.io.DataExternalizer
import com.intellij.util.io.DataInputOutputUtil
import com.intellij.util.io.EnumeratorStringDescriptor
import com.intellij.util.io.IOUtil
import java.io.DataInput
import java.io.DataOutput
import slanglsp.language.CodeToken
import slanglsp.language.ModuleDirectives
import slanglsp.language.ShaderEntryPoint
import slanglsp.language.SlangFileType
import slanglsp.language.SourceDeclarations

internal val shaderIndex = ID.create<String, List<ShaderSymbol>>("slang.shader.symbols")

internal class ShaderFileIndex : FileBasedIndexExtension<String, List<ShaderSymbol>>() {
    override fun getName() = shaderIndex
    override fun getVersion() = 2
    override fun dependsOnFileContent() = true
    override fun traceKeyHashToVirtualFileMapping() = true
    override fun getInputFilter(): FileBasedIndex.InputFilter = DefaultFileTypeSpecificInputFilter(SlangFileType)
    override fun getKeyDescriptor(): EnumeratorStringDescriptor = EnumeratorStringDescriptor.INSTANCE
    override fun getValueExternalizer(): DataExternalizer<List<ShaderSymbol>> = ShaderSymbolStorage

    override fun getIndexer() = DataIndexer<String, List<ShaderSymbol>, FileContent> { input ->
        shaderPostings(input.fileName, input.contentAsText)
    }
}

internal enum class ShaderKind { ENTRY, MODULE, IMPLEMENTATION }

internal data class ShaderSymbol(
    val kind: ShaderKind,
    val name: String,
    val offset: Int,
    val line: Int,
    val module: String?,
    val stages: List<String>,
) {
    fun searchNames(fileName: String): Set<String> = buildSet {
        add(fileName)
        module?.let(::add)
        for (stage in stages) {
            add(stage)
            // SourceDeclarations normalizes these Slang spellings.
            when (stage) {
                "fragment" -> add("pixel")
                "amplification" -> add("task")
                "hull" -> add("tesscontrol")
                "domain" -> add("tesseval")
            }
        }
        add(name)
    }
}

/** Keep every occurrence of a key, including same-named entries in different conditional branches. */
internal fun shaderPostings(
    fileName: String,
    text: CharSequence,
    entries: List<ShaderEntryPoint>? = null,
): Map<String, List<ShaderSymbol>> {
    val postings = mutableMapOf<String, MutableList<ShaderSymbol>>()
    var position = 0
    var line = 1

    fun record(kind: ShaderKind, name: String, offset: Int, module: String?, stages: List<String>) {
        ProgressManager.checkCanceled()
        while (position < offset) {
            if (text[position++] == '\n') line++
        }
        val symbol = ShaderSymbol(kind, name, offset, line, module, stages)
        for (key in symbol.searchNames(fileName)) {
            postings.getOrPut(key) { mutableListOf() }.add(symbol)
        }
    }

    // Reuse the header parser's validation and retain the source token it consumed before the semicolon.
    val declarations = SourceDeclarations(text)
    var operand: CodeToken? = null
    val tokens = declarations.tokens().onEach { if (it.text != ";") operand = it }
    val header = ModuleDirectives.header(tokens.iterator())?.takeIf { it.name.isNotBlank() }
    if (header != null) {
        val token = checkNotNull(operand)
        val start = if (token.text.startsWith('"')) {
            maxOf(1, token.text.lastIndexOf('/') + 1)
        } else {
            token.text.lastIndexOf('.') + 1
        }
        val kind = if (header.primary) ShaderKind.MODULE else ShaderKind.IMPLEMENTATION
        record(kind, header.name, token.start + start, null, emptyList())
    }

    for ((name, offset, stages) in entries ?: declarations.entryPoints()) {
        record(ShaderKind.ENTRY, name, offset, header?.name, stages)
    }
    return postings
}

internal object ShaderSymbolStorage : DataExternalizer<List<ShaderSymbol>> {
    override fun save(out: DataOutput, value: List<ShaderSymbol>) {
        DataInputOutputUtil.writeINT(out, value.size)
        for ((kind, name, offset, line, module, stages) in value) {
            out.writeByte(kind.ordinal)
            IOUtil.writeUTF(out, name)
            DataInputOutputUtil.writeINT(out, offset)
            DataInputOutputUtil.writeINT(out, line)
            IOUtil.writeUTF(out, module.orEmpty())
            DataInputOutputUtil.writeINT(out, stages.size)
            for (stage in stages) IOUtil.writeUTF(out, stage)
        }
    }

    override fun read(input: DataInput): List<ShaderSymbol> = List(DataInputOutputUtil.readINT(input)) {
        ShaderSymbol(
            ShaderKind.entries[input.readUnsignedByte()],
            IOUtil.readUTF(input),
            DataInputOutputUtil.readINT(input),
            DataInputOutputUtil.readINT(input),
            IOUtil.readUTF(input).ifEmpty { null },
            List(DataInputOutputUtil.readINT(input)) { IOUtil.readUTF(input) },
        )
    }
}
