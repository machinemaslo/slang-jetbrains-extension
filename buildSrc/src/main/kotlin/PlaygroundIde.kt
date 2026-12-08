@Suppress("unused") // The root build.gradle.kts uses these playground presets.
enum class PlaygroundIde(
    val displayName: String,
    val suffix: String,
    val vmOptionsVariable: String,
    val productCodes: List<String>,
) {
    IDEA("IntelliJ IDEA", "", "IDEA_VM_OPTIONS", listOf("IU", "IC")),
    CLION("CLion", "CLion", "CLION_VM_OPTIONS", listOf("CL")),
    RIDER("Rider", "Rider", "RIDER_VM_OPTIONS", listOf("RD")),
}
