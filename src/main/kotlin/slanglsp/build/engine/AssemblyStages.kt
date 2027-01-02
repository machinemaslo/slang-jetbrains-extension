package slanglsp.build.engine

import com.intellij.openapi.progress.ProgressManager
import java.nio.file.Files
import java.nio.file.Path
import slanglsp.SlangBundle.message
import slanglsp.build.targets.ShaderOutput

private val dxStages = mapOf(
    "cs" to "compute", "ps" to "fragment", "vs" to "vertex",
    "gs" to "geometry", "hs" to "hull", "ds" to "domain",
)
private val dxProfile = Regex("""(cs|ps|vs|gs|hs|ds)_5_0""")
private val metalStage = Regex("""!air\.(kernel|vertex|fragment)\s*=\s*!\{![0-9]+}""")

/** Only a single unambiguous stage declaration can contradict the requested entry. */
internal fun checkAssemblyStage(path: Path, format: ShaderOutput, requested: String): CheckOutcome {
    fun unknown() = CheckOutcome.Skipped(message("build.check.unsupported", format.id))
    if (requested !in dxStages.values || Files.size(path) > 4L * 1024 * 1024) return unknown()
    val metal = format == ShaderOutput.METALLIB_ASM
    var header = false
    var stage: String? = null
    Files.newBufferedReader(path).useLines { lines ->
        for (line in lines) {
            ProgressManager.checkCanceled()
            val text = line.trim().removeSuffix("\u0000")
            if ('\u0000' in text) return unknown()
            if (metal) {
                if (text.endsWith("file format metallib")) header = true
                if (!text.startsWith("!air.")) continue
                val name = metalStage.matchEntire(text)?.groupValues?.get(1) ?: continue
                if (stage != null) return unknown()
                stage = if (name == "kernel") "compute" else name
            } else {
                if (text.startsWith("Microsoft (R) Direct3D Shader Compiler") || text.startsWith("dcl_")) header = true
                val profile = dxProfile.matchEntire(text)?.groupValues?.get(1) ?: continue
                if (stage != null) return unknown()
                stage = dxStages[profile]
            }
        }
    }
    val actual = stage ?: return unknown()
    if (!header) return unknown()
    if (actual != requested) {
        return CheckOutcome.Rejected(format.id, message("build.check.stage.mismatch", actual, requested))
    }
    return CheckOutcome.Skipped(message("build.check.stage.only", actual))
}
