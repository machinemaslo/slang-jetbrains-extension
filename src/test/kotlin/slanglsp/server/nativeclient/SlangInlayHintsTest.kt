package slanglsp.server.nativeclient

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.editor.inlay.obviousInitializer
import slanglsp.editor.inlay.shouldLabelArgument

internal class SlangInlayHintsTest {
    @Test
    fun hidesSwizzlesOnlyWhenTheirWidthMatchesTheInferredType() {
        fun obvious(value: String, type: String) = obviousInitializer("let x = $value;", 5, ": $type")
        assertTrue(obvious("position.xy / 256.0", "vector<float,2>"))
        assertTrue(obvious("position.x", "float"))
        assertTrue(obvious("input.position.xyz", "float3"))
        assertTrue(obvious("color.rgb * 2.0 - 1.0", "half3"))
        assertFalse(obvious("position.xy", "float4"))
        assertFalse(obvious("position.xyz * transform", "float3"))
        assertFalse(obvious("position.xy + getOffset()", "float2"))
        assertFalse(obvious("position.xy", "Material"))
        assertFalse(obvious("color.xg", "float2"))
        assertFalse(obvious("xy", "float2"))
    }

    @Test
    fun keepsTypesWhenTheInitializerDoesMoreThanConstructTheValue() {
        fun obvious(value: String) = obviousInitializer("let x = $value;", 5, ": float4")
        assertTrue(obvious("float4(f(1), 2, 3, 4)"))
        assertTrue(obviousInitializer("let b = float4(0);", 5, ": vector<float,4>"))
        assertTrue(obviousInitializer("let m = float3x4(0);", 5, ": matrix<float,3,4>"))
        assertFalse(obviousInitializer("let b = float4(0).xyz;", 5, ": vector<float,3>"))
        assertTrue(obvious("/* scale */ -1.0f"))
        assertFalse(obvious("float4(0).xyz"))
        assertFalse(obvious("float3(0)"))
        assertFalse(obvious("1 + texture.Load(index)"))
        assertFalse(obvious("getColor()"))
        assertFalse(obvious("float4("))
    }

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
