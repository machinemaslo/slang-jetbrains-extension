package slanglsp.discovery

import com.google.gson.JsonParser
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.ManagingFS
import com.intellij.testFramework.runInEdtAndWait
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import slanglsp.discovery.ExecutableLocator.slangdName
import slanglsp.editor.NativeServerSupport

internal class VcpkgManifestTest {
    @Test
    fun discoversTheNearestManifestAndOffersAProjectManifestOnlyWhenVcpkgIsDetected(@TempDir root: Path) {
        val discovery = VcpkgDiscovery(slangdName, System.getProperty("os.name"), System.getProperty("os.arch"))
        val source = Files.createDirectories(root.resolve("shaders")).resolve("test.slang")
        assertNull(discovery.newAttempt(root, emptyMap()).importManifest(source))
        Files.createDirectories(root.resolve("vcpkg_installed"))
        val rootManifest = root.resolve("vcpkg.json")
        assertEquals(rootManifest, discovery.newAttempt(root, emptyMap()).importManifest(source))

        Files.writeString(rootManifest, "{}")
        val manifest = Files.writeString(source.resolveSibling("vcpkg.json"), "{}")
        assertEquals(manifest, discovery.newAttempt(root, emptyMap()).importManifest(source))
    }

    @Test
    fun sharesSavedBuildObservationsWithinOneRecoveryAttempt(@TempDir root: Path) {
        val discovery = VcpkgDiscovery(slangdName, System.getProperty("os.name"), System.getProperty("os.arch"))
        val source = Files.createDirectories(root.resolve("shaders")).resolve("test.slang")
        val attempt = discovery.newAttempt(root, emptyMap())
        assertNull(attempt.findExecutable())

        val metadataManifest = Files.writeString(Files.createDirectory(root.resolve("dependencies")).resolve("vcpkg.json"), "{}")
        val build = Files.createDirectory(root.resolve("cmake-build-new"))
        Files.writeString(build.resolve("CMakeCache.txt"), "VCPKG_MANIFEST_DIR:PATH=../dependencies\n")
        assertNull(attempt.importManifest(source))

        val retry = discovery.newAttempt(root, emptyMap())
        assertNull(retry.findExecutable())
        assertEquals(metadataManifest, retry.importManifest(source))
        val nearest = Files.writeString(source.resolveSibling("vcpkg.json"), "{}")
        assertEquals(nearest, retry.importManifest(source))
    }

    @Test
    fun addsAHostDependencyWithoutReplacingOrDuplicatingExistingDependencies() {
        val fixture = NativeServerSupport.isolatedFixture("SlangVcpkgManifestImport")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                val manifest = fixture.addFileToProject("vcpkg.json", """
                    {
                      "name": "test",
                      "dependencies": [
                        "fmt",
                        {"name": "zlib", "host": true}
                      ]
                    }
                """.trimIndent()).virtualFile
                val path = manifest.toNioPath()
                importVcpkgSlang(fixture.project, path)
                assertEquals(manifest, FileEditorManager.getInstance(fixture.project).selectedFiles.single())
                val updated = readSavedManifest(manifest)
                val dependencies = JsonParser.parseString(updated).asJsonObject.getAsJsonArray("dependencies")
                assertEquals(3, dependencies.size())
                assertEquals("fmt", dependencies[0].asString)
                assertEquals("zlib", dependencies[1].asJsonObject.get("name").asString)
                assertEquals("shader-slang", dependencies[2].asJsonObject.get("name").asString)
                assertTrue(dependencies[2].asJsonObject.get("host").asBoolean)
                assertNotNull(addSlangToManifest(fixture.project, path))
                assertEquals(updated, readSavedManifest(manifest))

                val malformed = fixture.addFileToProject("invalid/vcpkg.json", """{"dependencies":false}""").virtualFile
                assertThrows(IOException::class.java) { addSlangToManifest(fixture.project, malformed.toNioPath()) }
                assertEquals("""{"dependencies":false}""", Files.readString(malformed.toNioPath()))

                val empty = fixture.addFileToProject("empty/vcpkg.json", "{}").virtualFile
                val newManifest = Files.createDirectory(path.parent.resolve("new")).resolve("vcpkg.json")
                for (unconfigured in listOf(empty.toNioPath(), newManifest)) {
                    val saved = requireNotNull(addSlangToManifest(fixture.project, unconfigured))
                    val added = JsonParser.parseString(readSavedManifest(saved)).asJsonObject.getAsJsonArray("dependencies")
                    assertNotNull(added, "Expected dependencies in $unconfigured")
                    assertEquals("shader-slang", added.single().asJsonObject.get("name").asString)
                }
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Suppress("UnstableApiUsage") // Wait for this file's queued VFS write before asserting its physical contents.
    private fun readSavedManifest(file: VirtualFile): String {
        ManagingFS.getInstance().flushPendingUpdates(file)
        return Files.readString(file.toNioPath())
    }
}
