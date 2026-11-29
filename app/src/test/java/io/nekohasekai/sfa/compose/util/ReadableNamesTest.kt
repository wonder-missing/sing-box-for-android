package io.nekohasekai.sfa.compose.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class ReadableNamesTest {
    @Test
    fun namesAreTwoReadableWords() {
        repeat(100) {
            val name = ReadableNames.next()
            assertTrue(name.length in 3..64)
            assertEquals(2, name.split(' ').size)
            assertTrue(name.split(' ').all { part -> part.first().isUpperCase() })
        }
    }

    @Test
    fun theSameRandomSequenceProducesTheSameName() {
        assertEquals(
            ReadableNames.next(Random(7)),
            ReadableNames.next(Random(7)),
        )
    }

    @Test
    fun excludedNamesAreNotRepeated() {
        val random = Random(11)
        val used = mutableSetOf<String>()
        repeat(50) {
            val name = ReadableNames.next(random, excluding = used)
            assertTrue("$name was already used", used.add(name))
        }
    }
}
