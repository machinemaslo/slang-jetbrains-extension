package slanglsp.build.engine

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.HexFormat
import slanglsp.SlangBundle.message
import slanglsp.analysis.sha256
import slanglsp.build.ShaderResult
import slanglsp.build.ShaderDiagnostic
import slanglsp.build.ShaderTarget
import slanglsp.build.ShaderVariant
import slanglsp.build.ValidationOutcome
import slanglsp.build.targets.ShaderOutput
import slanglsp.build.targets.spirvMinorVersion
import slanglsp.editor.inspections.synchronization.sourceSafety
import slanglsp.gpu.validation.MAX_INTERFACE_BYTES
import slanglsp.gpu.validation.PipelineArtifact
import slanglsp.gpu.validation.directx.directXBufferLayouts
import slanglsp.gpu.validation.hasPipelineDecoder
import slanglsp.gpu.validation.readPipelineArtifact
import slanglsp.gpu.validation.safety.ComputeSafety
import slanglsp.gpu.validation.safety.SourceLines
import slanglsp.gpu.validation.safety.computeSafety
import slanglsp.gpu.validation.safety.dxilSafety
import slanglsp.gpu.validation.safety.generatedGroup

private const val MAX_CHECK_BYTES = 16L * 1024 * 1024
private val linkedStages = setOf("vertex", "fragment")
private val spirvVersion = Regex("""(?m)^; Version: 1\.([0-6])\r?$""")
private val spirvError = Regex("""(?im)^error: (?:line \d+|[0-9]+:|Invalid (?:SPIR-V|magic|instruction|binary)|[^\n]*overlap)""")
private val dxError = Regex("""(?im)^.*?(?:validation failed|invalid (?:dxil|bitcode|container)|:\d+:\d+: error:)""")
private val dxAssemblyError = Regex("""(?im)^(?:shader: |assembly failed\.)""")
private val llvmError = Regex("""(?im)^.*?(?:input module is broken|broken module found|does not dominate all uses|invalid operand)""")
private val ptxError = Regex("""(?im)^ptxas [^\n]*line \d+;?\s*(?:fatal|error)""")
private val ptxArchitecture = Regex("""(?m)^[ \t]*\.target[ \t]+(sm_[0-9]{2,3}[af]?)(?:[ \t]*,.*)?[ \t]*\r?$""")

/** The decoder may use a scratch binary while the build keeps its original source or assembly. */
private class CheckedOutput(
    val outcome: CheckOutcome,
    val path: Path,
    val format: ShaderOutput,
    val minor: Int? = null,
    val group: ComputeSafety? = null,
    val retryAnalysis: Boolean = false,
)

private fun Path.header(): String = Files.newInputStream(this).use {
    String(it.readNBytes(4096), Charsets.US_ASCII)
}

