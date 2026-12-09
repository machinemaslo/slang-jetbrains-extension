package slanglsp.formatting.clang

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.util.containers.CollectionFactory
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.codeStyle.CodeStyleSettings
import com.intellij.psi.codeStyle.CommonCodeStyleSettings
import com.intellij.psi.codeStyle.modifier.CodeStyleSettingsModifier
import com.intellij.psi.codeStyle.modifier.CodeStyleStatusBarUIContributor
import com.intellij.psi.codeStyle.modifier.TransientCodeStyleSettings
import java.io.IOException
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.error.YAMLException
import slanglsp.SlangBundle
import slanglsp.language.SlangFileType
import slanglsp.language.SlangLanguage
import slanglsp.settings.codestyle.SlangCodeStyleSettings

/**
 * Imports only settings that the native Slang model can represent. No subprocess is used. The platform's per-file
 * code-style modifier extension is still experimental.
 */
@Suppress("UnstableApiUsage")
class ClangFormatSettingsImporter : CodeStyleSettingsModifier {
    private data class ParsedConfig(val stamp: Long, val options: Map<String, Any?>)

    override fun modifySettings(settings: TransientCodeStyleSettings, file: PsiFile): Boolean {
        if (!file.language.isKindOf(SlangLanguage.INSTANCE)) {
            return false
        }

        val custom = settings.getCustomSettings(SlangCodeStyleSettings::class.java)

        if (!custom.READ_CLANG_FORMAT || custom.USE_CLANG_FORMAT) {
            return false
        }

        settings.addDependency(VirtualFileManager.getInstance())
        val source = file.getUserData(PsiFileFactory.ORIGINAL_FILE) ?: file
        val sourceFile = source.virtualFile ?: return false

        return try {
            val values = Options.find(sourceFile.parent)

            if (values.isEmpty()) {
                return false
            }

            Options.apply(values, settings)
            true
        } catch (failure: IOException) {
            Options.LOG.warn("Cannot read Slang .clang-format settings", failure)
            false
        } catch (failure: YAMLException) {
            Options.LOG.warn("Cannot read Slang .clang-format settings", failure)
            false
        }
    }

    override fun getName(): String {
        return SlangBundle.message("settings.clang.format.importer.name")
    }

    override fun getStatusBarUiContributor(settings: TransientCodeStyleSettings): CodeStyleStatusBarUIContributor? {
        return null
    }

    internal object Options {
        val LOG = Logger.getInstance(ClangFormatSettingsImporter::class.java)
        private val parsedConfigs = CollectionFactory.createConcurrentWeakMap<VirtualFile, ParsedConfig>()
        private val CONFIG_NAMES = listOf(".clang-format", "_clang-format")
        private val TAB_MODES = setOf("ForIndentation", "ForContinuationAndIndentation", "AlignWithSpaces", "Always")
        private const val MAX_CONFIG_BYTES = 1_000_000L

        fun find(directory: VirtualFile?): Map<String, Any?> {
            for (current in generateSequence(directory) { it.parent }) {
                val config = CONFIG_NAMES.firstNotNullOfOrNull { name ->
                    current.findChild(name)?.takeUnless { it.isDirectory }
                } ?: continue

                if (config.length > MAX_CONFIG_BYTES) {
                    return emptyMap()
                }

                val values = readOptions(config)

                if (values["BasedOnStyle"] != "InheritParentConfig") {
                    return values
                }

                return find(current.parent).toMutableMap().apply {
                    mergeOptions(this, values - "BasedOnStyle")
                }
            }

            return emptyMap()
        }

        fun readOptions(config: VirtualFile): Map<String, Any?> {
            val stamp = config.modificationStamp

            parsedConfigs[config]?.takeIf { it.stamp == stamp }?.let {
                return it.options
            }

            val options = supportedOptions(parse(VfsUtilCore.loadText(config)))

            if (config.modificationStamp == stamp) {
                parsedConfigs[config] = ParsedConfig(stamp, options)
            }

            return options
        }

