package slanglsp.reflection

import com.intellij.openapi.vfs.VirtualFile

internal data class CppTarget(val text: String, val location: ReflectionLocation, val relationship: ReflectionRelationship)

internal data class ReflectionLocation(
    val file: VirtualFile,
    val stamp: Long,
    val offset: Int,
    val line: Int,
    val endOffset: Int = offset,
)