private fun OutputChecks.validate(
    project: Project,
    format: ShaderOutput,
    binary: Path,
    target: ShaderTarget,
    variant: ShaderVariant,
    reflect: Boolean,
): CheckedOutput {
    var group: ComputeSafety? = null
    fun result(outcome: CheckOutcome) = CheckedOutput(outcome, binary, format, group = group)
    fun skipped() = result(CheckOutcome.Skipped(message("build.check.unsupported", format.id)))
    if (Files.size(binary) > MAX_CHECK_BYTES) return result(CheckOutcome.Skipped(message("build.check.large")))
    val file = binary.fileName.toString()
    val directory = binary.parent
    fun run(name: String, command: CheckCommand) = verify(project, name, binary, command)
    fun analyzeProduct(accepted: CheckOutcome.Accepted, product: Path): CheckedOutput {
        // The source validator has already accepted the output. Failure of this optional
        // step only withholds analysis. Retry transient failures on the next request.
        val arguments = if (format == ShaderOutput.GLSL) {
            listOf("--target-env", "vulkan1.2", product.fileName.toString())
        } else {
            // Naga's intermediate has no Vulkan environment contract.
            listOf(product.fileName.toString())
        }
        val verified = try {
            if (Files.size(product) > 262144) return result(accepted)
            run("spirv-val", CheckCommand(arguments, spirvError))
        } catch (_: IOException) {
            return CheckedOutput(accepted, binary, format, group = group, retryAnalysis = true)
        }
        return when (verified) {
            is CheckOutcome.Accepted -> CheckedOutput(accepted, product, ShaderOutput.SPIRV, group = group)
            is CheckOutcome.Skipped -> CheckedOutput(accepted, binary, format, group = group, retryAnalysis = verified.retry)
            is CheckOutcome.Rejected -> result(accepted)
        }
    }
    val outcome = when (format) {
        ShaderOutput.SLANG_VM -> checkVmContainer(binary)
        ShaderOutput.DXBC_ASM, ShaderOutput.METALLIB_ASM -> checkAssemblyStage(binary, format, target.stage)
        ShaderOutput.SPIRV_ASM, ShaderOutput.DXIL_ASM -> {
            val spirv = format == ShaderOutput.SPIRV_ASM
            val output = if (spirv) ShaderOutput.SPIRV else ShaderOutput.DXIL
            val destination = directory.resolve("assembled.${output.suffix}")
            val assembled = if (spirv) {
                val version = spirvVersion.find(binary.header())?.groupValues?.get(1) ?: return skipped()
                run("spirv-as", CheckCommand(
                    listOf("--target-env", "spv1.$version", file, "-o", destination.fileName.toString()), spirvError, destination,
                ))
            } else {
                run("dxa", CheckCommand(listOf(file, "-o=${destination.fileName}"), dxAssemblyError, destination))
            }
            if (assembled !is CheckOutcome.Accepted) return result(assembled)
            return validate(project, output, destination, target, variant, reflect)
        }
        ShaderOutput.SPIRV -> {
            val version = Files.newInputStream(binary).use { spirvMinorVersion(it.readNBytes(20)) }
            // Permit optional scalar layouts. Device feature availability is a separate contract.
            val env = if (version == 6) "vulkan1.3" else "vulkan1.2"
            val check = run("spirv-val", CheckCommand(listOf("--target-env", env, "--scalar-block-layout", file), spirvError))
            return CheckedOutput(check, binary, format, version)
        }
        ShaderOutput.DXIL -> run("dxv", CheckCommand(listOf(file, "-o=verified.dxil"), dxError, directory.resolve("verified.dxil")))
        ShaderOutput.DXBC -> run("fxc", CheckCommand(listOf("/dumpbin", file), dxError))
        ShaderOutput.LLVM_SHADER_IR -> run("opt", CheckCommand(listOf("-passes=verify", "-disable-output", file), llvmError))
        ShaderOutput.PTX -> {
            val arch = ptxArchitecture.find(binary.header())?.groupValues?.get(1) ?: return skipped()
            run("ptxas", CheckCommand(
                listOf("--gpu-name=$arch", file, "-o", "verified.cubin"), ptxError, directory.resolve("verified.cubin"),
            ))
        }
        ShaderOutput.METALLIB -> run("xcrun", CheckCommand(
            listOf("-sdk", "macosx", "metal-objdump", "--disassemble", file), Regex("""(?im)^.*error:.*invalid.*metallib"""),
        ))
        else -> {
            val tool = sourceTool(format) ?: return skipped()
            val compute = target.stage == "compute"
            val translate = compute && format == ShaderOutput.WGSL && "spirv-val" in tools
            val command = sourceCheck(format, binary, target, variant, prelude) { source ->
                if (translate || compute && variant.limits().any { it > 0 }) {
                    group = generatedGroup(format.id, target.entry, source)
                }
            } ?: return skipped()
            if (format == ShaderOutput.CPP && reflect && Files.size(binary) <= MAX_INTERFACE_BYTES) {
                // Syntax-only mode can leave the global parameter block uninstantiated.
                val args = listOf("-Xclang", "-fdump-record-layouts", "-S", "-emit-llvm", "-o", "layout.ll") +
                    (command.arguments - "-fsyntax-only")
                val dump = CheckCommand(args, command.rejection, directory.resolve("layout.ll"))
                return result(verify(project, tool, binary, dump, dumpRecords = true))
            }
            if (translate && group != null) {
                val product = directory.resolve("checked.spv")
                val translated = run(tool, CheckCommand(listOf(file, "checked.spv"), command.rejection, product))
                when (translated) {
                    is CheckOutcome.Accepted -> return analyzeProduct(translated, product)
                    is CheckOutcome.Rejected -> return result(translated)
                    // Only an inconclusive writer failure needs a validation-only invocation.
                    is CheckOutcome.Skipped -> if (!translated.retry) return result(translated)
                }
            }
            val check = if (compute && format == ShaderOutput.HLSL) {
                val arguments = buildList {
                    addAll(command.arguments.dropLast(1))
                    if (variant.debugInfo in setOf("-g1", "-g2", "-g3")) addAll(listOf("-Zi", "-Qembed_debug"))
                    addAll(listOf("-Fc", "checked.list", file))
                }
                run(tool, CheckCommand(arguments, command.rejection, command.product))
            } else if (compute && format == ShaderOutput.GLSL && variant.debugInfo in setOf("-g1", "-g2", "-g3")) {
                run(tool, CheckCommand(listOf("-g") + command.arguments, command.rejection, command.product))
            } else run(tool, command)
            if (compute && check is CheckOutcome.Accepted && command.product != null) {
                if (format == ShaderOutput.GLSL && "spirv-val" in tools) {
                    return analyzeProduct(check, command.product)
                }
                if (format == ShaderOutput.HLSL) return CheckedOutput(check, command.product, ShaderOutput.DXIL, group = group)
            }
            if (check !is CheckOutcome.Accepted || target.stage !in linkedStages) return result(check)
            val product = command.product ?: return result(check)
            return when (format) {
                ShaderOutput.GLSL -> CheckedOutput(check, product, ShaderOutput.SPIRV)
                ShaderOutput.HLSL -> CheckedOutput(check, product, ShaderOutput.DXIL)
                else -> result(check)
            }
        }
    }
    return result(outcome)
}

