package slanglsp.editor.inspections

import com.intellij.application.options.CodeStyle
import com.intellij.codeInsight.codeVision.settings.CodeVisionSettings
import com.intellij.codeInsight.daemon.HighlightDisplayKey
import com.intellij.codeInsight.intention.EmptyIntentionAction
import com.intellij.codeInspection.InspectionManager
import com.intellij.openapi.editor.impl.DocumentImpl
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.profile.codeInspection.InspectionProfileManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.configureInspections
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.testFramework.runInInitMode
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import slanglsp.TestDependencies
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.navigation.gpu.UsageVision
import slanglsp.editor.inspections.naming.InconsistentNamingInspection
import slanglsp.editor.inspections.unused.UnusedSymbolsInspection
import slanglsp.settings.codestyle.NamingRule
import slanglsp.settings.codestyle.SlangCodeStyleSettings

internal class InspectionSuppressionTest {
    @Test
    @Timeout(90)
    fun providesEditorInspectionOptionsAndHonorsSourceSuppressionsInBatch() {
        val fixture = NativeServerSupport.isolatedFixture("InspectionSuppression")
        val naming = InconsistentNamingInspection()
        val unused = UnusedSymbolsInspection()
        val source = """
            float firstName(float ignored) { return 1; }
            float secondName(float alsoIgnored) { return firstName(2); }
        """.trimIndent()
        lateinit var file: PsiFile
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                // Asynchronous usage counts restart the daemon, which doHighlighting forbids.
                val vision = CodeVisionSettings.getInstance()
                val usages = UsageVision().groupId
                if (vision.isProviderEnabled(usages)) {
                    Disposer.register(fixture.testRootDisposable) { vision.setProviderEnabled(usages, true) }
                    vision.setProviderEnabled(usages, false)
                }
                // The platform action clones the profile, so both tools must be in its supplier.
                configureInspections(arrayOf(naming, unused), fixture.project, fixture.testRootDisposable)
                NativeServerSupport.configure(fixture, TestDependencies.slangd())
                file = fixture.addFileToProject("suppressions.slang", source)
                CodeStyle.getSettings(file)
                    .getCustomSettings(SlangCodeStyleSettings::class.java)
                    .setNamingRules(NamingRule.defaults(false))
                fixture.configureFromExistingVirtualFile(file.virtualFile)
                FileEditorManager.getInstance(fixture.project).openFile(file.virtualFile, true)
            }
            NativeServerSupport.awaitLiveSymbols(file)

            runInEdtAndWait {
                val editor = fixture.editor
                fun options(name: String, hasCodeFix: Boolean) = run {
                    val offset = editor.document.text.indexOf(name)
                    editor.caretModel.moveToOffset(offset + 1)
                    val element = checkNotNull(file.findElementAt(offset))
                    val highlights = fixture.doHighlighting().filter { it.startOffset == offset }
                    val fix = highlights.firstNotNullOfOrNull { highlight ->
                        highlight.findRegisteredQuickFix { descriptor, _ ->
                            descriptor.takeIf {
                                if (hasCodeFix) it.action.text.startsWith("Rename to ")
                                else it.action is EmptyIntentionAction && it.action.familyName == "Unused Slang symbols"
                            }
                        }
                    } ?: error("No inspection action on $name: $highlights")
                    fix.getOptions(element, editor).filter { it.isAvailable(fixture.project, editor, file) }.toList()
                }

                val unusedOptions = options("ignored", hasCodeFix = false)
                Assertions.assertTrue(unusedOptions.any { it.text == "Disable inspection" })
                fixture.checkPreviewAndLaunchAction(unusedOptions.single { it.text == "Suppress for line" })
                Assertions.assertEquals("//noinspection ${unused.shortName}\n$source", editor.document.text)

                val namingOptions = options("firstName", hasCodeFix = true)
                fixture.launchAction(namingOptions.single { it.text == "Suppress for line" })
                Assertions.assertEquals(
                    "//noinspection ${unused.shortName}, ${naming.shortName}\n$source", editor.document.text,
                )
                Assertions.assertTrue(fixture.doHighlighting().none { it.description?.startsWith("Name 'firstName'") == true })
            }

