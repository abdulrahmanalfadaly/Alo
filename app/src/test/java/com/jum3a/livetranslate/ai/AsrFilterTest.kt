package com.jum3a.livetranslate.ai

import org.junit.Assert.assertEquals
import org.junit.Test

class AsrFilterTest {
    @Test
    fun `a phrase written twice in a row is kept once`() {
        assertEquals("أعرفك على أهم حاجة دي", AsrFilter.collapseRepeats("أعرفك على أهم حاجة دي أعرفك على أهم حاجة دي"))
        assertEquals("we must keep our trust, and that is all", AsrFilter.collapseRepeats("we must keep our trust, we must keep our trust, and that is all"))
    }

    @Test
    fun `short real repeats are left alone`() {
        assertEquals("Allahu akbar Allahu akbar", AsrFilter.collapseRepeats("Allahu akbar Allahu akbar"))
    }

    @Test
    fun `an echo of the previous chunk at the start is dropped`() {
        val prompt = "كنت عايز أعرفك على أهم حاجة كنت شغال عليها دلوقتي"
        assertEquals("وهي التطبيق ده", AsrFilter.stripPromptOverlap("أهم حاجة كنت شغال عليها دلوقتي وهي التطبيق ده", prompt))
        assertEquals("حاجة جديدة خالص", AsrFilter.stripPromptOverlap("حاجة جديدة خالص", prompt))
    }
}
