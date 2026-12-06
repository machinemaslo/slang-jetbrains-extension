package slanglsp.reflection

import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.testFramework.runInEdtAndWait
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.util.HexFormat
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import slanglsp.analysis.sha256
import slanglsp.reflection.ReflectionMetadataLookup.Result.Unavailable

internal class MsBuildReflectionConfigurationTest {
    @Test
    fun sparseMappingsRetainSolutionAndProjectOrder(@TempDir workspace: Path) {
        val solution = Files.writeString(
            workspace.resolve("Example.sln"),
            """
            Project("{type}") = "Host", "Host.vcxproj", "{host}"
            Project("{type}") = "Tool", "Tool.vcxproj", "{tool}"
            Project("{type}") = "Host again", "Host.vcxproj", "{alias}"
            Project("{type}") = "C Sharp", "App.csproj", "{app}"
            GlobalSection(SolutionConfigurationPlatforms) = preSolution
                Editor|Any CPU = Editor|Any CPU
                Shipping|Any CPU = Shipping|Any CPU
                Unmapped|Any CPU = Unmapped|Any CPU
            EndGlobalSection
            GlobalSection(ProjectConfigurationPlatforms) = postSolution
                {tool}.Shipping|Any CPU.ActiveCfg = Optimized|x64
                {alias}.Editor|Any CPU.ActiveCfg = Checked|x64
                {tool}.Editor|Any CPU.ActiveCfg = Release|x64
                {host}.Shipping|Any CPU.ActiveCfg = Checked|x64
                {app}.Editor|Any CPU.ActiveCfg = Debug|x64
                {host}.Editor|Any CPU.ActiveCfg = Checked|x64
                {host}.Absent|Any CPU.ActiveCfg = Unused|x64
            EndGlobalSection
            """.trimIndent(),
        )
        val indicator = EmptyProgressIndicator(ModalityState.nonModal())

        val choices = MsBuildReflectionConfiguration.choices(workspace, indicator)
        assertEquals(
            listOf(
                Triple("Host.vcxproj", "Checked", listOf("Editor|Any CPU", "Editor|Any CPU", "Shipping|Any CPU")),
                Triple("Tool.vcxproj", "Release", listOf("Editor|Any CPU")),
                Triple("Tool.vcxproj", "Optimized", listOf("Shipping|Any CPU")),
            ),
            choices.map { Triple(it.identity.target, it.identity.configuration, it.solutionConfigurations) },
        )

        val duplicate = Files.readString(solution).replace(
            "    {host}.Absent|Any CPU.ActiveCfg = Unused|x64",
            "    {host}.Absent|Any CPU.ActiveCfg = Unused|x64\n    {HOST}.Absent|Any CPU.ActiveCfg = Other|x64",
        )
        Files.writeString(solution, duplicate)
        assertThrows(InvalidReflectionMetadata::class.java) {
            MsBuildReflectionConfiguration.choices(workspace, indicator)
        }
    }

    @Test
    fun sortsAcceptedSolutionsAndRejectsAnOversizedWorkspace(@TempDir workspace: Path) {
        val solution = """
            Project("{type}") = "Host", "Host.vcxproj", "{host}"
            GlobalSection(SolutionConfigurationPlatforms) = preSolution
                Debug|x64 = Debug|x64
            EndGlobalSection
            GlobalSection(ProjectConfigurationPlatforms) = postSolution
                {host}.Debug|x64.ActiveCfg = Debug|x64
            EndGlobalSection
            """.trimIndent()
        val names = ('A'..'P').map { "$it.sln" }
        for (name in names.asReversed()) {
            Files.writeString(workspace.resolve(name), solution)
        }

        val indicator = EmptyProgressIndicator(ModalityState.nonModal())
        assertEquals(names, MsBuildReflectionConfiguration.choices(workspace, indicator).map { it.solution })

        Files.writeString(workspace.resolve("Q.sln"), solution)
        assertThrows(InvalidReflectionMetadata::class.java) {
            MsBuildReflectionConfiguration.choices(workspace, indicator)
        }
    }

