import java.nio.file.Files
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.stream.XMLStreamException
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SyncSandboxAppearanceTest {
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun usesTheInstalledIdeSettingsAndClearsStaleSandboxAppearance() {
        val configs = directory.newFolder("configs").toPath()
        val clion = Files.createDirectories(configs.resolve("CLion2026.3/options"))
        val idea = Files.createDirectories(configs.resolve("IntelliJIdea2026.3/options"))
        val sandbox = directory.newFolder("sandbox").toPath()
        val options = Files.createDirectories(sandbox.resolve("options"))
        val installation = directory.newFolder("installation").toPath()
        Files.writeString(installation.resolve("product-info.json"), """{"dataDirectoryName":"CLion2026.3"}""")
        Files.writeString(clion.resolve("other.xml"), scaleSettings("1.25"))
        Files.writeString(idea.resolve("other.xml"), scaleSettings("1.50"))
        Files.writeString(options.resolve("other.xml"), scaleSettings("1.00"))
        val ui = options.resolve("ui.lnf.xml")
        Files.writeString(ui, """
            <application>
              <component name="UISettings"><option name="UI_DENSITY" value="COMPACT" /></component>
              <component name="ProjectViewFileNesting" />
            </application>
        """.trimIndent())

        val project = ProjectBuilder.builder().withProjectDir(directory.newFolder("project")).build()
        val task = project.tasks.register("syncAppearance", SyncSandboxAppearance::class.java).get().apply {
            userConfigRoot.set(configs.toString())
            this.installation.set(installation.toFile())
            sandboxConfigDirectory.set(sandbox.toFile())
        }
        task.sync()

        assertTrue(Files.readString(options.resolve("other.xml")).contains("value=\"1.25\""))
        val uiSettings = Files.readString(ui)
        assertFalse(uiSettings.contains("UI_DENSITY"))
        assertTrue(uiSettings.contains("ProjectViewFileNesting"))
    }

    private fun scaleSettings(scale: String): String = """
        <application>
          <component name="NotRoamableUiSettings"><option name="ideScale" value="$scale" /></component>
        </application>
    """.trimIndent()

    @Test
    fun rejectsInternalAndExternalDoctypes() {
        val builder = DocumentBuilderFactory.newDefaultInstance().newDocumentBuilder()
        val declarations =
            listOf(
                """<!DOCTYPE application [<!ENTITY value "example">]>""",
                """<!DOCTYPE application SYSTEM "file:///not-read.dtd">""")
        for ((index, declaration) in declarations.withIndex()) {
            val file = directory.newFile("blocked-$index.xml")
            file.writeText("$declaration<application/>")
            assertThrows(XMLStreamException::class.java) {
                readAppearanceXml(file.toPath(), builder)
            }
        }
    }

    @Test
    fun preservesTheXmlEncodingAndDocumentComments() {
        val file = directory.newFile("appearance.xml")
        file.writeText(
            """<?xml version="1.0" encoding="UTF-16"?><!-- <!DOCTYPE example> --><application name="café"/>""",
            Charsets.UTF_16)
        val builder = DocumentBuilderFactory.newDefaultInstance().newDocumentBuilder()
        val document = readAppearanceXml(file.toPath(), builder)

        assertEquals(" <!DOCTYPE example> ", document.firstChild.nodeValue)
        assertEquals("café", document.documentElement.getAttribute("name"))
    }
}