        private fun supportedOptions(values: Map<String, Any?>): Map<String, Any?> = buildMap {
            for ((key, value) in values) {
                val fields = supportedOptionGroups[key]
                if (fields != null && value is Map<*, *>) {
                    put(key, buildMap {
                        for (field in fields) {
                            if (field in value) put(field, scalarOption(value[field]))
                        }
                    })
                } else if (fields != null || key in supportedScalarOptions) {
                    // Keep a present but invalid value so it still overrides an inherited one.
                    put(key, scalarOption(value))
                }
            }
        }

        private fun scalarOption(value: Any?): Any? = when (value) {
            is String, is Number, is Boolean -> value
            else -> null
        }

        fun parse(yaml: String): Map<String, Any?> {
            val defaults = mutableMapOf<String, Any?>()
            val cpp = mutableMapOf<String, Any?>()
            val slang = mutableMapOf<String, Any?>()

            for (document in Yaml(SafeConstructor(LoaderOptions())).loadAll(yaml)) {
                if (document !is Map<*, *>) {
                    continue
                }

                when (document["Language"].toString()) {
                    "null" -> mergeOptions(defaults, document)
                    "Cpp" -> mergeOptions(cpp, document)
                    "Slang" -> mergeOptions(slang, document)
                }
            }

            mergeOptions(defaults, cpp)
            mergeOptions(defaults, slang)
            return defaults
        }

        private fun mergeOptions(target: MutableMap<String, Any?>, source: Map<*, *>) {
            for ((key, value) in source) {
                if (key !is String || key == "Language") {
                    continue
                }

                val previous = target[key]
                target[key] = if (previous is Map<*, *> && value is Map<*, *>) {
                    buildMap {
                        putAll(previous)
                        putAll(value)
                    }
                } else {
                    value
                }
            }
        }

        fun apply(values: Map<String, Any?>, settings: CodeStyleSettings) {
            val indent = settings.getIndentOptions(SlangFileType)
            val custom = settings.getCustomSettings(SlangCodeStyleSettings::class.java)
            when (val base = values["BasedOnStyle"]?.toString()?.lowercase()) {
                "llvm",
                "google",
                "chromium",
                "mozilla",
                "gnu" -> {
                    indent.INDENT_SIZE = 2
                    indent.CONTINUATION_INDENT_SIZE = 4
                    indent.TAB_SIZE = 8
                    indent.USE_TAB_CHARACTER = false
                    settings.setRightMargin(SlangLanguage.INSTANCE, 80)
                    custom.BRACES_ON_NEW_LINE = base == "gnu"
                }

                "microsoft" -> {
                    indent.INDENT_SIZE = 4
                    indent.CONTINUATION_INDENT_SIZE = 4
                    indent.TAB_SIZE = 4
                    indent.USE_TAB_CHARACTER = false
                    settings.setRightMargin(SlangLanguage.INSTANCE, 120)
                    custom.BRACES_ON_NEW_LINE = true
                }
            }

            indent.INDENT_SIZE = number(values, "IndentWidth", indent.INDENT_SIZE, false)
            indent.CONTINUATION_INDENT_SIZE =
                number(values, "ContinuationIndentWidth", indent.CONTINUATION_INDENT_SIZE, false)
            indent.TAB_SIZE = number(values, "TabWidth", indent.TAB_SIZE, false)
            val margin = number(values, "ColumnLimit", settings.getRightMargin(SlangLanguage.INSTANCE), true)
            settings.setRightMargin(SlangLanguage.INSTANCE, if (margin == 0) Int.MAX_VALUE else margin)

            when (values["UseTab"].toString()) {
                "Never" -> indent.USE_TAB_CHARACTER = false
                in TAB_MODES -> indent.USE_TAB_CHARACTER = true
            }

            val common = settings.getCommonSettings(SlangLanguage.INSTANCE)
            custom.DISABLE_FORMAT = flag(values, "DisableFormat", custom.DISABLE_FORMAT)
            applyBraceStyle(values, custom, common)
            applySpacing(values, custom, common)
            common.INDENT_CASE_FROM_SWITCH = flag(values, "IndentCaseLabels", common.INDENT_CASE_FROM_SWITCH)
            custom.NAMESPACE_INDENTATION =
                when (values["NamespaceIndentation"].toString()) {
                    "All" -> 0
                    "None" -> 1
                    "Inner" -> 2
                    else -> custom.NAMESPACE_INDENTATION
                }
            common.KEEP_BLANK_LINES_IN_CODE =
                number(values, "MaxEmptyLinesToKeep", common.KEEP_BLANK_LINES_IN_CODE, true)
            common.KEEP_BLANK_LINES_IN_DECLARATIONS =
                number(values, "MaxEmptyLinesToKeep", common.KEEP_BLANK_LINES_IN_DECLARATIONS, true)
            common.KEEP_BLANK_LINES_BEFORE_RBRACE =
                number(values, "MaxEmptyLinesToKeep", common.KEEP_BLANK_LINES_BEFORE_RBRACE, true)
            custom.KEEP_BLANK_LINES_AFTER_LBRACE =
                flag(
                    options(values["KeepEmptyLines"]),
                    "AtStartOfBlock",
                    flag(values, "KeepEmptyLinesAtTheStartOfBlocks", custom.KEEP_BLANK_LINES_AFTER_LBRACE),
                )
        }

