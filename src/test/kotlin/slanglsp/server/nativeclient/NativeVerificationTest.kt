package slanglsp.server.nativeclient

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.impl.DocumentImpl
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiFile
import com.intellij.testFramework.TestApplicationManager
import com.intellij.testFramework.runInEdtAndWait
import java.lang.ref.Reference
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DidSaveTextDocumentParams
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.SymbolKind
import org.eclipse.lsp4j.services.TextDocumentService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import slanglsp.TestDependencies
import slanglsp.analysis.AnalysisDeadline
import slanglsp.analysis.DocumentSymbolReply
import slanglsp.analysis.DocumentSymbolRequests
import slanglsp.editor.NativeServerSupport
import slanglsp.replaceAllText
import slanglsp.server.ServerSettings
import slanglsp.server.protocol.DocumentUris
import slanglsp.settings.project.ProjectSettings

internal class NativeVerificationTest {
    @BeforeEach
    fun initializeApplication() {
        TestApplicationManager.getInstance()
    }

    @Test
    @Timeout(10)
    fun deliversVerificationRepliesInWindowsAndInRequestOrder() = runBlocking {
        val first = CompletableFuture<String>()
        val collected = mutableListOf<String>()

        listOf(1, 2, 3).forEachVerificationReply(2, send = { item ->
            when (item) {
                1 -> first
                2 -> CompletableFuture.completedFuture("second").also { first.complete("first") }
                else -> {
                    assertEquals(listOf("first", "second"), collected)
                    CompletableFuture.completedFuture("third")
                }
            }
        }) { _, reply ->
            collected.add(reply)
        }

        assertEquals(listOf("first", "second", "third"), collected)
    }

