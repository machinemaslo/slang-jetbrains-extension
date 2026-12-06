package slanglsp.compiler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

internal class ModuleWitnessesTest {
    @Test
    fun contractOnlyReadKeepsGenericLinksAndRequirementOrder() {
        val ir = """
            [export("_STContainer")]
            generic %generic : Type
            {
                let %interface : Type = interface(%first, %second)
                return_val(%interface)
            }
            [export("key__first")]
            [DebugLocation(%source, 1 : UInt, 1 : UInt)]
            [nameHint("Container.first")]
            let %firstKey : Type = key
            [export("key__second")]
            [nameHint("Container.second")]
            let %secondKey : Type = key
            let %second : Type = interface_req_entry(%secondKey, %type)
            let %first : Type = interface_req_entry(%firstKey, %type)
            let %source : Type = DebugSource("container.slang", "")
            witness_table_entry(%secondKey, %body)
        """.trimIndent()
        val expected = listOf(
            ModuleWitnesses.Contract("_STContainer", listOf(
                ModuleWitnesses.Key("key__first", "Container.first"),
                ModuleWitnesses.Key("key__second", "Container.second"),
            )),
        )

        assertEquals(expected, ModuleWitnesses(ir).contracts())
        assertEquals(expected, ModuleWitnesses.readContracts(ir.lineSequence()))
    }

    @Test
    fun readsOnlyTheLinesInsideEachLoweringSection() {
        val output = "warning\n### LOWER-TO-IR:\r\nfirst\r\n\r\nsecond\rthird\n###\r\n" +
            "ignored\r\n### LOWER-TO-IR:\nfourth\n###\n"

        assertEquals(
            listOf(listOf("first", "", "second", "third"), listOf("fourth")),
            ModuleWitnesses.sections(output).map { it.toList() }.toList(),
        )
    }
}