        private fun applyBraceStyle(
            values: Map<String, Any?>,
            custom: SlangCodeStyleSettings,
            common: CommonCodeStyleSettings,
        ) {
            val style = values["BreakBeforeBraces"].toString()

            when (style) {
                "Allman",
                "GNU",
                "Attach",
                "Linux",
                "Mozilla",
                "Stroustrup",
                "WebKit",
                "Custom" -> {
                    custom.resetBraceOverrides()
                    custom.BRACES_ON_NEW_LINE = style == "Allman" || style == "GNU"
                    common.ELSE_ON_NEW_LINE = custom.BRACES_ON_NEW_LINE || style == "Stroustrup"
                    common.CATCH_ON_NEW_LINE = common.ELSE_ON_NEW_LINE
                    common.WHILE_ON_NEW_LINE = style == "GNU"
                }

                else -> {
                    return
                }
            }

            when (style) {
                "Linux" -> {
                    custom.CLASS_BRACES = 2
                    custom.NAMESPACE_BRACES = custom.CLASS_BRACES
                    custom.FUNCTION_BRACES = custom.NAMESPACE_BRACES
                }

                "Mozilla" -> {
                    custom.ENUM_BRACES = 2
                    custom.CLASS_BRACES = custom.ENUM_BRACES
                    custom.STRUCT_BRACES = custom.CLASS_BRACES
                    custom.FUNCTION_BRACES = custom.STRUCT_BRACES
                }

                "Stroustrup",
                "WebKit" -> custom.FUNCTION_BRACES = 2
                "Custom" -> applyBraceWrapping(options(values["BraceWrapping"]), custom, common)
            }
        }

        private fun applyBraceWrapping(
            wrapping: Map<*, *>,
            custom: SlangCodeStyleSettings,
            common: CommonCodeStyleSettings,
        ) {
            custom.FUNCTION_BRACES = placement(wrapping, "AfterFunction")
            custom.NAMESPACE_BRACES = placement(wrapping, "AfterNamespace")
            custom.STRUCT_BRACES = placement(wrapping, "AfterStruct")
            custom.CLASS_BRACES = placement(wrapping, "AfterClass")
            custom.ENUM_BRACES = placement(wrapping, "AfterEnum")
            custom.CASE_BRACES = placement(wrapping, "AfterCaseLabel")

            if ("Always" == wrapping["AfterControlStatement"] || flag(wrapping, "AfterControlStatement", false)) {
                custom.SWITCH_BRACES = 2
                custom.CONTROL_BRACES = custom.SWITCH_BRACES
            }

            // ClangFormat does not use AfterControlStatement for initializer lists or case label blocks.
            custom.INITIALIZER_BRACES = 1
            common.ELSE_ON_NEW_LINE = flag(wrapping, "BeforeElse", false)
            common.CATCH_ON_NEW_LINE = flag(wrapping, "BeforeCatch", false)
            common.WHILE_ON_NEW_LINE = flag(wrapping, "BeforeWhile", false)
        }

