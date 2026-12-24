package slanglsp.renderdoc

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.psi.PsiFile
import com.intellij.testFramework.runInEdtAndWait
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.rendergraph.GraphModel
import slanglsp.editor.rendergraph.GraphScene
import slanglsp.gpu.model.Confidence
import slanglsp.gpu.runtime.RuntimeFragment
import slanglsp.gpu.runtime.RuntimeIndex
import slanglsp.gpu.graph.FrameNode
import slanglsp.gpu.graph.NodeId
import slanglsp.gpu.graph.OperationKind
import slanglsp.gpu.graph.frameGraph

internal fun Project.awaitCapture(path: String) = runBlocking {
    val index = service<RuntimeIndex>()
    withTimeout(30.seconds) {
        index.snapshots.first { path in it.fragments }.fragments.getValue(path)
    }
}

internal fun awaitCaptureUi(ready: () -> Boolean) = runBlocking {
    withTimeout(10.seconds) {
        var displayed = false
        while (!displayed) {
            delay(30.milliseconds)
            runInEdtAndWait { displayed = ready() }
        }
    }
}

/** Separate project and registry per scenario, including when a replay or UI assertion fails. */
internal fun withExtendedCapture(test: ExtendedCapture.() -> Unit) {
    val directory = Path.of(System.getenv("SLANG_RENDERDOC_FIXTURE"))
    val shaders = listOf("resolve.frag", "tonemap.frag", "fill.comp", "blend.frag").associate { name ->
        "$name.slang" to Files.readString(directory.resolve("$name.slang"))
    }
    val fixture = NativeServerSupport.isolatedFixture("ExtendedFrame")
    runInEdtAndWait { fixture.setUp() }
    try {
        val project = fixture.project
        runInEdtAndWait {
            TrustedProjects.setProjectTrusted(project, true)
            ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
            for ((file, text) in shaders) {
                fixture.addFileToProject(file, text)
            }
        }
        val registry = project.service<CaptureRegistry>()
        fun projectFiles() = Files.walk(Path.of(fixture.tempDirPath)).use { it.toList().toSet() }
        val originals = projectFiles()
        val capture = Path.of(System.getenv("SLANG_RENDERDOC_EXTENDED"))
        val path = runBlocking(Dispatchers.IO) {
            registry.importCapture(capture, project.shaderConfiguration(), refresh = true).revision.path
        }
        ExtendedCapture(project, path, project.awaitCapture(path), directory).test()
        assertEquals(originals, projectFiles())
    } finally {
        runInEdtAndWait { fixture.tearDown() }
    }
}

internal class ExtendedCapture(
    val project: Project,
    val path: String,
    val fragment: RuntimeFragment,
    val directory: Path,
) {
    val graph = fragment.versions
    val diagram = frameGraph(graph)
    val passes = diagram.nodes.values.filterIsInstance<FrameNode.Pass>()
    val scene = GraphScene(GraphModel(diagram, fragment))
    val writes = scene.inspections.cards.values.map { it.request }.filterNot { it.before }
    val overwritten by lazy { writes.groupBy { it.resource }.values.single { it.size == 4 }.sortedBy { it.event } }
    val clears = passes.filter { it.kind == OperationKind.CLEAR }.sortedBy { it.event.id }
    val rectangle get() = clears.last()
    val dispatch by lazy { passes.single { it.kind == OperationKind.COMPUTE } }
    val written by lazy { diagram.outgoing.getValue(dispatch.id).single().to }
    val constants by lazy { diagram.incoming.getValue(dispatch.id) }
    val pushEdge by lazy { constants.single { it.access.evidence == "PushConstants" } }
    val inline by lazy { constants.single { it.access.evidence == "InlineUniform" } }
    val cards by lazy { listOf(pushEdge.from, inline.from, written).map(scene.cards::getValue) }
    val preview by lazy { checkNotNull(cards.last().binding?.preview) }
    val output get() = overwritten[1]

    fun inspect(query: ReplayQuery) = runBlocking(Dispatchers.IO) {
        project.service<TexturePreviews>().inspect(path, fragment.digest, query)
    }

    fun bufferSample() = checkNotNull(inspect(checkNotNull(preview.request)).page).bytes

    fun loadImages(requests: List<ImageRequest> = writes) = runBlocking(Dispatchers.IO) {
        requests.chunked(IMAGE_BATCH).fold(emptyMap<ImageRequest, Preview>()) { result, batch ->
            result + project.service<TexturePreviews>().load(path, fragment.digest, batch)
        }
    }
}

internal fun withDiscoveredCapture(temp: Path, test: DiscoveredCapture.() -> Unit) {
    val directory = Path.of(System.getenv("SLANG_RENDERDOC_FIXTURE"))
    val resolve = Files.readString(directory.resolve("resolve.frag.slang"))
    val tonemap = Files.readString(directory.resolve("tonemap.frag.slang"))
    val root = temp.toRealPath()
    val fixture = NativeServerSupport.isolatedFixture("CaptureDiscovery")
    runInEdtAndWait { fixture.setUp() }
    val project = fixture.project
    val locations = service<CaptureLocations>()
    try {
        lateinit var source: PsiFile
        lateinit var target: PsiFile
        runInEdtAndWait {
            TrustedProjects.setProjectTrusted(project, true)
            ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
            source = fixture.addFileToProject("remote/resolve.frag.slang", resolve)
            target = fixture.addFileToProject("remote/tonemap.frag.slang", tonemap)
        }
        val capture = root.resolve("new.rdc")
        locations.set(project, root, true)
        Files.copy(Path.of(System.getenv("SLANG_RENDERDOC_CAPTURE")), capture)
        DiscoveredCapture(project, capture, source, target, project.awaitCapture(capture.toString())).test()
    } finally {
        locations.set(project, root, false)
        runInEdtAndWait { fixture.tearDown() }
    }
}

internal class DiscoveredCapture(
    val project: Project,
    val capture: Path,
    val source: PsiFile,
    val target: PsiFile,
    val fragment: RuntimeFragment,
) {
    val path = capture.toString()
    val graph = fragment.versions
    val diagram = frameGraph(graph)
    val scene = GraphScene(GraphModel(diagram, fragment))
    val writes = diagram.outgoing.getValue(NodeId.Operation(8))
    val emission = writes.single { it.confidence == Confidence.VERIFIED }.to as NodeId.Version
    val thumbnail = scene.inspections.cards.getValue(emission).request
    val selectedImage = thumbnail.copy(large = true)
    val items = scene.inspections.cards.values.map { it.request } + selectedImage
    val previews = project.service<TexturePreviews>()

    fun loadImages() = runBlocking(Dispatchers.IO) { previews.load(path, fragment.digest, items) }
}
