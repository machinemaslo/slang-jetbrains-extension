package slanglsp.gpu.validation

internal fun shaderType(scalar: String, columns: Int): String {
    val type = when (scalar) {
        "Float" -> "float"
        "SInt" -> "int"
        "UInt" -> "uint"
        else -> scalar
    }
    return if (columns == 1) type else "$type$columns"
}