            val manager = InspectionManager.getInstance(fixture.project)
            val context = manager.createNewGlobalContext()
            val unusedProblems = unused.checkFile(file, context, manager)
            Assertions.assertFalse(unusedProblems.any { it.descriptionTemplate.contains("'ignored'") })
            val descriptor = unusedProblems.first { it.descriptionTemplate.contains("'alsoIgnored'") }
            val namingProblems = naming.checkFile(file, context, manager).map { it.descriptionTemplate }
            Assertions.assertFalse(namingProblems.any { it.contains("'firstName'") }, namingProblems.toString())
            Assertions.assertTrue(namingProblems.any { it.contains("'secondName'") }, namingProblems.toString())

            runInEdtAndWait {
                val suppress = unused.getBatchSuppressActions(descriptor.psiElement).single { it.name == "Suppress for file" }
                suppress.applyFix(fixture.project, descriptor)
                PlatformTestUtil.waitWithEventsDispatching(
                    "File suppression applied",
                    { fixture.editor.document.text.startsWith("//file:noinspection ${unused.shortName}\n") },
                    10,
                )
                Assertions.assertTrue(fixture.doHighlighting().none { it.description == "Parameter 'alsoIgnored' is never used" })

                val editor = fixture.editor
                val offset = editor.document.text.indexOf("secondName")
                editor.caretModel.moveToOffset(offset + 1)
                val fix = fixture.doHighlighting().first { it.startOffset == offset && it.description?.startsWith("Name 'secondName'") == true }
                    .findRegisteredQuickFix { descriptor, _ -> descriptor }!!
                val element = checkNotNull(file.findElementAt(offset))
                val before = editor.document.text
                runInInitMode {
                    fixture.launchAction(fix.getOptions(element, editor).single { it.text == "Disable inspection" })
                }
                val profile = InspectionProfileManager.getInstance(fixture.project).currentProfile
                Assertions.assertFalse(profile.isToolEnabled(HighlightDisplayKey.find(naming.shortName)!!, file))
                Assertions.assertTrue(profile.isToolEnabled(HighlightDisplayKey.find(unused.shortName)!!, file))
                Assertions.assertEquals(before, editor.document.text)
                Assertions.assertTrue(fixture.doHighlighting().none { it.description?.startsWith("Name 'secondName'") == true })
            }
            Assertions.assertTrue(unused.checkFile(file, context, manager).isEmpty())
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    fun recognizesOnlyStandaloneSuppressionCommentsInTheirScope() {
        val source = """
            /* //file:noinspection SlangUnusedSymbols */
            //file: ${'\t'}noinspection SlangInconsistentNaming
            int headerEnd;
            //file:noinspection SlangUnusedSymbols
            int outOfHeader;
            int earlier; //noinspection SlangUnusedSymbols
            int afterTrailing;
            string value = R"(
            //noinspection SlangUnusedSymbols
            insideLiteral
            )";
            #define MULTILINE \
            //noinspection SlangUnusedSymbols
            int afterContinuation;
            //noinspection SlangUnusedSymbolsOther
            int differentId;
              // ${'\t'}noinspection ${'\u000C'}SlangUnusedSymbols
            int suppressed;
            int afterSuppressed;
            string tagMention = "noinspection";
            string commentMention = "//noinspection SlangUnusedSymbols";
        """.trimIndent()
        val document = DocumentImpl(source)
        val suppressions = InspectionSuppressions.forDocument(document)
        Assertions.assertTrue(suppressions.suppressesFile(InconsistentNamingInspection.ID))
        Assertions.assertFalse(suppressions.suppressesFile(UnusedSymbolsInspection.ID))
        for (name in listOf("outOfHeader", "afterTrailing", "insideLiteral", "afterContinuation", "differentId", "afterSuppressed")) {
            Assertions.assertFalse(suppressions.suppresses(document, source.indexOf(name), UnusedSymbolsInspection.ID), name)
        }
        Assertions.assertTrue(suppressions.suppresses(document, source.indexOf("int suppressed"), UnusedSymbolsInspection.ID))
    }
}
