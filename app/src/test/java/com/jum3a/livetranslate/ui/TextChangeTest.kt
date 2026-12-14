package com.jum3a.livetranslate.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextChangeTest {

    @Test
    fun `a new line or no change has nothing to animate`() {
        assertNull(TextChange.of("", "Hello."))
        assertNull(TextChange.of("Hello.", "Hello."))
    }

    @Test
    fun `a sentence that goes on types only the new words`() {
        val old = "I went to..."
        val new = "I went to the market."
        val c = TextChange.of(old, new)!!
        assertFalse(c.correction)
        assertEquals(" the market.", new.substring(c.typeStart, c.typeEnd))
    }

    @Test
    fun `a correction retypes from the changed word to the end of its sentence only`() {
        val old = "He came home. The bank was closed today. We waited outside."
        val new = "He came home. The shop was closed today. We waited outside."
        val c = TextChange.of(old, new)!!
        assertTrue(c.correction)
        assertFalse(c.whole)
        assertEquals("shop was closed today.", new.substring(c.typeStart, c.typeEnd))
        assertEquals("The shop was closed today.", new.substring(c.highlightStart, c.typeEnd))
    }

    @Test
    fun `a line that changed almost entirely is shown again as a whole`() {
        val c = TextChange.of("Peace be upon you all.", "Today we talk about trust and honesty.")!!
        assertTrue(c.whole)
    }
}
