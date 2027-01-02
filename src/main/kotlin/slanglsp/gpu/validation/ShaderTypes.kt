package slanglsp.gpu.validation

internal fun shaderType(scalar: String, columns: Int): String {
    val type = when (scalar) {
        "Float" -> "float"
        "Half" -> "half"
        "SShort" -> "int16_t"
        "UShort" -> "uint16_t"
        "SInt" -> "int"
        "UInt" -> "uint"
        "Double" -> "double"
        "SLong" -> "int64_t"
        "ULong" -> "uint64_t"
        else -> scalar
    }
    if (columns == 1) return type
    return if (scalar == "SShort" || scalar == "UShort") "vector<$type, $columns>" else "$type$columns"
}