/** Shared by manual builds, every explicit variant and the automatic validation scheduler. */
internal fun OutputChecks.checkOutput(
    project: Project,
    format: ShaderOutput,
    binary: Path,
    target: ShaderTarget,
    variant: ShaderVariant,
    compiled: ShaderResult,
    reflect: Boolean,
    timing: ((String) -> Unit)? = null,
): ShaderResult {
    val checked = try {
        validate(project, format, binary, target, variant, reflect)
    } catch (_: IOException) {
        CheckedOutput(CheckOutcome.Skipped(message("build.check.incomplete", format.id), retry = true), binary, format)
    }
    timing?.invoke("validator")
    val outcome = checked.outcome
    val summary = when (outcome) {
        is CheckOutcome.Accepted -> message("build.check.accepted", format.id, outcome.tool)
        is CheckOutcome.Rejected -> message("build.check.rejected", format.id, outcome.tool, outcome.reason)
        is CheckOutcome.Skipped -> outcome.reason
    }
    fun log(checks: String) = if (compiled.log.isBlank()) checks else "${compiled.log}\n$checks"
    if (outcome is CheckOutcome.Rejected) {
        return compiled.copy(
            outcome = ValidationOutcome.ARTIFACT_REJECTED,
            diagnostics = compiled.diagnostics + target.outputDiagnostic(summary, error = true),
            log = log(summary), checkSummary = summary,
        )
    }
    val diagnostics = compiled.diagnostics.toMutableList()
    val analysis = mutableListOf<String>()
    // Native prelude headers have transitive SDK dependencies outside Slang's depfile.
    var retry = prelude != null || checked.retryAnalysis || outcome is CheckOutcome.Skipped && outcome.retry
    var digest: String? = null
    // Decode before scratch cleanup, even when no stages are selected for comparison.
    val artifact = try {
        val compute = outcome is CheckOutcome.Accepted && target.stage == "compute"
        if (compute && variant.limits().any { it > 0 }) {
            val group = if (format == ShaderOutput.PTX && Files.size(binary) <= 262144) {
                generatedGroup(format.id, target.entry, Files.readString(binary))
            } else checked.group
            group?.limits(variant)?.forEach {
                diagnostics.add(target.outputDiagnostic(it, error = false))
            }
        }
        if (hasPipelineDecoder(checked.format.id) && Files.size(checked.path) <= MAX_INTERFACE_BYTES) {
            decode(project, target, format, binary, checked, reflect, { retry = true }) { bytes, listing ->
                if (compute && (checked.format == ShaderOutput.SPIRV || checked.format == ShaderOutput.DXIL)) {
                    target.analyzeCompute(bytes, variant, diagnostics, analysis, compiled, checked.format, listing)
                }
                // Use the exact decoder input. A validator product cannot identify its source artifact.
                if (format == ShaderOutput.DXIL || format == ShaderOutput.SPIRV) {
                    digest = HexFormat.of().formatHex(sha256(bytes))
                }
            }
        } else null
    } catch (_: IOException) {
        retry = true
        null
    }
    val requested = variant.profile.removePrefix("spirv_1_").toIntOrNull()
    if (checked.minor != null && requested != null && checked.minor > requested) {
        val warning = message("build.requirements.shader.model", "spirv_1_${checked.minor}", variant.profile)
        diagnostics.add(target.outputDiagnostic(warning, error = false))
    }
    if (artifact is PipelineArtifact.DirectX && !artifact.validatorProduct && outcome is CheckOutcome.Accepted) {
        artifact.module.higherProfile(variant.profile)?.let { emitted ->
            val warning = message("build.requirements.shader.model", emitted, variant.profile)
            diagnostics.add(target.outputDiagnostic(warning, error = false))
        }
    }
    // Validation cache entries retain the check summary, excluding compiler output and file details.
    // Include artifact findings here because some backends have no source locations to publish.
    val checks = if (analysis.isEmpty()) summary else analysis.joinToString("\n", prefix = "$summary\n")
    return compiled.copy(
        outputDigest = digest,
        diagnostics = diagnostics, log = log(checks), shaderInterface = artifact, checkSummary = checks,
        outcome = if (outcome is CheckOutcome.Accepted) ValidationOutcome.VERIFIED else ValidationOutcome.COMPILED,
        retryCheck = retry,
    )
}

