package slanglsp.language

import com.intellij.openapi.util.Key
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.util.CachedValue
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager

internal data class SourcePresentation(
    val module: ModuleDirectives.Header?,
    val entryPoints: List<ShaderEntryPoint>,
    val declarationKind: DeclarationKind?,
) {
    val stages: List<String> = entryPoints.flatMap(ShaderEntryPoint::stages).distinct()
}

private val SOURCE_PRESENTATION = Key.create<CachedValue<SourcePresentation>>("slang.sourcePresentation")

// Share the source scan between the icons, stage labels, and entry-point navigation.
internal fun filePresentation(file: PsiFile): SourcePresentation =
    CachedValuesManager.getCachedValue(file, SOURCE_PRESENTATION) {
        val documents = PsiDocumentManager.getInstance(file.project)
        val document = documents.getCachedDocument(file)
        val stamp = document?.modificationStamp
        val text = file.viewProvider.contents
        val scan = if (document != null && stamp != null && documents.isCommitted(document) && document.modificationStamp == stamp) {
            PreprocessorDirectives.scan(document, stamp, text)
        } else {
            PreprocessorDirectives.scan(text)
        }
        val declarations = SourceDeclarations(text, scan.directives)
        val module = ModuleDirectives.header(declarations.tokens().iterator())
        val entryPoints = declarations.entryPoints()
        val kind = if (entryPoints.isNotEmpty()) {
            DeclarationKind.ENTRY_POINT
        } else {
            declarations.singleTypeKind()
        }
        val presentation = SourcePresentation(module, entryPoints, kind)
        CachedValueProvider.Result.create(presentation, file)
    }