    @Test
    fun slnxDefaultsAndProjectMappingsUseNativeBuildIdentities(@TempDir workspace: Path) {
        val solution = workspace.resolve("Example.slnx")
        val indicator = EmptyProgressIndicator(ModalityState.nonModal())
        Files.writeString(solution, """<Solution><Project Path="Host.vcxproj" /></Solution>""")
        assertEquals(
            listOf(
                Triple("Debug", "x64", listOf("Debug|Any CPU")),
                Triple("Release", "x64", listOf("Release|Any CPU")),
            ),
            MsBuildReflectionConfiguration.choices(workspace, indicator).map {
                Triple(it.identity.configuration, it.identity.platform, it.solutionConfigurations)
            },
        )

        Files.writeString(solution, """
            <Solution>
              <Configurations>
                <BuildType Name="Editor" />
                <BuildType Name="Shipping" />
                <Platform Name="x86" />
                <Platform Name="ARM64" />
                <ProjectType><BuildType Solution="Shipping|*" Project="Release" /></ProjectType>
              </Configurations>
              <Folder Name="/Native/">
                <Project Path="src\Host.vcxproj">
                  <BuildType Solution="editor|*" Project="Checked" />
                  <Platform Solution="Shipping|ARM64" Project="?" />
                  <Platform Solution="*|ARM64" Project="*" />
                  <Platform Solution="Editor|x86" Project="?" />
                </Project>
              </Folder>
              <Project Path="Tools.csproj" />
            </Solution>
        """.trimIndent())
        val choices = MsBuildReflectionConfiguration.choices(workspace, indicator)
        assertTrue(choices.all { it.identity.target == "src/Host.vcxproj" })
        assertEquals(
            listOf(
                Triple("Checked", "ARM64", listOf("Editor|ARM64")),
                Triple("Release", "Win32", listOf("Shipping|x86")),
                Triple("Release", "ARM64", listOf("Shipping|ARM64")),
            ),
            choices.map { Triple(it.identity.configuration, it.identity.platform, it.solutionConfigurations) },
        )
        assertEquals(choices.first(), MsBuildReflectionConfiguration.refreshChoice(workspace, choices.first(), indicator))
        val timestamp = Files.getLastModifiedTime(solution)
        Files.writeString(solution, Files.readString(solution).replace("Checked", "Changed"))
        Files.setLastModifiedTime(solution, timestamp)
        assertEquals(null, MsBuildReflectionConfiguration.refreshChoice(workspace, choices.first(), indicator))
        assertEquals("Changed", MsBuildReflectionConfiguration.choices(workspace, indicator).first().identity.configuration)
    }

    @Test
    fun slnxRejectsDoctypesTraversalAndExcessiveConfigurationWork(@TempDir workspace: Path) {
        val path = workspace.resolve("Rejected.slnx")
        val indicator = EmptyProgressIndicator(ModalityState.nonModal())
        val dimensions = (1..200).joinToString("") { """<BuildType Name="C$it"/><Platform Name="P$it"/>""" }
        for (text in listOf(
            """<!DOCTYPE Solution SYSTEM "https://invalid.example/ignored"><Solution/>""",
            """<Solution><Folder><Project Path="../Host.vcxproj"/></Folder></Solution>""",
            """<Solution><Project Path="Host.vcxproj">""",
            """<Solution><Configurations>$dimensions</Configurations><Project Path="Host.vcxproj"/></Solution>""",
        )) {
            Files.writeString(path, text)
            assertThrows(InvalidReflectionMetadata::class.java) {
                MsBuildReflectionConfiguration.choices(workspace, indicator)
            }
        }
    }

    @Test
    fun renamePlanningSharesInputsButChecksEachPublishedVariant(@TempDir temporary: Path) {
        val workspace = temporary.toRealPath()
        val guid = "{11111111-1111-1111-1111-111111111111}"
        val solution = Files.writeString(
            workspace.resolve("Example.sln"),
            """
            Project("{22222222-2222-2222-2222-222222222222}") = "Host", "Host.vcxproj", "$guid"
            EndProject
            GlobalSection(SolutionConfigurationPlatforms) = preSolution
                Debug|x64 = Debug|x64
                Release|x64 = Release|x64
            EndGlobalSection
            GlobalSection(ProjectConfigurationPlatforms) = postSolution
                $guid.Debug|x64.ActiveCfg = Debug|x64
                $guid.Release|x64.ActiveCfg = Release|x64
            EndGlobalSection
            """.trimIndent(),
        )
        val projectFile = Files.writeString(workspace.resolve("Host.vcxproj"), "<Project />")
        val projectHash = HexFormat.of().formatHex(sha256(Files.readAllBytes(projectFile)))
        val fixture = IdeaTestFixtureFactory.getFixtureFactory().createFixtureBuilder("AssociationPlanning", workspace, false).fixture
        val indicator = EmptyProgressIndicator(ModalityState.nonModal())

        runInEdtAndWait { fixture.setUp() }
        try {
            val choices = MsBuildReflectionConfiguration.choices(workspace, indicator)
            assertEquals(listOf("Debug", "Release"), choices.map { it.identity.configuration })

            fun publish(choice: MsBuildReflectionConfiguration.Choice, hash: String) {
                val association = MsBuildReflectionConfiguration.associationPath(workspace, choice)
                Files.createDirectories(association.parent)
                val directory = workspace.resolve(choice.identity.configuration)
                Files.writeString(association, "JB-SLANGLSP-MSBUILD-1\n${choice.solutionHash}\n$hash\n$directory\n")
            }

            fun planned() =
                MsBuildReflectionConfiguration.renameAssociations(fixture.project, workspace, indicator).map { it.first }

            publish(choices[0], projectHash)
            publish(choices[1], "0".repeat(64))
            assertEquals(choices.take(1), planned())

            publish(choices[1], projectHash)
            assertEquals(choices, planned())

            Files.writeString(projectFile, "<Project/> ")
            assertTrue(planned().isEmpty())
            Files.writeString(projectFile, "<Project />")
            Files.writeString(solution, "\n", APPEND)
            assertEquals(
                MsBuildReflectionConfiguration.Association.Rejected(Unavailable.STALE),
                MsBuildReflectionConfiguration.resolve(fixture.project, workspace, choices.first()),
            )
            assertTrue(planned().isEmpty())
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
