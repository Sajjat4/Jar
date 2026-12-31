package ai.skydive.agent.automation

import ai.skydive.agent.accessibility.UiNodeSnapshot
import ai.skydive.agent.accessibility.UiTreeSnapshot
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Process-wide monotonic interruption token shared across Live audio, STT voice loop,
 * JarvisCommandRouter, SmartTaskPilot, and accessibility automation workers so any
 * barge-in or mid-action redirection cancels stale in-flight actions in <1 ms.
 */
object BargeInHub {
    private val generation = AtomicLong(1L)
    @Volatile var lastReason: String = ""
        private set
    @Volatile var lastTriggeredAtMs: Long = 0L
        private set

    fun currentGeneration(): Long = generation.get()

    fun trigger(reason: String, nowMs: Long = System.currentTimeMillis()): Long {
        lastReason = reason
        lastTriggeredAtMs = nowMs
        return generation.incrementAndGet()
    }

    fun isCurrent(capturedGeneration: Long): Boolean = generation.get() == capturedGeneration
}

/**
 * Pure, unit-testable engine powering Skydive's real-time behaviors:
 * 1) Pre-end-of-sentence speculative app launches (with negation guards & per-utterance dedup)
 * 2) Bengali / Banglish messaging order parsing (scan-first, auto-search fallback)
 * 3) Sub-second mid-task relative interruption & directional correction
 * 4) Smart text editing (append, append-on-new-line, targeted word/line replace, tone rewrite)
 * 5) Live visual coaching / annotation intent detection & session tracker
 * 6) Bengali/Banglish stop & pause phrase recognition
 */
object RealTimeSkydiveEngine {

    enum class RelativeDirection {
        BELOW, ABOVE, LEFT, RIGHT, NEXT, PREVIOUS
    }

    data class SpeculativeLaunch(
        val rawAlias: String,
        val canonicalAppQuery: String
    )

    data class LastTapRecord(
        val packageName: String,
        val label: String,
        val leftPx: Int,
        val topPx: Int,
        val rightPx: Int,
        val bottomPx: Int,
        val timestampMs: Long = System.currentTimeMillis()
    ) {
        val centerX: Float get() = (leftPx + rightPx) / 2f
        val centerY: Float get() = (topPx + bottomPx) / 2f
    }

    sealed class TextEditIntent {
        data class Append(val text: String, val newLine: Boolean) : TextEditIntent()
        data class ReplaceSpan(val target: String, val replacement: String, val lineNumber: Int? = null) : TextEditIntent()
        data class RewriteTone(val instruction: String) : TextEditIntent()
    }

    data class CoachingStep(
        val packageName: String,
        val label: String,
        val instruction: String,
        val normX: Float,
        val normY: Float,
        val stepIndex: Int,
        val startedAtMs: Long = System.currentTimeMillis()
    )

    private val APP_ALIAS_MAP: List<Pair<String, String>> = listOf(
        // Multi-word first so more specific names match first
        "facebook messenger" to "Messenger",
        "fb messenger" to "Messenger",
        "ফেসবুক মেসেঞ্জার" to "Messenger",
        "instagram lite" to "Instagram Lite",
        "facebook lite" to "Facebook Lite",
        "google maps" to "Maps",
        "গুগল ম্যাপস" to "Maps",
        "গুগল ম্যাপ" to "Maps",
        "মেসেঞ্জারে" to "Messenger",
        "মেসেঞ্জার" to "Messenger",
        "messenger" to "Messenger",
        "হোয়াটসঅ্যাপে" to "WhatsApp",
        "হোয়াটসঅ্যাপে" to "WhatsApp",
        "হোয়াটসঅ্যাপ" to "WhatsApp",
        "হোয়াটসঅ্যাপ" to "WhatsApp",
        "whatsapp" to "WhatsApp",
        "ক্রোমে" to "Chrome",
        "ক্রোম" to "Chrome",
        "क्रोम" to "Chrome",
        "chrome" to "Chrome",
        "ইউটিউবে" to "YouTube",
        "ইউটিউব" to "YouTube",
        "यूट्यूब" to "YouTube",
        "youtube" to "YouTube",
        "ম্যাপসে" to "Maps",
        "ম্যাপে" to "Maps",
        "ম্যাপস" to "Maps",
        "ম্যাপ" to "Maps",
        "maps" to "Maps",
        "জিমেইলে" to "Gmail",
        "জিমেইল" to "Gmail",
        "gmail" to "Gmail",
        "ইনস্টাগ্রামে" to "Instagram",
        "ইনস্টাগ্রাম" to "Instagram",
        "ইনস্টায়" to "Instagram",
        "ইনস্টায়" to "Instagram",
        "instagram" to "Instagram",
        "insta" to "Instagram",
        "টেলিগ্রামে" to "Telegram",
        "টেলিগ্রাম" to "Telegram",
        "telegram" to "Telegram",
        "ফেসবুকে" to "Facebook",
        "ফেসবুক" to "Facebook",
        "facebook" to "Facebook",
        "সেটিংসে" to "Settings",
        "সেটিংস" to "Settings",
        "settings" to "Settings",
        "ক্যামেরায়" to "Camera",
        "ক্যামেরায়" to "Camera",
        "ক্যামেরা" to "Camera",
        "camera" to "Camera",
        "ক্যালকুলেটরে" to "Calculator",
        "ক্যালকুলেটর" to "Calculator",
        "calculator" to "Calculator",
        "নোটসে" to "Notes",
        "নোটস" to "Notes",
        "notes" to "Notes",
        "ক্যালেন্ডারে" to "Calendar",
        "ক্যালেন্ডার" to "Calendar",
        "calendar" to "Calendar",
        "গ্যালারিতে" to "Gallery",
        "গ্যালারি" to "Gallery",
        "gallery" to "Gallery",
        "ফটোসে" to "Photos",
        "ফটোস" to "Photos",
        "photos" to "Photos",
        "স্পটিফাইয়ে" to "Spotify",
        "স্পটিফাইয়ে" to "Spotify",
        "স্পটিফাই" to "Spotify",
        "spotify" to "Spotify",
        "টিকটকে" to "TikTok",
        "টিকটক" to "TikTok",
        "tiktok" to "TikTok"
    )

