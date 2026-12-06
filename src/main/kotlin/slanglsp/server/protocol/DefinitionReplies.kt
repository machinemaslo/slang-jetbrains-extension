package slanglsp.server.protocol

import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.LocationLink
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.jsonrpc.messages.Either

internal inline fun <T : Any> mapDefinitionLocations(
    response: Either<out List<Location>, out List<LocationLink>>?,
    transform: (String, Position, Position) -> T?,
): List<T>? = when {
    response == null -> null
    response.isLeft -> response.left.mapNotNull { mapLocation(it.uri, it.range, transform) }
    else -> response.right.mapNotNull { mapLocation(it.targetUri, it.targetSelectionRange, transform) }
}

internal fun definitionLocations(response: Either<out List<Location>, out List<LocationLink>>?): List<Location>? =
    mapDefinitionLocations(response, ::location)

internal fun protocolLocation(uri: String?, range: Range?): Location? =
    mapLocation(uri, range, ::location)

private fun location(uri: String, start: Position, end: Position): Location =
    Location(uri, Range(start, end))

private inline fun <T : Any> mapLocation(
    uri: String?,
    range: Range?,
    transform: (String, Position, Position) -> T?,
): T? {
    val start = range?.start ?: return null
    val end = range.end ?: return null
    return uri?.let { transform(it, start, end) }
}
