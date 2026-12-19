package inc.`fun`.joyride

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GeminiConfigTest {
    @Test fun normalizeApiKeyTrimsAndRejectsWhitespaceOrBlank() {
        assertEquals("AIzaSyTestKey123", GeminiConfig.normalizeApiKey("  AIzaSyTestKey123  "))
        assertNull(GeminiConfig.normalizeApiKey(""))
        assertNull(GeminiConfig.normalizeApiKey("   "))
        assertNull(GeminiConfig.normalizeApiKey("AIza bad"))
        assertNull(GeminiConfig.normalizeApiKey("AIza\r\nInject"))
        assertNull(GeminiConfig.normalizeApiKey(null))
    }

    @Test fun normalizeModelAddsPrefixAndFallsBackToDefault() {
        assertEquals(GeminiConfig.DEFAULT_MODEL, GeminiConfig.normalizeModel(null))
        assertEquals(GeminiConfig.DEFAULT_MODEL, GeminiConfig.normalizeModel("   "))
        assertEquals("models/gemini-2.5-flash", GeminiConfig.normalizeModel("gemini-2.5-flash"))
        assertEquals("models/gemini-2.5-flash", GeminiConfig.normalizeModel("models/gemini-2.5-flash"))
    }

    @Test fun maskApiKeyHidesMiddleCharacters() {
        assertEquals("AIza••••••••7890", GeminiConfig.maskApiKey("AIzaSy1234567890"))
        assertEquals("••••••••", GeminiConfig.maskApiKey("short"))
    }
}