private fun ShaderTarget.analyzeCompute(
    bytes: ByteArray,
    variant: ShaderVariant,
    diagnostics: MutableList<ShaderDiagnostic>,
    analysis: MutableList<String>,
    compiled: ShaderResult,
    product: ShaderOutput,
    listing: String?,
) {
    val files = compiled.inputs.filter { it.isInLocalFileSystem }.associateBy { it.toNioPath().toString() }
    val path = file.toNioPath().toString()
    val sources = if (variant.target == "wgsl" || variant.debugInfo.isEmpty() || variant.debugInfo == "-g0") emptyMap() else runReadActionBlocking {
        val documents = FileDocumentManager.getInstance()
        var remaining = 1048576
        buildMap {
            for ((name, input) in files) {
                val document = documents.getCachedDocument(input) ?: continue
                if (document.textLength > minOf(remaining, 262144)) continue
                remaining -= document.textLength
                put(name, SourceLines(document.text))
            }
        }
    }
    val dxil = product == ShaderOutput.DXIL
    val result = if (dxil) dxilSafety(bytes, entry, listing, path) else computeSafety(bytes, entry, path, sources, listing)
    if (result == null) return
    for (warning in result.limits(variant)) {
        if (diagnostics.none { it.message == warning }) diagnostics.add(outputDiagnostic(warning, error = false))
    }
    if (result.findings.isEmpty()) return
    val independent by lazy { sources[path]?.text?.let(::sourceSafety).orEmpty() }
    val backend = when (variant.target) {
        "glsl" -> "GLSL → SPIR-V"
        "wgsl" -> "WGSL → Naga SPIR-V"
        "hlsl" -> "HLSL → DXIL"
        else -> if (dxil) "DXIL" else "SPIR-V"
    }
    for (finding in result.findings) {
        val text = message("safety.artifact", backend, finding.details)
        analysis.add(text)
        val name = finding.sourcePath ?: path
        val input = files[name] ?: continue
        val lines = sources[name] ?: continue
        val content = lines.text
        val offset = when {
            finding.sourcePath != null -> finding.offset
            finding.sourceLine != null -> independent.singleOrNull {
                it.kind == finding.kind && it.details == finding.details && lines.line(it.offset) == finding.sourceLine
            }?.offset ?: continue
            finding.offset >= 0 && finding in independent -> finding.offset
            else -> continue
        }
        if (offset !in content.indices) continue
        val line = lines.line(offset)
        val column = offset - lines.start(line) + 1
        var end = offset
        while (end < content.length && (content[end].isLetterOrDigit() || content[end] == '_')) end++
        diagnostics.add(ShaderDiagnostic(
            input, line, column, text, false, line, column + (end - offset).coerceAtLeast(1),
            code = "${product.name}_${finding.kind.name}",
        ))
    }
}

