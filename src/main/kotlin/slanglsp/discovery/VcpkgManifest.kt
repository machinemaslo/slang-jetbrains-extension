package slanglsp.discovery

import com.intellij.json.psi.JsonArray
import com.intellij.json.psi.JsonElementGenerator
import com.intellij.json.psi.JsonFile
import com.intellij.json.psi.JsonObject
import com.intellij.json.psi.JsonPsiUtil
import com.intellij.json.psi.JsonStringLiteral
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.ReadonlyStatusHandler
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiManager
import com.intellij.psi.codeStyle.CodeStyleManager
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.IncorrectOperationException
import java.io.IOException
import java.nio.file.Path
import slanglsp.SlangBundle.message
import slanglsp.settings.project.ProjectSettings

private const val packageName = "shader-slang"
private const val hostDependency = """{"name": "$packageName", "host": true}"""

internal fun importVcpkgSlang(project: Project, manifest: Path) {
    try {
        val file = addSlangToManifest(project, manifest) ?: return
        val settings = ProjectSettings.getInstance(project)
        val state = settings.getState()
        if (!state.useLocalVcpkgSlangd) {
            settings.setState(state.copy(useLocalVcpkgSlangd = true))
        }
        OpenFileDescriptor(project, file).navigate(true)
    } catch (failure: IOException) {
        Messages.showErrorDialog(project, failure.localizedMessage, message("server.missing.vcpkg.failed"))
    } catch (_: IncorrectOperationException) {
        Messages.showErrorDialog(project, message("server.missing.vcpkg.write", manifest.toString()),
            message("server.missing.vcpkg.failed"))
    }
}

/** Edits only the manifest declaration. The project's build integration is responsible for installing its dependencies. */
internal fun addSlangToManifest(project: Project, manifest: Path): VirtualFile? {
    val title = message("server.missing.vcpkg")
    val parent = VfsUtil.findFile(manifest.parent, true)
        ?: throw IOException(message("server.missing.vcpkg.write", manifest.toString()))
    val existing = VfsUtil.findFile(manifest, true)
    if (existing?.isDirectory == true) {
        throw IOException(message("server.missing.vcpkg.invalid", manifest.toString()))
    }
    if (ReadonlyStatusHandler.getInstance(project).ensureFilesWritable(listOf(existing ?: parent)).hasReadonlyFiles()) {
        return null
    }

    if (existing == null) {
        return WriteCommandAction.writeCommandAction(project).withName(title).compute<VirtualFile, IOException> {
            val file = parent.createChildData(VcpkgManifestRequestor, manifest.fileName.toString())
            VfsUtil.saveText(file, "{\n  \"dependencies\": [\n    $hostDependency\n  ]\n}\n")
            file
        }
    }

    val documents = FileDocumentManager.getInstance()
    val document = documents.getDocument(existing)
        ?: throw IOException(message("server.missing.vcpkg.invalid", manifest.toString()))
    val psiDocuments = PsiDocumentManager.getInstance(project)
    psiDocuments.commitDocument(document)
    val file = PsiManager.getInstance(project).findFile(existing) as? JsonFile
    val root = file?.allTopLevelValues?.singleOrNull() as? JsonObject
    if (root == null || PsiTreeUtil.hasErrorElements(file)) {
        throw IOException(message("server.missing.vcpkg.invalid", manifest.toString()))
    }
    val properties = root.propertyList.filter { it.name == "dependencies" }
    val dependencies = properties.singleOrNull()?.value as? JsonArray
    if (properties.isNotEmpty() && dependencies == null) {
        throw IOException(message("server.missing.vcpkg.invalid", manifest.toString()))
    }
    if (dependencies?.valueList?.any { entry ->
            val name = if (entry is JsonObject) entry.findProperty("name")?.value else entry
            (name as? JsonStringLiteral)?.value == packageName
        } == true) {
        return existing
    }

    WriteCommandAction.writeCommandAction(project, file).withName(title).run<IncorrectOperationException> {
        val generator = JsonElementGenerator(project)
        val style = CodeStyleManager.getInstance(project)
        if (dependencies == null) {
            val added = JsonPsiUtil.addProperty(root, generator.createProperty("dependencies", "[$hostDependency]"), false)
            style.reformatNewlyAddedElement(root.node, added.node)
        } else {
            val last = dependencies.valueList.lastOrNull()
            val added = dependencies.addAfter(generator.createArrayItemValue(hostDependency), last ?: dependencies.firstChild)
            if (last != null) {
                dependencies.addBefore(generator.createComma(), added)
            }
            style.reformatNewlyAddedElement(dependencies.node, added.node)
        }
        psiDocuments.doPostponedOperationsAndUnblockDocument(document)
    }
    documents.saveDocument(document)
    return existing
}

private object VcpkgManifestRequestor
