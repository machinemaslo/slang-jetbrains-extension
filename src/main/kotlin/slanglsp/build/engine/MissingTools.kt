package slanglsp.build.engine

import slanglsp.SlangBundle.message
import slanglsp.build.ShaderDiagnostic

private val loadFailure = Regex("""failed to load downstream compiler '([a-z-]+)'""")
private val missingCompiler = Regex("""could not find a suitable pass-through compiler for '([a-z-]+)'\.""")

private fun ShaderDiagnostic.missingTool(): String? {
    if (!error || file != null) return null
    val pattern = when (code) {
        "E00100" -> loadFailure
        "E52002" -> missingCompiler
        else -> return null
    }
    return pattern.matchEntire(message)?.groupValues?.get(1)
}

// Slang may report the loader error, its library probes and a pass-through error for one failure.
internal fun diagnoseMissingTools(diagnostics: List<ShaderDiagnostic>): List<ShaderDiagnostic> {
    val failures = diagnostics.mapIndexedNotNull { index, issue ->
        issue.missingTool()?.let { index to it }
    }
    if (failures.isEmpty()) return diagnostics

    // The same versioned Slang library supplies glslang, spirv-dis and spirv-opt.
    val groups = failures.groupBy { (_, tool) ->
        if (tool == "spirv-dis" || tool == "spirv-opt") "glslang" else tool
    }
    val result = diagnostics.toMutableList<ShaderDiagnostic?>()
    for ((compiler, group) in groups) {
        val remedy = when (compiler) {
            "dxc" -> message("build.engine.missing.dxc")
            "fxc" -> message("build.engine.missing.fxc")
            "nvrtc" -> message("build.engine.missing.nvrtc")
            "llvm" -> message("build.engine.missing.llvm")
            "metal" -> message("build.engine.missing.metal")
            "tint" -> message("build.engine.missing.tint")
            "glslang" -> message("build.engine.missing.glslang", group.map { it.second }.distinct().joinToString())
            else -> continue
        }
        val notes = group.flatMap { (index, _) -> diagnostics[index].notes }.filterNot {
            it.file == null && it.code == "E99996" && it.message.startsWith("failed to load dynamic library '")
        }
        val first = group.first().first
        result[first] = diagnostics[first].copy(message = remedy, notes = notes.distinct())
        for ((index, _) in group.drop(1)) result[index] = null
    }
    return result.filterNotNull()
}
