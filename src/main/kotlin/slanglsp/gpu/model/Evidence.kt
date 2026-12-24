package slanglsp.gpu.model

internal enum class Confidence { UNKNOWN, PROBABLE, VERIFIED }
internal enum class Origin { DECLARATION, INFERENCE, COMPILER, TRACE, CAPTURE }
internal enum class Reason { DECLARED_ADDRESS, REFLECTED_LAYOUT, HOST_BINDING, EXACT_TRACE, DIRECT, COPY, CANDIDATE_SOURCE, UNCERTAIN_ACCESS }

internal data class CaptureAccess(
    val event: Long,
    val ordinal: Int,
    val resource: String,
    val stage: String,
    val address: Address?,
    val view: String,
    val mip: Long,
    val mips: Long,
    val layer: Long,
    val layers: Long,
    val offset: Long,
    val size: Long,
    val aspect: String,
)

internal data class CaptureReference(
    val capture: String,
    val digest: String,
    val refresh: Long,
    val access: CaptureAccess,
    val generation: Int?,
    val writer: CaptureAccess? = null,
    val transfers: List<Pair<CaptureAccess, CaptureAccess>> = emptyList(),
) {
    val read get() = access.event
    val copies get() = transfers.map { it.first.event }
}

internal data class Evidence(
    val origin: Origin,
    val confidence: Confidence,
    val reason: Reason,
    val path: String,
    val current: Boolean = true,
    val capture: CaptureReference? = null,
    val declaration: DeclarationKey? = null,
)

/** A route has the same evidence in both indexes. Confidence belongs to this route alone. */
internal data class Link(
    val producer: Endpoint,
    val consumer: Endpoint,
    val view: String,
    val evidence: Evidence,
    val outgoing: Boolean,
    val corroboration: Set<Evidence> = emptySet(),
) {
    val source get() = if (outgoing) producer.fact else consumer.fact
    val target get() = if (outgoing) consumer else producer
    val runtime get() = evidence.capture
    val verified get() = evidence.current && evidence.confidence == Confidence.VERIFIED
}
