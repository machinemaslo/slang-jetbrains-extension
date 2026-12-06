package slanglsp.discovery

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import slanglsp.discovery.ExecutableLocator.Executable
import slanglsp.discovery.ExecutableLocator.Source
import slanglsp.discovery.ExecutableLocator.locate

internal class VcpkgDiscoveryTest {
    @TempDir var root: Path? = null

    @Test
    @Throws(Exception::class)
    fun resolvesExplicitDirectoryAgainstProjectRoot() {
        val tool = executable("vcpkg_installed/tools/shader-slang/slangd")
        val project = Files.createDirectories(root!!.resolve("build/playground"))
        Assertions.assertEquals(
            tool.toString(),
            locate(Source.entries, "../../vcpkg_installed/tools/shader-slang", { null }, null, "slangd", project.toString())?.path)
        Assertions.assertEquals(
            tool.toString(), locate(Source.entries, tool.parent.toString(), { null }, null, "slangd", project.toString())?.path)
    }

    @Test
    fun usesTheIdeDirectoryWhenAProjectOverrideIsMissingOrUnavailable() {
        val name = ExecutableLocator.slangdName
        val default = executable("ide/$name")
        val local = executable("project/tools/$name")
        val project = local.parent.parent
        for ((directory, expected) in listOf("" to default, "unavailable" to default, "tools" to local)) {
            Assertions.assertEquals(
                Executable(expected.toString(), Source.CONFIGURED),
                locate(Source.entries, directory, { null }, null, name, project.toString(),
                    defaultDirectory = default.parent.toString()),
            )
        }
    }

    @Test
    @Throws(Exception::class)
    fun honorsReorderedSourcesAndSkipsUnavailableBundledSource() {
        val explicit = executable("explicit/slangd")
        val local = executable("local/slangd")
        val onPath = executable("path/slangd")
        val path = onPath.parent.toString()
        val directory = explicit.parent.toString()
        Assertions.assertEquals(
            Executable(local.toString(), Source.VCPKG),
            locate(Source.entries, directory, { local.toString() }, path, "slangd"),
        )
        Assertions.assertEquals(
            Executable(explicit.toString(), Source.CONFIGURED),
            locate(Source.entries, directory, { null }, path, "slangd"),
        )
        Assertions.assertEquals(
            Executable(onPath.toString(), Source.PATH),
            locate(
                listOf(Source.BUNDLED, Source.PATH, Source.VCPKG, Source.CONFIGURED),
                directory,
                { Assertions.fail<String>("vcpkg should not be probed after PATH succeeds") },
                path,
                "slangd",
            ),
        )
        Assertions.assertEquals(
            Executable(local.toString(), Source.VCPKG),
            locate(listOf(Source.VCPKG, Source.CONFIGURED, Source.PATH, Source.BUNDLED), directory,
                { local.toString() }, path, "slangd"),
        )
        Assertions.assertNull(locate(Source.entries, null, { null }, null, "slangd"))
        val managed = executable("managed/bin/slangd")
        Assertions.assertEquals(
            Executable(managed.toString(), Source.BUNDLED),
            locate(Source.entries, null, { null }, null, "slangd", managed = { managed.toString() }),
        )
    }

    @Test
    @Throws(Exception::class)
    fun findsServerBesideLinkedCompilerButPrefersServerOnPath() {
        Assumptions.assumeFalse(
            System.getProperty("os.name").startsWith("Windows"),
            "Creating symlinks may require elevated privileges on Windows")
        val compiler = executable("sdk/slangc")
        val bin = Files.createDirectories(root!!.resolve("bin"))
        Files.createSymbolicLink(bin.resolve("slangc"), compiler)
        Assertions.assertNull(locate(Source.entries, "", { null }, bin.toString(), "slangd"))
        val server = executable("sdk/slangd")
        Assertions.assertEquals(
            server.toRealPath().toString(), locate(Source.entries, "", { null }, bin.toString(), "slangd")?.path)
        val direct = executable("other/slangd")
        Assertions.assertEquals(
            direct.toString(),
            locate(Source.entries, "", { null }, bin.toString() + File.pathSeparator + direct.parent, "slangd")?.path)
    }

    @Throws(Exception::class)
    private fun file(relative: String, content: String): Path {
        val path = root!!.resolve(relative)
        Files.createDirectories(path.parent)

        return Files.writeString(path, content)
    }

    @Throws(Exception::class)
    private fun executable(relative: String): Path {
        val path = file(relative, "test fixture")
        Assertions.assertTrue(path.toFile().setExecutable(true))

        return path
    }

