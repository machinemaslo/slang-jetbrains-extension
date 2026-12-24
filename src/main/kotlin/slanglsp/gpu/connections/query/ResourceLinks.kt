package slanglsp.gpu.connections.query

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import org.jetbrains.annotations.TestOnly
import slanglsp.analysis.WeightedCache
import slanglsp.gpu.connections.index.StaticIndex
import slanglsp.gpu.model.CaptureReference
import slanglsp.gpu.model.Confidence
import slanglsp.gpu.model.Endpoint
import slanglsp.gpu.model.Evidence
import slanglsp.gpu.model.Link
import slanglsp.gpu.model.Origin
import slanglsp.gpu.model.Reason
import slanglsp.gpu.runtime.RuntimeFile
import slanglsp.gpu.runtime.RuntimeIndex
import slanglsp.gpu.runtime.binding
import slanglsp.renderdoc.CaptureRegistry

@Service(Service.Level.PROJECT)
internal class ResourceLinks(project: Project, scope: CoroutineScope) : Disposable {
    private val runtime = project.service<RuntimeIndex>()
    private val registry = project.service<CaptureRegistry>()
    private val publisher = lazy { StaticIndex(project, this, scope) }

    @get:TestOnly
    val indexForTests get() = publisher.value

    private val resolutions = AtomicLong()

    @get:TestOnly
    val destinationLookups get() = resolutions.get()

    private class Combined(
        val static: Map<Int, Set<Link>>,
        val observed: RuntimeFile?,
        val probable: Boolean,
        val links: Map<Int, Set<Link>>,
    )

    private val combined = WeightedCache<String, Combined>(4L * 1024 * 1024, 512)

    fun observations(path: String?) = runtime.file(path)

    fun protectedOffsets(path: String?) = runtime.protectedOffsets(path)

    fun resource(reference: CaptureReference) = runtime.snapshot.fragments[reference.capture]?.takeIf {
        it.digest == reference.digest && it.refresh == reference.refresh
    }?.byResource?.get(reference.access.resource)

    // Reflection only corroborates the local descriptor. It cannot establish a relationship or raise its confidence.
    private fun supportingEvidence(row: Link): Set<Evidence> = buildSet {
        for (endpoint in listOf(row.producer, row.consumer)) {
            add(Evidence(Origin.DECLARATION, Confidence.UNKNOWN, Reason.DECLARED_ADDRESS, endpoint.path,
                declaration = endpoint.key))
        }
        val reference = row.runtime ?: return@buildSet
        val fragment = runtime.snapshot.fragments[reference.capture] ?: return@buildSet
        if (reference.digest != fragment.digest || reference.refresh != fragment.refresh) return@buildSet
        val event = fragment.byEvent[reference.read] ?: return@buildSet
        val access = event.accesses.getOrNull(reference.access.ordinal) ?: return@buildSet
        val shader = fragment.frame.shaders[access.shader] ?: return@buildSet
        if (shader.binding(access)?.name == row.consumer.fact.name && fragment.versions.verifiedMatch(access.shader) != null) {
            add(Evidence(Origin.COMPILER, Confidence.VERIFIED, Reason.REFLECTED_LAYOUT, row.consumer.path,
                capture = reference, declaration = row.consumer.key))
        }
    }

    fun declaration(file: PsiFile, offset: Int): Endpoint? {
        val path = file.virtualFile?.path ?: return null
        val snapshot = publisher.value.snapshot
        if (path !in snapshot.hidden) {
            snapshot.graph.declaration(path, offset)?.let { return it }
        }
        val row = observations(path)?.links?.get(offset)?.firstOrNull() ?: return null
        return if (row.outgoing) row.producer else row.consumer
    }

    fun targets(file: PsiFile): Map<Int, Set<Link>> {
        val path = file.virtualFile?.path ?: return emptyMap()
        val snapshot = publisher.value.snapshot
        val observed = observations(path)
        val probable = registry.state.probable
        val static = if (path in snapshot.hidden) emptyMap() else snapshot.graph.targets(path)
        combined[path]?.let {
            if (it.static === static && it.observed === observed && it.probable == probable) return it.links
        }
        val captured = observed?.links.orEmpty()
        if (static.isEmpty() && captured.isEmpty()) {
            combined.remove(path)
            return emptyMap()
        }
        val result = buildMap {
            for (offset in static.keys + captured.keys) {
                fun visible(row: Link) = row.evidence.current && (row.verified ||
                    probable && row.evidence.confidence == Confidence.PROBABLE)
                val local = static[offset].orEmpty().filter(::visible)
                val remaining = local.toMutableSet()
                val rows = linkedSetOf<Link>()
                for (row in captured[offset].orEmpty().filter(::visible)) {
                    val supporting = local.filter {
                        it.producer.key == row.producer.key && it.consumer.key == row.consumer.key &&
                            it.producer.fact.address == row.producer.fact.address &&
                            it.consumer.fact.address == row.consumer.fact.address && it.originatesFrom(row.runtime)
                    }
                    remaining.removeAll(supporting.toSet())
                    rows.add(row.copy(corroboration = supportingEvidence(row) + supporting.map { it.evidence }))
                }
                remaining.mapTo(rows) { it.copy(corroboration = supportingEvidence(it)) }
                if (rows.isNotEmpty()) put(offset, rows.toSet())
            }
        }
        combined.put(path, Combined(static, observed, probable, result), 256L + result.values.sumOf { it.size * 768L })
        return result
    }

    private fun Link.originatesFrom(capture: CaptureReference?): Boolean {
        if (capture == null || evidence.origin != Origin.TRACE || capture.transfers.isNotEmpty()) return false
        val access = capture.access
        return view == "${access.resource}/mip${access.mip}/layer${access.layer}/events${capture.writer?.event}-${access.event}"
    }

    fun file(endpoint: Endpoint): VirtualFile? {
        resolutions.incrementAndGet()
        val path = endpoint.path
        val snapshot = publisher.value.snapshot
        val target = observations(path)?.file ?: snapshot.files[path]?.takeUnless { path in snapshot.hidden }
        return target?.takeIf { it.isValid && it.path == path }
    }

    override fun dispose() {
        if (publisher.isInitialized()) publisher.value.clear()
        combined.clear()
    }
}
