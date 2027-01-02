package slanglsp.build

import com.intellij.openapi.application.readAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.runInEdtAndWait
import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import slanglsp.TestDependencies
import slanglsp.build.engine.outputChecks
import slanglsp.build.engine.validatorStarts
import slanglsp.build.targets.ShaderOutput
import slanglsp.build.validation.ShaderValidation
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.documentation.HoverDefinition
import slanglsp.editor.documentation.withLayout
import slanglsp.replaceAllText

@Tag("benchmark")
@Tag("validationBenchmark")
internal class ValidationBenchmarkTest {
    private fun starts(compiler: ShaderCompiler): Long = compiler.worker.requests.toLong()

    @Test
    @Timeout(3600)
    fun automaticSaveAndTyping() = runBlocking(Dispatchers.IO) {
        val fixture = NativeServerSupport.isolatedFixture("AutomaticPublication")
        runInEdtAndWait { fixture.setUp() }
        val project = fixture.project
        try {
            lateinit var file: PsiFile
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    file = fixture.addFileToProject("input.slang", "// initial\n")
                    fixture.tempDirPath
                }
                FileDocumentManager.getInstance().saveAllDocuments()
            }
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            val validation = project.service<ShaderValidation>()
            val compiler = project.service<ShaderCompiler>()
            compiler.awaitDependencies()
            val document = readAction { file.fileDocument }
            val source = file.virtualFile
            for (mode in listOf(ValidationMode.SAVE, ValidationMode.TYPING)) {
                runInEdtAndWait {
                    project.service<ShaderBuildSettings>().options = BuildOptions(validation = mode, delayMillis = 200)
                }
                val samples = mutableMapOf<String, MutableList<Long>>()
                repeat(rounds() + 1) { round ->
                    fun record(stage: String, elapsed: Long) {
                        if (round > 0) samples.getOrPut(stage) { mutableListOf() }.add(elapsed)
                    }
                    for (broken in listOf(true, false)) {
                        val case = if (broken) "invalid" else "repair"
                        val code = """
                            struct Tile { float scale; [[vk::offset(${if (broken) 0 else 64})]] float4 tint; float weight; };
                            StructuredBuffer<Tile> tiles;
                            [shader("fragment")] float shade() : SV_Target { return tiles[0].weight; }
                            // $mode $round
                        """.trimIndent()
                        val starts = starts(compiler)
                        val done = CompletableDeferred<Long>()
                        val lookup = CompletableDeferred<Long>()
                        compiler.benchmark = { if (it == "lookup") lookup.complete(System.nanoTime()) }
                        validation.benchmark = { revision, stage ->
                            if (stage == "published" && lookup.isCompleted && validation.revision.value == revision) {
                                val coverage = validation.coverage(source)
                                if (if (broken) coverage.failed == 1 else coverage.passed == 1) {
                                    done.complete(System.nanoTime())
                                }
                            }
                        }
                        val start = System.nanoTime()
                        try {
                            runInEdtAndWait {
                                WriteCommandAction.runWriteCommandAction(project) { document.replaceAllText(code) }
                                PsiDocumentManager.getInstance(project).commitDocument(document)
                                if (mode == ValidationMode.SAVE) FileDocumentManager.getInstance().saveDocument(document)
                            }
                            val end = withTimeout(15.seconds) { done.await() }
                            record("$case.total", end - start)
                            record("$case.afterLookup", end - lookup.await())
                        } finally {
                            compiler.benchmark = null
                            validation.benchmark = null
                        }
                        val issues = validation.diagnostics(source)
                        if (broken) {
                            check(issues.any { "overlap" in it.second && "spirv-val" in it.second })
                        } else {
                            check(issues.isEmpty())
                            val report = validation.results(source).single()
                            val result = checkNotNull(report.result)
                            val before = System.nanoTime()
                            checkNotNull(compiler.currentEvidence(report.target, report.variant, result))
                            record("evidence", System.nanoTime() - before)
                            val hover = System.nanoTime()
                            val layout = readAction {
                                val place = checkNotNull(file.findElementAt(code.indexOf("Tile")))
                                HoverDefinition("struct Tile").withLayout(place).layout
                            }
                            check(layout?.stride == 96L)
                            record("cachedLayoutHover", System.nanoTime() - hover)
                        }
                        check(starts(compiler) == starts + 1)
                    }
                }
                report(mode.name, samples)
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    private fun rounds() = (System.getenv("SLANG_VALIDATION_ROUNDS")?.toInt() ?: 3).also {
        require(it in 1..1000)
    }

    private fun report(name: String, measurements: Map<String, List<Long>>) {
        for ((metric, values) in measurements) {
            val sorted = values.sorted()
            fun percentile(p: Int) = sorted[(p * sorted.size - 1) / 100]
            println("Validation $name.$metric n=${values.size} p50=${percentile(50)} p95=${percentile(95)} " +
                "p99=${percentile(99)} max=${sorted.last()} raw=${values.joinToString(",")}")
        }
    }

    @Test
    @Timeout(3600)
    fun computeSafetyAcrossEdits() = runBlocking(Dispatchers.IO) {
        val fixture = NativeServerSupport.isolatedFixture("ComputeValidation")
        runInEdtAndWait { fixture.setUp() }
        val project = fixture.project
        try {
            val code = debugComputeShader(64)
            val repaired = debugComputeShader(32)
            lateinit var file: PsiFile
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    file = fixture.addFileToProject("compute.slang", code)
                    fixture.tempDirPath
                }
                project.service<ShaderBuildSettings>().options = BuildOptions(validation = ValidationMode.OFF)
                FileDocumentManager.getInstance().saveAllDocuments()
            }
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            val compiler = project.service<ShaderCompiler>()
            compiler.awaitDependencies()
            val document = readAction { file.fileDocument }
            val target = readAction { ShaderTargets.declared(file).single() }
            val variants = buildList {
                add(ShaderVariant(debugInfo = "-g2"))
                if ("naga" in outputChecks(project, ShaderOutput.WGSL, false).tools) {
                    add(ShaderVariant(target = "wgsl", profile = ""))
                }
            }
            for (variant in variants) {
                val measurements = mutableMapOf<String, MutableList<Long>>()
                repeat(rounds() + 1) { round ->
                    val unsafe = round % 2 == 0
                    val text = if (unsafe) code else repaired
                    runInEdtAndWait {
                        WriteCommandAction.runWriteCommandAction(project) { document.replaceAllText("$text// $round\n") }
                    }
                    for (case in listOf("edit", "hit")) {
                        val requests = starts(compiler)
                        val validators = validatorStarts
                        val start = System.nanoTime()
                        val result = compiler.compile(target, variant, validation = true)
                        val elapsed = System.nanoTime() - start
                        check(result.outcome == ValidationOutcome.VERIFIED) { result.log }
                        check(("32–63" in result.log) == unsafe) { "${variant.target} $case $round: ${result.log}" }
                        val edit = case == "edit"
                        check(starts(compiler) - requests == if (edit) 1L else 0L)
                        val tools = if (variant.target == "wgsl") 2L else 1L
                        check(validatorStarts - validators == if (edit) tools else 0L)
                        if (round > 0) measurements.getOrPut("$case.total") { mutableListOf() }.add(elapsed)
                    }
                }
                report("compute.${variant.target}", measurements)
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    @Timeout(3600)
    fun requestThroughPublication() = runBlocking(Dispatchers.IO) {
        val rounds = rounds()
        val fixture = NativeServerSupport.isolatedFixture("ValidationBenchmark")
        runInEdtAndWait { fixture.setUp() }
        val project = fixture.project
        val sources = linkedMapOf<String, PsiFile>()
        val sizes = mapOf(
            "tiny" to 0, "small" to 8, "typical" to 48, "large" to 256,
            "shared" to 1, "variants" to 1, "complex" to 1, "stress" to 1,
        )
        try {
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    repeat(256) {
                        fixture.addFileToProject("part$it.slangh", "#define PART$it $it\n")
                    }
                    for ((name, count) in sizes) {
                        sources[name] = fixture.addFileToProject("$name.slang", shader(name, count))
                    }
                    fixture.tempDirPath
                }
                project.service<ShaderBuildSettings>().options = BuildOptions(validation = ValidationMode.OFF)
                FileDocumentManager.getInstance().saveAllDocuments()
            }
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            val compiler = project.service<ShaderCompiler>()
            val validation = project.service<ShaderValidation>()
            compiler.awaitDependencies()
            val allocations = ManagementFactory.getThreadMXBean() as ThreadMXBean
            check(allocations.isThreadAllocatedMemoryEnabled)
            for ((name, file) in sources) {
                val targets = readAction { ShaderTargets.declared(file) }
                check(targets.size == if (name == "shared") 32 else 1)
                val document = readAction { checkNotNull(FileDocumentManager.getInstance().getDocument(file.virtualFile)) }
                val original = document.text
                val measurements = mutableMapOf<String, MutableList<Long>>()
                repeat(rounds + 1) { round ->
                    fun record(case: String, stage: String, value: Long) {
                        if (round == 0) {
                            if (stage == "total") println("Validation warmup $name.$case ns=$value")
                            return
                        }
                        measurements.getOrPut("$case.$stage") { mutableListOf() }.add(value)
                    }
                    val target = targets[round % targets.size]
                    val variant = if (name == "variants") ShaderVariant(defines = listOf("QUALITY=$round")) else ShaderVariant()
                    for (case in listOf("edit", "hit", "error")) {
                        val marks = linkedMapOf<String, Long>()
                        val done = CompletableDeferred<Unit>()
                        val starts = starts(compiler)
                        val before = allocations.totalThreadAllocatedBytes
                        val start = System.nanoTime()
                        fun stamp(stage: String) {
                            check(marks.put(stage, System.nanoTime()) == null) { "Duplicate $stage" }
                        }
                        if (case != "hit") {
                            runInEdtAndWait {
                                WriteCommandAction.runWriteCommandAction(project) {
                                    val suffix = if (case == "error") "\nuint broken = missing$round();\n" else "\n// $round\n"
                                    document.replaceAllText(original + suffix)
                                }
                            }
                        }
                        stamp("editOrReuse")
                        val request = validation.beginExplicit(target, variant)
                        stamp("begin")
                        compiler.benchmark = ::stamp
                        val result = try {
                            compiler.compile(target, variant, validation = true)
                        } finally {
                            compiler.benchmark = null
                        }
                        stamp("return")
                        val expected = validation.revision.value + 1
                        validation.benchmark = { revision, stage ->
                            if (revision == expected) {
                                stamp(stage)
                                if (stage == "published") done.complete(Unit)
                            }
                        }
                        try {
                            validation.finishExplicit(request, result)
                            withTimeout(10.seconds) { done.await() }
                        } finally {
                            validation.benchmark = null
                        }
                        val bytes = allocations.totalThreadAllocatedBytes - before
                        check(validation.revision.value == expected)
                        check(starts(compiler) - starts == if (case == "hit") 0L else 1L)
                        val diagnostics = validation.diagnostics(target.file)
                        val errors = validation.variantErrors(target.file)
                        if (case == "error") {
                            check(result.outcome == ValidationOutcome.SOURCE_ERROR && "edt" in marks)
                            if (name == "variants") {
                                check(diagnostics.isEmpty() && errors.any {
                                    it.variant == variant && "missing$round" in it.issue.message
                                }) { result.log }
                            } else {
                                check(diagnostics.any { "missing$round" in it.first.message }) { result.log }
                            }
                        } else {
                            check(result.outcome == ValidationOutcome.VERIFIED && result.evidenceId != 0L) { result.log }
                            check(result.inputs.size == sizes.getValue(name) + 1 && diagnostics.isEmpty() && errors.isEmpty())
                            check(("validator" in marks) == (case == "edit"))
                        }
                        var previous = start
                        for ((stage, time) in marks) {
                            record(case, stage, time - previous)
                            previous = time
                        }
                        record(case, "total", previous - start)
                        record(case, "jvmAllocatedBytes", bytes)
                    }
                }
                // Cancellation tears down a worker. Keep cold starts out of warm edit measurements.
                repeat(rounds + 1) { round ->
                    val target = targets.last()
                    val variant = ShaderVariant()
                    val starts = starts(compiler)
                    val job = async { compiler.compile(target, variant, validation = true) }
                    withTimeout(10.seconds) {
                        while (starts(compiler) == starts && job.isActive) delay(1.milliseconds)
                    }
                    check(job.isActive && starts(compiler) > starts)
                    val cancel = System.nanoTime()
                    job.cancelAndJoin()
                    check(job.isCancelled)
                    if (round > 0) measurements.getOrPut("cancel.join") { mutableListOf() }.add(System.nanoTime() - cancel)
                }
                report(name, measurements)
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}

internal fun debugComputeShader(limit: Int) = buildString {
    append("\n".repeat(2400))
    appendLine("RWStructuredBuffer<uint> outputData;")
    appendLine("groupshared uint values[32];")
    appendLine("[shader(\"compute\")] [numthreads(64,1,1)]")
    appendLine("void dispatchMain(uint i : SV_GroupIndex) {")
    repeat(18) { appendLine("    if (i < 32) values[i] = i + $it;") }
    appendLine("    if (i < $limit) values[i] = i + 1;")
    appendLine("    GroupMemoryBarrierWithGroupSync();")
    appendLine("    outputData[i] = values[i & 31];")
    appendLine("}")
}

private fun shader(name: String, count: Int) = buildString {
    repeat(count) { appendLine("#include \"part$it.slangh\"") }
    appendLine("RWStructuredBuffer<uint> data;")
    if (name == "complex") appendLine("T identity<T>(T value) { return value; }")
    repeat(if (name == "shared") 32 else 1) { entry ->
        appendLine("[shader(\"compute\")] [numthreads(1,1,1)]")
        appendLine("void run$entry(uint3 tid : SV_DispatchThreadID) {")
        appendLine("uint x = tid.x;")
        if (name == "complex") appendLine("x = identity<uint>(x);")
        if (name == "variants") appendLine("x += QUALITY;")
        if (name == "stress") repeat(512) { appendLine("if (x == ${it}u) x ^= ${it + 3}u;") }
        appendLine("data[tid.x] = x + ${entry}u;")
        appendLine("}")
    }
}