    private val NEGATION_MARKERS = listOf(
        "don't", "dont", "do not", "never", "stop", "cancel", "no open",
        "খুলো না", "খুলবেন না", "খুলবে না", "যাবে না", "যেও না", "পাঠিও না", "পাঠাবে না",
        "দিও না", "করো না", "করবেন না", "বন্ধ করো", "না খুলে",
        "mat kholo", "mat jao", "mat bhejo", "nahi kholna", "na kholo",
        "मत खोलो", "मत जाओ", "मत भेजो", "नहीं खोलना"
    )

    private val QUESTION_ONLY_MARKERS = listOf(
        "what is ", "why is ", "how does ", "explain ", "tell me about ",
        "কীভাবে ", "কিভাবে ", "কেন ", "মানে কী", "মানে কি", "কী করে "
    )

    private val LAUNCH_TRIGGER_BENGALI_BANGLISH = Regex(
        """^(?:দয়া\s+করে\s+|দয়া\s+করে\s+|প্লিজ\s+|please\s+)?(.+?)\s+(?:গিয়ে|গিয়ে|ঢুকে|ওপেন\s+করে|খুলে|খোলো|ওপেন\s+করো|যাও|giye|dhuke|open\s+kore|khule|kholo|open\s+koro|e\s+giye|e\s+dhuke|e\s+jao|pe\s+jao|mein\s+jao|me\s+jao|में\s+जाओ|खोलो|खोल\s+के)""",
        RegexOption.IGNORE_CASE
    )

    private val LAUNCH_TRIGGER_ENGLISH = Regex(
        """^(?:please\s+)?(?:open|launch|go\s+to|switch\s+to)\s+([a-zA-Z][a-zA-Z\s]{1,22}?)(?:\s+(?:and|then|to|,)|[.!]|$)""",
        RegexOption.IGNORE_CASE
    )

    private val LAUNCH_TRIGGER_IN_APP_BANGLISH = Regex(
        """^(?:please\s+)?(facebook\s+messenger|fb\s+messenger|messenger|whatsapp|chrome|youtube|maps|google\s+maps|gmail|instagram|insta|telegram|facebook)\s+(?:e|te|pe|me|mein)\s+.{2,}""",
        RegexOption.IGNORE_CASE
    )

    private val LAUNCH_TRIGGER_IN_APP_BENGALI = Regex(
        """^(?:দয়া\s+করে\s+|দয়া\s+করে\s+|প্লিজ\s+)?(মেসেঞ্জারে|হোয়াটসঅ্যাপে|হোয়াটসঅ্যাপে|ক্রোমে|ইউটিউবে|ম্যাপসে|ম্যাপে|জিমেইলে|ইনস্টাগ্রামে|ইনস্টায়|ইনস্টায়|টেলিগ্রামে|ফেসবুকে|সেটিংসে|ক্যামেরায়|ক্যামেরায়|ক্যালকুলেটরে|নোটসে|ক্যালেন্ডারে)\s+.{2,}"""
    )

    private val lastClaimedLaunchByUtterance = ConcurrentHashMap<String, String>()
    private val lastTapRef = AtomicReference<LastTapRecord?>(null)
    private val activeCoachingRef = AtomicReference<CoachingStep?>(null)

    fun resolveAliasToEnglishApp(raw: String): String? {
        val clean = raw.trim().lowercase(Locale.US)
            .replace(Regex("""[,.?!।:;]+$"""), "")
            .trim()
        if (clean.isEmpty()) return null
        return APP_ALIAS_MAP.firstOrNull { (alias, _) ->
            clean == alias || clean == "$alias app" || clean.endsWith(" $alias")
        }?.second
    }

    /**
     * Parses the first safe app-launch clause out of a partial transcript so the app starts
     * opening BEFORE the user finishes speaking the rest of their sentence.
     * Example: `"ক্রোমে গিয়ে..."` -> `SpeculativeLaunch("ক্রোমে", "Chrome")`.
     */
    fun parseEarlyAppLaunch(partial: String): SpeculativeLaunch? =
        parseEarlyAppLaunch(partial, emptyList())

    fun parseEarlyAppLaunch(
        partial: String,
        installedApps: List<InstalledAppCandidate>
    ): SpeculativeLaunch? {
        val trimmed = partial.trim()
        if (trimmed.length < 4) return null
        val low = trimmed.lowercase(Locale.US)
        if (NEGATION_MARKERS.any { low.contains(it) }) return null
        if (QUESTION_ONLY_MARKERS.any { low.startsWith(it) }) return null
        if (isCoachingQuestion(trimmed)) return null

        // If user is correcting a tap mid-sentence, never fire a speculative app launch.
        if (parseRelativeCorrection(trimmed) != null) return null

        // 1) English: "open chrome and..." / "go to youtube and..."
        LAUNCH_TRIGGER_ENGLISH.find(trimmed)?.let { m ->
            val candidate = m.groupValues[1].trim()
            val canonical = resolveAliasToEnglishApp(candidate) ?: return@let
            return SpeculativeLaunch(candidate, canonical)
        }

        // 2) Bengali locative + action: "ক্রোমে গিয়ে...", "মেসেঞ্জারে শ্রাবণকে..."
        LAUNCH_TRIGGER_IN_APP_BENGALI.find(trimmed)?.let { m ->
            val alias = m.groupValues[1].trim()
            val canonical = resolveAliasToEnglishApp(alias) ?: return@let
            return SpeculativeLaunch(alias, canonical)
        }

        // 3) Banglish locative + action: "chrome e giye...", "messenger e shrabon..."
        LAUNCH_TRIGGER_IN_APP_BANGLISH.find(trimmed)?.let { m ->
            val alias = m.groupValues[1].trim()
            val canonical = resolveAliasToEnglishApp(alias) ?: return@let
            return SpeculativeLaunch(alias, canonical)
        }

        // 4) Verb-trailing Bengali/Banglish/Hindi: "ক্রোমে গিয়ে", "ক্রোম ওপেন করে", "chrome kholo"
        LAUNCH_TRIGGER_BENGALI_BANGLISH.find(trimmed)?.let { m ->
            val candidate = m.groupValues[1].trim()
            val canonical = resolveAliasToEnglishApp(candidate) ?: return@let
            return SpeculativeLaunch(candidate, canonical)
        }

        // 5) Dynamic installed apps fallback (matches ANY installed app on device!)
        if (installedApps.isNotEmpty()) {
            StreamingSpeechActionPipeline.extractEarlyAppLaunch(trimmed, installedApps)?.let { (spec, _, _) ->
                return spec
            }
        }

        return null
    }

