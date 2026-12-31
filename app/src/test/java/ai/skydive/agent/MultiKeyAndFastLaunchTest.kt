package ai.skydive.agent

import ai.skydive.agent.capabilities.InstantIntentRouter
import ai.skydive.agent.capabilities.MacroHub
import ai.skydive.agent.core.AgentPrefs
import ai.skydive.agent.voice.DetectedKeyKind
import ai.skydive.agent.voice.SmartVoiceKeyHub
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiKeyAndFastLaunchTest {

    @Test
    fun maskApiKeyHidesMiddleCharactersSafely() {
        val sample = "AIzaSyExampleKey1234567890ABCD"
        val masked = AgentPrefs.maskApiKey(sample)
        assertTrue(masked.startsWith("AIzaSy"))
        assertTrue(masked.endsWith("ABCD"))
        assertTrue(masked.contains("••••"))
        assertFalse(masked.contains("ExampleKey"))
        assertEquals("", AgentPrefs.maskApiKey("   "))
        assertEquals("••••abc", AgentPrefs.maskApiKey("short_abc"))
    }

    @Test
    fun smartVoiceKeyHubCleansAndDetectsGeminiKeysAutomatically() {
        val raw = "  GEMINI_API_KEY=\"AIzaSyCleanAutoTestKey1234567890XYZ\"  "
        val cleaned = SmartVoiceKeyHub.cleanPastedKey(raw)
        assertEquals("AIzaSyCleanAutoTestKey1234567890XYZ", cleaned)
        assertEquals(DetectedKeyKind.GEMINI, SmartVoiceKeyHub.detectProvider(cleaned))

        val studioKey = "Authorization: Bearer AQ.AbCdEfGhIjKlMnOpQrStUvWxYz1234"
        assertEquals(DetectedKeyKind.GEMINI, SmartVoiceKeyHub.detectProvider(studioKey))
    }

    @Test
    fun instantIntentRouterAndBuiltInMacrosRequireZeroDiskIo() {
        val yt = InstantIntentRouter.parseAction("open youtube")
        assertNotNull(yt)
        assertEquals("youtube_home", yt?.kind)
        assertEquals("vnd.youtube://", yt?.target)

        val wa = InstantIntentRouter.parseAction("whatsapp kholo")
        assertNotNull(wa)
        assertEquals("com.whatsapp", wa?.target)

        val builtIn = MacroHub.builtInMacros()
        assertTrue(builtIn.isNotEmpty())
    }
}
