package slanglsp.language

import com.intellij.openapi.fileTypes.LanguageFileType
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.vfs.VirtualFile
import javax.swing.Icon
import slanglsp.SlangBundle

object SlangFileType : LanguageFileType(SlangLanguage.INSTANCE) {
    private val sourceIcon = IconLoader.getIcon("/icons/slang.svg", SlangFileType::class.java)

    internal fun isHeader(file: VirtualFile?): Boolean =
        file?.extension.equals("slangh", ignoreCase = true)

    override fun getName(): String {
        return "Slang"
    }

    override fun getDescription(): String {
        return SlangBundle.message("file.description")
    }

    override fun getDefaultExtension(): String {
        return "slang"
    }

    override fun getIcon(): Icon {
        return sourceIcon
    }
}