    /**
     * Ensures each utterance triggers a given speculative app launch at most once.
     */
    fun tryClaimSpeculativeLaunch(utteranceKey: String, canonicalAppQuery: String): Boolean {
        val normApp = canonicalAppQuery.trim().lowercase(Locale.US)
        if (utteranceKey.isBlank() || normApp.isEmpty()) return false
        if (lastClaimedLaunchByUtterance.size > 64) {
            lastClaimedLaunchByUtterance.clear()
        }
        val prev = lastClaimedLaunchByUtterance.putIfAbsent(utteranceKey, normApp)
        return prev == null
    }

    fun wasSpeculativeLaunchClaimed(utteranceKey: String, canonicalAppQuery: String? = null): Boolean {
        val claimed = lastClaimedLaunchByUtterance[utteranceKey] ?: return false
        return canonicalAppQuery == null || claimed.equals(canonicalAppQuery.trim(), ignoreCase = true)
    }

    fun resetSpeculativeLaunch(utteranceKey: String) {
        lastClaimedLaunchByUtterance.remove(utteranceKey)
    }

    fun clearSpeculativeLaunchCache() {
        lastClaimedLaunchByUtterance.clear()
    }

    // --- Bengali / Banglish messaging orders ---

    private val BENGALI_MSG_APP_TO_KEY = linkedMapOf(
        "ফেসবুক মেসেঞ্জারে" to "facebook messenger",
        "ফেসবুক মেসেঞ্জার" to "facebook messenger",
        "মেসেঞ্জারে" to "messenger",
        "মেসেঞ্জার" to "messenger",
        "হোয়াটসঅ্যাপে" to "whatsapp",
        "হোয়াটসঅ্যাপে" to "whatsapp",
        "হোয়াটসঅ্যাপ" to "whatsapp",
        "হোয়াটসঅ্যাপ" to "whatsapp",
        "ইনস্টাগ্রামে" to "instagram",
        "ইনস্টাগ্রাম" to "instagram",
        "ইনস্টায়" to "instagram",
        "ইনস্টায়" to "instagram",
        "টেলিগ্রামে" to "telegram",
        "টেলিগ্রাম" to "telegram",
        "facebook messenger" to "facebook messenger",
        "fb messenger" to "fb messenger",
        "messenger" to "messenger",
        "whatsapp" to "whatsapp",
        "instagram lite" to "instagram lite",
        "instagram" to "instagram",
        "insta" to "insta",
        "telegram" to "telegram"
    )

    private val BENGALI_MSG_FULL_REGEX = Regex(
        """^(?:দয়া\s+করে\s+|দয়া\s+করে\s+)?(ফেসবুক\s+মেসেঞ্জারে|মেসেঞ্জারে|হোয়াটসঅ্যাপে|হোয়াটসঅ্যাপে|ইনস্টাগ্রামে|ইনস্টায়|ইনস্টায়|টেলিগ্রামে)\s+(.{1,36}?)(?:কে|রে)\s+(?:একটা\s+)?(?:মেসেজ|ম্যাসেজ|বার্তা)?\s*(?:দাও|পাঠাও|পাঠিয়ে\s+দাও|পাঠিয়ে\s+দাও|লিখো|লেখো|বলো)(?:\s*[:,-]?\s*(.*))?[.?!।]*$"""
    )

    private val BENGALI_MSG_BEFORE_VERB_REGEX = Regex(
        """^(?:দয়া\s+করে\s+|দয়া\s+করে\s+)?(ফেসবুক\s+মেসেঞ্জারে|মেসেঞ্জারে|হোয়াটসঅ্যাপে|হোয়াটসঅ্যাপে|ইনস্টাগ্রামে|ইনস্টায়|ইনস্টায়|টেলিগ্রামে)\s+(.{1,36}?)(?:কে|রে)\s+(.+?)\s+(?:মেসেজ|ম্যাসেজ|বার্তা)\s*(?:দাও|পাঠাও|পাঠিয়ে\s+দাও|পাঠিয়ে\s+দাও|লিখো|লেখো)|^(?:দয়া\s+করে\s+|দয়া\s+করে\s+)?(ফেসবুক\s+মেসেঞ্জারে|মেসেঞ্জারে|হোয়াটসঅ্যাপে|হোয়াটসঅ্যাপে|ইনস্টাগ্রামে|টেলিগ্রামে)\s+(.{1,36}?)(?:কে|রে)\s+['"“‘](.+?)['"”’]\s*(?:পাঠাও|লিখো|লেখো|বলো|দাও)[.?!।]*$"""
    )

    private val BANGLISH_MSG_REGEX = Regex(
        """^(?:please\s+)?(facebook\s+messenger|fb\s+messenger|messenger|whatsapp|instagram\s+lite|instagram|insta|telegram)\s+(?:e|te|pe|me|mein)\s+(.{2,32}?)\s*(?:ke|ko)\s+(?:(.*?)\s+)?(?:message|msg|text)\s*(?:dao|pathao|koro|bhejo|likho|send)(?:\s+(.+))?[.?!।]*$""",
        RegexOption.IGNORE_CASE
    )

