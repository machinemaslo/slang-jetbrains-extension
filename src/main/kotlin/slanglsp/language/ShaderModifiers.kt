package slanglsp.language

/** Prefixes before a shader variable's type, shared by declaration readers. */
internal val shaderDeclarationModifiers = setOf(
    "public", "private", "protected", "internal", "export", "extern", "static", "const", "constexpr", "uniform",
    "in", "out", "inout", "ref", "constref", "__ref", "__constref", "nointerpolation", "noperspective", "linear",
    "sample", "centroid", "precise", "row_major", "column_major", "groupshared", "volatile", "coherent", "restrict",
    "readonly", "writeonly", "inline", "no_diff", "point", "line", "triangle", "vertices", "indices", "primitives",
    "payload", "varying", "highp", "mediump", "lowp", "snorm", "unorm", "globallycoherent",
)
