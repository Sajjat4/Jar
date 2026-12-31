package ai.skydive.agent

import ai.skydive.agent.automation.InstalledAppCandidate
import ai.skydive.agent.automation.RealTimeSkydiveEngine
import ai.skydive.agent.automation.RealTimeSkydiveEngine.MidActionRedirect
import ai.skydive.agent.automation.RealTimeSkydiveEngine.TextEditIntent
import ai.skydive.agent.automation.ScreenCommands
import ai.skydive.agent.automation.StreamingSpeechActionPipeline
import ai.skydive.agent.capabilities.CrossScriptMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingSpeechPipelineTest {

    private val installedApps = listOf(
        InstalledAppCandidate("Messenger", "com.facebook.orca"),
        InstalledAppCandidate("WhatsApp", "com.whatsapp"),
        InstalledAppCandidate("bKash", "com.bKash.customerapp"),
        InstalledAppCandidate("Nagad", "com.konasl.nagad"),
        InstalledAppCandidate("Pathao", "com.pathao.user"),
        InstalledAppCandidate("Discord", "com.discord"),
        InstalledAppCandidate("Phone", "com.google.android.dialer"),
        InstalledAppCandidate("Chrome", "com.android.chrome")
    )

    @Test
    fun crossScriptMatcher_matchesBengaliAndLatinNames() {
        assertTrue(CrossScriptMatcher.scoreCrossScriptMatch("সোরাব মোল্লা", "Sorab Molla") >= 0.90f)
        assertTrue(CrossScriptMatcher.scoreCrossScriptMatch("মেসেঞ্জার", "Messenger") >= 0.90f)
        assertTrue(CrossScriptMatcher.scoreCrossScriptMatch("বিকাশ", "bKash") >= 0.90f)
        assertTrue(CrossScriptMatcher.scoreCrossScriptMatch("ডিসকর্ড", "Discord") >= 0.90f)
    }

    @Test
    fun headerMatchesRecipient_supportsCrossScriptWithoutBreakingSameScriptExactMatch() {
        assertTrue(ScreenCommands.headerMatchesRecipient("Sorab Molla", "সোরাব মোল্লা"))
        assertTrue(ScreenCommands.headerMatchesRecipient("Sorab Molla · Active now", "সোরাব মোল্লা"))
        assertTrue(ScreenCommands.headerMatchesRecipient("Shrabon Das", "শ্রাবণ দাস"))
        // Existing same-script safety rule must remain strict (first-name-only must NOT match full-name)
        assertFalse(ScreenCommands.headerMatchesRecipient("Sandeep Sharma", "Sandeep"))
        assertFalse(ScreenCommands.headerMatchesRecipient("Sorab Molla", "Sorab"))
    }

    @Test
    fun matchDynamicInstalledApp_matchesAnyInstalledAppFromBengaliOrBanglish() {
        val bkash = StreamingSpeechActionPipeline.matchDynamicInstalledApp("বিকাশে", installedApps)
        assertNotNull(bkash)
        assertEquals("com.bKash.customerapp", bkash!!.second)

        val nagad = StreamingSpeechActionPipeline.matchDynamicInstalledApp("নগদে", installedApps)
        assertNotNull(nagad)
        assertEquals("com.konasl.nagad", nagad!!.second)

        val pathao = StreamingSpeechActionPipeline.matchDynamicInstalledApp("পাঠাওতে", installedApps)
        assertNotNull(pathao)
        assertEquals("com.pathao.user", pathao!!.second)

        val discord = StreamingSpeechActionPipeline.matchDynamicInstalledApp("ডিসকর্ডে", installedApps)
        assertNotNull(discord)
        assertEquals("com.discord", discord!!.second)
    }

    @Test
    fun streamingProgression_sorabMollaFlagshipSentenceExecutesStageByStage() {
        // Stage 1: App name heard -> immediately open Messenger even before recipient is named
        val p1 = StreamingSpeechActionPipeline.parseStreamingSpeech("মেসেঞ্জারে গিয়ে", installedApps)
        assertEquals("Messenger", p1.openApp?.canonicalAppQuery)
        assertEquals("com.facebook.orca", p1.matchedPackageName)
        assertNull(p1.recipient)
        assertNull(p1.dictationText)
        assertFalse(p1.sendTriggered)

        // Mid-name guard: NEVER search/tap prematurely on partial first token "সোরাব" alone
        val p2a = StreamingSpeechActionPipeline.parseStreamingSpeech("মেসেঞ্জারে গিয়ে সোরাব", installedApps)
        assertEquals("Messenger", p2a.openApp?.canonicalAppQuery)
        assertNull(p2a.recipient)
        assertNull(p2a.dictationText)
        assertFalse(p2a.sendTriggered)

        // Stage 2: Recipient delimiter finishes -> lock recipient "সোরাব মোল্লা" & begin scan/search
        val p2b = StreamingSpeechActionPipeline.parseStreamingSpeech("মেসেঞ্জারে গিয়ে সোরাব মোল্লাকে ", installedApps)
        assertEquals("সোরাব মোল্লা", p2b.recipient)
        assertNull(p2b.dictationText)
        assertFalse(p2b.sendTriggered)

        // Stage 3a: Live dictation mid-quote streams into composer as words arrive
        val p3a = StreamingSpeechActionPipeline.parseStreamingSpeech(
            "মেসেঞ্জারে গিয়ে সোরাব মোল্লাকে 'হ্যালো কেমন",
            installedApps
        )
        assertEquals("সোরাব মোল্লা", p3a.recipient)
        assertEquals("হ্যালো কেমন", p3a.dictationText)
        assertFalse(p3a.sendTriggered)

        // Stage 3b: Quote finished + partial command tail -> strip boilerplate, DO NOT send yet
        val p3b = StreamingSpeechActionPipeline.parseStreamingSpeech(
            "মেসেঞ্জারে গিয়ে সোরাব মোল্লাকে 'হ্যালো কেমন আছেন' লিখে মেসেজটা পাঠিয়ে",
            installedApps
        )
        assertEquals("সোরাব মোল্লা", p3b.recipient)
        assertEquals("হ্যালো কেমন আছেন", p3b.dictationText)
        assertFalse(p3b.sendTriggered)

        // Stage 4: Full send verb arrives -> keep clean body + trigger send
        val p4 = StreamingSpeechActionPipeline.parseStreamingSpeech(
            "মেসেঞ্জারে গিয়ে সোরাব মোল্লাকে 'হ্যালো কেমন আছেন' লিখে মেসেজটা পাঠিয়ে দাও।",
            installedApps
        )
        assertEquals("Messenger", p4.openApp?.canonicalAppQuery)
        assertEquals("com.facebook.orca", p4.matchedPackageName)
        assertEquals("সোরাব মোল্লা", p4.recipient)
        assertEquals("হ্যালো কেমন আছেন", p4.dictationText)
        assertTrue(p4.sendTriggered)
        assertTrue(p4.suppressGenericRouter)
    }

    @Test
    fun streamingProgression_unquotedDictationStripsPartialBoilerplateAndSendsOnlyAtEnd() {
        val mid = StreamingSpeechActionPipeline.parseStreamingSpeech(
            "হোয়াটসঅ্যাপে করিমকে আমি এখন বের হচ্ছি লিখে মেসেজটা",
            installedApps
        )
        assertEquals("com.whatsapp", mid.matchedPackageName)
        assertEquals("করিম", mid.recipient)
        assertEquals("আমি এখন বের হচ্ছি", mid.dictationText)
        assertFalse(mid.sendTriggered)

        val end = StreamingSpeechActionPipeline.parseStreamingSpeech(
            "হোয়াটসঅ্যাপে করিমকে আমি এখন বের হচ্ছি লিখে মেসেজটা পাঠিয়ে দাও",
            installedApps
        )
        assertEquals("করিম", end.recipient)
        assertEquals("আমি এখন বের হচ্ছি", end.dictationText)
        assertTrue(end.sendTriggered)
    }

    @Test
    fun draftPreservationAndGuards_respectExistingDraftInlineEditAndNegations() {
        // Non-erasing append preserves pre-existing draft
        val combined = RealTimeSkydiveEngine.applyTextEdit(
            existing = "ভাই আমি আসছি",
            intent = TextEditIntent.Append("হ্যালো কেমন আছেন", newLine = false)
        )
        assertEquals("ভাই আমি আসছি হ্যালো কেমন আছেন", combined)

        // Negations & coaching must produce zero streaming actions
        val negSend = StreamingSpeechActionPipeline.parseStreamingSpeech(
            "মেসেঞ্জারে সোরাব মোল্লাকে হ্যালো পাঠিও না",
            installedApps
        )
        assertNull(negSend.openApp)
        assertNull(negSend.recipient)
        assertFalse(negSend.sendTriggered)

        val coach = StreamingSpeechActionPipeline.parseStreamingSpeech(
            "কীভাবে বিকাশে টাকা পাঠাব?",
            installedApps
        )
        assertNull(coach.openApp)

        // Dynamic mid-action redirect resolves arbitrary installed apps too
        val redirect = RealTimeSkydiveEngine.parseMidActionRedirect("না ওটা না, বিকাশ খোলো", installedApps)
        assertTrue(redirect is MidActionRedirect.OpenApp)
        assertEquals("bKash", (redirect as MidActionRedirect.OpenApp).launch.canonicalAppQuery)
    }

    @Test
    fun mergeTranscriptStreams_deduplicatesOverlapAndCumulativeStreams() {
        assertEquals(
            "মেসেঞ্জারে গিয়ে সোরাব মোল্লাকে",
            StreamingSpeechActionPipeline.mergeTranscriptStreams("মেসেঞ্জারে গিয়ে", "গিয়ে সোরাব মোল্লাকে")
        )
        assertEquals(
            "মেসেঞ্জারে গিয়ে সোরাব মোল্লাকে",
            StreamingSpeechActionPipeline.mergeTranscriptStreams("মেসেঞ্জারে গিয়ে", "মেসেঞ্জারে গিয়ে সোরাব মোল্লাকে")
        )
        assertEquals(
            "মেসেঞ্জারে গিয়ে",
            StreamingSpeechActionPipeline.mergeTranscriptStreams("মেসেঞ্জারে গিয়ে", "গিয়ে")
        )
    }
}
