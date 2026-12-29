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
import slanglsp.analysis.sourceDigest
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.navigation.gpu.CaptureChoice
import slanglsp.editor.navigation.gpu.imageRequest
import slanglsp.gpu.runtime.CapturedSite
import slanglsp.gpu.runtime.RuntimeFragment
import slanglsp.gpu.runtime.RuntimeIndex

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
internal fun withExtendedCapture(
    withBuild: Boolean = false, compiler: String? = null, test: ExtendedCapture.() -> Unit,
) {
    val directory = Path.of(System.getenv("SLANG_RENDERDOC_FIXTURE"))
    val shaders = listOf("resolve.frag", "tonemap.frag", "fill.comp", "blend.frag").associate { name ->
        "$name.slang" to Files.readString(directory.resolve("$name.slang"))
    }
    val fixture = NativeServerSupport.isolatedFixture("ExtendedFrame")
    runInEdtAndWait { fixture.setUp() }
    try {
        val project = fixture.project
        runInEdtAndWait {
            if (compiler != null) NativeServerSupport.configure(fixture, compiler)
            else {
                TrustedProjects.setProjectTrusted(project, true)
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
            }
            for ((file, text) in shaders) {
                fixture.addFileToProject(file, text)
            }
        }
        val registry = project.service<CaptureRegistry>()
        registry.mapSources(directory.toRealPath().toString().replace('\\', '/'), fixture.tempDirPath)
        // These scenarios inspect both tentative and verified graph routes, then exercise filtering.
        if (!withBuild) registry.preferences(discover = false, automatic = false, probable = true)
        val capture = Path.of(System.getenv("SLANG_RENDERDOC_EXTENDED"))
        if (withBuild) {
            val generated = directory.resolve(".slang-index/stripped.slangbuild")
            val manifest = if (Files.isRegularFile(generated)) {
                Files.readString(generated).replace(directory.toRealPath().toString().replace('\\', '/'), fixture.tempDirPath)
            } else {
                val metadata = runBlocking(Dispatchers.IO) { service<CaptureAnalysis>().inspect(capture).metadata }
                val stripped = metadata.analysis.shaders.values.single { it.stage == "Pixel" && it.sources.isEmpty() }
                val hash = sourceDigest(shaders.getValue("blend.frag.slang"))
                val file = "${fixture.tempDirPath}/blend.frag.slang"
                """
                    {"version":1,"binary":"${stripped.binary}","source":"$file","entry":"main",
                     "stage":"fragment","inputs":{"$file":"$hash"},
                     "options":["-entry","main","-target","spirv","-profile","spirv_1_5","-O3","-g0"]}
                """.trimIndent()
            }
            runInEdtAndWait {
                fixture.addFileToProject(".slang-index/release.slangbuild", manifest)
            }
        }
        fun projectFiles() = Files.walk(Path.of(fixture.tempDirPath)).use { it.toList().toSet() }
        val originals = projectFiles()
        val path = runBlocking(Dispatchers.IO) {
            registry.importCapture(capture, project.shaderConfiguration(), refresh = true).revision.path
        }
        ExtendedCapture(project, path, project.awaitCapture(path), directory).test()
        assertEquals(originals, projectFiles())
    } finally {
        runInEdtAndWait { fixture.tearDown() }
    }
}

private fun RuntimeFragment.textureWrites(path: String) = frame.events.flatMap { event ->
    event.accesses.mapIndexedNotNull { ordinal, access ->
        if (byResource[access.resource]?.kind != "Texture" ||
            access.mode != AccessMode.WRITE && access.mode != AccessMode.DESTINATION && access.evidence != "Clear"
        ) return@mapIndexedNotNull null
        CaptureChoice(this, CapturedSite(path, event.id, ordinal)).imageRequest(false)
    }
}

internal class ExtendedCapture(
    val project: Project,
    val path: String,
    val fragment: RuntimeFragment,
    val directory: Path,
) {
    val graph = fragment.versions
    val passes = fragment.frame.events
    val writes = fragment.textureWrites(path)
    val overwritten by lazy { writes.groupBy { it.resource }.values.single { it.size == 4 }.sortedBy { it.event } }
    val clears = passes.filter { event -> event.accesses.any { it.evidence == "Clear" } }
    val rectangle get() = clears.last()
    val dispatch by lazy { passes.single { "Dispatch" in it.flags } }
    val output get() = overwritten[1]

    fun inspect(query: ReplayQuery) = runBlocking(Dispatchers.IO) {
        project.service<TexturePreviews>().inspect(path, fragment.digest, query)
    }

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
        project.service<CaptureRegistry>().mapSources(
            directory.toRealPath().toString().replace('\\', '/'), source.virtualFile.parent.path,
        )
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
    val writes = fragment.textureWrites(path).filter { it.event == 8L }
    val items = writes + writes.single { it.resource == graph.connections.single().version.resource }.copy(large = true)
    val previews = project.service<TexturePreviews>()

    fun loadImages() = runBlocking(Dispatchers.IO) { previews.load(path, fragment.digest, items) }
}
