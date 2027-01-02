package slanglsp.build.targets

private val shaderModels = (0..9).map { "sm_6_$it" }

/**
 * Concrete outputs in Slang 2026.22 `slangc -h target`. An empty suffix limits
 * validation to the frontend. An empty profile string uses the compiler default.
 * Variants apply across entry points, so profiles must not fix a shader stage.
 */
internal enum class ShaderOutput(
    val id: String,
    val suffix: String = "",
    val profiles: List<String> = listOf(""),
    val aliases: List<String> = emptyList(),
    val downstream: String? = null,
) {
    SPIRV("spirv", "spv", (0..6).map { "spirv_1_$it" }),
    DXIL("dxil", "dxil", shaderModels, downstream = "dxc"),
    DXBC("dxbc", "dxbc", listOf("sm_5_0"), downstream = "fxc"),
    HLSL("hlsl", "hlsl", listOf("") + shaderModels),
    GLSL("glsl", "glsl", listOf("", "glsl_450", "glsl_460")),
    METAL("metal", "metal", listOf("")),
    WGSL("wgsl", "wgsl", listOf("")),

    DXBC_ASM("dxbc-asm", "dxbc-asm", listOf("sm_5_0"), listOf("dxbc-assembly"), downstream = "fxc"),
    DXIL_ASM("dxil-asm", "dxil-asm", shaderModels, listOf("dxil-assembly"), downstream = "dxc"),
    // Slang's direct backend warns that versions below SPIR-V 1.3 are unsupported.
    SPIRV_ASM(
        "spirv-asm", "spirv-asm", listOf("") + (3..6).map { "spirv_1_$it" },
        aliases = listOf("spirv-assembly"), downstream = "spirv-dis",
    ),
    CPP("cpp", "cpp", listOf(""), aliases = listOf("c++", "cxx")),
    CUDA("cuda", "cu", listOf(""), aliases = listOf("cu")),
    PTX("ptx", "ptx", listOf(""), downstream = "nvrtc"),
    METALLIB("metallib", "metallib", listOf(""), downstream = "metal"),
    METALLIB_ASM("metallib-asm", "metallib-asm", listOf(""), downstream = "metal"),
    LLVM_SHADER_IR("llvm-shader-ir", "ll", listOf(""), downstream = "llvm"),

    C("c"),
    HPP("hpp", "hpp"),
    TORCH("torch", aliases = listOf("torch-binding", "torch-cpp", "torch-cpp-binding")),
    HOST_CPP("host-cpp", aliases = listOf("host-c++", "host-cxx")),
    EXE("exe", aliases = listOf("executable")),
    SHADER_SHAREDLIB("shader-sharedlib", aliases = listOf("shader-sharedlibrary", "shader-dll")),
    SHAREDLIB("sharedlib", aliases = listOf("sharedlibrary", "dll")),
    CUH("cuh", "cuh"),
    CUOBJ("cuobj", aliases = listOf("cubin")),
    HOST_CALLABLE("host-callable", aliases = listOf("callable")),
    OBJECT_CODE("object-code", aliases = listOf("shader-object-code")),
    HOST_HOST_CALLABLE("host-host-callable"),
    WGSL_SPIRV_ASM("wgsl-spirv-asm", aliases = listOf("wgsl-spirv-assembly")),
    WGSL_SPIRV("wgsl-spirv"),
    SLANG_VM("slangvm", "slangvm", aliases = listOf("slang-vm")),
    HOST_OBJECT_CODE("host-object-code"),
    LLVM_HOST_IR("llvm-host-ir", aliases = listOf("llvm-ir"));

    val frontendOnly: Boolean get() = suffix.isEmpty()
    val supportsDirectSpirv: Boolean get() = this == SPIRV || this == SPIRV_ASM
}

private val outputs by lazy {
    buildMap {
        for (output in ShaderOutput.entries) {
            put(output.id, output)
            for (alias in output.aliases) put(alias, output)
        }
    }
}

internal fun shaderOutput(id: String): ShaderOutput? = outputs[id]