    private val BANGLISH_MSG_SAY_REGEX = Regex(
        """^(?:please\s+)?(facebook\s+messenger|fb\s+messenger|messenger|whatsapp|instagram|insta|telegram)\s+(?:e|te)\s+(.{2,32}?)\s*ke\s+(?:bolo|likho|pathao)\s+(.+?)[.?!।]*$""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Parses Bengali and Banglish messaging commands such as:
     * - `"মেসেঞ্জারে শ্রাবণকে মেসেজ দাও"` (open chat with শ্রাবণ, openOnly=true)
     * - `"মেসেঞ্জারে শ্রাবণকে হ্যালো মেসেজ দাও"`
     * - `"মেসেঞ্জারে শ্রাবণকে মেসেজ দাও হ্যালো কেমন আছো"`
     * - `"messenger e shrabon ke message dao"`
     * - `"whatsapp e rahim ke hi message dao"`
     */
    fun parseBengaliMessageOrder(raw: String): MessageOrder? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val low = trimmed.lowercase(Locale.US)
        if (NEGATION_MARKERS.any { low.contains(it) }) return null

        fun build(appRaw: String, recipientRaw: String, msgRaw: String): MessageOrder? {
            val key = BENGALI_MSG_APP_TO_KEY[appRaw.trim().lowercase(Locale.US)]
                ?: BENGALI_MSG_APP_TO_KEY[appRaw.trim()]
                ?: return null
            val recipient = recipientRaw.trim().trim('"', '\'', ',', '.', '“', '”', '‘', '’')
            val msg = msgRaw.trim().trim('"', '\'', ',', '.', '“', '”', '‘', '’')
                .replace(Regex("""^(?:যে|বলে|saying|that)\s+""", RegexOption.IGNORE_CASE), "")
                .trim()
            if (recipient.length < 2) return null
            return SmartTaskPilot.buildMessageOrder(key, recipient, msg, openOnly = msg.isEmpty())
        }

        BENGALI_MSG_BEFORE_VERB_REGEX.find(trimmed)?.let { m ->
            val app = m.groupValues[1].ifBlank { m.groupValues[4] }
            val recipient = m.groupValues[2].ifBlank { m.groupValues[5] }
            val msg = m.groupValues[3].ifBlank { m.groupValues[6] }
            build(app, recipient, msg)?.let { return it }
        }

        BENGALI_MSG_FULL_REGEX.matchEntire(trimmed)?.let { m ->
            val app = m.groupValues[1]
            val recipientAndMaybeMsg = m.groupValues[2].trim()
            val trailingMsg = m.groupValues[3].trim()
            // Handle "মেসেঞ্জারে শ্রাবণকে হ্যালো মেসেজ দাও" vs "মেসেঞ্জারে শ্রাবণকে মেসেজ দাও"
            return build(app, recipientAndMaybeMsg, trailingMsg)
        }

        BANGLISH_MSG_SAY_REGEX.matchEntire(trimmed)?.let { m ->
            return build(m.groupValues[1], m.groupValues[2], m.groupValues[3])
        }

        BANGLISH_MSG_REGEX.matchEntire(trimmed)?.let { m ->
            val msg = m.groupValues[3].ifBlank { m.groupValues[4] }
            return build(m.groupValues[1], m.groupValues[2], msg)
        }

        return null
    }

    // --- Relative interruption & mid-task correction ---

    fun recordLastTap(
        packageName: String,
        label: String,
        leftPx: Int,
        topPx: Int,
        rightPx: Int,
        bottomPx: Int
    ) {
        if (rightPx <= leftPx || bottomPx <= topPx) return
        lastTapRef.set(LastTapRecord(packageName, label, leftPx, topPx, rightPx, bottomPx))
    }

    fun getLastTap(): LastTapRecord? = lastTapRef.get()

    fun clearLastTap() {
        lastTapRef.set(null)
    }

    private val RELATIVE_BELOW_RX = Regex(
        """(?:নিচেরটা|নিচের\s*(?:টা|অপশন|বাটন|একটা)?|nicher\s*(?:ta|option|button)?|नीचे\s*वाला|niche\s*wala|the\s+one\s+below|one\s+below|below\s+one|lower\s+one|below\s+it|under\s+it|নিচে\s*টা)""",
        RegexOption.IGNORE_CASE
    )
    private val RELATIVE_ABOVE_RX = Regex(
        """(?:ওপরেরটা|উপরেরটা|ওপরের\s*(?:টা|অপশন|বাটন)?|উপরের\s*(?:টা|অপশন|বাটন)?|oporer\s*ta|uporer\s*ta|ऊपर\s*वाला|upar\s*wala|the\s+one\s+above|one\s+above|above\s+one|upper\s+one|above\s+it)""",
        RegexOption.IGNORE_CASE
    )
    private val RELATIVE_NEXT_RX = Regex(
        """(?:পরেরটা|পরবর্তীটা|porer\s*ta|अगला\s*वाला|अगला|agla\s*wala|next\s+one|the\s+next\s+one)""",
        RegexOption.IGNORE_CASE
    )
    private val RELATIVE_PREV_RX = Regex(
        """(?:আগেরটা|পূর্বেরটা|ager\s*ta|पिछला\s*वाला|पिछला|pichla\s*wala|previous\s+one|the\s+previous\s+one|prev\s+one)""",
        RegexOption.IGNORE_CASE
    )
    private val RELATIVE_RIGHT_RX = Regex(
        """(?:ডানদিকেরটা|ডানেরটা|ডান\s*দিকেরটা|dan\s*diker\s*ta|daner\s*ta|दाएं\s*वाला|right\s+one|the\s+one\s+on\s+the\s+right|to\s+the\s+right)""",
        RegexOption.IGNORE_CASE
    )
    private val RELATIVE_LEFT_RX = Regex(
        """(?:বামদিকেরটা|বামেরটা|বাম\s*দিকেরটা|bam\s*diker\s*ta|bamer\s*ta|बाएं\s*वाला|left\s+one|the\s+one\s+on\s+the\s+left|to\s+the\s+left)""",
        RegexOption.IGNORE_CASE
    )
    private val CORRECTION_PREFIX_RX = Regex(
        """^(?:না\s+ওটা\s+না|ওটা\s+না|এটা\s+না|না\s+এটা\s+না|না|ভুল\s+হয়েছে|ভুল\s+হয়েছে|no\s+not\s+that|not\s+that\s+one|not\s+that|not\s+this|wrong\s+one|wrong|nahi\s+wo\s+nahi|wo\s+nahi|ye\s+nahi|नहीं\s+वो\s+नहीं|वो\s+नहीं|na\s+ota\s+na|ota\s+na)[\s,।!.-]*""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Detects mid-task relative corrections such as:
     * `"না ওটা না, নিচেরটা"`, `"ওপরেরটা"`, `"no not that, the one below"`, `"next one"`.
     */
    fun parseRelativeCorrection(raw: String): RelativeDirection? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > 96) return null
        val hasCorrectionPrefix = CORRECTION_PREFIX_RX.containsMatchIn(trimmed)
        val stripped = trimmed.replace(CORRECTION_PREFIX_RX, "").trim()
        if (stripped.isEmpty()) return null

