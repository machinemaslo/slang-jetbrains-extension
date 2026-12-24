package slanglsp.gpu.model

internal data class SourceLocation(val path: String, val offset: Int)

internal sealed interface Address {
    data class Vulkan(val set: Int, val binding: Int, val element: Int?) : Address
    data class Register(val kind: Char, val space: Int, val index: Int, val element: Int?) : Address
    data class Color(val location: Int, val index: Int?) : Address
    data object PushConstants : Address
}

internal enum class Access { READ, WRITE, READ_WRITE }

internal data class Use(val offset: Int, val mode: Access)

internal sealed interface ResourceFact

internal data class ShaderFact(
    val name: String,
    val entry: String,
    val stage: String,
    val scope: String,
    val address: Address,
    val offset: Int,
    val digest: String,
    val uses: List<Use> = emptyList(),
    val occurrence: Int = 0,
) : ResourceFact {
    val range get() = offset until offset + name.length
}

internal sealed interface HostFact : ResourceFact
internal data class Pipeline(val name: String, val outputs: Int) : HostFact
internal data class Location(val location: Int, val attachment: Int) : HostFact
internal data class Attachment(val view: String, val index: Int) : HostFact
internal data class BoundSet(val name: String, val set: Int, val pipeline: String) : HostFact
internal data class DescriptorWrite(val view: String, val binding: Int, val set: String) : HostFact

internal data class TraceFact(
    val resource: String,
    val path: String,
    val entry: String,
    val digest: String,
    val address: Address,
) : ResourceFact

internal data class DeclarationKey(
    val root: String,
    val file: String,
    val entry: String,
    val stage: String,
    val scope: String,
    val symbol: String,
    val occurrence: Int,
)

internal data class Endpoint(val path: String, val fact: ShaderFact, val root: String = "") {
    val key = DeclarationKey(
        root, path.removePrefix("$root/"), fact.entry, fact.stage, fact.scope, fact.name, fact.occurrence,
    )
}
