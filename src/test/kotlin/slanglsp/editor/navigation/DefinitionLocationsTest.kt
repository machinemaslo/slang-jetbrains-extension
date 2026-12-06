package slanglsp.editor.navigation

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.testFramework.fixtures.impl.TempDirTestFixtureImpl
import com.intellij.testFramework.runInEdtAndWait
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import slanglsp.server.protocol.DocumentUris.fileUri

internal class DefinitionLocationsTest {
    @Test
    @Throws(Exception::class)
    fun correctsShiftedColumnsWithoutGuessingBetweenSameLineNames() {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val fixture =
            factory.createCodeInsightFixture(
                factory.createLightFixtureBuilder("SlangDefinitionLocations").getFixture(), TempDirTestFixtureImpl())
        runInEdtAndWait { fixture.setUp() }

        try {
            runInEdtAndWait {
                val definitions = DefinitionLocations()
                val file =
                    fixture.addFileToProject(
                        "grid_traversal.slang",
                        "module grid_traversal;\npublic bool intersect_box(\n\tfloat3 origin) { return true; }\n")
                val expected = Range(Position(1, 12), Position(1, 25))

                // Exercise URI and column repair together, including on Linux CI.
                val encodedUri =
                    fileUri(file.virtualFile).toString().replace("grid_traversal.slang", "%67rid_traversal.slang")
                val location = Location(encodedUri, Range(Position(1, 1), Position(1, 2)))
                val repaired = definitions.normalize(file, 0, "intersect_box", listOf(location))
                Assertions.assertEquals(1, repaired.size)
                Assertions.assertEquals(fileUri(file.virtualFile).toString(), repaired.first().uri)
                Assertions.assertEquals(expected, repaired.first().range)
                repaired.first().range.start.character = 0
                Assertions.assertEquals(expected, definitions.normalize(file, 0, "intersect_box", listOf(location)).single().range)
                val missing = Location("$encodedUri.missing", expected)
                Assertions.assertTrue(definitions.normalize(file, 0, "intersect_box", listOf(missing)).isEmpty())

                val duplicate = Location(encodedUri, Range(Position(1, 1), Position(1, 2)))
                val otherEnd = Location(encodedUri, Range(Position(1, 1), Position(1, 3)))
                val remote = Location("slang://external/definition", expected)
                val replies = listOf(location, remote, duplicate, otherEnd)
                val canonical = Location(fileUri(file.virtualFile).toString(), expected)
                val setLike = DefinitionLocations(deduplicateWireLocations = true)
                Assertions.assertEquals(
                    listOf(canonical, remote, canonical),
                    setLike.normalize(file, 0, "intersect_box", replies),
                )
                Assertions.assertEquals(
                    listOf(canonical, remote, canonical, canonical),
                    definitions.normalize(file, 0, "intersect_box", replies),
                )

                for (column in intArrayOf(1, 2, 12, 200)) {
                    Assertions.assertEquals(
                        expected,
                        definitions.identifierRange(file, "intersect_box", Range(Position(1, column), Position(1, column + 13))))
                }

                Assertions.assertNull(definitions.identifierRange(file, "other", Range(Position(1, 1), Position(1, 6))))
                Assertions.assertNull(definitions.identifierRange(file, "sect_box", Range(Position(1, 1), Position(1, 9))))
                Assertions.assertNull(definitions.identifierRange(file, "intersect_box", Range(Position(20, 1), Position(20, 14))))

                val documents = PsiDocumentManager.getInstance(fixture.project)
                val document = checkNotNull(documents.getDocument(file))
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    document.insertString(document.getLineStartOffset(1), "    ")
                    documents.commitDocument(document)
                }
                Assertions.assertEquals(
                    Range(Position(1, 16), Position(1, 29)),
                    definitions.normalize(file, 0, "intersect_box", listOf(location)).single().range,
                )

                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    file.virtualFile.rename(this, "renamed.slang")
                }
                Assertions.assertTrue(definitions.normalize(file, 0, "intersect_box", listOf(location)).isEmpty())
                val replacement = fixture.addFileToProject("grid_traversal.slang", "\nbool intersect_box() {}")
                val rebound = definitions.normalize(file, 0, "intersect_box", listOf(location)).single()
                Assertions.assertEquals(fileUri(replacement.virtualFile).toString(), rebound.uri)
                Assertions.assertEquals(Range(Position(1, 5), Position(1, 18)), rebound.range)

                val ambiguous =
                    fixture.addFileToProject(
                        "ambiguous.slang", "float f(); float f(float x); float f(float x, float y);")
                Assertions.assertNull(definitions.identifierRange(ambiguous, "f", Range(Position(0, 1), Position(0, 2))))
                Assertions.assertEquals(
                    Range(Position(0, 6), Position(0, 7)),
                    definitions.identifierRange(ambiguous, "f", Range(Position(0, 6), Position(0, 7))))

                val declaration = "float dense; "
                val dense = fixture.addFileToProject("dense.slang", declaration.repeat(256))
                for (index in listOf(0, 127, 255)) {
                    val column = index * declaration.length + declaration.indexOf("dense")
                    val reported = Range(Position(0, column), Position(0, column + 1))
                    val identifier = Range(Position(0, column), Position(0, column + "dense".length))
                    Assertions.assertEquals(identifier, definitions.identifierRange(dense, "dense", reported))
                    val between = Range(Position(0, column + 1), Position(0, column + 2))
                    Assertions.assertNull(definitions.identifierRange(dense, "dense", between))
                }

                val names = fixture.addFileToProject("names.slang", "float first; float other;")
                val first = Range(Position(0, 6), Position(0, 11))
                val second = Range(Position(0, 19), Position(0, 24))
                Assertions.assertEquals(first, definitions.identifierRange(names, "first", first))
                Assertions.assertEquals(second, definitions.identifierRange(names, "other", second))
                val namesDocument = checkNotNull(documents.getDocument(names))
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    namesDocument.replaceString(19, 24, "newer")
                }
                Assertions.assertFalse(documents.isCommitted(namesDocument))
                Assertions.assertNull(definitions.identifierRange(names, "other", second))
                Assertions.assertEquals(second, definitions.identifierRange(names, "newer", second))
                documents.commitDocument(namesDocument)
                Assertions.assertEquals(first, definitions.identifierRange(names, "first", first))
                Assertions.assertEquals(second, definitions.identifierRange(names, "newer", second))

