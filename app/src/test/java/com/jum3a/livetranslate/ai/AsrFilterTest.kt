package com.jum3a.livetranslate.ai

import org.junit.Assert.assertEquals
import org.junit.Test

private fun seg(text: String, noSpeech: Double = 0.05, logprob: Double = -0.3, compression: Double = 1.4) =
    AsrSegment(text, noSpeech, logprob, compression)

private fun result(vararg segs: AsrSegment) = AsrResult(segs.joinToString(" ") { it.text }, segs.toList(), null)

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

    @Test
    fun `video sign-offs are dropped in many languages`() {
        for (junk in listOf(
            "Thanks for watching!", "Terima kasih kerana menonton.", "ترجمة نانسي قنقر", "شكرا للمشاهدة",
            "Субтитры сделал DimaTorzok", "ご視聴ありがとうございました", "Untertitel im Auftrag des ZDF, 2021",
            "Sous-titres réalisés par la communauté d'Amara.org", "देखने के लिए धन्यवाद",
        )) {
            assertEquals(junk, "", AsrFilter.clean(result(seg(junk)), null))
        }
    }

    @Test
    fun `a sign-off after real speech only removes the sign-off`() {
        val r = result(seg("Today we talk about patience."), seg("Thanks for watching!"))
        assertEquals("Today we talk about patience.", AsrFilter.clean(r, null))
    }

    @Test
    fun `a lone thank you is kept when Whisper is sure it was said`() {
        assertEquals("Thank you.", AsrFilter.clean(result(seg("Thank you.")), null))
        assertEquals("Terima kasih.", AsrFilter.clean(result(seg("Terima kasih.")), null))
    }

    @Test
    fun `a lone thank you on near-silence is dropped`() {
        assertEquals("", AsrFilter.clean(result(seg("Thank you.", noSpeech = 0.45)), null))
        assertEquals("", AsrFilter.clean(result(seg("شكرا", logprob = -0.95)), null))
    }

    @Test
    fun `looping text is dropped`() {
        assertEquals("", AsrFilter.clean(result(seg("la la la la la la la la", compression = 2.5)), null))
    }
}
