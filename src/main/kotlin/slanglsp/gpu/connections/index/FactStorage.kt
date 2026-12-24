package slanglsp.gpu.connections.index

import com.intellij.util.io.DataExternalizer
import java.io.DataInput
import java.io.DataOutput
import java.io.IOException
import slanglsp.gpu.model.Access
import slanglsp.gpu.model.Address
import slanglsp.gpu.model.Attachment
import slanglsp.gpu.model.BoundSet
import slanglsp.gpu.model.DescriptorWrite
import slanglsp.gpu.model.Location
import slanglsp.gpu.model.Pipeline
import slanglsp.gpu.model.ResourceFact
import slanglsp.gpu.model.ShaderFact
import slanglsp.gpu.model.TraceFact
import slanglsp.gpu.model.Use

/** Tags are independent of enum order. Bound aggregate allocations even for a corrupt index. */
internal object FactStorage : DataExternalizer<List<ResourceFact>> {
    private const val MAX_ROWS = 100_000
    private const val MAX_TEXT = 8_000_000

    fun fits(rows: List<ResourceFact>): Boolean {
        if (rows.size > MAX_ROWS) return false
        var remaining = MAX_TEXT
        var uses = MAX_ROWS
        fun fits(vararg fields: String): Boolean = fields.all {
            remaining -= it.length
            it.length <= 4096 && remaining >= 0
        }
        return rows.all {
            when (it) {
                is ShaderFact -> {
                    uses -= it.uses.size
                    uses >= 0 && fits(it.name, it.entry, it.stage, it.scope, it.digest) &&
                        it.uses.all { use -> fits(use.mode.name) }
                }
                is Pipeline -> fits(it.name)
                is Location -> true
                is Attachment -> fits(it.view)
                is BoundSet -> fits(it.name, it.pipeline)
                is DescriptorWrite -> fits(it.view, it.set)
                is TraceFact -> fits(it.resource, it.path, it.entry, it.digest)
            }
        }
    }

    override fun save(out: DataOutput, value: List<ResourceFact>) = with(out) {
        require(fits(value))
        writeInt(value.size)
        for (row in value) {
            when (row) {
                is ShaderFact -> {
                    writeByte(1)
                    writeUTF(row.name)
                    writeUTF(row.entry)
                    writeUTF(row.stage)
                    writeUTF(row.scope)
                    address(row.address)
                    writeInt(row.offset)
                    writeUTF(row.digest)
                    writeInt(row.uses.size)
                    for ((offset, mode) in row.uses) {
                        writeInt(offset)
                        writeUTF(mode.name)
                    }
                    writeInt(row.occurrence)
                }
                is Pipeline -> {
                    writeByte(2)
                    writeUTF(row.name)
                    writeInt(row.outputs)
                }
                is Location -> {
                    writeByte(3)
                    writeInt(row.location)
                    writeInt(row.attachment)
                }
                is Attachment -> {
                    writeByte(4)
                    writeUTF(row.view)
                    writeInt(row.index)
                }
                is BoundSet -> {
                    writeByte(5)
                    writeUTF(row.name)
                    writeInt(row.set)
                    writeUTF(row.pipeline)
                }
                is DescriptorWrite -> {
                    writeByte(6)
                    writeUTF(row.view)
                    writeInt(row.binding)
                    writeUTF(row.set)
                }
                is TraceFact -> {
                    writeByte(7)
                    writeUTF(row.resource)
                    writeUTF(row.path)
                    writeUTF(row.entry)
                    writeUTF(row.digest)
                    address(row.address)
                }
            }
        }
    }

    private fun DataOutput.address(value: Address) {
        when (value) {
            is Address.Color -> {
                writeByte(1)
                writeInt(value.location)
                writeInt(value.index ?: -1)
            }
            is Address.Vulkan -> {
                writeByte(2)
                writeInt(value.set)
                writeInt(value.binding)
                writeInt(value.element ?: -1)
            }
            is Address.Register -> {
                writeByte(3)
                writeChar(value.kind.code)
                writeInt(value.space)
                writeInt(value.index)
                writeInt(value.element ?: -1)
            }
            Address.PushConstants -> writeByte(4)
        }
    }

    override fun read(input: DataInput): List<ResourceFact> = with(input) {
        var remaining = MAX_TEXT
        var uses = MAX_ROWS
        fun invalid(): Nothing = throw IOException("Invalid GPU resource index")
        fun text(): String {
            val value = readUTF()
            remaining -= value.length
            if (value.length > 4096 || remaining < 0) invalid()
            return value
        }
        fun count(limit: Int) = readInt().takeIf { it in 0..limit } ?: invalid()
        fun element(): Int? = when (val value = readInt()) {
            -1 -> null
            in 0..Int.MAX_VALUE -> value
            else -> invalid()
        }
        fun address() = when (readUnsignedByte()) {
            1 -> Address.Color(count(Int.MAX_VALUE), element())
            2 -> Address.Vulkan(count(Int.MAX_VALUE), count(Int.MAX_VALUE), element())
            3 -> Address.Register(readChar(), count(Int.MAX_VALUE), count(Int.MAX_VALUE), element())
            4 -> Address.PushConstants
            else -> invalid()
        }
        List(count(MAX_ROWS)) {
            when (readUnsignedByte()) {
                1 -> ShaderFact(text(), text(), text(), text(), address(), count(2_000_000), text(), List(count(uses)) {
                    uses--
                    val offset = count(2_000_000)
                    val mode = text()
                    Use(offset, Access.entries.firstOrNull { it.name == mode } ?: invalid())
                }, count(MAX_ROWS))
                2 -> Pipeline(text(), readInt())
                3 -> Location(readInt(), readInt())
                4 -> Attachment(text(), readInt())
                5 -> BoundSet(text(), readInt(), text())
                6 -> DescriptorWrite(text(), readInt(), text())
                7 -> TraceFact(text(), text(), text(), text(), address())
                else -> invalid()
            }
        }
    }
}
