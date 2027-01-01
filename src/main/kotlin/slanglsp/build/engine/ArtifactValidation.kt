package slanglsp.build.engine

import com.intellij.openapi.project.Project
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import slanglsp.SlangBundle.message
import slanglsp.build.ShaderResult
import slanglsp.build.ShaderTarget
import slanglsp.build.ShaderVariant
import slanglsp.build.requirements.parseTargetRequirements
import slanglsp.build.targets.ShaderOutput
import slanglsp.gpu.validation.MAX_INTERFACE_BYTES
import slanglsp.gpu.validation.directx.directXBufferLayouts
import slanglsp.gpu.validation.readPipelineArtifact

private const val MAX_CHECK_BYTES = 16L * 1024 * 1024
private val spirvVersion = Regex("""(?m)^; Version: 1\.([0-6])\r?$""")
private val spirvError = Regex("""(?im)^error: (?:line \d+|[0-9]+:|Invalid (?:SPIR-V|magic|instruction|binary)|[^\n]*overlap)""")
private val dxError = Regex("""(?im)^.*?(?:validation failed|invalid (?:dxil|bitcode|container)|:\d+:\d+: error:)""")
private val dxAssemblyError = Regex("""(?im)^(?:shader: |assembly failed\.)""")
private val llvmError = Regex("""(?im)^.*?(?:input module is broken|broken module found|does not dominate all uses|invalid operand)""")
private val ptxError = Regex("""(?im)^ptxas [^\n]*line \d+;?\s*(?:fatal|error)""")
private val ptxArchitecture = Regex("""(?m)^[ \t]*\.target[ \t]+(sm_[0-9]{2,3}[af]?)(?:[ \t]*,.*)?[ \t]*\r?$""")

/** Assembly is checked through a scratch binary; the user's assembly is never rewritten. */
private class CheckedOutput(val outcome: CheckOutcome, val path: Path, val format: ShaderOutput)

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
    fun result(outcome: CheckOutcome) = CheckedOutput(outcome, binary, format)
    fun skipped() = result(CheckOutcome.Skipped(message("build.check.unsupported", format.id)))
    if (Files.size(binary) > MAX_CHECK_BYTES) return result(CheckOutcome.Skipped(message("build.check.large")))
    val file = binary.fileName.toString()
    val directory = binary.parent
    fun run(name: String, command: CheckCommand) = verify(project, name, binary, command)
    val outcome = when (format) {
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
            val header = Files.newInputStream(binary).use { it.readNBytes(8) }
            // Permit optional scalar layouts. Device feature availability is a separate contract.
            val env = if (header.size == 8 && header[5].toInt() >= 6) "vulkan1.3" else "vulkan1.2"
            run("spirv-val", CheckCommand(listOf("--target-env", env, "--scalar-block-layout", file), spirvError))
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
            val command = sourceCheck(format, binary, target, variant, prelude) ?: return skipped()
            if (format == ShaderOutput.CPP && reflect && Files.size(binary) <= MAX_INTERFACE_BYTES) {
                // Syntax-only mode can leave the global parameter block uninstantiated.
                val args = listOf("-Xclang", "-fdump-record-layouts", "-S", "-emit-llvm", "-o", "layout.ll") +
                    (command.arguments - "-fsyntax-only")
                val dump = CheckCommand(args, command.rejection, directory.resolve("layout.ll"))
                verify(project, tool, binary, dump, dumpRecords = true)
            } else run(tool, command)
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
): ShaderResult {
    val checked = try {
        validate(project, format, binary, target, variant, reflect)
    } catch (_: IOException) {
        CheckedOutput(CheckOutcome.Skipped(message("build.check.incomplete", format.id), retry = true), binary, format)
    }
    val outcome = checked.outcome
    val summary = when (outcome) {
        is CheckOutcome.Accepted -> message("build.check.accepted", format.id, outcome.tool)
        is CheckOutcome.Rejected -> message("build.check.rejected", format.id, outcome.tool, outcome.reason)
        is CheckOutcome.Skipped -> outcome.reason
    }
    val log = listOf(compiled.log, summary).filter(String::isNotBlank).joinToString("\n")
    if (outcome is CheckOutcome.Rejected) {
        return compiled.copy(
            success = false, diagnostics = compiled.diagnostics + target.outputDiagnostic(summary, error = true),
            log = log, checkSummary = summary,
        )
    }
    val diagnostics = compiled.diagnostics.toMutableList()
    if (requirements != null) {
        val rules = parseTargetRequirements(requirements)
        if (rules == null) {
            diagnostics.add(target.outputDiagnostic(message("build.requirements.invalid", REQUIREMENTS_FILE), error = false))
        } else {
            for (issue in rules.check(binary, format.id).take(16)) {
                diagnostics.add(target.outputDiagnostic(issue.message, error = false))
            }
        }
    }
    // Native prelude headers have transitive SDK dependencies outside Slang's depfile.
    var retry = prelude != null || outcome is CheckOutcome.Skipped && outcome.retry
    val artifact = if (reflect && Files.size(checked.path) <= MAX_INTERFACE_BYTES) {
        val dxc = tools["dxc"]
        val definitions = when (format) {
            // Reassembly strips resource names. Use only this listing's own DXC definitions.
            ShaderOutput.DXIL_ASM if outcome is CheckOutcome.Accepted && Files.size(binary) <= MAX_LAYOUT_REPORT ->
                Files.readString(binary)
            ShaderOutput.DXIL if dxc != null -> {
                val dump = dxc.runCheck(project, binary.parent, listOf("-dumpbin", checked.path.fileName.toString()), MAX_LAYOUT_REPORT)
                if (dump == null || dump.exit != 0) retry = true
                dump?.takeIf { it.exit == 0 && !it.truncated }?.text
            }
            else -> null
        }
        val layouts = definitions?.let { directXBufferLayouts(it, slangNames = true) }
        val records = (outcome as? CheckOutcome.Accepted)?.layoutDump
        readPipelineArtifact(checked.path, checked.format.id, target.entry, target.stage, layouts, records)
    } else null
    return compiled.copy(
        diagnostics = diagnostics, log = log, shaderInterface = artifact, checkSummary = summary,
        checkSkipped = outcome is CheckOutcome.Skipped, retryCheck = retry,
    )
}