                val nonCode = fixture.addFileToProject("nonCode.slang", "// intersect_box\n\"intersect_box\"")
                Assertions.assertNull(definitions.identifierRange(nonCode, "intersect_box", Range(Position(0, 3), Position(0, 16))))

                val line = "😀 target */ float target;"
                val mixed = fixture.addFileToProject("mixed.slang", "/* comment\n$line\n")
                val column = line.lastIndexOf("target")
                val offset = "/* comment\n".length + column
                val target = Range(Position(1, column), Position(1, column + "target".length))
                Assertions.assertEquals(target, definitions.identifierRange(mixed, "target", Range(Position(1, 0), Position(1, 1))))
                Assertions.assertTrue(isSlangIdentifier(mixed.findElementAt(offset)))
                Assertions.assertTrue(isSlangIdentifier(NavigationPsiElement(mixed, TextRange.from(offset, "target".length))))
                Assertions.assertFalse(isSlangIdentifier(mixed.findElementAt(offset - column)))
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun repairsDistinctNamesAndDeclarationsOnARepeatedlyRequestedLine() {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val fixture = factory.createCodeInsightFixture(
            factory.createLightFixtureBuilder("SlangPromotedDefinitionLine").getFixture(), TempDirTestFixtureImpl(),
        )
        runInEdtAndWait { fixture.setUp() }

        try {
            runInEdtAndWait {
                val code = buildString {
                    repeat(512) { append("float padding$it; ") }
                    append("float first; float second; float third; float chosen(); float chosen; float chosenTail; ")
                    append("float Aa; float BB; // chosen")
                }
                val file = fixture.addFileToProject("repeated.slang", code)
                val definitions = DefinitionLocations()
                val shifted = Range(Position(0, 0), Position(0, 1))
                for (name in listOf("first", "second", "third")) {
                    val column = code.indexOf(name)
                    val expected = Range(Position(0, column), Position(0, column + name.length))
                    Assertions.assertEquals(expected, definitions.identifierRange(file, name, shifted))
                }
                // Equal String hashes must still select the exact token.
                for (name in listOf("Aa", "BB")) {
                    val column = code.indexOf("$name;")
                    Assertions.assertEquals(
                        Range(Position(0, column), Position(0, column + name.length)),
                        definitions.identifierRange(file, name, shifted),
                    )
                }

                val declaration = code.indexOf("chosen()")
                val variable = code.indexOf("chosen;")
                val declarationRange = Range(Position(0, declaration), Position(0, declaration + "chosen".length))
                val variableRange = Range(Position(0, variable), Position(0, variable + "chosen".length))
                val location = Location(fileUri(file.virtualFile).toString(), shifted)
                Assertions.assertNull(definitions.identifierRange(file, "chosen", shifted))
                Assertions.assertEquals(variableRange, definitions.identifierRange(file, "chosen", variableRange))
                val repaired = definitions.normalize(file, 0, "chosen", listOf(location)).single()
                Assertions.assertEquals(declarationRange, repaired.range)
                repaired.range.end.character = 0
                Assertions.assertEquals(declarationRange, definitions.normalize(file, 0, "chosen", listOf(location)).single().range)

                val documents = PsiDocumentManager.getInstance(fixture.project)
                val document = checkNotNull(documents.getDocument(file))
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    document.replaceString(declaration, declarationRange.end.character, "former")
                }
                Assertions.assertFalse(documents.isCommitted(document))
                Assertions.assertEquals(variableRange, definitions.identifierRange(file, "chosen", shifted))
                Assertions.assertEquals(declarationRange, definitions.identifierRange(file, "former", shifted))
                documents.commitDocument(document)
                Assertions.assertEquals(variableRange, definitions.normalize(file, 0, "chosen", listOf(location)).single().range)
                Assertions.assertEquals(declarationRange, definitions.normalize(file, 0, "former", listOf(location)).single().range)

                val genericSource = "float pick<Broken; > (); " + "float pick<Unclosed; ".repeat(128) +
                    "float pick<let Count : int = (2 > 1 ? 2 : 1), T>\n(T value);"
                val generic = fixture.addFileToProject("generic-recovery.slang", genericSource)
                val genericLocation = Location(fileUri(generic.virtualFile).toString(), shifted)
                val pick = genericSource.lastIndexOf("pick")
                Assertions.assertEquals(
                    Range(Position(0, pick), Position(0, pick + "pick".length)),
                    definitions.normalize(generic, 0, "pick", listOf(genericLocation)).single().range,
                )
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
