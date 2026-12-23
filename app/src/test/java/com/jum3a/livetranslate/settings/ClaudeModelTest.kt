package com.jum3a.livetranslate.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class ClaudeModelTest {
    @Test
    fun `Auto picks the model from Speed`() {
        assertEquals(ClaudeModel.HAIKU, ClaudeModel.AUTO.resolve(Pace.FAST))
        assertEquals(ClaudeModel.SONNET, ClaudeModel.AUTO.resolve(Pace.BALANCED))
        assertEquals(ClaudeModel.OPUS, ClaudeModel.AUTO.resolve(Pace.ACCURATE))
        assertEquals(ClaudeModel.OPUS, ClaudeModel.OPUS.resolve(Pace.FAST))
        assertEquals(ClaudeModel.AUTO, AppSettings().claudeModel)
    }

    @Test
    fun `Balanced and Accurate use the 5_6 models, Fast stays on Haiku 5_5`() {
        assertEquals("claude-haiku-5-5", ClaudeModel.HAIKU.id)
        assertEquals("claude-sonnet-5-6", ClaudeModel.SONNET.id)
        assertEquals("claude-opus-5-6", ClaudeModel.OPUS.id)
    }
}
