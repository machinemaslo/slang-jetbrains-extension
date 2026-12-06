package slanglsp.discovery.buildsystems

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import slanglsp.discovery.DiscoveryContext

class SavedBuildMetadataTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun cmakeKeepsParentOrderAndDistinguishesPresetFromParentEnvironment() {
        write(
            "CMakePresets.json",
            $$"""
            {
              "include": "CMakePresets.json",
              "configurePresets": [
                {"name":"first","hidden":true,"cacheVariables":{"VCPKG_INSTALLED_DIR":{"value":"$env{SDK_ROOT}"}}},
                {"name":"second","hidden":true,"cacheVariables":{"VCPKG_INSTALLED_DIR":"unused"}},
                {
                  "name":"release",
                  "inherits":"first",
                  "cacheVariables":{"VCPKG_INSTALLED_DIR":{"value":"release-sdk"}}
                },
                {
                  "name":"debug",
                  "inherits":["first","second"],
                  "environment":{"SDK_ROOT":"selected"},
                  "toolchainFile":"$penv{SDK_ROOT}/scripts/buildsystems/vcpkg.cmake"
                }
              ]
            }
        """
                .trimIndent())
        val context = DiscoveryContext(directory, mapOf("SDK_ROOT" to "parent"))

        CmakeDiscoveryAdapter().discover(context)

