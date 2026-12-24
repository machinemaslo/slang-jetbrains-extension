package slanglsp.gpu.connections.index

import com.intellij.util.indexing.DataIndexer
import com.intellij.util.indexing.FileBasedIndex
import com.intellij.util.indexing.FileBasedIndexExtension
import com.intellij.util.indexing.FileContent
import com.intellij.util.indexing.ID
import com.intellij.util.io.EnumeratorStringDescriptor
import slanglsp.gpu.connections.hostFacts
import slanglsp.gpu.connections.shaderFacts
import slanglsp.gpu.connections.traceFacts
import slanglsp.gpu.model.ResourceFact

private val extensions = setOf("cpp", "cxx", "cc", "cppm", "ccm", "ixx", "h", "hpp", "hxx", "c", "slang")
internal val resourceIndex = ID.create<String, List<ResourceFact>>("slang.gpu.resources")
internal const val RESOURCE_KEY = "interfaces"

internal fun candidate(name: String) = name.substringAfterLast('.') in extensions || name.endsWith(".slang-gpu.tsv")

internal fun extract(name: String, text: CharSequence): List<ResourceFact> {
    if (text.length > 2_000_000) return emptyList()
    val facts = when {
        name.endsWith(".slang") -> shaderFacts(text)
        name.endsWith(".slang-gpu.tsv") -> traceFacts(text)
        else -> hostFacts(text)
    }
    return facts.takeIf(FactStorage::fits).orEmpty()
}

internal class ResourceIndex : FileBasedIndexExtension<String, List<ResourceFact>>() {
    override fun getName() = resourceIndex
    override fun getVersion() = 4
    override fun dependsOnFileContent() = true
    override fun getKeyDescriptor(): EnumeratorStringDescriptor = EnumeratorStringDescriptor.INSTANCE
    override fun getValueExternalizer() = FactStorage
    override fun getInputFilter() = FileBasedIndex.InputFilter { candidate(it.name) }

    override fun getIndexer() = DataIndexer<String, List<ResourceFact>, FileContent> { input ->
        val facts = extract(input.file.name, input.contentAsText)
        if (facts.isEmpty()) emptyMap() else mapOf(RESOURCE_KEY to facts)
    }
}
