package slanglsp.editor.navigation

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class MarkedProbeSourcesTest {
    @Test
    fun reusesTheSameProbeAndEvictsOlderTextWhenTheBudgetIsFull() {
        val cache = MarkedProbeSources()
        val path = Path.of("contract.slang")
        val original = "interface Contract { float value(); }"
        val probe = InterfaceProbe(path, original)
        val marked = checkNotNull(cache.text(probe) { original })
        assertSame(marked, cache.text(probe) { error("The cached probe should not read its source again") })
        assertNull(cache.text(InterfaceProbe(path, "float value;")) { error("There are no markers") })
        val edit = "interface Contract { int value(); }"
        val edited = cache.text(InterfaceProbe(path, edit)) { edit }.orEmpty()
        assertTrue("int value();" in edited)
        assertTrue("float value();" in marked)

        val largeSource = "interface Contract { float value(); }\n" + " ".repeat(1024 * 1024)
        repeat(8) {
            cache.text(InterfaceProbe(Path.of("contract$it.slang"), largeSource)) { largeSource }
        }
        val regenerated = cache.text(probe) { original }
        assertNotSame(marked, regenerated)
        assertEquals(marked, regenerated)
    }
}
