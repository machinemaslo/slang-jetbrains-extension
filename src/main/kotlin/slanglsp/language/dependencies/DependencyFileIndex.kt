package slanglsp.language.dependencies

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
import slanglsp.language.SlangFileType

internal val dependencyIndex = ID.create<String, List<DependencyReference>>("slang.file.dependencies")

/** Only source facts belong here. Search paths, shadowing and defines can change without editing this file. */
internal class DependencyFileIndex : FileBasedIndexExtension<String, List<DependencyReference>>() {
    override fun getName() = dependencyIndex
    override fun getVersion() = 2
    override fun dependsOnFileContent() = true
    override fun getKeyDescriptor(): EnumeratorStringDescriptor = EnumeratorStringDescriptor.INSTANCE
    override fun getValueExternalizer(): DataExternalizer<List<DependencyReference>> = referenceExternalizer
    override fun getInputFilter(): FileBasedIndex.InputFilter = DefaultFileTypeSpecificInputFilter(SlangFileType)

    override fun getIndexer() = DataIndexer<String, List<DependencyReference>, FileContent> { input ->
        dependencyReferences(input.contentAsText)
    }
}

private val referenceExternalizer = object : DataExternalizer<List<DependencyReference>> {
    override fun save(out: DataOutput, value: List<DependencyReference>) {
        DataInputOutputUtil.writeINT(out, value.size)
        for ((kind, path, offset, conditional, length) in value) {
            out.writeByte(kind.ordinal)
            IOUtil.writeUTF(out, path)
            DataInputOutputUtil.writeINT(out, offset)
            out.writeBoolean(conditional)
            DataInputOutputUtil.writeINT(out, length)
        }
    }

    override fun read(input: DataInput): List<DependencyReference> = List(DataInputOutputUtil.readINT(input)) {
        DependencyReference(
            DependencyKind.entries[input.readUnsignedByte()],
            IOUtil.readUTF(input),
            DataInputOutputUtil.readINT(input),
            input.readBoolean(),
            DataInputOutputUtil.readINT(input),
        )
    }
}
