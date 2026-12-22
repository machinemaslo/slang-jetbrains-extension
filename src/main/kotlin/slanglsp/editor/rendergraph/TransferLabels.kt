package slanglsp.editor.rendergraph

import java.util.Locale
import slanglsp.SlangBundle.message
import slanglsp.gpu.graph.FrameNode
import slanglsp.gpu.graph.OperationKind
import slanglsp.renderdoc.AccessMode
import slanglsp.renderdoc.GpuResource
import slanglsp.renderdoc.ResourceAccess
import slanglsp.renderdoc.TransferArea

private val TransferArea.extent get() = "$width × $height"

internal fun ResourceAccess.transferRange(): String? {
    val slice = when {
        region.size > 0 -> message("graph.boundRange", region.offset, region.size)
        region.mips == 1L && region.layers > 0 -> message("graph.slice", region.mip, region.layer) +
            if (region.layers > 1) " × ${region.layers}" else ""
        else -> null
    }
    return listOfNotNull(slice, area?.let { "${it.extent} @ (${it.x}, ${it.y})" })
        .joinToString(" · ").ifBlank { null }
}

/** A transfer may cover only part of a mip. Never substitute the entire resource's dimensions. */
internal fun FrameNode.Pass.transferLines(inventory: Map<String, GpuResource>): List<String> {
    if (!transfer) return emptyList()
    val lines = mutableListOf<String>()
    if (event.command.isNotBlank()) lines.add(event.command)
    if (kind == OperationKind.CLEAR) {
        val clears = event.accesses.filter { it.evidence == "Clear" }
        val area = clears.map { it.area }.distinct().singleOrNull()
        if (area != null) {
            if (clears.none { it.partial }) {
                lines.add("${message("graph.full")} · ${area.extent}")
            } else {
                lines.add("${area.extent} @ (${area.x}, ${area.y})")
                val extents = clears.map { inventory[it.resource]?.let { data -> data.width to data.height } }
                val extent = extents.distinct().singleOrNull()
                if (extent != null && extent.first > 0 && extent.second > 0) {
                    val fraction = 100.0 * area.width / extent.first * area.height / extent.second
                    val value = String.format(Locale.ROOT, "%.3f", fraction).trimEnd('0').trimEnd('.')
                    lines.add(message("graph.clearCoverage", value))
                }
            }
        } else lines.add(message("graph.unknownArea"))
    } else {
        val src = event.accesses.singleOrNull { it.mode == AccessMode.SOURCE }
        val dst = event.accesses.singleOrNull { it.mode == AccessMode.DESTINATION }
        val sizes = listOfNotNull(src?.area?.extent, dst?.area?.extent).distinct()
        if (sizes.isNotEmpty()) {
            val format = inventory[dst?.resource]?.compactFormat().orEmpty()
            lines.add(listOf(sizes.joinToString(" → "), format).filter(String::isNotBlank).joinToString(" · "))
        } else if (dst != null && dst.region.size > 0) {
            lines.add("${dst.region.size} B")
        } else lines.add(message("graph.unknownArea"))
        if (src != null && dst != null && src.region.mips > 0 && dst.region.mips > 0) {
            lines.add(message("graph.slice", src.region.mip, src.region.layer) + " → " +
                message("graph.slice", dst.region.mip, dst.region.layer))
        }
    }
    return lines
}
