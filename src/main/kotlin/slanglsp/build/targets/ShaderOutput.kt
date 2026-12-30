package slanglsp.build.targets

private val shaderModels = (0..9).map { "sm_6_$it" }

/**
 * Concrete outputs in Slang 2026.22 `slangc -h target`. An empty profile list
 * disables builds; an empty profile string lets the compiler choose a default.
 * Variants apply across entry points, so profiles must not fix a shader stage.
 */
internal enum class ShaderOutput(
    val id: String,
    val suffix: String = "",
    val profiles: List<String> = emptyList(),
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

    DXBC_ASM("dxbc-asm", aliases = listOf("dxbc-assembly")),
    DXIL_ASM("dxil-asm", aliases = listOf("dxil-assembly")),
    SPIRV_ASM("spirv-asm", aliases = listOf("spirv-assembly")),
    C("c"),
    CPP("cpp", aliases = listOf("c++", "cxx")),
    HPP("hpp"),
    TORCH("torch", aliases = listOf("torch-binding", "torch-cpp", "torch-cpp-binding")),
    HOST_CPP("host-cpp", aliases = listOf("host-c++", "host-cxx")),
    EXE("exe", aliases = listOf("executable")),
    SHADER_SHAREDLIB("shader-sharedlib", aliases = listOf("shader-sharedlibrary", "shader-dll")),
    SHAREDLIB("sharedlib", aliases = listOf("sharedlibrary", "dll")),
    CUDA("cuda", aliases = listOf("cu")),
    CUH("cuh"),
    PTX("ptx"),
    CUOBJ("cuobj", aliases = listOf("cubin")),
    HOST_CALLABLE("host-callable", aliases = listOf("callable")),
    OBJECT_CODE("object-code", aliases = listOf("shader-object-code")),
    HOST_HOST_CALLABLE("host-host-callable"),
    METALLIB("metallib"),
    METALLIB_ASM("metallib-asm"),
    WGSL_SPIRV_ASM("wgsl-spirv-asm", aliases = listOf("wgsl-spirv-assembly")),
    WGSL_SPIRV("wgsl-spirv"),
    SLANG_VM("slangvm", aliases = listOf("slang-vm")),
    HOST_OBJECT_CODE("host-object-code"),
    LLVM_HOST_IR("llvm-host-ir", aliases = listOf("llvm-ir")),
    LLVM_SHADER_IR("llvm-shader-ir"),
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