private fun OutputChecks.decode(
    project: Project,
    target: ShaderTarget,
    format: ShaderOutput,
    binary: Path,
    checked: CheckedOutput,
    reflect: Boolean,
    retry: () -> Unit,
    onBinary: (ByteArray, String?) -> Unit,
): PipelineArtifact? {
    val compute = target.stage == "compute" && checked.outcome is CheckOutcome.Accepted
    val dxc = tools["dxc"]?.takeIf { reflect || compute }
    val definitions = when (format) {
        // Reassembly strips resource names. Use only this listing's own DXC definitions.
        ShaderOutput.DXIL_ASM if checked.outcome is CheckOutcome.Accepted && Files.size(binary) <= MAX_LAYOUT_REPORT ->
            Files.readString(binary)
        ShaderOutput.DXIL if dxc != null -> {
            val dump = dxc.runCheck(project, binary.parent, listOf("-dumpbin", checked.path.fileName.toString()), MAX_LAYOUT_REPORT)
            if (dump == null || dump.exit != 0) retry()
            dump?.takeIf { it.exit == 0 && !it.truncated }?.text
        }
        else -> null
    }
    val listing = when (format) {
        ShaderOutput.HLSL if compute -> {
            val file = binary.resolveSibling("checked.list")
            if (Files.isRegularFile(file) && Files.size(file) <= MAX_LAYOUT_REPORT) Files.readString(file) else null
        }
        ShaderOutput.GLSL if compute && Files.size(binary) <= 262144 -> Files.readString(binary)
        else -> definitions
    }
    val layouts = definitions?.takeIf { reflect || format == ShaderOutput.DXIL_ASM }?.let { directXBufferLayouts(it, slangNames = true) }
    val records = (checked.outcome as? CheckOutcome.Accepted)?.layoutDump
    val entry = if (format == ShaderOutput.GLSL) "main" else target.entry
    if (compute && format != checked.format && format in setOf(ShaderOutput.GLSL, ShaderOutput.HLSL, ShaderOutput.WGSL)) {
        // Consume the validator product only for safety. It cannot own the shader's emitted interface.
        val bytes = Files.newInputStream(checked.path).use { it.readNBytes(MAX_INTERFACE_BYTES + 1) }
        if (bytes.size <= MAX_INTERFACE_BYTES) onBinary(bytes, listing)
        return if (format == ShaderOutput.WGSL) readPipelineArtifact(binary, format.id, entry, target.stage) else null
    }
    return readPipelineArtifact(
        checked.path, checked.format.id, entry, target.stage, layouts, records,
        validatorProduct = format == ShaderOutput.GLSL || format == ShaderOutput.HLSL,
        onBinary = { onBinary(it, listing) },
    )
}
