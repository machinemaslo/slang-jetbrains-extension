package slanglsp.settings.project

import com.intellij.codeInspection.ex.InspectionProfileImpl
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.util.JDOMUtil
import com.intellij.profile.codeInspection.ProjectInspectionProfileManager
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.ui.CollectionListModel
import com.intellij.ui.components.JBList
import com.intellij.util.ui.UIUtil
import com.intellij.util.xmlb.XmlSerializer
import java.nio.file.Path
import javax.swing.JCheckBox
import javax.swing.JComboBox
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import slanglsp.SlangBundle.message
import slanglsp.discovery.ExecutableLocator.Source
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.inlay.InlayHintTypesConfigurable
import slanglsp.editor.inlay.InlaySettingsConfigurable
import slanglsp.editor.inspections.unused.UnusedSymbolsInspection
import slanglsp.editor.inspections.unused.migrateUnusedInspection
import slanglsp.settings.ExternalSlangSettings
import slanglsp.settings.project.ProjectSettings.InlayVisibility

internal class SettingsPanelTest {
    @Test
    fun functionParameterInlaysAreOptIn() {
        val state = ProjectSettings.State()
        Assertions.assertEquals(false, state.createServerSettings()["slang.inlayHints.parameterNames"])
        state.enableInlayHintsForParameterNames = true
        Assertions.assertEquals(true, state.createServerSettings()["slang.inlayHints.parameterNames"])
    }

    @Test
    fun readsLegacyProjectSettingsXml() {
        val xml =
            JDOMUtil.load(
                """
            <component name="SlangPersistentStateComponentConfig">
                <option name="additionalIncludePaths">
                    <list>
                        <option value="shaders/include" />
                    </list>
                </option>
                 <option name="explicitSlangdLocation" value="tools" />
                 <option name="enableInlayHintsForParameterNames" value="false" />
                 <option name="inlayHintsOnControl" value="true" />
            </component>
            """
                    .trimIndent())

        val restored = XmlSerializer.deserialize(xml, ProjectSettings.State::class.java)
        Assertions.assertEquals(listOf("shaders/include"), restored.additionalIncludePaths)
        Assertions.assertEquals("tools", restored.explicitSlangdLocation)
        Assertions.assertFalse(restored.enableInlayHintsForParameterNames)
        Assertions.assertEquals(InlayVisibility.PUSH_TO_HINT, restored.defaultInlayVisibility())
        Assertions.assertTrue(restored.enableInlayHints)
        Assertions.assertTrue(restored.reservePushToHint)
        Assertions.assertTrue(restored.useLocalVcpkgSlangd)
    }

