package app.orchard.tv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PinyinInputTest {

    private fun loadBundledDict(): PinyinInput.Dict {
        val candidates = listOf(
            File("src/main/assets/pinyin.json"),
            File("player/src/main/assets/pinyin.json"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("pinyin.json not found from ${File(".").absolutePath}")
        return PinyinInput.parseJson(file.readText(Charsets.UTF_8))
    }

    @Test
    fun `matchT9 ranks higher-frequency syllables before alphabetical`() {
        val dict = loadBundledDict()
        val matches = PinyinInput.matchT9(dict, "2426")
        assertTrue(matches.isNotEmpty())
        assertEquals("chao", matches.first())
    }

    @Test
    fun `context prevChar boosts matching syllable and char to top`() {
        val dict = loadBundledDict()
        val next = PinyinInput.nextChars(dict, "狂")
        assertTrue(next.contains("飙"))
        assertEquals("飙", next.first())

        val matches = PinyinInput.matchT9(dict, "2426", prevChar = "狂")
        assertEquals("biao", matches.first())

        val chars = PinyinInput.charsFor(dict, "biao", prevChar = "狂")
        assertEquals("飙", chars.first())
    }
}
