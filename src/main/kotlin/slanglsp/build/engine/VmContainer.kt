package slanglsp.build.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import slanglsp.SlangBundle.message

/** Only the version 100 envelope with an empty host function table is understood. */
internal fun checkVmContainer(path: Path): CheckOutcome {
    val tool = message("build.check.vm")
    val size = Files.size(path)
    val header = Files.newInputStream(path).use { it.readNBytes(40) }
    val data = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
    fun tag(offset: Int, text: String) = String(header, offset, 4, Charsets.US_ASCII) == text
    if (header.size < 40 || !tag(0, "SVMC") || data.getInt(4) != 100 ||
        !tag(8, "SVFN") || data.getInt(12) != 4 || data.getInt(16) != 0 || !tag(20, "SVKN")
    ) return CheckOutcome.Skipped(message("build.check.unsupported", "slangvm"))

    val kernel = data.getInt(24)
    if (kernel < 12 || kernel > size - 28 || !tag(28, "RIFF") || data.getInt(32) != kernel - 8 || !tag(36, "smod")) {
        return CheckOutcome.Rejected(tool, message("build.check.vm.invalid"))
    }
    // No claim about the semantics of the enclosed IR or the contents of optional sections.
    return CheckOutcome.Accepted(tool)
}