        val match = when {
            RELATIVE_BELOW_RX.containsMatchIn(stripped) -> RelativeDirection.BELOW
            RELATIVE_ABOVE_RX.containsMatchIn(stripped) -> RelativeDirection.ABOVE
            RELATIVE_RIGHT_RX.containsMatchIn(stripped) -> RelativeDirection.RIGHT
            RELATIVE_LEFT_RX.containsMatchIn(stripped) -> RelativeDirection.LEFT
            RELATIVE_NEXT_RX.containsMatchIn(stripped) -> RelativeDirection.NEXT
            RELATIVE_PREV_RX.containsMatchIn(stripped) -> RelativeDirection.PREVIOUS
            else -> null
        } ?: return null

        // Require either a correction prefix or a short, direct correction phrase to avoid false positives in prose.
        return if (hasCorrectionPrefix || stripped.length <= 28) match else null
    }

    /**
     * Selects the nearest clickable/visible node relative to `lastTap` along `direction`.
     */
    fun findRelativeTarget(
        tree: UiTreeSnapshot,
        lastTap: LastTapRecord,
        direction: RelativeDirection
    ): UiNodeSnapshot? {
        if (tree.nodes.isEmpty()) return null
        val refX = lastTap.centerX
        val refY = lastTap.centerY
        val refW = (lastTap.rightPx - lastTap.leftPx).coerceAtLeast(1)
        val refH = (lastTap.bottomPx - lastTap.topPx).coerceAtLeast(1)

        val candidates = tree.nodes.filter { n ->
            if (n.password || n.scrollable) return@filter false
            if (!n.clickable && n.label.isBlank() && n.hint.isBlank()) return@filter false
            val w = n.rightPx - n.leftPx
            val h = n.bottomPx - n.topPx
            if (w <= 4 || h <= 4) return@filter false
            // Exclude the exact same element we just tapped
            val sameCenter = abs(n.centerX - refX) <= (refW * 0.25f).coerceAtLeast(12f) &&
                abs(n.centerY - refY) <= (refH * 0.25f).coerceAtLeast(12f)
            if (sameCenter) return@filter false

            when (direction) {
                RelativeDirection.BELOW, RelativeDirection.NEXT ->
                    n.centerY > refY + (refH * 0.20f).coerceAtLeast(8f)
                RelativeDirection.ABOVE, RelativeDirection.PREVIOUS ->
                    n.centerY < refY - (refH * 0.20f).coerceAtLeast(8f)
                RelativeDirection.RIGHT ->
                    n.centerX > refX + (refW * 0.20f).coerceAtLeast(8f)
                RelativeDirection.LEFT ->
                    n.centerX < refX - (refW * 0.20f).coerceAtLeast(8f)
            }
        }

        if (candidates.isEmpty()) return null

        return candidates.minByOrNull { n ->
            val dx = abs(n.centerX - refX)
            val dy = abs(n.centerY - refY)
            val primaryAndPenalty = when (direction) {
                RelativeDirection.BELOW, RelativeDirection.ABOVE,
                RelativeDirection.NEXT, RelativeDirection.PREVIOUS -> dy + dx * 1.8f
                RelativeDirection.LEFT, RelativeDirection.RIGHT -> dx + dy * 1.8f
            }
            val clickableBonus = if (n.clickable) -20f else 0f
            primaryAndPenalty + clickableBonus + hypot(dx, dy) * 0.05f
        }
    }

    // --- Smart text editing (append, new-line append, targeted word/line replace, rewrite tone) ---

    private val APPEND_NEWLINE_RX = Regex(
        """(?:আগের\s+লেখা(?:টা|গুলো)?\s+না\s+মুছে[,\s]*)?(?:একদম\s+শেষে\s+|নিচে\s+)?নতুন\s+লাইনে\s+(?:এই\s+কথাটা\s+)?(?:যোগ\s+করো|যোগ\s+কর|লেখো|লিখো|বসাও)[:,\s-]*(.+)$|^(?:please\s+)?(?:without\s+(?:deleting|erasing|clearing)\s+(?:the\s+)?(?:previous|existing)\s+text[,\s]*)?(?:add|append|write|type)\s+(?:on\s+a\s+)?new\s+line[:,\s-]+(.+)$""",
        RegexOption.IGNORE_CASE
    )

    private val APPEND_INLINE_RX = Regex(
        """^(?:আগের\s+লেখা(?:টা)?\s+(?:না\s+মুছে|রেখে)[,\s]*)?(?:একদম\s+)?শেষে\s+(?:যোগ\s+করো|যোগ\s+কর|লেখো|লিখো)[:,\s-]*(.+)$|^(?:please\s+)?(?:append|add\s+at\s+the\s+end|add\s+to\s+the\s+end)[:,\s-]+(.+)$""",
        RegexOption.IGNORE_CASE
    )

    private val REPLACE_QUOTED_BENGALI_RX = Regex(
        """^(?:(প্রথম|দ্বিতীয়|দ্বিতীয়|তৃতীয়|তৃতীয়|চতুর্থ|পঞ্চম|\d+\s*(?:নং|নম্বর)?)\s+লাইনের\s+)?['"“‘]([^'"”’]+)['"”’]\s*(?:শব্দটা|লেখাটা|অংশটা)?\s*(?:কেটে|বদলে|রিপ্লেস\s+করে|সরিয়ে|সরিয়ে)\s*['"“‘]([^'"”’]+)['"”’]\s*(?:করে\s+দাও|লেখো|লিখো|বসাও|দাও)?[.?!।]*$"""
    )

    private val REPLACE_ENGLISH_RX = Regex(
        """^(?:in\s+line\s+(\d+)[,\s]+|on\s+(?:the\s+)?(first|second|third|fourth|fifth)\s+line[,\s]+)?(?:replace|change)\s+['"“‘]?([^'"”’]+?)['"”’]?\s+(?:with|to)\s+['"“‘]?([^'"”’]+?)['"”’]?[.?!।]*$""",
        RegexOption.IGNORE_CASE
    )

    private val REWRITE_TONE_RX = Regex(
        """(?:পুরো\s+লেখাটা\s+(?:আরেকটু\s+)?(.+?)\s*(?:করে\s+দাও|করো|বানিয়ে\s+দাও|বানিয়ে\s+দাও)|make\s+(?:it|the\s+text|this)\s+(?:more\s+)?(formal|casual|polite|professional|shorter|longer|friendly|concise)|rewrite\s+(?:it|this|the\s+text)\s+(.+))""",
        RegexOption.IGNORE_CASE
    )

    private fun parseOrdinalLineNumber(token: String?): Int? {
        val t = token?.trim()?.lowercase(Locale.US).orEmpty()
        if (t.isEmpty()) return null
        return when {
            t.startsWith("প্রথম") || t == "first" || t == "1" -> 1
            t.startsWith("দ্বিত") || t == "second" || t == "2" -> 2
            t.startsWith("তৃত") || t == "third" || t == "3" -> 3
            t.startsWith("চতুর্থ") || t == "fourth" || t == "4" -> 4
            t.startsWith("পঞ্চম") || t == "fifth" || t == "5" -> 5
            else -> t.filter { it.isDigit() }.toIntOrNull()
        }
    }

    fun parseTextEditIntent(raw: String): TextEditIntent? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        REPLACE_QUOTED_BENGALI_RX.matchEntire(trimmed)?.let { m ->
            val lineNum = parseOrdinalLineNumber(m.groupValues[1])
            val target = m.groupValues[2].trim()
            val replacement = m.groupValues[3].trim()
            if (target.isNotEmpty()) {
                return TextEditIntent.ReplaceSpan(target, replacement, lineNum)
            }
        }

        REPLACE_ENGLISH_RX.matchEntire(trimmed)?.let { m ->
            val lineNum = parseOrdinalLineNumber(m.groupValues[1].ifBlank { m.groupValues[2] })
            val target = m.groupValues[3].trim()
            val replacement = m.groupValues[4].trim()
            if (target.isNotEmpty() && replacement.isNotEmpty()) {
                return TextEditIntent.ReplaceSpan(target, replacement, lineNum)
            }
        }

        APPEND_NEWLINE_RX.find(trimmed)?.let { m ->
            val text = m.groupValues[1].ifBlank { m.groupValues[2] }.trim().trim('"', '\'', '“', '”', '‘', '’')
            if (text.isNotEmpty()) return TextEditIntent.Append(text, newLine = true)
        }

        APPEND_INLINE_RX.find(trimmed)?.let { m ->
            val text = m.groupValues[1].ifBlank { m.groupValues[2] }.trim().trim('"', '\'', '“', '”', '‘', '’')
            if (text.isNotEmpty()) return TextEditIntent.Append(text, newLine = false)
        }

        REWRITE_TONE_RX.find(trimmed)?.let { m ->
            val style = m.groupValues[1].ifBlank { m.groupValues[2] }.ifBlank { m.groupValues[3] }.trim()
            if (style.isNotEmpty()) return TextEditIntent.RewriteTone(style)
        }

        return null
    }

    /**
     * Pure helper that computes updated field text without ever wiping unrelated existing lines.
     */
    fun applyTextEdit(existing: String, intent: TextEditIntent): String {
        return when (intent) {
            is TextEditIntent.Append -> {
                if (existing.isEmpty()) return intent.text
                if (intent.newLine) {
                    if (existing.endsWith("\n")) existing + intent.text else "$existing\n${intent.text}"
                } else {
                    if (existing.endsWith(" ") || existing.endsWith("\n")) existing + intent.text
                    else "$existing ${intent.text}"
                }
            }
            is TextEditIntent.ReplaceSpan -> {
                if (existing.isEmpty() || intent.target.isEmpty()) return existing
                val lineNum = intent.lineNumber
                if (lineNum != null && lineNum >= 1) {
                    val lines = existing.split('\n').toMutableList()
                    val idx = lineNum - 1
                    if (idx in lines.indices) {
                        val updated = lines[idx].replaceFirst(intent.target, intent.replacement, ignoreCase = true)
                        if (updated != lines[idx]) {
                            lines[idx] = updated
                            return lines.joinToString("\n")
                        }
                    }
                    // Fallback: return unchanged if exact target not found on requested line
                    existing
                } else {
                    existing.replaceFirst(intent.target, intent.replacement, ignoreCase = true)
                }
            }
            is TextEditIntent.RewriteTone -> existing
        }
    }

    // --- Live visual annotations & coaching mode ---

    private val COACHING_RX = Regex(
        """(?:কীভাবে\s+করব|কিভাবে\s+করব|কীভাবে\s+.*|কিভাবে\s+.*|কোথায়\s+ক্লিক\s+করব|কোথায়\s+ক্লিক\s+করব|কোনটায়\s+চাপ\s+দেব|কোনটায়\s+চাপ\s+দেব|দেখিয়ে\s+দাও|দেখিয়ে\s+দাও|শিখিয়ে\s+দাও|শিখিয়ে\s+দাও|how\s+do\s+i\b|how\s+to\b|where\s+should\s+i\s+(?:click|tap)|where\s+do\s+i\s+(?:click|tap)|guide\s+me|show\s+me\s+where|point\s+to\s+(?:the|where)|coach\s+me)""",
        RegexOption.IGNORE_CASE
    )

    fun isCoachingQuestion(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.length < 5) return false
        return COACHING_RX.containsMatchIn(trimmed)
    }

    fun startOrAdvanceCoaching(
        packageName: String,
        label: String,
        instruction: String,
        normX: Float,
        normY: Float
    ): CoachingStep {
        val prev = activeCoachingRef.get()
        val nextIndex = if (prev != null && prev.packageName == packageName) prev.stepIndex + 1 else 1
        val step = CoachingStep(packageName, label, instruction, normX, normY, nextIndex)
        activeCoachingRef.set(step)
        return step
    }

    fun getActiveCoachingStep(): CoachingStep? = activeCoachingRef.get()

    fun clearCoaching() {
        activeCoachingRef.set(null)
    }

    // --- Bengali stop/pause ---

    private val BENGALI_STOP_RX = Regex(
        """^(?:না\s+)?(?:থামো|থামুন|থাম|দাঁড়াও|দাঁড়াও|বন্ধ\s+করো|বন্ধ\s+কর|বাদ\s+দাও|অপেক্ষা\s+করো|একটু\s+থামো|রোকো|রুখো|রুকো)[.?!।]*$"""
    )

    fun isBengaliStopOrPause(raw: String): Boolean {
        val t = raw.trim()
        return t.isNotEmpty() && t.length <= 36 && BENGALI_STOP_RX.matches(t)
    }

    // --- Real-time mid-action barge-in & redirection ---

    enum class NavTarget { BACK, HOME }

    sealed class MidActionRedirect {
        abstract val redirectKey: String

        data class RelativeTap(val direction: RelativeDirection) : MidActionRedirect() {
            override val redirectKey: String get() = "rel_${direction.name}"
        }
        data class OpenApp(val launch: SpeculativeLaunch) : MidActionRedirect() {
            override val redirectKey: String get() = "app_${launch.canonicalAppQuery.lowercase(Locale.US)}"
        }
        data class TapNamedTarget(val targetLabel: String) : MidActionRedirect() {
            override val redirectKey: String get() = "tap_${targetLabel.lowercase(Locale.US)}"
        }
        data class ScrollDirection(val down: Boolean) : MidActionRedirect() {
            override val redirectKey: String get() = if (down) "scroll_down" else "scroll_up"
        }
        data class Navigate(val target: NavTarget) : MidActionRedirect() {
            override val redirectKey: String get() = "nav_${target.name}"
        }
        data object StopOnly : MidActionRedirect() {
            override val redirectKey: String get() = "stop_only"
        }
    }

    private val REDIRECT_PREFIX_RX = Regex(
        """^(?:(?:না|আরে\s+না|ওটা\s+না|ওইটা\s+না|এইটা\s+না|এটা\s+না|থামো|থাম|দাঁড়াও|দাঁড়াও|বস|বাদ\s+দাও|অন্যটা|বরং|no|nope|not\s+that|wrong\s+one|wrong|wait|hold\s+on|stop|cancel\s+that|never\s+mind|actually|instead|nahi|nah|रुको|नहीं|वो\s+नहीं|ये\s+नहीं)[,.:;\s-]*)+""",
        RegexOption.IGNORE_CASE
    )
    private val REDIRECT_SUFFIX_RX = Regex(
        """(?:[,\s]+(?:instead|now|please|দাও|করো|কর|হবে|না))[.?!।]*$""",
        RegexOption.IGNORE_CASE
    )
    private val REDIRECT_BACK_RX = Regex(
        """^(?:go\s+back|back|back\s+out|ফিরে\s+যাও|ব্যাকে\s+যাও|পিছনে\s+যাও|আগের\s+পেজে\s+যাও|पीछे\s+जाओ|वापस\s+जाओ|back\s+koro|back\s+jao)[.?!।]*$""",
        RegexOption.IGNORE_CASE
    )
    private val REDIRECT_HOME_RX = Regex(
        """^(?:go\s+home|go\s+to\s+home|home\s+screen|হোমে\s+যাও|হোম\s+স্ক্রিনে\s+যাও|होम\s+पर\s+जाओ|home\s+jao)[.?!।]*$""",
        RegexOption.IGNORE_CASE
    )
    private val REDIRECT_SCROLL_DOWN_RX = Regex(
        """^(?:scroll\s+down|swipe\s+down|go\s+down|নিচে\s+(?:স্ক্রল\s+করো|নামো|যাও)|niche\s+(?:scroll\s+koro|jao)|नीचे\s+(?:स्क्रॉल\s+करो|जाओ))[.?!।]*$""",
        RegexOption.IGNORE_CASE
    )
    private val REDIRECT_SCROLL_UP_RX = Regex(
        """^(?:scroll\s+up|swipe\s+up|go\s+up|উপরে\s+(?:স্ক্রল\s+করো|ওঠো|উঠো|যাও)|ওপরে\s+(?:স্ক্রল\s+করো|ওঠো|উঠো|যাও)|upore\s+(?:scroll\s+koro|jao)|upar\s+(?:scroll\s+karo|jao)|ऊपर\s+(?:स्क्रॉल\s+करो|जाओ))[.?!।]*$""",
        RegexOption.IGNORE_CASE
    )
    private val REDIRECT_NAMED_TAP_ENGLISH_RX = Regex(
        """^(?:please\s+)?(?:click|tap|press|hit|select|choose)\s+(?:on\s+)?(?:the\s+)?([^\r\n,?!]{1,36}?)(?:\s+(?:button|btn|tab|icon|option|instead|now))?[.?!।]*$""",
        RegexOption.IGNORE_CASE
    )
    private val REDIRECT_NAMED_TAP_BENGALI_RX = Regex(
        """^([^\r\n,?!]{1,32}?)\s*(?:-এ|-তে|এ|তে|টা|টি)?\s*(?:চাপ\s+দাও|চাপো|ক্লিক\s+করো|ক্লিক\s+কর|ট্যাপ\s+করো|ট্যাপ\s+কর|খোলো|দাও)[.?!।]*$"""
    )
    private val REDIRECT_STOP_WORDS = setOf(
        "stop", "stop it", "cancel", "cancel it", "abort", "wait", "hold on", "never mind", "nevermind", "quiet", "hush"
    )

    fun parseMidActionRedirect(
        raw: String,
        installedApps: List<InstalledAppCandidate> = emptyList()
    ): MidActionRedirect? {
        val trimmed = raw.trim()
        if (trimmed.length < 2) return null

        // 1) Relative spatial adjustment ("না ওটা না, নিচেরটা", "the one below") takes priority.
        parseRelativeCorrection(trimmed)?.let { dir ->
            return MidActionRedirect.RelativeTap(dir)
        }

        val lowOriginal = trimmed.lowercase(Locale.US)
        if (QUESTION_ONLY_MARKERS.any { lowOriginal.startsWith(it) } || isCoachingQuestion(trimmed)) {
            return null
        }

        // Reject negative target commands ("ক্রোম খুলো না", "don't open chrome", "পাঠিও না")
        val hardNegationInTarget = listOf(
            "don't", "dont", "do not", "never", "খুলো না", "খুলবে না", "যাবে না",
            "পাঠিও না", "পাঠাবে না", "mat kholo", "mat jao", "मत खोलो", "मत जाओ"
        )
        if (hardNegationInTarget.any { lowOriginal.contains(it) }) return null

        // Strip interruption prefixes ("না ওটা না, ...", "no not that, ...", "wait, ...")
        val stripped = trimmed.replaceFirst(REDIRECT_PREFIX_RX, "").trim()
        val hasPrefix = stripped.length != trimmed.length &&
            REDIRECT_PREFIX_RX.containsMatchIn(trimmed)
        val normalizedBody = stripped.replaceFirst(Regex("""^(?:to\s+)""", RegexOption.IGNORE_CASE), "")
            .replace(REDIRECT_SUFFIX_RX, "")
            .trim()
            .trim('"', '\'', '“', '”', ',')

        // 2) Explicit stop/wait phrases
        if (isBengaliStopOrPause(trimmed) || lowOriginal.replace(Regex("[.?!।]+$"), "").trim() in REDIRECT_STOP_WORDS) {
            return MidActionRedirect.StopOnly
        }
        if (normalizedBody.isEmpty()) return null

        // 3) Back / Home / Scroll mid-action redirection
        if (REDIRECT_BACK_RX.matches(normalizedBody) || REDIRECT_BACK_RX.matches(stripped)) {
            return MidActionRedirect.Navigate(NavTarget.BACK)
        }
        if (REDIRECT_HOME_RX.matches(normalizedBody) || REDIRECT_HOME_RX.matches(stripped)) {
            return MidActionRedirect.Navigate(NavTarget.HOME)
        }
        if (REDIRECT_SCROLL_DOWN_RX.matches(normalizedBody) || REDIRECT_SCROLL_DOWN_RX.matches(stripped)) {
            return MidActionRedirect.ScrollDirection(down = true)
        }
        if (REDIRECT_SCROLL_UP_RX.matches(normalizedBody) || REDIRECT_SCROLL_UP_RX.matches(stripped)) {
            return MidActionRedirect.ScrollDirection(down = false)
        }

        // 4) Switch to another app mid-action ("না ওটা না, ইউটিউব খোলো" / "no open Chrome instead")
        parseEarlyAppLaunch(stripped, installedApps)?.let { spec ->
            return MidActionRedirect.OpenApp(spec)
        }
        if (hasPrefix) {
            // Concise prefix + bare app name, e.g. "না ওটা না, Chrome" / "wait, YouTube instead"
            resolveAliasToEnglishApp(normalizedBody)?.let { canonical ->
                return MidActionRedirect.OpenApp(SpeculativeLaunch(normalizedBody, canonical))
            }
            if (installedApps.isNotEmpty()) {
                StreamingSpeechActionPipeline.matchDynamicInstalledApp(normalizedBody, installedApps)?.let { (label, _) ->
                    return MidActionRedirect.OpenApp(SpeculativeLaunch(normalizedBody, label))
                }
            }
        }

        // 5) Tap a named control/button mid-action ("tap Search instead", "সার্চে চাপ দাও", "না ওটা না, Inbox টা")
        REDIRECT_NAMED_TAP_ENGLISH_RX.matchEntire(stripped)?.let { m ->
            val target = m.groupValues[1].trim()
            if (target.isNotEmpty() && target.length <= 36 && resolveAliasToEnglishApp(target) == null) {
                return MidActionRedirect.TapNamedTarget(target)
            }
        }
        REDIRECT_NAMED_TAP_BENGALI_RX.matchEntire(stripped)?.let { m ->
            val target = m.groupValues[1].trim()
            if (target.isNotEmpty() && target.length <= 32 && resolveAliasToEnglishApp(target) == null) {
                return MidActionRedirect.TapNamedTarget(target)
            }
        }
        if (hasPrefix && normalizedBody.length in 2..28 && normalizedBody.split(Regex("""\s+""")).size <= 3) {
            // Wait: allow bare "Search টা" / "Inbox" only after an explicit "না ওটা না" / "not that" correction prefix
            val strongCorrection = Regex(
                """^(?:না\s+ওটা\s+না|ওটা\s+না|এইটা\s+না|এটা\s+না|no\s+not\s+that|not\s+that|wrong\s+one|অন্যটা|instead)""",
                RegexOption.IGNORE_CASE
            ).containsMatchIn(trimmed)
            if (strongCorrection) {
                val cleanedLabel = normalizedBody.replace(Regex("""(?:টা|টি)$"""), "").trim()
                if (cleanedLabel.length >= 2) {
                    return MidActionRedirect.TapNamedTarget(cleanedLabel)
                }
            }
        }

        return null
    }
}
