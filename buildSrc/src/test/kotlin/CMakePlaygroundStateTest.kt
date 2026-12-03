import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.io.path.invariantSeparatorsPathString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.w3c.dom.Element

class CMakePlaygroundStateTest {
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun usesSharedRunsWithoutChangingUnrelatedSandboxSettings() {
        val sandbox = directory.newFolder("sandbox").toPath()
        val advanced = sandbox.resolve("options/advancedSettings.xml")
        Files.createDirectories(advanced.parent)
        Files.writeString(advanced, """
            <application><component name="AdvancedSettings"><option name="settings"><map>
              <entry key="unrelated" value="true"/>
              <entry key="cmake.initial.project.configuration" value="true"/>
            </map></option></component></application>
        """.trimIndent())
        CMakePlaygroundState.configureSandbox(sandbox, useSharedRunConfigurations = true)
        assertEquals(
            mapOf(
                "unrelated" to "true",
                "cmake.initial.project.configuration" to "false",
                "run.shouldGenerateConfigs" to "false",
            ),
            elements(advanced, "entry").associate { it.getAttribute("key") to it.getAttribute("value") },
        )
    }

    @Test
    fun invalidatesOnlyTheSandboxCmakeModelForMissingEnabledBuildDirectories() {
        val project = directory.newFolder("playground").toPath()
        val shared = project.resolve(".idea/cmake.xml")
        Files.createDirectories(shared.parent)
        Files.writeString(shared, """
            <project version="4"><component name="CMakeSharedSettings"><configurations>
              <configuration PROFILE_NAME="Playground Debug" ENABLED="true" GENERATION_DIR="${'$'}PROJECT_DIR${'$'}/debug"/>
              <configuration PROFILE_NAME="Playground Release" ENABLED="false" GENERATION_DIR="${'$'}PROJECT_DIR${'$'}/release"/>
            </configurations></component></project>
        """.trimIndent())

        val system = directory.newFolder("system").toPath()
        val hash = Integer.toHexString(project.invariantSeparatorsPathString.hashCode())
        val model = system.resolve("projects/playground.$hash/cmake/CMakeModel")
        val otherModel = system.resolve("projects/other/cmake/CMakeModel")
        for (path in listOf(model, otherModel)) {
            Files.createDirectories(path.parent)
            Files.createFile(path)
        }
        val debug = Files.createDirectory(project.resolve("debug"))
        val cache = Files.createFile(debug.resolve("CMakeCache.txt"))
        CMakePlaygroundState.invalidateStaleModel(project, system)
        assertTrue(Files.isRegularFile(model))

        Files.setLastModifiedTime(shared, FileTime.fromMillis(Files.getLastModifiedTime(model).toMillis() + 2000))
        CMakePlaygroundState.invalidateStaleModel(project, system)
        assertFalse(Files.exists(model))
        Files.createFile(model)
        Files.setLastModifiedTime(model, Files.getLastModifiedTime(shared))

        Files.delete(cache)
        CMakePlaygroundState.invalidateStaleModel(project, system)
        assertFalse(Files.exists(model))
        assertTrue(Files.isRegularFile(otherModel))
        assertFalse(Files.exists(project.resolve(".idea/workspace.xml")))
    }

    private fun elements(path: Path, tag: String): List<Element> {
        val document = DocumentBuilderFactory.newDefaultInstance().newDocumentBuilder().parse(path.toFile())
        val nodes = document.getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }
}
