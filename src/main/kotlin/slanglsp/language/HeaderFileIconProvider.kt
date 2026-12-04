package slanglsp.language

import com.intellij.icons.AllIcons
import com.intellij.ide.FileIconProvider
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import javax.swing.Icon

/** Source and header files share a language file type but have distinct file-group icons. */
internal class HeaderFileIconProvider : FileIconProvider, DumbAware {
    override fun getIcon(file: VirtualFile, flags: Int, project: Project?): Icon? {
        return if (file.fileType === SlangFileType && SlangFileType.isHeader(file)) {
            AllIcons.FileTypes.H
        } else {
            null
        }
    }
}
