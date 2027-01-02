package slanglsp.gpu.validation.safety

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

internal class LaunchDimensionsTest {
    @Test
    fun ptxRequiresAnExactEntryAndLaunchShape() {
        fun shape(text: String) = generatedGroup("ptx", "dispatch", text)?.dimensions
        val source = ".visible .entry dispatch(.param .u32 n)\n.reqntid 128, 2, 1\n{ ret; }"
        assertEquals(GroupSize(128, 2, 1), shape(source))
        assertEquals(GroupSize(128, 1, 1), shape(source.replace(", 2, 1", "")))
        for (control in listOf(
            source.replace(".reqntid", ".maxntid"), source.replace("dispatch", "other"),
            source.replace("128", "0"), source.replace(".reqntid", "// .reqntid"),
            source + "\n" + source, source.replace("128", "999999999999"),
        )) assertNull(shape(control), control)
    }
}