        private fun applySpacing(
            values: Map<String, Any?>,
            custom: SlangCodeStyleSettings,
            common: CommonCodeStyleSettings,
        ) {
            val before = values["SpaceBeforeAssignmentOperators"]

            if (before is Boolean) {
                custom.SPACE_BEFORE_ASSIGNMENT = if (before) 1 else 0
            }

            when (values["SpacesInAngles"].toString()) {
                "Always",
                "true" -> custom.SPACE_WITHIN_GENERIC_ANGLES = true
                "Never",
                "false" -> custom.SPACE_WITHIN_GENERIC_ANGLES = false
            }

            val beforeInitializer = values["SpaceBeforeCpp11BracedList"]
            if (beforeInitializer is Boolean &&
                custom.INITIALIZER_BRACES != 2 &&
                (custom.INITIALIZER_BRACES != 0 || !custom.BRACES_ON_NEW_LINE && custom.CONTROL_BRACES != 2)
            ) {
                custom.INITIALIZER_BRACES = if (beforeInitializer) 1 else 3
            }

            common.SPACE_WITHIN_BRACKETS = flag(values, "SpacesInSquareBrackets", common.SPACE_WITHIN_BRACKETS)
            custom.SPACE_AFTER_LOGICAL_NOT = flag(values, "SpaceAfterLogicalNot", custom.SPACE_AFTER_LOGICAL_NOT)
            common.SPACE_WITHIN_PARENTHESES = flag(values, "SpacesInParentheses", common.SPACE_WITHIN_PARENTHESES)

            if ("Never" == values["SpacesInParens"]) {
                common.SPACE_WITHIN_PARENTHESES = false
            }

            val (beforeControls, beforeCalls) =
                when (values["SpaceBeforeParens"].toString()) {
                    "Never" -> false to false
                    "Always" -> true to true
                    "ControlStatements",
                    "ControlStatementsExceptControlMacros" -> true to false
                    "Custom" -> {
                        val options = options(values["SpaceBeforeParensOptions"])
                        // ClangFormat can distinguish declarations from calls; the native formatter cannot.
                        flag(options, "AfterControlStatements", false) to common.SPACE_BEFORE_METHOD_CALL_PARENTHESES
                    }
                    else -> return
                }

            common.SPACE_BEFORE_FOR_PARENTHESES = beforeControls
            common.SPACE_BEFORE_IF_PARENTHESES = beforeControls
            common.SPACE_BEFORE_SWITCH_PARENTHESES = beforeControls
            common.SPACE_BEFORE_WHILE_PARENTHESES = beforeControls
            common.SPACE_BEFORE_CATCH_PARENTHESES = beforeControls
            common.SPACE_BEFORE_METHOD_CALL_PARENTHESES = beforeCalls
        }

        private fun placement(values: Map<*, *>, key: String): Int {
            return if (flag(values, key, false)) 2 else 1
        }

        private fun flag(values: Map<*, *>, key: String, fallback: Boolean): Boolean {
            return values[key] as? Boolean ?: fallback
        }

        private fun options(value: Any?): Map<*, *> {
            return value as? Map<*, *> ?: emptyMap<Any?, Any?>()
        }

        private fun number(values: Map<String, Any?>, key: String, fallback: Int, zero: Boolean): Int {
            val minimum = if (zero) 0 else 1
            return (values[key] as? Number)?.toInt()?.takeIf { it in minimum..10_000 } ?: fallback
        }
    }
}

private val supportedScalarOptions = setOf(
    "BasedOnStyle", "IndentWidth", "ContinuationIndentWidth", "TabWidth", "ColumnLimit", "UseTab",
    "DisableFormat", "IndentCaseLabels", "NamespaceIndentation", "MaxEmptyLinesToKeep",
    "KeepEmptyLinesAtTheStartOfBlocks", "BreakBeforeBraces", "SpaceBeforeAssignmentOperators",
    "SpacesInAngles", "SpaceBeforeCpp11BracedList", "SpacesInSquareBrackets", "SpaceAfterLogicalNot",
    "SpacesInParentheses", "SpacesInParens", "SpaceBeforeParens",
)

private val supportedOptionGroups = mapOf(
    "KeepEmptyLines" to setOf("AtStartOfBlock"),
    "BraceWrapping" to setOf(
        "AfterFunction", "AfterNamespace", "AfterStruct", "AfterClass", "AfterEnum", "AfterCaseLabel",
        "AfterControlStatement", "BeforeElse", "BeforeCatch", "BeforeWhile",
    ),
    "SpaceBeforeParensOptions" to setOf("AfterControlStatements"),
)
