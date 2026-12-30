package slanglsp.editor.documentation

import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import slanglsp.SlangBundle.message
import slanglsp.build.ShaderTarget
import slanglsp.build.effectiveVariant
import slanglsp.build.targets.ShaderOutput
import slanglsp.editor.navigation.isSlangIdentifier
import slanglsp.language.adjacentCodeToken
import slanglsp.language.filePresentation
import slanglsp.settings.project.ProjectSettings

/** Source facts are cached with the declaration. Only implicit storage depends on the active recipe. */
internal data class ShaderStorage(val label: String, val payload: String? = null, val implicitEntry: ShaderTarget? = null)

internal fun ShaderTarget.usesDefaultPushConstants(project: Project): Boolean {
    val active = ProjectSettings.getInstance(project).activeShaderVariant()
    return effectiveVariant(project, this, active).target == ShaderOutput.SPIRV.id
}

internal fun shaderStorage(
    type: PsiElement,
    prefix: PsiElement,
    parameter: Boolean,
    buffer: Boolean,
    details: ShaderDetails,
): ShaderStorage? {
    // slangc ignores vk::push_constant on entry parameters. Their storage follows the parameter type.
    if (details.pushConstant && !parameter) {
        return ShaderStorage(message("documentation.shader.push.constant"), bufferPayload(type))
    }
    if (buffer) {
        if (parameter && !details.hasBinding && entryForParameter(prefix) == null) return null
        return ShaderStorage(message("documentation.shader.uniform.buffer"), bufferPayload(type))
    }
    if (!parameter || details.hasBinding || !prefix.textMatches("uniform")) return null
    val entry = entryForParameter(prefix) ?: return null
    if (!isPlainShaderData(type)) return null
    return ShaderStorage(message("documentation.shader.push.default"), implicitEntry = entry)
}

private fun bufferPayload(type: PsiElement): String? {
    val open = type.adjacentCodeToken()?.takeIf { it.textMatches("<") } ?: return null
    val payload = open.adjacentCodeToken()?.takeIf(::isSlangIdentifier) ?: return null
    return payload.text.takeIf { payload.adjacentCodeToken()?.textMatches(">") == true }
}

private fun entryForParameter(prefix: PsiElement): ShaderTarget? {
    val file = prefix.containingFile
    val entry = filePresentation(file).entryPoints.lastOrNull { it.offset < prefix.textOffset } ?: return null
    val stage = entry.stages.singleOrNull() ?: return null
    val function = file.findElementAt(entry.offset) ?: return null
    val open = SourceFunctionSignature.parameterList(function) ?: return null
    val close = open.shaderDelimiter("(", ")") ?: return null
    if (prefix.textOffset !in open.textRange.endOffset until close.textOffset) return null
    return ShaderTarget(file.virtualFile ?: return null, entry.name, stage, entry.offset)
}
