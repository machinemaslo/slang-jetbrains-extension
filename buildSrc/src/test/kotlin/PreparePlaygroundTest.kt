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
    fun retiresOnlyUnchangedGeneratedSamplesAndCapture() {
        val templates = directory.newFolder("templates").toPath()
        val playground = directory.newFolder("sandbox").toPath()
        val task = prepareTask(templates, null, playground)
        task.connectNativeTools.set(false)
        write(templates, "old.slang", "original")
        write(templates, "edited.slang", "original")
        task.exampleCapture.set(directory.newFile("extended.rdc"))
        task.prepare()
        write(playground, "edited.slang", "local edit")
        write(playground, "mine.slang", "mine")
        Files.delete(templates.resolve("old.slang"))
        Files.delete(templates.resolve("edited.slang"))
        task.exampleCapture.unset()
        task.prepare()
        assertFalse(Files.exists(playground.resolve("old.slang")))
        assertFalse(Files.exists(playground.resolve("renderdoc/extended.rdc")))
        assertEquals("local edit", Files.readString(playground.resolve("edited.slang")))
        assertEquals("mine", Files.readString(playground.resolve("mine.slang")))
    }

    @Test
    fun refreshesTheClionPlaygroundAndRetainsOnlyTheCurrentBuildDirectory() {
        val templates = directory.newFolder("idea-template").toPath()
        write(templates, ".idea/modules.xml", "IDEA module list")
        write(templates, ".idea/playground.iml", "IDEA module")
        write(templates, ".idea/workspace.xml", "IDEA workspace")
        write(templates, "main.slang", "sample")
        val cpp = directory.newFolder("cpp-template").toPath()
        write(cpp, ".idea/misc.xml", "CMake workspace")
        val activeBuild = "cmake-build-playground"
        val activeProfile = profile(activeBuild)
        write(cpp, ".idea/cmake.xml", activeProfile)
        write(cpp, ".idea/.name", "Playground")
        write(cpp, ".idea/workspace.xml", "Template author's local workspace")
        write(cpp, "$activeBuild/CMakeCache.txt", "Template author's local build")
        write(cpp, "$activeBuild/template-only.txt", "Template author's local build")
        val unconfiguredBuildOutput = "cmake-build-unconfigured/generated/bindings.hpp"
        write(cpp, unconfiguredBuildOutput, "Discarded build output")
        val nestedSource = "examples/cmake-build-example/main.cpp"
        write(cpp, nestedSource, "Example source")
        val sharedRunConfiguration = ".idea/runConfigurations/playground.xml"
        write(cpp, sharedRunConfiguration, "Shared CMake run configuration")
        val playground = directory.newFolder("staging").toPath()
        write(playground, ".idea/modules.xml", "IDEA module list")
        write(playground, ".idea/playground.iml", "IDEA module")
        write(playground, ".idea/workspace.xml", "CLion user's selected profile")
        write(playground, ".idea/cmake.xml", activeProfile)
        val staleFiles = listOf(
            "CMakePresets.json",
            ".idea/runConfigurations/reflection_preview.xml",
            "cmake-build-default/CMakeCache.txt",
            "cmake-build-playground-release/CMakeCache.txt",
            "reflection/release/main.cpp",
        )
        for (path in staleFiles) {
            write(playground, path, "Old playground file: $path")
        }
        val activeHeader = "$activeBuild/generated/bindings.hpp"
        write(playground, activeHeader, "Current bindings")
        write(playground, "$activeBuild/CMakeCache.txt", "Current build cache")
        val task = prepareTask(templates, cpp, playground)
        val capture = directory.newFile("extended.rdc").toPath()
        Files.writeString(capture, "Local capture")
        task.exampleCapture.set(capture.toFile())
        val helperPath = "jb-slanglsp-reflection-meta.hpp"
        write(templates, helperPath, "Bundled reflection helper")
        val helper = templates.resolve(helperPath)
        task.reflectionHelperFile.set(helper.toFile())
        val projectHelper = playground.resolve("reflection/$helperPath")

        task.prepare()
        assertEquals("Local capture", Files.readString(playground.resolve("renderdoc/extended.rdc")))
        assertFalse(Files.exists(playground.resolve(".idea/modules.xml")))
        assertFalse(Files.exists(playground.resolve(".idea/playground.iml")))
        assertFalse(Files.exists(playground.resolve(".idea/workspace.xml")))
        assertTrue(Files.isRegularFile(playground.resolve("main.slang")))
        assertTrue(Files.isRegularFile(playground.resolve(".idea/misc.xml")))
        assertEquals(activeProfile, Files.readString(playground.resolve(".idea/cmake.xml")))
        assertEquals("Playground", Files.readString(playground.resolve(".idea/.name")))
        assertEquals("Shared CMake run configuration", Files.readString(playground.resolve(sharedRunConfiguration)))
        assertEquals(Files.readString(helper), Files.readString(projectHelper))
        for (path in staleFiles) {
            assertFalse(Files.exists(playground.resolve(path)))
        }
        assertEquals("Current bindings", Files.readString(playground.resolve(activeHeader)))
        assertEquals("Current build cache", Files.readString(playground.resolve("$activeBuild/CMakeCache.txt")))
        assertFalse(Files.exists(playground.resolve("$activeBuild/template-only.txt")))
        assertFalse(Files.exists(playground.resolve(unconfiguredBuildOutput)))
        assertEquals("Example source", Files.readString(playground.resolve(nestedSource)))
        assertTrue(Files.isRegularFile(playground.resolve(".idea/slang-tools.path")))

        val nextBuild = "out/native"
        val nextProfile = profile(nextBuild)
        write(cpp, ".idea/cmake.xml", nextProfile)
        write(cpp, "$nextBuild/CMakeCache.txt", "Template author's local build")
        Files.writeString(projectHelper, "Locally edited reflection helper")
        val sibling = Files.writeString(playground.resolveSibling("keep.txt"), "Unrelated")
        task.prepare()
        assertFalse(Files.exists(playground.resolve(activeBuild)))
        assertFalse(Files.exists(playground.resolve(nextBuild)))
        assertEquals(nextProfile, Files.readString(playground.resolve(".idea/cmake.xml")))
        assertEquals(Files.readString(helper), Files.readString(projectHelper))
        assertEquals("Unrelated", Files.readString(sibling))

        write(playground, "$nextBuild/generated/bindings.hpp", "New bindings")
        write(playground, "out/stale.txt", "Unrelated project file")
        task.prepare()
        assertEquals("New bindings", Files.readString(playground.resolve("$nextBuild/generated/bindings.hpp")))
        assertFalse(Files.exists(playground.resolve("out/stale.txt")))

        write(cpp, ".idea/cmake.xml", profile("out"))
        write(playground, "out/CMakeCache.txt", "Current parent build")
        task.prepare()
        assertFalse(Files.exists(playground.resolve(nextBuild)))
        assertEquals("Current parent build", Files.readString(playground.resolve("out/CMakeCache.txt")))
    }

    @Test
    fun leavesExternalSlangUnsetAndRemovesOnlyTheOldGeneratedVcpkgPath() {
        val templates = directory.newFolder("template").toPath()
        val playground = directory.newFolder("playground").toPath()
        val task = prepareTask(templates, null, playground)
        val executable = Path.of(task.slangdCandidate.get())
        val tools = directory.newFolder("vcpkg_installed", "host", "tools", "shader-slang").toPath()
        val candidate = Files.copy(executable, tools.resolve(executable.fileName), COPY_ATTRIBUTES)
        task.slangdCandidate.set(candidate.toString())
        val settings = playground.resolve(".idea/SlangPluginSettings.xml")

        task.prepare()

        assertFalse(Files.readString(settings).contains("explicitSlangdLocation"))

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

    private fun prepareTask(templates: Path, cpp: Path?, playground: Path): PreparePlayground {
        val project = ProjectBuilder.builder().withProjectDir(directory.newFolder("project")).build()
        val windows = System.getProperty("os.name").startsWith("Windows")
        val executable = Path.of(System.getProperty("java.home"), "bin", if (windows) "java.exe" else "java")
        return project.tasks.register("prepare", PreparePlayground::class.java).get().apply {
            templateDirectory.set(templates.toFile())
            cpp?.let { cppTemplateDirectory.set(it.toFile()) }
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

    private fun profile(buildDirectory: String): String = $$"""
        <project version="4"><component name="CMakeSharedSettings"><configurations>
          <configuration PROFILE_NAME="Playground" ENABLED="true" GENERATION_DIR="$PROJECT_DIR$/$$buildDirectory"/>
        </configurations></component></project>
    """.trimIndent()
}