    private fun discover(): String? {
        return VcpkgDiscovery("slangd", "Linux", "amd64").find(root!!)
    }

    @Test
    @Throws(Exception::class)
    fun findsManifestInstallationIncludingTransitivePackage() {
        file("vcpkg.json", "{\"dependencies\":[\"some-parent-package\"]}")
        val tool = executable("vcpkg_installed/x64-linux/tools/shader-slang/slangd")
        Assertions.assertEquals(tool.toString(), discover())
    }

    @ParameterizedTest
    @CsvSource(
        "Windows 11, amd64, x64-windows, slangd.exe",
        "Windows 11, aarch64, arm64-windows, slangd.exe",
        "Mac OS X, x86_64, x64-osx, slangd",
        "Mac OS X, aarch64, arm64-osx, slangd",
        "Darwin, arm64, arm64-osx, slangd",
        "Linux, amd64, x64-linux, slangd",
        "Linux, aarch64, arm64-linux, slangd")
    @Throws(Exception::class)
    fun selectsHostToolAcrossOperatingSystems(os: String, arch: String, triplet: String?, name: String) {
        file("vcpkg.json", "{}")

        for (candidate in arrayOf("x64-windows", "arm64-windows", "x64-osx", "arm64-osx", "x64-linux", "arm64-linux")) {
            executable(
                "vcpkg_installed/" +
                    candidate +
                    "/tools/shader-slang/" +
                    (if (candidate.endsWith("windows")) "slangd.exe" else "slangd"))
        }
        Assertions.assertEquals(
            root!!.resolve("vcpkg_installed/$triplet/tools/shader-slang/$name").toString(),
            VcpkgDiscovery(name, os, arch).find(root!!))
    }

    @Test
    @Throws(Exception::class)
    fun readsCustomInstallDirectoryFromCmakeCache() {
        file("vcpkg.json", "{}")
        val tool = executable("custom-install/x64-linux/tools/shader-slang/slangd")
        file(
            "CMakePresets.json",
            $$"""
                {"version":3,"configurePresets":[{"name":"debug","binaryDir":"${sourceDir}/build/cache/debug"}]}
                
                """
                .trimIndent())
        file(
            "build/cache/debug/CMakeCache.txt",
            "VCPKG_INSTALLED_DIR:PATH=" +
                root!!.resolve("custom-install") +
                "\nVCPKG_TARGET_TRIPLET:STRING=arm64-linux\n")
        executable("custom-install/arm64-linux/tools/shader-slang/slangd")
        Assertions.assertEquals(tool.toString(), discover())
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun environmentHostPreservesEarlierMetadataCandidate() {
        val first = executable("first/x64-custom/tools/shader-slang/slangd")
        val second = executable("second/x64-linux/tools/shader-slang/slangd")
        val firstInstallation = root!!.resolve("first").toString()
        file("CMakeCache.txt", "VCPKG_INSTALLED_DIR:PATH=$firstInstallation\n")
        file("build/CMakeCache.txt", "VCPKG_INSTALLED_DIR:PATH=${root!!.resolve("second")}\n")

        val discovery = VcpkgDiscovery("slangd", "Linux", "amd64")
        Assertions.assertEquals(second.toString(), discovery.find(root!!))
        val environment = mapOf("VCPKG_INSTALLED_DIR" to firstInstallation, "VCPKG_HOST_TRIPLET" to "x64-custom")
        Assertions.assertEquals(first.toString(), discovery.find(root!!, environment))
    }

    @Test
    @Throws(Exception::class)
    fun skipsVcpkgWhenAnEarlierSourceSucceeds() {
        val explicit = executable("explicit/slangd")
        val onPath = executable("path/slangd")
        val mustNotDiscover: () -> String? = {
            Assertions.fail<String>("vcpkg must not be scanned")
        }
        Assertions.assertEquals(
            explicit.toString(),
            locate(listOf(Source.CONFIGURED, Source.VCPKG, Source.PATH, Source.BUNDLED),
                explicit.parent.toString(), mustNotDiscover, onPath.parent.toString(), "slangd")?.path)
    }

    @Test
    @Throws(Exception::class)
    fun vcpkgWinsOverPathAndMissingVcpkgFallsBack() {
        val local = executable("local/slangd")
        val onPath = executable("path/slangd")
        Assertions.assertEquals(
            local.toString(), locate(Source.entries, "", { local.toString() }, onPath.parent.toString(), "slangd")?.path)
        Assertions.assertEquals(
            onPath.toString(), locate(Source.entries, "missing", { null }, onPath.parent.toString(), "slangd")?.path)
    }
}
