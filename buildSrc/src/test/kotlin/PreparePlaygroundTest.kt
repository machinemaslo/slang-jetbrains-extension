import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.COPY_ATTRIBUTES
import kotlin.io.path.invariantSeparatorsPathString
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PreparePlaygroundTest {
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun removesOnlyTheTemplateModuleAndPreservesClionWorkspace() {
        val templates = directory.newFolder("idea-template").toPath()
        write(templates, ".idea/modules.xml", "IDEA module list")
        write(templates, ".idea/playground.iml", "IDEA module")
        write(templates, ".idea/workspace.xml", "IDEA workspace")
        write(templates, "main.slang", "sample")
        val cpp = directory.newFolder("cpp-template").toPath()
        write(cpp, ".idea/misc.xml", "CMake workspace")
        write(cpp, ".idea/cmake.xml", "Shared CMake profiles")
        val playground = directory.newFolder("staging").toPath()
        write(playground, ".idea/modules.xml", "IDEA module list")
        write(playground, ".idea/playground.iml", "IDEA module")
        write(playground, ".idea/workspace.xml", "CLion user's selected profile")
        val task = prepareTask(templates, cpp, playground)

        task.prepare()
        assertFalse(Files.exists(playground.resolve(".idea/modules.xml")))
        assertFalse(Files.exists(playground.resolve(".idea/playground.iml")))
        assertEquals("CLion user's selected profile", Files.readString(playground.resolve(".idea/workspace.xml")))
        assertTrue(Files.isRegularFile(playground.resolve("main.slang")))
        assertTrue(Files.isRegularFile(playground.resolve(".idea/misc.xml")))
        assertEquals("Shared CMake profiles", Files.readString(playground.resolve(".idea/cmake.xml")))

        write(playground, ".idea/modules.xml", "CLion module list")
        write(playground, ".idea/playground.iml", "CLion module")
        write(playground, ".idea/cmake.xml", "Edited CMake profiles")
        task.prepare()
        assertEquals("CLion module list", Files.readString(playground.resolve(".idea/modules.xml")))
        assertEquals("CLion module", Files.readString(playground.resolve(".idea/playground.iml")))
        assertEquals("Edited CMake profiles", Files.readString(playground.resolve(".idea/cmake.xml")))
    }

    @Test
    fun leavesExternalSlangUnsetAndRemovesOnlyTheOldGeneratedVcpkgPath() {
        val templates = directory.newFolder("template").toPath()
        val cpp = directory.newFolder("cpp").toPath()
        val playground = directory.newFolder("playground").toPath()
        val task = prepareTask(templates, cpp, playground)
        val executable = Path.of(task.slangdCandidate.get())
        val tools = directory.newFolder("vcpkg_installed", "host", "tools", "shader-slang").toPath()
        val candidate = Files.copy(executable, tools.resolve(executable.fileName), COPY_ATTRIBUTES)
        task.slangdCandidate.set(candidate.toString())
        val settings = playground.resolve(".idea/SlangPluginSettings.xml")

        task.prepare()

        assertFalse(Files.readString(settings).contains("explicitSlangdLocation"))
        assertEquals("$tools".replace('\\', '/') + "\n", Files.readString(playground.resolve(".idea/slang-tools.path")))

        fun savedSettings(external: String): String =
            """
            <project version="4">
              <component name="SlangPersistentStateComponentConfig">
                <option name="explicitSlangdLocation" value="$external" />
                <option name="clangFormatLocation" value="custom-formatter" />
                <option name="enableInlayHints" value="false" />
              </component>
            </project>
            """.trimIndent()

        Files.writeString(settings, savedSettings(playground.relativize(tools).invariantSeparatorsPathString))
        task.prepare()

        val migrated = Files.readString(settings)
        assertFalse(migrated.contains("explicitSlangdLocation"))
        assertTrue(migrated.contains("custom-formatter"))
        assertTrue(migrated.contains("name=\"enableInlayHints\""))

        val manual = savedSettings("local-slang")
        Files.writeString(settings, manual)
        task.prepare()
        assertEquals(manual, Files.readString(settings))
    }

    private fun prepareTask(templates: Path, cpp: Path, playground: Path): PreparePlayground {
        val project = ProjectBuilder.builder().withProjectDir(directory.newFolder("project")).build()
        val windows = System.getProperty("os.name").startsWith("Windows")
        val executable = Path.of(System.getProperty("java.home"), "bin", if (windows) "java.exe" else "java")
        return project.tasks.register("prepare", PreparePlayground::class.java).get().apply {
            templateDirectory.set(templates.toFile())
            cppTemplateDirectory.set(cpp.toFile())
            playgroundDirectory.set(playground.toFile())
            slangdCandidate.set(executable.toString())
            clangFormatCandidate.set(executable.toString())
            searchPath.set("")
        }
    }

    private fun write(root: Path, relative: String, text: String) {
        val file = root.resolve(relative)
        Files.createDirectories(file.parent)
        Files.writeString(file, text)
    }
}
