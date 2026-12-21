package com.urchi.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiProviderPresetTest {
    @Test
    fun groqPresetUsesOpenAiCompatibleEndpoint() {
        val p = AiProviderStore.GROQ_PRESET
        assertEquals("https://api.groq.com/openai/v1", p.baseUrl)
        assertEquals("/chat/completions", p.chatPath)
    }

    @Test
    fun groqPresetHasModelsAndNoEmbeddedKey() {
        val p = AiProviderStore.GROQ_PRESET
        assertTrue(p.model.isNotBlank())
        assertTrue(p.fastModel.isNotBlank())
        assertFalse(p.toString().contains("gsk_"))
    }
}
