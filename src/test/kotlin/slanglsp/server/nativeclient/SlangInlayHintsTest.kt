package slanglsp.server.nativeclient

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.editor.inlay.shouldLabelArgument

internal class SlangInlayHintsTest {
    @Test
    fun hidesLabelsForMissingArgumentsOnly() {
        assertFalse(shouldLabelArgument("getMetallic()", 12, "value"))
        assertFalse(shouldLabelArgument("getMetallic( /* comment */ )", 12, "value"))
        assertFalse(shouldLabelArgument("getMetallic(, value)", 12, "value"))
        assertFalse(shouldLabelArgument("getMetallic(value)", 12, "value"))
        assertFalse(shouldLabelArgument("getMetallic(/* value = */ material)", 12, "value"))
        assertTrue(shouldLabelArgument("getMetallic(/* comment */ material)", 12, "value"))
        assertTrue(shouldLabelArgument("getMetallic(value + other)", 12, "value"))
        assertTrue(shouldLabelArgument("getMetallic(0.75)", 12, "value"))
        assertTrue(shouldLabelArgument("getMetallic(value)", 12, null))
    }

    @Test
    fun skipsSingleArgumentSetterWithMatchingName() {
        assertFalse(shouldLabelArgument("set_weight(0.75)", 11, "weight", checkSetter = true))
        assertTrue(shouldLabelArgument("set_weight(0.75, id)", 11, "weight", checkSetter = true))
        assertTrue(shouldLabelArgument("setTimeout(50)", 11, "timeoutMs", checkSetter = true))
    }
}
