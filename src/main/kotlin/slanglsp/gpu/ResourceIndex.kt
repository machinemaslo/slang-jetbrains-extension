package slanglsp.gpu

import com.intellij.util.indexing.DataIndexer
import com.intellij.util.indexing.FileBasedIndex
import com.intellij.util.indexing.FileBasedIndexExtension
import com.intellij.util.indexing.FileContent
import com.intellij.util.indexing.ID
import com.intellij.util.io.DataExternalizer
import com.intellij.util.io.EnumeratorStringDescriptor
import com.intellij.util.io.IOUtil
import java.io.DataInput
import java.io.DataOutput

private val extensions = setOf("cpp", "cxx", "cc", "cppm", "ccm", "ixx", "h", "hpp", "hxx", "c", "slang")
internal val resourceIndex = ID.create<String, List<Fact>>("slang.gpu.resources")
internal const val RESOURCE_KEY = "interfaces"

internal class ResourceIndex : FileBasedIndexExtension<String, List<Fact>>() {
    override fun getName() = resourceIndex
    override fun getVersion() = 2
    override fun dependsOnFileContent() = true
    override fun getKeyDescriptor() = EnumeratorStringDescriptor.INSTANCE
    override fun getValueExternalizer() = factStorage

    override fun getInputFilter() = FileBasedIndex.InputFilter { file ->
        file.extension in extensions || file.name.endsWith(".slang-gpu.tsv")
    }

    override fun getIndexer() = DataIndexer<String, List<Fact>, FileContent> { input ->
        val text = input.contentAsText
        val facts = when {
            text.length > 2_000_000 -> emptyList()
            input.file.extension == "slang" -> shaderFacts(text)
            input.file.name.endsWith(".slang-gpu.tsv") -> traceFacts(text)
            else -> hostFacts(text)
        }
        if (facts.isEmpty()) emptyMap() else mapOf(RESOURCE_KEY to facts)
    }
}

private val factStorage = object : DataExternalizer<List<Fact>> {
    override fun save(out: DataOutput, value: List<Fact>) {
        out.writeInt(value.size)
        for (fact in value) {
            out.writeByte(fact.kind.ordinal)
            IOUtil.writeUTF(out, fact.name)
            out.writeInt(fact.slot)
            out.writeInt(fact.set)
            IOUtil.writeUTF(out, fact.owner)
            out.writeInt(fact.offset)
            IOUtil.writeUTF(out, fact.digest)
        }
    }

    override fun read(input: DataInput): List<Fact> = List(input.readInt()) {
        Fact(
            Kind.entries[input.readUnsignedByte()], IOUtil.readUTF(input), input.readInt(),
            input.readInt(), IOUtil.readUTF(input), input.readInt(), IOUtil.readUTF(input),
        )
    }
}
