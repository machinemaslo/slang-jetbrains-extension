package slanglsp.highlighting.branches

import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.ExternalAnnotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.colors.CodeInsightColors
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.psi.PsiFile
import slanglsp.analysis.ProjectTrust
import slanglsp.compiler.Compiler
import slanglsp.language.PreprocessorDirectives
import slanglsp.settings.project.ProjectSettings

/** Editor-only: the platform coalesces external annotators after typing and cancels obsolete passes. */
internal class InactiveBranchAnnotator : ExternalAnnotator<InactiveBranchAnnotator.Input, InactiveBranchAnnotator.Input>() {
    class Input(val file: PsiFile, val document: Document, val text: CharSequence, val entry: BranchHighlights.Entry)

    override fun collectInformation(file: PsiFile, editor: Editor, hasErrors: Boolean): Input? {
        if (editor.isDisposed) return null

        val virtual = file.virtualFile ?: return null
        val document = editor.document
        val stamp = document.modificationStamp
        val text = document.immutableCharSequence
        if (!virtual.isInLocalFileSystem || '#' !in text || !ProjectTrust.isTrusted(file.project) ||
            document.modificationStamp != stamp) return null
        val path = virtual.toNioPath().normalize()
        val cache = file.project.service<BranchHighlights>()
        val entry = synchronized(cache) {
            if (editor.isDisposed) return null

            cache.entry(file, stamp, path)
        }
        return Input(file, document, text, entry)
    }

    override fun doAnnotate(input: Input): Input? {
        val file = input.file
        val entry = input.entry
        val cache = file.project.service<BranchHighlights>()
        if (!ProjectTrust.isTrusted(file.project)) return null
        if (cache.cached(entry) != null) return input
        val text = input.text
        val directives = PreprocessorDirectives.scan(input.document, entry.stamp, input.text).completeDirectives
        val probe = directives?.let { BranchProbe.create(text, entry.path, it) }
        if (probe == null) {
            cache.publish(file, entry, emptyList())
            return input
        }
        try {
            val compiler = Compiler.forProject(file.project, entry.path, entry.settings)
            val includes = ProbeIncludes(cache.headers)
            val before = cache.revision()
            val ready = directives.none { it.name == "include" } ||
                includes.collect(entry.path, text, directives, compiler.searchPaths)
            if (!cache.watch(file, entry, includes, before)) return null
            val ranges = if (ready) includes.run(compiler, entry.path, text, probe) else emptyList()
            cache.publish(file, entry, ranges)
            return input
        } catch (cancelled: ProcessCanceledException) {
            throw cancelled
        } catch (failure: Exception) {
            LOG.debug("Inactive Slang branches unavailable for ${entry.path}", failure)
            return null
        }
    }

    override fun apply(file: PsiFile, result: Input?, holder: AnnotationHolder) {
        if (result == null || result.document.modificationStamp != result.entry.stamp ||
            ProjectSettings.getInstance(file.project).sourceAnalysisSettings() != result.entry.settings) return
        val cache = file.project.service<BranchHighlights>()
        if (!cache.current(file, result.entry)) return
        for (range in cache.cached(result.entry).orEmpty()) {
            holder.newSilentAnnotation(HighlightSeverity.INFORMATION).range(range)
                .textAttributes(CodeInsightColors.NOT_USED_ELEMENT_ATTRIBUTES).create()
        }
    }

    private companion object {
        val LOG = Logger.getInstance(InactiveBranchAnnotator::class.java)
    }
}
