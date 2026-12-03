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
        assertNull(discovery.importManifest(root, source, emptyMap()))
        Files.createDirectories(root.resolve("vcpkg_installed"))
        assertEquals(root.resolve("vcpkg.json"), discovery.importManifest(root, source, emptyMap()))

        val manifest = Files.writeString(source.resolveSibling("vcpkg.json"), "{}")
        assertEquals(manifest, discovery.importManifest(root, source, emptyMap()))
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

    private fun readSavedManifest(file: VirtualFile): String {
        // The IntelliJ VFS can finish saving after the write action returns.
        ManagingFS.getInstance().flushPendingUpdates(file)
        return Files.readString(file.toNioPath())
    }
}
