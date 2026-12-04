package slanglsp.compiler

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

internal class CompilerSourceOverlayTest {
    @Test
    fun readsEscapedPathsFromEachDependencyRule(@TempDir directory: Path) {
        val depfile = directory.resolve("module.d")
        val source = directory.resolve("surface #[]\$ body.slang")
        val shared = directory.resolve("shared.slang")

        Files.writeString(
            depfile,
            "first.slang-module: surface\\ \\#\\[\\]\$\$\\ body.slang shared.slang\n" +
                "second.slang-module: shared.slang\n",
        )

        assertEquals(setOf(source, shared), CompilerSourceOverlay.dependencies(depfile, directory))
    }
}
