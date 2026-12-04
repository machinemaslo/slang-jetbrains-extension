package slanglsp.language

import com.intellij.openapi.util.IconLoader

internal object NodeIcons {
    val entryPoint = IconLoader.getIcon("/icons/entryPoint.svg", NodeIcons::class.java)
    val struct = IconLoader.getIcon("/icons/struct.svg", NodeIcons::class.java)
    val sourceBadge = IconLoader.getIcon("/icons/slangBadge.svg", NodeIcons::class.java)
}
