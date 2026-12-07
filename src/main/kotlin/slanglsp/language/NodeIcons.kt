package slanglsp.language

import com.intellij.openapi.util.IconLoader

internal object NodeIcons {
    val entryPoint = IconLoader.getIcon("/icons/entryPoint.svg", NodeIcons::class.java)
    val struct = IconLoader.getIcon("/icons/struct.svg", NodeIcons::class.java)

    val entryPointFile = IconLoader.getIcon("/icons/entryPointFile.svg", NodeIcons::class.java)
    val structFile = IconLoader.getIcon("/icons/structFile.svg", NodeIcons::class.java)
    val interfaceFile = IconLoader.getIcon("/icons/interfaceFile.svg", NodeIcons::class.java)
    val enumFile = IconLoader.getIcon("/icons/enumFile.svg", NodeIcons::class.java)
    val classFile = IconLoader.getIcon("/icons/classFile.svg", NodeIcons::class.java)
}
