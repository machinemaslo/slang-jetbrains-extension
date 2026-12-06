package slanglsp.editor.completion

import com.intellij.openapi.vfs.VirtualFile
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
import com.intellij.util.io.KeyDescriptor
import java.io.DataInput
import java.io.DataOutput
import slanglsp.language.SlangFileType

/** Exact name postings, plus one entry per exporting file for broad searches. */
internal class ModuleExportFileIndex : FileBasedIndexExtension<String, ExportIndexValue>() {
    override fun getName(): ID<String, ExportIndexValue> = moduleExportsIndex

    override fun getIndexer(): DataIndexer<String, ExportIndexValue, FileContent> = DataIndexer { content ->
        buildMap {
            for (declaration in ModuleExports.declarations(content.contentAsText)) {
                putIfAbsent(declaration.name, declaration.symbol())
            }
            if (isNotEmpty()) put(EXPORTING_FILE_KEY, ExportIndexValue.File(size))
        }
    }

    override fun getKeyDescriptor(): KeyDescriptor<String> = EnumeratorStringDescriptor.INSTANCE

    override fun getValueExternalizer(): DataExternalizer<ExportIndexValue> = exportValueExternalizer

    override fun getInputFilter(): FileBasedIndex.InputFilter = DefaultFileTypeSpecificInputFilter(SlangFileType)

    override fun getVersion(): Int = 3

    override fun dependsOnFileContent(): Boolean = true
}

internal val moduleExportsIndex: ID<String, ExportIndexValue> = ID.create("slang.module.exports")

internal const val EXPORTING_FILE_KEY = ""

internal sealed interface ExportIndexValue {
    data class File(val declarations: Int) : ExportIndexValue

    data class Symbol(val module: String, val kind: ModuleExports.Kind) : ExportIndexValue {
        fun matchesFile(file: VirtualFile): Boolean = module.replace('_', '-') == file.nameWithoutExtension
    }
}

private val exportValueExternalizer = object : DataExternalizer<ExportIndexValue> {
    override fun save(out: DataOutput, value: ExportIndexValue) {
        when (value) {
            is ExportIndexValue.File -> {
                out.writeByte(0)
                DataInputOutputUtil.writeINT(out, value.declarations)
            }
            is ExportIndexValue.Symbol -> {
                out.writeByte(value.kind.ordinal + 1)
                IOUtil.writeUTF(out, value.module)
            }
        }
    }

    override fun read(input: DataInput): ExportIndexValue {
        val kind = input.readUnsignedByte()
        return if (kind == 0) {
            ExportIndexValue.File(DataInputOutputUtil.readINT(input))
        } else {
            ExportIndexValue.Symbol(IOUtil.readUTF(input), ModuleExports.Kind.entries[kind - 1])
        }
    }
}
