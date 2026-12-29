package slanglsp.gpu.connections.query

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.LowMemoryWatcher
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import java.lang.ref.WeakReference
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
        observed: RuntimeFile?,
        val probable: Boolean,
        links: Map<Int, Set<Link>>,
    ) {
        private val reference = observed?.let { WeakReference(it) }
        // Transfer evidence resolves ordinals against its frame. Never pin a retired capture.
        private val retained = links.takeUnless { rows ->
            rows.values.any { bucket -> bucket.any { it.runtime?.transferPath != null } }
        }
        private val borrowed = if (retained == null) WeakReference(links) else null
        val links get() = retained ?: borrowed?.get()
        fun matches(file: RuntimeFile?) = if (file == null) reference == null else reference?.get() === file
    }

    private val combined = WeightedCache<String, Combined>(4L * 1024 * 1024, 512)

    init {
        LowMemoryWatcher.register({ combined.clear() }, this)
    }

    fun observations(path: String?) = runtime.file(path)

    fun protectedOffsets(path: String?) = runtime.protectedOffsets(path)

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

    fun declarations(file: PsiFile, offset: Int): List<Endpoint> {
        val path = file.virtualFile?.path ?: return emptyList()
        val snapshot = publisher.value.snapshot
        val local = if (path in snapshot.hidden) emptyList() else snapshot.graph.declarations(path, offset)
        val fileRows = observations(path) ?: return local
        val rows = fileRows.links[offset]
        val observed = fileRows.endpoints[offset].orEmpty()
        if (rows == null && observed.isEmpty()) return local
        return buildList {
            addAll(local)
            addAll(observed)
            rows?.representatives()?.mapTo(this) { if (it.outgoing) it.producer else it.consumer }
        }.distinctBy { it.key }
    }

    fun relationships(file: PsiFile, offset: Int): Set<Link> {
        val links = targets(file)
        links[offset]?.let { return it }
        return buildSet {
            for (site in declarations(file, offset)) {
                for (row in links[site.fact.offset].orEmpty()) {
                    val local = if (row.outgoing) row.producer else row.consumer
                    if (local.key == site.key) add(row)
                }
            }
        }
    }

    fun targets(file: PsiFile): Map<Int, Set<Link>> {
        val path = file.virtualFile?.path ?: return emptyMap()
        val snapshot = publisher.value.snapshot
        val observed = observations(path)
        val probable = registry.state.probable
        val static = if (path in snapshot.hidden) emptyMap() else snapshot.graph.targets(path)
        combined[path]?.let {
            if (it.static === static && it.matches(observed) && it.probable == probable) it.links?.let { links -> return links }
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
                val remaining = static[offset].orEmpty().filterTo(linkedSetOf(), ::visible)
                val traces = if (offset in captured && remaining.isNotEmpty()) {
                    remaining.asSequence().filter { it.evidence.origin == Origin.TRACE }.groupBy { it.view }
                } else emptyMap()
                val rows = linkedSetOf<Link>()
                for (row in captured[offset]?.representatives() ?: emptyList()) {
                    if (!visible(row)) continue
                    val view = if (traces.isEmpty()) null else row.runtime?.traceView()
                    val supporting = traces[view].orEmpty().filter {
                        it.producer.key == row.producer.key && it.consumer.key == row.consumer.key &&
                            it.producer.fact.address == row.producer.fact.address &&
                            it.consumer.fact.address == row.consumer.fact.address
                    }
                    for (link in supporting) remaining.remove(link)
                    rows.add(row.copy(corroboration = supportingEvidence(row) + supporting.map { it.evidence }))
                }
                remaining.mapTo(rows) { it.copy(corroboration = supportingEvidence(it)) }
                if (rows.isNotEmpty()) put(offset, rows)
            }
        }
        combined.put(path, Combined(static, observed, probable, result), 256L + result.values.sumOf { it.size * 768L })
        return result
    }

    private fun CaptureReference.traceView() = if (transferPath != null) null else
        "${access.resource}/mip${access.mip}/layer${access.layer}/events${writer?.event}-${access.event}"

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