    @Test
    fun projectFormPreservesPreferencesOwnedByOtherSettingsPages() {
        val fixture = NativeServerSupport.isolatedFixture("SlangProjectSettings")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                val project = fixture.project
                val settings = ProjectSettings.getInstance(project)
                val externalSlang = ExternalSlangSettings.getInstance()
                val savedDefault = externalSlang.directory
                val defaultDirectory = Path.of(fixture.tempDirPath, "default-tools").toString()
                val newDefault = Path.of(fixture.tempDirPath, "other-tools").toString()
                val original = settings.getState().copy(
                    additionalIncludePaths = mutableListOf("shader includes"),
                    predefinedMacros = mutableListOf("FEATURE=1"),
                    explicitSlangdLocation = "tools",
                    clangFormatFallbackStyle = "LLVM",
                    allowLineBreakChangesInRangeFormatting = true,
                )
                settings.setState(original)
                val configurable = SettingsConfigurable(project)
                val inlaySettings = InlaySettingsConfigurable(project)
                val hintTypes = InlayHintTypesConfigurable(project)
                try {
                    externalSlang.directory = defaultDirectory
                    val form = configurable.createComponent()
                    configurable.reset()
                    Assertions.assertFalse(configurable.isModified)
                    val choosers = UIUtil.findComponentsOfType(form, TextFieldWithBrowseButton::class.java)
                    val chooser = choosers.single { it.text == defaultDirectory }
                    val override = choosers.single { it.text == "tools" }
                    Assertions.assertTrue(override.isVisible)
                    chooser.text = "relative/default"
                    Assertions.assertThrows(ConfigurationException::class.java) { configurable.apply() }
                    Assertions.assertEquals(defaultDirectory, externalSlang.directory)
                    val list = checkNotNull(UIUtil.findComponentOfType(form, JBList::class.java))
                    val sources = list.model as CollectionListModel<*>
                    Assertions.assertEquals(listOf(Source.VCPKG, Source.CONFIGURED, Source.PATH, Source.BUNDLED), sources.items)
                    sources.exchangeRows(0, 2)
                    val reordered = listOf(Source.PATH, Source.CONFIGURED, Source.VCPKG, Source.BUNDLED)
                    Assertions.assertEquals(reordered, sources.items)
                    Assertions.assertTrue(configurable.isModified)
                    chooser.text = newDefault

                    val inlayForm = inlaySettings.createComponent()
                    inlaySettings.reset()
                    val checkboxes = UIUtil.findComponentsOfType(inlayForm, JCheckBox::class.java)
                    Assertions.assertEquals(2, checkboxes.size)
                    Assertions.assertTrue(checkboxes.all { it.isSelected })
                    val visibility = checkNotNull(UIUtil.findComponentOfType(inlayForm, JComboBox::class.java))
                    Assertions.assertEquals(InlayVisibility.ALWAYS, visibility.selectedItem)
                    visibility.selectedItem = InlayVisibility.NEVER
                    inlaySettings.apply()
                    Assertions.assertFalse(settings.showInlaysAlways())
                    Assertions.assertFalse(settings.pushToHintEnabled())

                    val types = hintTypes.createComponent()
                    hintTypes.reset()
                    val parameters = UIUtil.findComponentsOfType(types, JCheckBox::class.java)
                        .single { it.text == message("settings.show.inlay.hints.for.parameter.names") }
                    Assertions.assertFalse(parameters.isSelected)
                    parameters.isSelected = true
                    hintTypes.apply()
                    configurable.apply()
                    Assertions.assertFalse(configurable.isModified)
                    val saved = XmlSerializer.deserialize(XmlSerializer.serialize(settings.getState()), ProjectSettings.State::class.java)
                    Assertions.assertEquals(
                        original.copy(
                            serverSourceOrder = reordered,
                            enableInlayHintsForParameterNames = true,
                            inlayVisibility = InlayVisibility.NEVER,
                        ),
                        saved,
                    )
                    val savedExternal = XmlSerializer.deserialize(
                        XmlSerializer.serialize(externalSlang.getState()), ExternalSlangSettings.State::class.java)
                    Assertions.assertEquals(newDefault, savedExternal.directory)

                    override.text = ""
                    configurable.apply()
                    Assertions.assertEquals("", settings.getState().explicitSlangdLocation)
                    Assertions.assertEquals(newDefault, externalSlang.directory)
                    Assertions.assertFalse(override.isVisible)
                } finally {
                    externalSlang.directory = savedDefault
                    hintTypes.disposeUIResources()
                    inlaySettings.disposeUIResources()
                    configurable.disposeUIResources()
                }
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun transfersLegacyUnusedSymbolOptOutWithoutChangingTheApplicationProfile() {
        val fixture = NativeServerSupport.isolatedFixture("SlangInspectionMigration")
        runInEdtAndWait { fixture.setUp() }
        val initializeInspections = InspectionProfileImpl.INIT_INSPECTIONS
        try {
            runInEdtAndWait {
                InspectionProfileImpl.INIT_INSPECTIONS = true
                val project = fixture.project
                val settings = ProjectSettings.getInstance(project)
                val manager = ProjectInspectionProfileManager.getInstance(project)
                manager.setRootProfile(null)
                val applicationProfile = manager.currentProfile
                val id = UnusedSymbolsInspection.ID
                Assertions.assertTrue(checkNotNull(applicationProfile.getToolsOrNull(id, project)).isEnabled)
                settings.setState(settings.getState().copy(useSlangdUnusedDiagnosticsOnly = true))

                migrateUnusedInspection(project)

                val migrated = manager.currentProfile
                Assertions.assertTrue(migrated.isProjectLevel)
                Assertions.assertFalse(checkNotNull(migrated.getToolsOrNull(id, project)).isEnabled)
                Assertions.assertTrue(checkNotNull(applicationProfile.getToolsOrNull(id, project)).isEnabled)
                Assertions.assertFalse(settings.getState().useSlangdUnusedDiagnosticsOnly)
                migrated.setToolEnabled(id, true, project)
                migrateUnusedInspection(project)
                Assertions.assertTrue(checkNotNull(migrated.getToolsOrNull(id, project)).isEnabled)
            }
        } finally {
            runInEdtAndWait {
                InspectionProfileImpl.INIT_INSPECTIONS = initializeInspections
                fixture.tearDown()
            }
        }
    }
}
