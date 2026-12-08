package slanglsp.editor.navigation

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.runInEdtAndWait
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import slanglsp.editor.NativeServerSupport
import slanglsp.settings.project.ProjectSettings

internal class UsageSearchTest {
    @Test
    fun interleavesPendingNamesAndDropsResolvedNamesBeforeTheNextWindow() {
        val occurrences = linkedMapOf(
            "resolved" to listOf(1),
            "common" to (10..30).toList(),
            "other" to (40..45).toList(),
            "declarationOnly" to listOf(50),
        )
        val pending = mutableSetOf("common", "other", "declarationOnly")
        val declarationOffsets = mapOf("common" to 10, "declarationOnly" to 50)
        val windows = UsageSearch.unusedReferenceWindows(occurrences, pending, declarationOffsets::get).iterator()

        assertEquals(
            listOf(
                11 to "common", 40 to "other",
                12 to "common", 41 to "other",
                13 to "common", 42 to "other",
                14 to "common", 43 to "other",
            ),
            windows.next(),
        )
        pending.remove("common")
        assertEquals(listOf(44 to "other", 45 to "other"), windows.next())
        assertFalse(windows.hasNext())
    }

    @Test
    fun batchCandidateDataSurvivesUnrelatedEditsButRechecksTheChangedBuffer(@TempDir directory: Path) {
        val fixture = NativeServerSupport.isolatedFixture("BatchUsageCandidates")
        val code = "float BB; float Aa; float BBA; // Aa\nfloat f() { return BB + Aa; }\n"
        val text = "$code/* trailing comment */\n"
        lateinit var source: PsiFile
        lateinit var candidate: PsiFile
        lateinit var onDisk: PsiFile
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                source = fixture.addFileToProject("source.slang", "float BB;\nfloat sourceOnly;\n")
                candidate = fixture.addFileToProject("candidate.slang", text)
                onDisk = fixture.addFileToProject("onDisk.slang", "float diskOnly;\n")
                FileDocumentManager.getInstance().saveAllDocuments()
            }
            val project = fixture.project
            val documents = PsiDocumentManager.getInstance(project)
            val document = runReadActionBlocking { checkNotNull(documents.getDocument(candidate)) }
            val service = project.service<ProjectUsageCandidates>()
            val sourceFile = source.virtualFile
            val candidateFile = candidate.virtualFile

            fun candidates(names: Set<String>, from: VirtualFile = sourceFile): List<VirtualFile> {
                val visited = mutableListOf<VirtualFile>()
                assertTrue(IndexedSourceFiles.processWordCandidates(project, names, from, service.postings, visited::add))
                return visited
            }

            assertEquals(listOf(candidateFile), candidates(setOf("BB", "sourceOnly")))
            assertEquals(listOf(sourceFile), candidates(setOf("BB"), candidateFile))
            assertEquals(listOf(candidateFile), candidates(linkedSetOf("BB", "Aa", "sourceOnly")))

            val pending = linkedSetOf("BB", "diskOnly", "π")
            val approximateCandidates = mutableListOf<VirtualFile>()
            assertTrue(IndexedSourceFiles.processWordCandidates(project, pending, sourceFile, service.postings) { file ->
                approximateCandidates.add(file)
                // A resolved posting can still reveal a candidate for another name in an approximate search.
                pending.remove("BB")
                pending.remove("diskOnly")
                true
            })
            assertEquals(listOf(candidateFile, onDisk.virtualFile), approximateCandidates)

            assertEquals(
                UsageCandidates.index(text, setOf("BB")),
                service.occurrences.index(candidateFile, document, document.modificationStamp, text, setOf("BB")),
            )
            val bb = setOf("BB")
            val focused = service.occurrences.index(candidateFile, document, document.modificationStamp, text, bb)
            val cachedText = object : CharSequence {
                override val length: Int get() = text.length
                override fun get(index: Int): Char = error("A focused cache hit should not read character $index")
                override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
                    error("A focused cache hit should not scan the text")
            }
            assertEquals(focused, service.occurrences.index(candidateFile, document, document.modificationStamp, cachedText, bb))
            assertEquals(
                UsageCandidates.index(text, setOf("Aa")),
                service.occurrences.index(candidateFile, document, document.modificationStamp, text, setOf("Aa")),
            )

