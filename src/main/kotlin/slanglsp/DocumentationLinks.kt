package slanglsp

import com.intellij.ide.BrowserUtil
import com.intellij.ui.components.ActionLink
import javax.swing.SwingConstants
import org.jetbrains.annotations.Nls

private const val DOCUMENTATION_ROOT = "https://slang-jetbrains.machinemaslo.uk"
internal const val CPP_REFLECTION_GUIDE = "$DOCUMENTATION_ROOT/cpp-reflection-view"
internal const val FORMATTING_GUIDE = "$DOCUMENTATION_ROOT/formatting"
internal const val INTRODUCTION_GUIDE = "$DOCUMENTATION_ROOT/introduction"
internal const val SLANG_DISCOVERY_GUIDE = "$DOCUMENTATION_ROOT/finding-slang-installation"

internal fun documentationLink(@Nls text: String, url: String): ActionLink =
    ActionLink(text) { BrowserUtil.browse(url) }.apply {
        setExternalLinkIcon()
        horizontalAlignment = SwingConstants.LEADING
        isFocusable = true
    }