        assertEquals(
            listOf("release-sdk", "selected", "parent/installed").map(directory::resolve),
            context.installations.keys.toList(),
        )
    }

    @Test
    fun cmakeClipsSharedAncestorsAtTheDepthLimit() {
        val chain = (1..14).map { depth ->
            val parent = if (depth < 14) "step${depth + 1}" else "shared"
            """{"name":"step$depth","hidden":true,"inherits":"$parent"}"""
        }
        val presets = listOf(
            """{"name":"boundary","inherits":"step2"}""",
            """{"name":"clipped","inherits":"step1"}""",
            """{"name":"shared","inherits":"base"}""",
            $$"""{"name":"base","hidden":true,"binaryDir":"output/${presetName}"}""",
        ) + chain
        write("CMakePresets.json", """{"configurePresets":[${presets.joinToString()}]}""")

        assertEquals(
            listOf("", "build", "output/boundary", "output/shared").map(directory::resolve),
            CmakeDiscoveryAdapter.configuredBuildDirectories(directory).toList(),
        )
    }

    @Test
    fun cmakeClipsCyclesAtTheActiveAncestor() {
        write(
            "CMakePresets.json",
            $$"""
            {
              "configurePresets": [
                {"name":"a","inherits":["shared","fallback-a"]},
                {"name":"b","inherits":["shared","fallback-b"]},
                {"name":"shared","hidden":true,"inherits":["a","b"]},
                {"name":"fallback-a","hidden":true,"binaryDir":"from-a/${presetName}"},
                {"name":"fallback-b","hidden":true,"binaryDir":"from-b/${presetName}"}
              ]
            }
            """.trimIndent(),
        )

        assertEquals(
            listOf("", "build", "from-b/a", "from-a/b").map(directory::resolve),
            CmakeDiscoveryAdapter.configuredBuildDirectories(directory).toList(),
        )
    }

    @Test
    fun msbuildReadsClassicSolutionAndRestoresFileDirectoryAfterImport() {
        write("game.sln", "Project(\"{type}\") = \"Game\", \"src/game.vcxproj\", \"{project}\"")
        write(
            "src/game.vcxproj",
            """
            <Project>
                <Import Project="../metadata/deps.props"/>
                <PropertyGroup>
                    <VcpkgManifestInstalledBaseDir>$(MSBuildThisFileDirectory)sdk</VcpkgManifestInstalledBaseDir>
                </PropertyGroup>
                <PropertyGroup Condition="true"><VcpkgInstalledDir>ignored</VcpkgInstalledDir></PropertyGroup>
            </Project>
        """
                .trimIndent())
        write(
            "metadata/deps.props",
            """
            <Project><PropertyGroup>
                <SdkPath>$(MSBuildThisFileDirectory)../selected</SdkPath>
            </PropertyGroup></Project>
        """
                .trimIndent())
        write(
            "Directory.Build.targets",
            """
            <Project><PropertyGroup>
                <VcpkgInstalledDir>$(SdkPath)</VcpkgInstalledDir>
                <VcpkgInstalledDir Condition="true">ignored</VcpkgInstalledDir>
            </PropertyGroup></Project>
        """
                .trimIndent())
        val context = DiscoveryContext(directory, emptyMap())

        MsbuildDiscoveryAdapter().discover(context)

        assertEquals(
            listOf("selected", "src/sdk", "src/vcpkg_installed").map(directory::resolve),
            context.installations.keys.toList(),
        )
    }

    @Test
    fun msbuildExpandsSharedPropertyFilesForEachProject() {
        write(
            "game.sln",
            """
            Project("{type}") = "First", "first/game.vcxproj", "{first}"
            Project("{type}") = "Second", "second/game.vcxproj", "{second}"
            """.trimIndent(),
        )
        for (project in listOf("first", "second")) {
            write("$project/game.vcxproj", "<Project/>")
        }
        write(
            "Directory.Build.props",
            """
            <Project>
                <Import Project="metadata/shared.props"/>
                <PropertyGroup><VcpkgInstalledDir>$(SdkDir)</VcpkgInstalledDir></PropertyGroup>
            </Project>
            """.trimIndent(),
        )
        write(
            "metadata/shared.props",
            """
            <Project><PropertyGroup><SdkDir>$(MSBuildProjectDirectory)/sdk</SdkDir></PropertyGroup></Project>
            """.trimIndent(),
        )
        val context = DiscoveryContext(directory, emptyMap())

        MsbuildDiscoveryAdapter().discover(context)

        assertEquals(
            listOf("first/sdk", "first/vcpkg_installed", "second/sdk", "second/vcpkg_installed").map(directory::resolve),
            context.installations.keys.toList(),
        )
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun msbuildKeepsItsMetadataBudgetForProjectsAfterReachingTheProjectCap(rootProjectsFillCap: Boolean) {
        write(
            "p0.vcxproj",
            "<Project><PropertyGroup><VcpkgInstalledDir>root-sdk</VcpkgInstalledDir></PropertyGroup></Project>",
        )
        for (index in 1..30) {
            write("p$index.vcxproj", "<Project/>")
        }
        if (rootProjectsFillCap) {
            write(
                "root.csproj",
                "<Project><PropertyGroup><VcpkgInstalledDir>csharp-sdk</VcpkgInstalledDir></PropertyGroup></Project>",
            )
        }

        write(
            "first.slnx",
            """
            <Solution>
                <Project Path="p0.vcxproj"/>
                <Project Path="nested/game.vcxproj"/>
                <Project Path="ignored/game.vcxproj"/>
            </Solution>
            """.trimIndent(),
        )
        write("nested/game.vcxproj", "<Project/>")
        write("ignored/game.vcxproj", "<Project/>")
        for (index in 1..128) {
            write("unused$index.slnx", "<Solution/>")
            write("unused$index.sln", "")
        }

        val context = DiscoveryContext(directory, emptyMap())
        MsbuildDiscoveryAdapter().discover(context)

        val expected = listOf("root-sdk", "vcpkg_installed") +
            if (rootProjectsFillCap) "csharp-sdk" else "nested/vcpkg_installed"
        assertEquals(expected.map(directory::resolve), context.installations.keys.toList())
    }

    @Test
    fun xmakePrefersProjectConfigAndMesonReadsItsSavedBuildDirectory() {
        write("xmake.lua", "error('must not execute')")
        write(
            "config/.xmake/host/arch/xmake.conf",
            """
            ["vcpkg"] = "project-sdk",
            ["builddir"] = "output",
        """
                .trimIndent())
        write("home/.xmake/xmake.conf", "vcpkg = \"global-sdk\"")
        write("meson.build", "error('must not execute')")
        write(
            "output/meson-info/intro-dependencies.json",
            """
            [{
                "include_directories": "../headers/x64-linux/include",
                "compile_args": ["-I", "../compiler/x64-linux/include"],
                "link_args": ["-L../linker/x64-linux/lib"]
            }]
        """
                .trimIndent())
        for (root in listOf("headers", "compiler", "linker")) {
            write("$root/vcpkg/status", "")
        }
        val context = DiscoveryContext(directory, mapOf("XMAKE_CONFIGDIR" to "config", "XMAKE_GLOBALDIR" to "home"))

        XmakeDiscoveryAdapter().discover(context)
        MesonDiscoveryAdapter().discover(context)

        assertEquals(
            listOf("project-sdk/installed", "global-sdk/installed", "headers", "compiler", "linker")
                .map(directory::resolve),
            context.installations.keys.toList(),
        )
    }

    @Test
    fun xmakeAndMesonIgnoreSavedMetadataWhenTheirProjectMarkersAreMissingOrBlank() {
        write(".xmake/host/arch/xmake.conf", "vcpkg = \"project-sdk\"")
        write("home/.xmake/xmake.conf", "vcpkg = \"global-sdk\"")
        write("deps/vcpkg/status", "")
        write(
            "builddir/meson-info/intro-dependencies.json",
            """[{"include_directories": ["../deps/x64-linux/include"]}]""",
        )

        fun assertMetadataSkipped() {
            val context = DiscoveryContext(directory, mapOf("XMAKE_GLOBALDIR" to "home"))

            XmakeDiscoveryAdapter().discover(context)
            MesonDiscoveryAdapter().discover(context)

            assertTrue(context.installations.isEmpty())
            assertFalse(directory.resolve("builddir") in context.buildDirectories)
        }

        assertMetadataSkipped()

        write("xmake.lua", " \n")
        write("meson.build", "\n")

        assertMetadataSkipped()
    }

    private fun write(file: String, text: String) {
        val path = directory.resolve(file)
        Files.createDirectories(path.parent)
        Files.writeString(path, text)
    }
}