            val outsidePath = Files.writeString(directory.resolve("outside.slang"), "float unrelated;\n")
            val outside = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(outsidePath))
            val outsideBuffer = runReadActionBlocking {
                assertFalse(ProjectFileIndex.getInstance(project).isInContent(outside))
                checkNotNull(FileDocumentManager.getInstance().getDocument(outside))
            }
            val before = runReadActionBlocking { service.revision() }
            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(project) { outsideBuffer.insertString(0, "// edited elsewhere\n") }
            }
            // Committing PSI for an external Slang file can advance the IDE's language-wide counter.
            assertEquals(before.sources.documents, runReadActionBlocking { service.revision().sources.documents })
            assertEquals(focused, service.occurrences.index(candidateFile, document, document.modificationStamp, cachedText, bb))
            runInEdtAndWait {
                val settings = ProjectSettings.getInstance(project)
                settings.loadState(settings.state.copy(predefinedMacros = mutableListOf("USED_IN_SNAPSHOT=1")))
            }
            assertNotEquals(before.settings, runReadActionBlocking { service.revision().settings })

            var lastVisited = -1
            val tracked = object : CharSequence {
                override val length: Int get() = text.length
                override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = text.subSequence(startIndex, endIndex)

                override fun get(index: Int): Char {
                    lastVisited = maxOf(lastVisited, index)
                    return text[index]
                }
            }
            val names = linkedSetOf("Aa", "BB", "missing")
            val warm = service.occurrences.index(candidateFile, document, document.modificationStamp, tracked, names)
            assertEquals(UsageCandidates.index(text, names), warm)
            assertEquals(listOf("BB", "Aa"), warm.keys.toList())
            assertTrue(lastVisited in code.indices, "Semantic invalidation must not rescan an unchanged candidate")

            val added = setOf("addedInBuffer")
            assertTrue(candidates(added).isEmpty())
            val beforeEdit = runReadActionBlocking { service.revision() }
            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(project) {
                    document.insertString(0, "float addedInBuffer;\n")
                }
                assertFalse(documents.isCommitted(document))
                assertTrue(FileDocumentManager.getInstance().isDocumentUnsaved(document))
            }
            assertNotEquals(beforeEdit.sources.documents, runReadActionBlocking { service.revision().sources.documents })
            assertEquals(listOf(candidateFile), candidates(added))
            assertEquals(
                listOf(candidateFile, onDisk.virtualFile),
                candidates(linkedSetOf("diskOnly", "addedInBuffer")),
                "The unsaved buffer is verified before disk postings",
            )
            assertEquals(
                listOf("float ".length),
                service.occurrences.index(candidateFile, document, document.modificationStamp, document.text, added)
                    .getValue("addedInBuffer"),
            )

            runInEdtAndWait {
                FileDocumentManager.getInstance().saveDocument(document)
                FileDocumentManager.getInstance().saveDocument(outsideBuffer)
            }
            assertEquals(listOf(candidateFile), candidates(added))

            val savedName = setOf("addedOnDisk")
            assertEquals(listOf(onDisk.virtualFile), candidates(setOf("diskOnly")))
            assertTrue(candidates(savedName).isEmpty())
            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(project) {
                    onDisk.virtualFile.setBinaryContent("float addedOnDisk;\n".encodeToByteArray())
                }
            }
            assertTrue(candidates(setOf("diskOnly")).isEmpty())
            assertEquals(listOf(onDisk.virtualFile), candidates(savedName))
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
