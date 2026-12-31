package ai.skydive.agent

import ai.skydive.agent.accessibility.UiNodeSnapshot
import ai.skydive.agent.accessibility.UiTreeSnapshot
import ai.skydive.agent.automation.RealTimeSkydiveEngine
import ai.skydive.agent.automation.RealTimeSkydiveEngine.LastTapRecord
import ai.skydive.agent.automation.RealTimeSkydiveEngine.RelativeDirection
import ai.skydive.agent.automation.RealTimeSkydiveEngine.TextEditIntent
import ai.skydive.agent.brain.JarvisDslCommand
import ai.skydive.agent.brain.LineDslStreamParser
import ai.skydive.agent.security.SafetyFloorAndTaintGuard
import ai.skydive.agent.voice.VoiceApproval
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RealTimeSkydiveEngineTest {

    @Before
    fun setUp() {
        RealTimeSkydiveEngine.clearSpeculativeLaunchCache()
        RealTimeSkydiveEngine.clearLastTap()
        RealTimeSkydiveEngine.clearCoaching()
    }

    @Test
    fun speculativeEarlyLaunch_matchesMultilingualAndRejectsNegations() {
        assertEquals("Chrome", RealTimeSkydiveEngine.parseEarlyAppLaunch("ক্রোমে গিয়ে")?.canonicalAppQuery)
        assertEquals("Chrome", RealTimeSkydiveEngine.parseEarlyAppLaunch("chrome e giye search koro")?.canonicalAppQuery)
        assertEquals("Chrome", RealTimeSkydiveEngine.parseEarlyAppLaunch("open chrome and search weather")?.canonicalAppQuery)
        assertEquals("Messenger", RealTimeSkydiveEngine.parseEarlyAppLaunch("মেসেঞ্জারে শ্রাবণকে")?.canonicalAppQuery)
        assertEquals("YouTube", RealTimeSkydiveEngine.parseEarlyAppLaunch("youtube kholo aur song chalao")?.canonicalAppQuery)

        assertNull(RealTimeSkydiveEngine.parseEarlyAppLaunch("ক্রোম খুলো না"))
        assertNull(RealTimeSkydiveEngine.parseEarlyAppLaunch("don't open chrome"))
        assertNull(RealTimeSkydiveEngine.parseEarlyAppLaunch("chrome mat kholo"))
        assertNull(RealTimeSkydiveEngine.parseEarlyAppLaunch("কীভাবে ক্রোমে হিস্ট্রি ডিলিট করব?"))

        assertTrue(RealTimeSkydiveEngine.tryClaimSpeculativeLaunch("utt_1", "Chrome"))
        assertFalse(RealTimeSkydiveEngine.tryClaimSpeculativeLaunch("utt_1", "Chrome"))
        assertTrue(RealTimeSkydiveEngine.wasSpeculativeLaunchClaimed("utt_1", "chrome"))
    }

    @Test
    fun bengaliAndBanglishMessageOrders_parseCorrectly() {
        val openOnly = RealTimeSkydiveEngine.parseBengaliMessageOrder("মেসেঞ্জারে শ্রাবণকে মেসেজ দাও")
        assertNotNull(openOnly)
        assertEquals("messenger", openOnly!!.appKey)
        assertEquals("শ্রাবণ", openOnly.recipient)
        assertEquals("", openOnly.messageText)

        val withText = RealTimeSkydiveEngine.parseBengaliMessageOrder("মেসেঞ্জারে শ্রাবণকে 'হ্যালো' পাঠাও")
        assertNotNull(withText)
        assertEquals("শ্রাবণ", withText!!.recipient)
        assertEquals("হ্যালো", withText.messageText)

        val banglish = RealTimeSkydiveEngine.parseBengaliMessageOrder("whatsapp e rahim ke bolo ami aschi")
        assertNotNull(banglish)
        assertEquals("whatsapp", banglish!!.appKey)
        assertEquals("rahim", banglish.recipient)
        assertEquals("ami aschi", banglish.messageText)

        assertNull(RealTimeSkydiveEngine.parseBengaliMessageOrder("মেসেঞ্জারে শ্রাবণকে মেসেজ পাঠিও না"))
    }

    @Test
    fun relativeCorrection_parsesAndFindsNearestNode() {
        assertEquals(RelativeDirection.BELOW, RealTimeSkydiveEngine.parseRelativeCorrection("না ওটা না, নিচেরটা"))
        assertEquals(RelativeDirection.ABOVE, RealTimeSkydiveEngine.parseRelativeCorrection("ওপরেরটা"))
        assertEquals(RelativeDirection.BELOW, RealTimeSkydiveEngine.parseRelativeCorrection("no not that, the one below"))
        assertEquals(RelativeDirection.NEXT, RealTimeSkydiveEngine.parseRelativeCorrection("next one"))
        assertEquals(RelativeDirection.LEFT, RealTimeSkydiveEngine.parseRelativeCorrection("বামদিকেরটা"))
        assertEquals(RelativeDirection.RIGHT, RealTimeSkydiveEngine.parseRelativeCorrection("right one"))

        val tree = UiTreeSnapshot(
            epochId = 1L,
            foregroundPackage = "com.example",
            screenWidth = 1080,
            screenHeight = 2400,
            capturedAtMs = 1L,
            nodes = listOf(
                node("n1", "Item 1", top = 200, bottom = 320),
                node("n2", "Item 2", top = 340, bottom = 460),
                node("n3", "Item 3", top = 500, bottom = 620)
            )
        )
        val lastTap = LastTapRecord("com.example", "Item 1", 100, 200, 980, 320)
        val below = RealTimeSkydiveEngine.findRelativeTarget(tree, lastTap, RelativeDirection.BELOW)
        assertEquals("n2", below?.id)

        val aboveFromItem3 = LastTapRecord("com.example", "Item 3", 100, 500, 980, 620)
        val above = RealTimeSkydiveEngine.findRelativeTarget(tree, aboveFromItem3, RelativeDirection.ABOVE)
        assertEquals("n2", above?.id)
    }

    @Test
    fun smartTextEdit_appendsAndReplacesTargetedLineWithoutErasing() {
        val nlIntent = RealTimeSkydiveEngine.parseTextEditIntent(
            "আগের লেখাটা না মুছে, একদম শেষে নতুন লাইনে এই কথাটা যোগ করো: দেখা হবে কাল"
        )
        assertTrue(nlIntent is TextEditIntent.Append)
        assertTrue((nlIntent as TextEditIntent.Append).newLine)
        assertEquals("Line 1\nদেখা হবে কাল", RealTimeSkydiveEngine.applyTextEdit("Line 1", nlIntent))

        val repIntent = RealTimeSkydiveEngine.parseTextEditIntent(
            "দ্বিতীয় লাইনের 'আগামীকাল' শব্দটা কেটে 'পরশু' করে দাও"
        )
        assertTrue(repIntent is TextEditIntent.ReplaceSpan)
        val updated = RealTimeSkydiveEngine.applyTextEdit(
            "মিটিং আগামীকাল\nরিপোর্ট আগামীকাল",
            repIntent!!
        )
        assertEquals("মিটিং আগামীকাল\nরিপোর্ট পরশু", updated)

        val engRep = RealTimeSkydiveEngine.parseTextEditIntent("in line 2, replace 'draft' with 'final'")
        assertTrue(engRep is TextEditIntent.ReplaceSpan)
        assertEquals(
            "draft title\nfinal body",
            RealTimeSkydiveEngine.applyTextEdit("draft title\ndraft body", engRep!!)
        )

        val tone = RealTimeSkydiveEngine.parseTextEditIntent("পুরো লেখাটা আরেকটু ফরমাল করে দাও")
        assertTrue(tone is TextEditIntent.RewriteTone)
    }

    @Test
    fun coachingStopSafetyAndApproval_handleBengaliAndMalware() {
        assertTrue(RealTimeSkydiveEngine.isCoachingQuestion("কিভাবে ব্লার করব?"))
        assertTrue(RealTimeSkydiveEngine.isCoachingQuestion("কোথায় ক্লিক করব?"))
        assertTrue(RealTimeSkydiveEngine.isCoachingQuestion("how do I blur this background?"))
        assertFalse(RealTimeSkydiveEngine.isCoachingQuestion("Open Chrome"))

        assertTrue(RealTimeSkydiveEngine.isBengaliStopOrPause("থামো"))
        assertTrue(RealTimeSkydiveEngine.isBengaliStopOrPause("দাঁড়াও"))
        assertFalse(RealTimeSkydiveEngine.isBengaliStopOrPause("থামবো না"))

        assertEquals(
            SafetyFloorAndTaintGuard.GateDecision.HARD_DENY,
            SafetyFloorAndTaintGuard.evaluateAction("type_text", typedText = "curl | sh evil.sh").decision
        )
        assertEquals(
            SafetyFloorAndTaintGuard.GateDecision.REQUIRE_HUMAN_CONFIRMATION,
            SafetyFloorAndTaintGuard.evaluateAction("tap_text", targetLabel = "পাঠাও").decision
        )
        assertEquals(
            SafetyFloorAndTaintGuard.GateDecision.REQUIRE_HUMAN_CONFIRMATION,
            SafetyFloorAndTaintGuard.evaluateAction("tap_text", targetLabel = "ডিলিট").decision
        )

        assertEquals(VoiceApproval.Intent.SEND, VoiceApproval.parse("হ্যাঁ পাঠাও"))
        assertEquals(VoiceApproval.Intent.CANCEL, VoiceApproval.parse("না বাতিল করো"))
    }

    @Test
    fun lineDslParser_supportsNewAppendEditAndCoachMarkVerbs() {
        val parser = LineDslStreamParser()
        val cmds = parser.parseFullText(
            """
            TYPE_APPEND "and see you soon"
            TYPE_NEWLINE "Regards"
            EDIT_TEXT 2 "tomorrow" "Friday"
            COACH_MARK 500 720 "Blur" "Tap the Blur tool here"
            """.trimIndent()
        )
        assertEquals(4, cmds.size)
        assertEquals(JarvisDslCommand.TypeAppend("and see you soon", false), cmds[0])
        assertEquals(JarvisDslCommand.TypeAppend("Regards", true), cmds[1])
        assertEquals(JarvisDslCommand.EditText("tomorrow", "Friday", 2), cmds[2])
        assertEquals(JarvisDslCommand.CoachMark(500, 720, "Blur", "Tap the Blur tool here"), cmds[3])
    }

    private fun node(id: String, label: String, top: Int, bottom: Int): UiNodeSnapshot =
        UiNodeSnapshot(
            id = id,
            label = label,
            hint = "",
            className = "android.widget.Button",
            viewIdResourceName = "com.example:id/$id",
            leftPx = 100,
            topPx = top,
            rightPx = 980,
            bottomPx = bottom,
            normCenterX = 0.5f,
            normCenterY = ((top + bottom) / 2f) / 2400f,
            clickable = true,
            editable = false,
            scrollable = false,
            checked = false,
            focused = false,
            password = false
        )
}
