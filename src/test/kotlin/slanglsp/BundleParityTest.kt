package slanglsp

import com.ibm.icu.text.MessagePattern
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

@Tag("fast")
internal class BundleParityTest {
    private fun arguments(pattern: String): Set<Int> {
        val parsed = MessagePattern(pattern)
        return (0 until parsed.countParts()).mapNotNullTo(sortedSetOf()) { index ->
            val part = parsed.getPart(index)
            part.value.takeIf { part.type == MessagePattern.Part.Type.ARG_NUMBER }
        }
    }

    @Test
    fun translationsPreserveArguments() {
        fun bundle(suffix: String): Properties {
            val file = Path.of("src/main/resources/messages/SlangBundle$suffix.properties")
            return Properties().apply { Files.newBufferedReader(file).use(::load) }
        }
        val english = bundle("")
        for (locale in listOf("_ru", "_zh_CN")) {
            val translation = bundle(locale)
            assertEquals(english.stringPropertyNames(), translation.stringPropertyNames(), locale)
            for (key in english.stringPropertyNames()) {
                assertEquals(arguments(english.getProperty(key)), arguments(translation.getProperty(key)), "$locale: $key")
            }
        }
    }

    @Test
    fun quotedBracesAndPluralAlternatives() {
        assertEquals(setOf(0, 2, 3), arguments("'{1}' ''{0}'' {2,plural,one{one} other{{3}}}"))
    }
}