    @Test
    @Timeout(10)
    fun cancelsPendingVerificationRepliesWhenOneFails() {
        val pending = CompletableFuture<String>()
        val failure = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                listOf(1, 2, 3).forEachVerificationReply(2, send = { item ->
                    when (item) {
                        1 -> pending
                        2 -> CompletableFuture.failedFuture(IllegalStateException("Failed reply"))
                        else -> error("The next window should not be sent")
                    }
                }) { _, _ ->
                    error("A failed window should not deliver replies")
                }
            }
        }

        assertEquals("Failed reply", failure.message)
        assertTrue(pending.isCancelled)
    }

    @Test
    @Timeout(30)
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun stopsTheIdleVerificationProcessAndStartsAnotherOnDemand(@TempDir sdk: Path) {
        val executable = Path.of(TestDependencies.slangd()).toRealPath()
        val pid = sdk.resolve("pid")
        val wrapper = sdk.resolve("slangd")
        fun quoted(path: Path) = "'" + path.toString().replace("'", "'\"'\"'") + "'"
        Files.writeString(wrapper, "#!/bin/sh\nprintf '%s\\n' \"$$\" > ${quoted(pid)}\nexec ${quoted(executable)} \"$@\"\n")
        assertTrue(wrapper.toFile().setExecutable(true))

        val fixture = NativeServerSupport.isolatedFixture("VerificationIdle")
        runInEdtAndWait { fixture.setUp() }
        try {
            lateinit var source: PsiFile
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, wrapper.toString()) {
                    source = fixture.addFileToProject("standalone.slang", "int value() { return 1; }\n")
                    fixture.tempDirPath
                }
            }
            val document = runReadActionBlocking { source.fileDocument }
            suspend fun launchedPid(): Long = withContext(Dispatchers.IO) { Files.readString(pid).trim().toLong() }
            suspend fun process(): ProcessHandle = ProcessHandle.of(launchedPid()).orElseThrow()
            runBlocking {
                val idle = 250.milliseconds
                val verification = NativeVerification(fixture.project, this, idle)
                try {
                    suspend fun symbols() = checkNotNull(
                        verification.withSnapshot(source.virtualFile, document, document.modificationStamp) { it.documentSymbols() },
                    )

                    val reply = symbols()
                    val target = Location(source.virtualFile.toNioPath().toUri().toString(), Range(Position(0, 4), Position(0, 9)))
                    verification.withSnapshot(source.virtualFile, document, document.modificationStamp) {
                        it.rememberDefinition(4, listOf(target))
                    }
                    val initial = process()
                    val entered = CompletableDeferred<Unit>()
                    val finish = CompletableDeferred<Unit>()
                    val active = async {
                        verification.request(source.virtualFile, document, document.modificationStamp) { _, _ ->
                            entered.complete(Unit)
                            finish.await()
                        }
                    }
                    withTimeout(5.seconds) { entered.await() }
                    val serving = process()
                    delay(idle * 2)
                    assertTrue(serving.isAlive)
                    finish.complete(Unit)
                    active.await()
                    assertSame(reply, symbols())
                    withTimeout(5.seconds) { serving.onExit().await() }
                    assertFalse(initial.isAlive)
                    assertSame(reply, symbols(), "A self-contained cache hit must not restart slangd")
                    val cached = verification.withSnapshot(source.virtualFile, document, document.modificationStamp) {
                        it.cachedDefinition(4)
                    }
                    assertEquals(listOf(target), cached)
                    assertEquals(serving.pid(), launchedPid())

                    verification.request(source.virtualFile, document, document.modificationStamp) { _, _ -> }
                    assertTrue(process().isAlive)
                    assertFalse(serving.isAlive)
                } finally {
                    Disposer.dispose(verification)
                }
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun evictsByEstimatedBytesInAccessOrder() = runBlocking {
        val cache = NativeVerification.SymbolReplyCache(byteBudget = 2_500)
        val document = DocumentImpl("")
        val reply = DocumentSymbolReply(listOf(symbol("field")))

        suspend fun remember(uri: String, revision: Int = 1) {
            cache.remember(uri, revision, reply, document, document.modificationStamp)
        }

        remember("first")
        remember("second")
        assertSame(reply, cache.get("first", 1))
        remember("third")
        assertNull(cache.get("second", 1))
        assertSame(reply, cache.get("first", 1))
        assertSame(reply, cache.get("third", 1))

        assertNull(cache.get("first", 2))
        remember("first", revision = 2)
        assertSame(reply, cache.get("third", 1))
        assertSame(reply, cache.get("first", 2))
    }

    @Test
    fun keepsTheCountLimitAndClearsAccounting() = runBlocking {
        val cache = NativeVerification.SymbolReplyCache(byteBudget = 20_000)
        val document = DocumentImpl("")
        val reply = DocumentSymbolReply(emptyList())
        repeat(2) {
            repeat(32) { index ->
                cache.remember(index.toString(), 1, reply, document, document.modificationStamp)
            }
            assertSame(reply, cache.get("0", 1))
            cache.remember("next", 1, reply, document, document.modificationStamp)
            assertNull(cache.get("1", 1))
            assertSame(reply, cache.get("0", 1))

            cache.clear()
            assertNull(cache.get("0", 1))
        }
    }

    @Test
    fun bypassesOversizedMixedAndStaleRepliesWithoutEvictingSmallReplies() = runBlocking {
        val cache = NativeVerification.SymbolReplyCache(byteBudget = 4_000)
        val document = DocumentImpl("small() {}")
        val stamp = document.modificationStamp
        val small = DocumentSymbolReply(listOf(symbol("small", SymbolKind.Function, end = Position(0, 10))))
        cache.remember("small", 1, small, document, stamp)

        val container = symbol("container").apply {
            children = listOf(symbol("member").apply {
                detail = "d".repeat(2_000)
            })
        }
        val largeTree = DocumentSymbolReply(listOf(container))
        val mixed = DocumentSymbolReply(listOf(symbol("partial")), allHierarchical = false)
        for ((uri, reply) in listOf("nested" to largeTree, "mixed" to mixed)) {
            cache.remember(uri, 1, reply, document, stamp)
            assertNull(cache.get(uri, 1), uri)
            assertSame(small, cache.get("small", 1), uri)
        }

        cache.remember("stale", 1, small, document, stamp - 1)
        assertNull(cache.get("stale", 1))
        assertSame(small, cache.get("small", 1))
    }

    @Test
    fun cachesSparseFunctionsByReplyShape() = runBlocking {
        val cache = NativeVerification.SymbolReplyCache()
        val text = "int sparse() { /*" + "x".repeat(145 * 1024) + "*/ }\n"
        val document = DocumentImpl(text)
        val reply = DocumentSymbolReply(listOf(symbol("sparse", SymbolKind.Function, end = Position(0, text.length - 1))))

        cache.remember("sparse", 1, reply, document, document.modificationStamp)
        assertSame(reply, cache.get("sparse", 1))
    }

    @Test
    fun keepsOnlySuccessfulDefinitionRepliesForTheExactRevision() {
        val cache = NativeVerification.DefinitionReplyCache()
        val target = Location("file:///sample.slang", Range(Position(0, 3), Position(0, 6)))
        cache.remember("first revision", 15, listOf(target))
        target.range.start.character = 9

        val cached = checkNotNull(cache.get("first revision", 15)).single()
        assertEquals(3, cached.range.start.character)
        cached.range.start.character = 12
        assertEquals(3, cache.get("first revision", 15)?.single()?.range?.start?.character)
        assertNull(cache.get("second revision", 15))

        cache.remember("first revision", 20, emptyList())
        assertNull(cache.get("first revision", 20))
        cache.clear()
        assertNull(cache.get("first revision", 15))
    }

    @Test
    fun reusesTheLookupProofAcrossSnapshotsAndRechecksAfterEdits() {
        val text = "int value() { return 1; }\n"
        val buffer = DocumentImpl(text)
        var textReads = 0
        @Suppress("JavaDefaultMethodsNotOverriddenByDelegation") // Only stamps, user data and immutable text are read here.
        val document = object : Document by buffer {
            override fun getImmutableCharSequence(): CharSequence {
                textReads++
                return buffer.immutableCharSequence
            }
        }

        val original = runReadActionBlocking {
            val source = NativeVerification.Source(document)
            assertTrue(source.hasNoFileLookups())
            repeat(10) { assertTrue(NativeVerification.Source(document).hasNoFileLookups()) }
            assertEquals(1, textReads)
            source
        }

        runInEdtAndWait { runWriteAction { buffer.replaceAllText("import values;\n$text") } }
        runReadActionBlocking {
            assertFalse(original.hasNoFileLookups())
            assertEquals(1, textReads)
            repeat(10) { assertFalse(NativeVerification.Source(document).hasNoFileLookups()) }
            assertEquals(2, textReads)
        }
    }

    @Test
    fun synchronizesOnlyChangedTargetsAndReconcilesAfterAPartialSend() {
        val buffers = mutableListOf<Document>()
        var textReads = 0
        fun source(text: String): NativeVerification.Source {
            val buffer = DocumentImpl(text)
            @Suppress("JavaDefaultMethodsNotOverriddenByDelegation") // Only stamps, user data and immutable text are read here.
            val document = object : Document by buffer {
                override fun getImmutableCharSequence(): CharSequence {
                    textReads++
                    return buffer.immutableCharSequence
                }
            }
            buffers.add(document)
            return NativeVerification.Source(document)
        }

        val firstBase = source("first base")
        val secondBase = source("second base")
        val firstTarget = source("first override")
        val secondTarget = source("second override")
        val detached = source("outside the overlay")
        val base = mapOf("first" to firstBase, "second" to secondBase, "dependency" to source("unchanged"))
        var traversals = 0
        val documents = object : AbstractMap<String, NativeVerification.Source>() {
            override val size: Int get() = base.size

            override fun get(key: String): NativeVerification.Source? = base[key]

            override val entries: Set<Map.Entry<String, NativeVerification.Source>>
                get() {
                    traversals++
                    return base.entries
                }
        }

        val events = mutableListOf<String>()
        var failOnOpen = false
        val service = object : TextDocumentService {
            override fun didOpen(params: DidOpenTextDocumentParams) {
                check(!failOnOpen)
                events.add("open ${params.textDocument.uri}: ${params.textDocument.text}")
            }

            override fun didClose(params: DidCloseTextDocumentParams) {
                events.add("close ${params.textDocument.uri}")
            }

            override fun didChange(params: DidChangeTextDocumentParams) = error("Unexpected change notification")
            override fun didSave(params: DidSaveTextDocumentParams) = error("Unexpected save notification")
        }
        val sync = NativeVerification.DocumentSync()
        fun synchronize(uri: String, source: NativeVerification.Source, vararg expected: String) {
            events.clear()
            assertTrue(runBlocking { sync.synchronize(service, documents, uri, source) })
            assertEquals(expected.toList(), events)
            assertEquals(expected.count { it.startsWith("open ") }, textReads)
            textReads = 0
        }

        assertEquals(0, textReads, "Gathering document revisions does not read any text")
        synchronize("first", firstTarget, "open first: first override", "open second: second base", "open dependency: unchanged")
        synchronize("first", firstTarget)
        synchronize("second", secondTarget, "close first", "close second", "open first: first base", "open second: second override")
        synchronize("detached", detached, "close second", "open second: second base", "open detached: outside the overlay")
        synchronize("detached", firstTarget, "close detached", "open detached: first override")
        synchronize("first", firstBase, "close detached")
        assertEquals(1, traversals)

        events.clear()
        val stale = source("before edit")
        val editedBuffer = buffers.last()
        runInEdtAndWait { runWriteAction { editedBuffer.replaceAllText("after edit") } }
        textReads = 0
        assertFalse(runBlocking { sync.synchronize(service, documents, "second", stale) })
        assertTrue(events.isEmpty())
        assertEquals(0, textReads)

        failOnOpen = true
        assertThrows(IllegalStateException::class.java) {
            runBlocking { sync.synchronize(service, documents, "second", secondTarget) }
        }
        failOnOpen = false
        textReads = 0
        synchronize("first", firstBase, "open second: second base")
        assertEquals(2, traversals)
        // The test owns these detached buffers; the verification state holds only weak references.
        Reference.reachabilityFence(buffers)
    }

    @Test
    @Timeout(60)
    fun updatesTheSharedSnapshotAfterEditsSavesReloadsAndSettingsChanges(@TempDir external: Path) {
        val fixture = NativeServerSupport.isolatedFixture("VerificationSnapshots")
        lateinit var target: PsiFile
        lateinit var dependency: PsiFile
        val caller = "import selections;\nint caller() { return select(); }\n"
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    target = fixture.addFileToProject("caller.slang", caller)
                    dependency = fixture.addFileToProject(
                        "selections.slang",
                        """
                            module selections;
                            #ifdef ALTERNATE
                            public int select() { return 2; }
                            #else
                            public int select() { return 1; }
                            #endif
                        """.trimIndent(),
                    )
                    fixture.tempDirPath
                }
            }
            val project = fixture.project
            val file = target.virtualFile
            val (document, imported) = runReadActionBlocking { target.fileDocument to dependency.fileDocument }
            val requests = project.service<NativeNavigationRequests>()
            val verification = project.service<NativeVerification>()
            val documents = FileDocumentManager.getInstance()
            val outsidePath = Files.writeString(external.resolve("outside.slang"), "int outside;\n")
            val outside = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(outsidePath))
            val outsideDocument = runReadActionBlocking { checkNotNull(documents.getDocument(outside)) }

            fun definitionLine(): Int = requests.verificationDefinitions(
                file, document, document.modificationStamp, listOf(caller.indexOf("select()")),
                reuseSuccessfulReplies = true,
            ).use { batch ->
                val location = checkNotNull(AnalysisDeadline.await(batch.replies.single())).single()
                assertEquals(DocumentUris.fileUri(dependency.virtualFile), DocumentUris.normalizeUri(location.uri))
                location.range.start.line
            }

            fun prependComment() = runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(project) { imported.insertString(0, "// moved\n") }
            }

            assertEquals(4, definitionLine())
            assertEquals(4, definitionLine())
            val symbols = runBlocking {
                checkNotNull(verification.withSnapshot(file, document, document.modificationStamp) {
                    it.documentSymbols()
                })
            }
            fun batchSymbols() = AnalysisDeadline.await(
                DocumentSymbolRequests.get(target, document, document.modificationStamp, batch = true),
            )
            assertEquals(listOf("caller"), symbols.nested.map { it.name })
            assertSame(symbols, batchSymbols())
            fun connectedServer() = runBlocking {
                verification.request(file, document, document.modificationStamp) { server, _ -> server }
            }
            val connected = checkNotNull(connectedServer())
            runInEdtAndWait {
                val settings = ProjectSettings.getInstance(project)
                settings.loadState(settings.state.copy(clangFormatStyle = "LLVM", enableInlayHintsForDeducedTypes = false))
                ServerSettings.notifySettingsChanged(project)
            }
            assertSame(symbols, batchSymbols(), "Display-only settings must keep the verified reply")
            assertSame(connected, connectedServer(), "Display-only settings must keep the verification session")
            try {
                runInEdtAndWait {
                    WriteCommandAction.runWriteCommandAction(project) { outsideDocument.insertString(0, "// Not sent\n") }
                }
                assertSame(symbols, batchSymbols(), "An unsent edit should keep the verified reply")
            } finally {
                runInEdtAndWait { documents.saveDocument(outsideDocument) }
            }
            ServerSettings.invalidateAnalysis(project)
            val afterServerChange = batchSymbols()
            assertEquals(listOf("caller"), afterServerChange?.nested?.map { it.name })
            assertNotSame(symbols, afterServerChange)
            assertSame(afterServerChange, batchSymbols())
            verification.reset()
            val afterReset = batchSymbols()
            assertEquals(listOf("caller"), afterReset?.nested?.map { it.name })
            assertNotSame(afterServerChange, afterReset)
            assertSame(afterReset, batchSymbols())
            prependComment()
            assertEquals(5, definitionLine())
            val afterEdit = batchSymbols()
            assertEquals(listOf("caller"), afterEdit?.nested?.map { it.name })
            assertNotSame(afterReset, afterEdit)
            assertSame(afterEdit, batchSymbols())
            runInEdtAndWait { documents.saveDocument(imported) }
            assertFalse(documents.isDocumentUnsaved(imported))
            assertEquals(5, definitionLine())

            prependComment()
            assertEquals(6, definitionLine())
            runInEdtAndWait { documents.reloadFromDisk(imported, project) }
            assertFalse(documents.isDocumentUnsaved(imported))
            assertEquals(5, definitionLine())

            runInEdtAndWait {
                runWriteAction {
                    dependency.virtualFile.setBinaryContent(("// saved edit\n" + imported.text).toByteArray())
                }
            }
            assertEquals(6, definitionLine(), "A saved dependency edit must refresh the existing server workspace")

            runInEdtAndWait {
                val settings = ProjectSettings.getInstance(project)
                settings.loadState(settings.state.copy(predefinedMacros = mutableListOf("ALTERNATE=1")))
            }
            assertEquals(4, definitionLine())
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    @Timeout(60)
    fun preservesOnlySelfContainedRepliesWhenAnArbitraryIncludeFileIsSaved() {
        val fixture = NativeServerSupport.isolatedFixture("VerificationSavedContent")
        lateinit var standalone: PsiFile
        lateinit var dependent: PsiFile
        lateinit var header: PsiFile
        val standaloneCode = "int ownFunction() { return 1; }\nint first() { return ownFunction(); }\n"
        val dependentCode = "#include \"library.txt\"\nint second() { return fromHeader(); }\n"
        val originalHeader = "int fromHeader() { return 2; }\n"
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    standalone = fixture.addFileToProject("standalone.slang", standaloneCode)
                    dependent = fixture.addFileToProject("dependent.slang", dependentCode)
                    header = fixture.addFileToProject("library.txt", originalHeader)
                    FileDocumentManager.getInstance().saveAllDocuments()
                    fixture.tempDirPath
                }
            }
            val requests = fixture.project.service<NativeNavigationRequests>()
            val verification = fixture.project.service<NativeVerification>()
            val standaloneDocument = runReadActionBlocking { standalone.fileDocument }
            val dependentDocument = runReadActionBlocking { dependent.fileDocument }
            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    dependentDocument.insertString(dependentDocument.textLength, "int onlyInBuffer() { return 3; }\n")
                }
            }
            fun symbols(file: PsiFile, document: Document): DocumentSymbolReply = checkNotNull(
                AnalysisDeadline.await(requests.verificationSymbols(file.virtualFile, document, document.modificationStamp)),
            )
            fun definitionLine(file: PsiFile, document: Document, offset: Int): Int =
                requests.verificationDefinitions(
                    file.virtualFile, document, document.modificationStamp, listOf(offset), reuseSuccessfulReplies = true,
                ).use { batch -> checkNotNull(AnalysisDeadline.await(batch.replies.single())).single().range.start.line }

            val local = symbols(standalone, standaloneDocument)
            val imported = symbols(dependent, dependentDocument)
            val localCall = standaloneCode.lastIndexOf("ownFunction()")
            val call = dependentCode.indexOf("fromHeader()")
            assertEquals(0, definitionLine(standalone, standaloneDocument, localCall))
            assertEquals(0, definitionLine(dependent, dependentDocument, call))
            assertTrue(local.nested.any { it.name == "ownFunction" })
            assertTrue(imported.nested.any { it.name == "onlyInBuffer" })

            runInEdtAndWait {
                runWriteAction { header.virtualFile.setBinaryContent(("// moved\n$originalHeader").encodeToByteArray()) }
            }

            assertSame(local, symbols(standalone, standaloneDocument))
            val cached = runBlocking {
                verification.withSnapshot(standalone.virtualFile, standaloneDocument, standaloneDocument.modificationStamp) {
                    it.cachedDefinition(localCall)
                }
            }
            assertEquals(0, cached?.single()?.range?.start?.line)
            val refreshed = symbols(dependent, dependentDocument)
            assertNotSame(imported, refreshed)
            assertTrue(refreshed.nested.any { it.name == "onlyInBuffer" })
            assertEquals(1, definitionLine(dependent, dependentDocument, call))
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    private fun symbol(
        name: String,
        kind: SymbolKind = SymbolKind.Variable,
        startLine: Int = 0,
        end: Position = Position(startLine, name.length),
    ): DocumentSymbol {
        val selection = Range(Position(startLine, 0), Position(startLine, name.length))
        return DocumentSymbol(name, kind, Range(selection.start, end), selection)
    }
}
