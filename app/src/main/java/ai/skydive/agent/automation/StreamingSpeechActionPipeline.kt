package ai.skydive.agent.automation

import ai.skydive.agent.capabilities.CrossScriptMatcher
import java.util.Locale

data class InstalledAppCandidate(
    val label: String,
    val packageName: String
)

/**
 * Pure, unit-testable streaming speech parser for Skydive's word-by-word execution:
 *
 * Parses an incrementally growing live transcript into progressive action milestones
 * without waiting for the speaker to finish the sentence:
 *   1. Instant dynamic app launch (`openApp` / `matchedPackageName`) against ALL installed apps
 *   2. Recipient lock ONLY once the recipient delimiter (`কে`, `রে`, `ke`, `ko`, `saying`) finishes
 *   3. Incremental live dictation text (`dictationText`) + smart non-erasing append/edit
 *   4. Explicit send trigger (`sendTriggered`) when `পাঠিয়ে দাও` / `পাঠাও` / `সেন্ড করো` / `send` completes
 */
object StreamingSpeechActionPipeline {

    data class StreamingActionPlan(
        val openApp: RealTimeSkydiveEngine.SpeculativeLaunch? = null,
        val matchedPackageName: String? = null,
        val recipient: String? = null,
        val dictationText: String? = null,
        val inlineEdit: RealTimeSkydiveEngine.TextEditIntent? = null,
        val appendNewLine: Boolean = false,
        val sendTriggered: Boolean = false,
        val suppressGenericRouter: Boolean = false
    )

    private val NON_APP_STOP_STEMS = setOf(
        "আমার", "তোমার", "আপনার", "তাদের", "এখানে", "ওখানে", "সেখানে", "কোথায়", "কোথায়",
        "ঘরে", "বাড়িতে", "বাড়িতে", "বাইরে", "নিচে", "উপরে", "ওপরে", "শেষে", "শুরুতে",
        "প্রথম", "দ্বিতীয়", "দ্বিতীয়", "তৃতীয়", "তৃতীয়", "লাইনে", "লাইন", "আগের", "পরের",
        "একটা", "একটি", "কিছু", "অনেক", "সব", "মনে", "হাতে", "পায়ে", "পায়ে", "কাজে",
        "অন্য", "কথা", "বার্তা", "মেসেজ", "ম্যাসেজ", "ইংরেজি", "বাংলা", "হিন্দি", "ফোন",
        "আজ", "আজকে", "কাল", "কালকে", "এখন", "সকালে", "রাতে", "বিকালে", "দুপুরে",
        "my", "your", "here", "there", "home", "work", "line", "next", "back", "this", "that", "it"
    )

    private val BENGALI_LOCATIVE_SUFFIX_RX = Regex("""(?:-?(?:য়ে|য়ে|তে|য়|য়|র|কে|ে))$""")
    private val LATIN_LOCATIVE_SUFFIX_RX = Regex("""(?i)(?:\s+(?:e|te|pe|me|mein))$""")
    private val LEADING_POLITE_RX = Regex(
        """^(?:দয়া\s+করে\s+|দয়া\s+করে\s+|প্লিজ\s+|একটু\s+|please\s+)+""",
        RegexOption.IGNORE_CASE
    )

    private val HARD_NEGATIONS = listOf(
        "don't", "dont", "do not", "never", "stop", "cancel",
        "খুলো না", "খুলবেন না", "খুলবে না", "যাবে না", "যেও না",
        "পাঠিও না", "পাঠাবে না", "পাঠাবেন না", "দিও না", "করো না", "করবেন না",
        "লিখো না", "লিখবে না", "বন্ধ করো",
        "mat kholo", "mat jao", "mat bhejo", "nahi kholna", "na kholo",
        "मत खोलो", "मत जाओ", "मत भेजो", "नहीं खोलना"
    )

    private val EXPLICIT_APP_CLAUSE_BENGALI_RX = Regex(
        """^(?:দয়া\s+করে\s+|দয়া\s+করে\s+|প্লিজ\s+|please\s+)?(.+?)\s+(?:গিয়ে|গিয়ে|ঢুকে|ওপেন\s+করে|খুলে|খোলো|ওপেন\s+করো|যাও|giye|dhuke|open\s+kore|khule|kholo|open\s+koro|e\s+giye|e\s+dhuke|e\s+jao|pe\s+jao|mein\s+jao|me\s+jao|में\s+जाओ|खोलो|खोल\s+के)(?:\s+(.*)|$)""",
        RegexOption.IGNORE_CASE
    )
    private val EXPLICIT_APP_CLAUSE_ENGLISH_RX = Regex(
        """^(?:please\s+)?(?:open|launch|go\s+to|switch\s+to)\s+(.+?)(?:\s+(?:and|then|,)|[.!]|$)\s*(.*)$""",
        RegexOption.IGNORE_CASE
    )
    private val RECIPIENT_BENGALI_RX = Regex(
        """^(.{2,38}?)(?:\s+)?(?:কে|রে)(?:(?:\s+|[,:'"“‘।-]+)(.*)|$)$"""
    )
    private val RECIPIENT_BANGLISH_RX = Regex(
        """^(.{2,38}?)\s+(?:ke|ko)(?:(?:\s+|[,:'"“‘।-]+)(.*)|$)$""",
        RegexOption.IGNORE_CASE
    )
    private val RECIPIENT_ENGLISH_RX = Regex(
        """^(?:and\s+)?(?:(?:message|text|dm)\s+([a-zA-Z0-9\p{L}][a-zA-Z0-9\p{L}\s.'-]{1,34}?)\s+(?:saying|that|:|,|-)|(?:send(?:\s+(?:a\s+)?message)?\s+)?(?:to|for)\s+([a-zA-Z0-9\p{L}][a-zA-Z0-9\p{L}\s.'-]{1,34}?)\s+(?:saying|that|write|type|:|,|-))\s*(.*)$""",
        RegexOption.IGNORE_CASE
    )
    private val DIRECT_DICTATION_RX = Regex(
        """^(?:(?:আগের\s+লেখা(?:টা)?\s+না\s+মুছে[,\s]*)?(?:নতুন\s+লাইনে\s+)?(?:লিখো|লেখো|টাইপ\s+করো|টাইপ\s+কর|যোগ\s+করো)|(?:type|write|dictate))[:,\s-]+(.+)$""",
        RegexOption.IGNORE_CASE
    )

    private val COMPLETE_SEND_TRAILING_RX = Regex(
        """(?i)(?:^|\s|['"”’])(?:(?:একটা\s+)?(?:মেসেজ|ম্যাসেজ|বার্তা)(?:টা|টি)?\s*)?(?:(?:পাঠিয়ে|পাঠিয়ে)\s+দাও|পাঠাও|পাঠান|(?:সেন্ড|send)\s*(?:করে\s+দাও|করো|কর|karo|kar\s+do|it|now)?|pathao|bhejo|bhej\s+do)[.?!।\s]*$"""
    )
    private val COMPLETE_WRITE_SEND_PHRASE_RX = Regex(
        """(?i)(?:^|\s|['"”’])(?:বলে|লিখে|লেখা|লেখে|likhe|likh\s+ke|bole|saying)(?:\s+(?:একটা\s+)?(?:মেসেজ|ম্যাসেজ|বার্তা)(?:টা|টি)?)?\s+(?:(?:পাঠিয়ে|পাঠিয়ে)\s+দাও|পাঠাও|পাঠান|(?:সেন্ড|send)\s*(?:করে\s+দাও|করো|কর|karo|kar\s+do|it|now)?|দাও|pathao|bhejo)[.?!।\s]*$"""
    )
    // Partial boilerplate tokens at tail of incomplete dictation while speaking
    private val PARTIAL_TRAILING_BOILERPLATE_RX = Regex(
        """(?i)(?:\s+|['"”’])(?:(?:লিখে|লেখো|লিখো|বলে|likhe|bole)(?:\s+(?:একটা\s+)?(?:মেসেজ|ম্যাসেজ|বার্তা)(?:টা|টি)?)?(?:\s+(?:পাঠিয়ে|পাঠিয়ে|পাঠা|সেন্ড|send)(?:\s+(?:দা|কর|করে|koro))?)?|(?:একটা\s+)?(?:মেসেজ|ম্যাসেজ|বার্তা)(?:টা|টি)?(?:\s+(?:পাঠিয়ে|পাঠিয়ে|সেন্ড|send)(?:\s+(?:দা|কর))?)?|(?:পাঠিয়ে|পাঠিয়ে)(?:\s+দা)?)$"""
    )
    private val LEADING_DICTATION_CUE_RX = Regex(
        """^(?:(?:একটা\s+)?(?:মেসেজ|ম্যাসেজ|বার্তা)(?:টা|টি)?\s+(?:দাও|লিখো|লেখো|পাঠাও|পাঠিয়ে\s+দাও)\s*(?:[:,-]|যে|বলে)?\s*|(?:যে|বলে|saying|that|নতুন\s+লাইনে(?:\s+লিখো|\s+লেখো)?)\s+)+""",
        RegexOption.IGNORE_CASE
    )
    private val QUOTE_TRIM_CHARS = charArrayOf('"', '\'', '“', '”', '‘', '’', ',', '.', '।', ':', '-')

    private fun stripLocativeSuffix(raw: String): List<String> {
        val cleaned = raw.trim()
            .replace(Regex("""[,.?!।:;]+$"""), "")
            .trim()
        if (cleaned.isEmpty()) return emptyList()
        val variants = linkedSetOf(cleaned)
        val noSpacedBengali = cleaned.replace(Regex("""\s+(?:য়ে|য়ে|তে|য়|য়|এ)$"""), "").trim()
        if (noSpacedBengali.length >= 2) variants.add(noSpacedBengali)
        val noBengali = cleaned.replace(BENGALI_LOCATIVE_SUFFIX_RX, "").trim()
        if (noBengali.length >= 2) variants.add(noBengali)
        val noLatin = cleaned.replace(LATIN_LOCATIVE_SUFFIX_RX, "").trim()
        if (noLatin.length >= 2) variants.add(noLatin)
        // Also support "-te" / "তে" / "ে" attached to English/Banglish tokens like "bKash-e" / "messenger-e"
        if (cleaned.endsWith("-e", true) || cleaned.endsWith("ে")) {
            val base = cleaned.removeSuffix("-e").removeSuffix("-E").removeSuffix("ে").trim()
            if (base.length >= 2) variants.add(base)
        }
        return variants.toList()
    }

    /**
     * Transliterates Bengali and Devanagari strings into a compact phonetic Latin representation
     * so non-ASCII spoken names ("সোরাব মোল্লা") or app names ("বিকাশ") can also search/match
     * Latin-only UI fields and contact lists cleanly.
     */
    fun transliterateIndicToLatin(input: String): String {
        if (input.isBlank()) return ""
        val words = input.trim().split(Regex("""\s+""")).filter { it.isNotEmpty() }
        return words.joinToString(" ") { transliterateSingleWord(it) }.trim()
    }

    private fun transliterateSingleWord(word: String): String {
        val sb = StringBuilder(word.length * 2)
        val n = word.length
        var i = 0
        while (i < n) {
            val c = word[i]
            val next = if (i + 1 < n) word[i + 1] else '\u0000'
            val prev = if (i > 0) word[i - 1] else '\u0000'
            when {
                c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' -> sb.append(c.lowercaseChar())
                // Bengali independent vowels
                c == '\u0985' -> sb.append("o")
                c == '\u0986' -> sb.append("a")
                c == '\u0987' || c == '\u0988' -> sb.append("i")
                c == '\u0989' || c == '\u098A' -> sb.append("u")
                c == '\u098B' -> sb.append("ri")
                c == '\u098F' || c == '\u0990' -> sb.append("e")
                c == '\u0993' || c == '\u0994' -> sb.append("o")
                // Bengali vowel signs
                c == '\u09BE' -> sb.append("a")
                c == '\u09BF' || c == '\u09C0' -> sb.append("i")
                c == '\u09C1' || c == '\u09C2' -> sb.append("u")
                c == '\u09C3' -> sb.append("ri")
                c == '\u09C7' || c == '\u09C8' -> sb.append("e")
                c == '\u09CB' || c == '\u09CC' -> sb.append("o")
                c == '\u0981' || c == '\u0982' -> sb.append("n")
                c == '\u09CD' || c == '\u09BC' -> Unit
                // Bengali consonants
                isBengaliConsonant(c) -> {
                    val cons = when (c) {
                        '\u0995' -> "k"
                        '\u0996' -> "kh"
                        '\u0997' -> "g"
                        '\u0998' -> "gh"
                        '\u0999', '\u099E', '\u09A3', '\u09A8' -> "n"
                        '\u099A' -> "ch"
                        '\u099B' -> "chh"
                        '\u099C', '\u099D' -> "j"
                        '\u099F', '\u09A4', '\u09CE' -> "t"
                        '\u09A0', '\u09A5' -> "th"
                        '\u09A1', '\u09A6', '\u09DC' -> "d"
                        '\u09A2', '\u09A7', '\u09DD' -> "dh"
                        '\u09AA' -> "p"
                        '\u09AB' -> "f"
                        '\u09AC' -> "b"
                        '\u09AD' -> "bh"
                        '\u09AE' -> "m"
                        '\u09AF' -> if (prev == '\u09CD') "y" else "j"
                        '\u09B0' -> "r"
                        '\u09B2' -> "l"
                        '\u09B6', '\u09B7' -> "sh"
                        '\u09B8' -> "s"
                        '\u09B9' -> "h"
                        '\u09DF' -> "y"
                        else -> ""
                    }
                    sb.append(cons)
                    // Insert inherent 'a'/'o' if consonant isn't word-final and next char isn't halant or vowel sign
                    val isWordEnd = (i == n - 1)
                    val nextBlocksInherent = next == '\u09CD' || next in '\u09BE'..'\u09CC' || c == '\u09CE' || next == '\u09BC'
                    if (!isWordEnd && !nextBlocksInherent && cons.isNotEmpty()) {
                        sb.append('a')
                    }
                }
                // Devanagari independent vowels
                c == '\u0905' || c == '\u0906' -> sb.append("a")
                c == '\u0907' || c == '\u0908' -> sb.append("i")
                c == '\u0909' || c == '\u090A' -> sb.append("u")
                c == '\u090F' || c == '\u0910' -> sb.append("e")
                c == '\u0913' || c == '\u0914' -> sb.append("o")
                c == '\u093E' -> sb.append("a")
                c == '\u093F' || c == '\u0940' -> sb.append("i")
                c == '\u0941' || c == '\u0942' -> sb.append("u")
                c == '\u0947' || c == '\u0948' -> sb.append("e")
                c == '\u094B' || c == '\u094C' -> sb.append("o")
                c == '\u0901' || c == '\u0902' -> sb.append("n")
                c == '\u094D' || c == '\u093C' -> Unit
                isDevanagariConsonant(c) -> {
                    val cons = when (c) {
                        '\u0915', '\u0958' -> "k"
                        '\u0916', '\u0959' -> "kh"
                        '\u0917', '\u095A' -> "g"
                        '\u0918' -> "gh"
                        '\u0919', '\u091E', '\u0923', '\u0928', '\u0929' -> "n"
                        '\u091A' -> "ch"
                        '\u091B' -> "chh"
                        '\u091C', '\u091D', '\u095B' -> "j"
                        '\u091F', '\u0924' -> "t"
                        '\u0920', '\u0925' -> "th"
                        '\u0921', '\u0926', '\u095C' -> "d"
                        '\u0922', '\u0927', '\u095D' -> "dh"
                        '\u092A' -> "p"
                        '\u092B', '\u095E' -> "f"
                        '\u092C' -> "b"
                        '\u092D' -> "bh"
                        '\u092E' -> "m"
                        '\u092F', '\u095F' -> "y"
                        '\u0930', '\u0931' -> "r"
                        '\u0932', '\u0933', '\u0934' -> "l"
                        '\u0935' -> "v"
                        '\u0936', '\u0937' -> "sh"
                        '\u0938' -> "s"
                        '\u0939' -> "h"
                        else -> ""
                    }
                    sb.append(cons)
                    val isWordEnd = (i == n - 1)
                    val nextBlocksInherent = next == '\u094D' || next in '\u093E'..'\u094C' || next == '\u093C'
                    if (!isWordEnd && !nextBlocksInherent && cons.isNotEmpty()) {
                        sb.append('a')
                    }
                }
                c in '\u09E6'..'\u09EF' -> sb.append(('0'.code + (c.code - 0x09E6)).toChar())
                c in '\u0966'..'\u096F' -> sb.append(('0'.code + (c.code - 0x0966)).toChar())
            }
            i++
        }
        return sb.toString()
    }

    private fun isBengaliConsonant(c: Char): Boolean =
        c in '\u0995'..'\u09B9' || c in '\u09DC'..'\u09DF' || c == '\u09CE'

    private fun isDevanagariConsonant(c: Char): Boolean =
        c in '\u0915'..'\u0939' || c in '\u0958'..'\u095F'

    private fun phoneticLooseEqual(skelA: String, skelB: String): Boolean {
        if (skelA.isEmpty() || skelB.isEmpty()) return false
        if (skelA == skelB) return true
        // Fold interchangeable Bengali/English consonant pairs ('v'/'b', 'sh'/'ch', leading 'ch'/'k' for Chrome/etc.)
        fun fold(s: String) = s
            .replace('v', 'b')
            .replace("chr", "kr")
            .replace("chl", "kl")
        return fold(skelA) == fold(skelB)
    }

    /**
     * Matches ANY spoken app phrase (English, Bengali, Devanagari, Banglish, with or without locative suffix)
     * against both built-in aliases and the live list of all installed apps on the user's device.
     *
     * Returns `Pair(appLabel, packageName)` (where `packageName` may be empty only when [installedApps] is empty
     * and the candidate resolved via built-in aliases).
     */
    fun matchDynamicInstalledApp(
        rawCandidate: String,
        installedApps: List<InstalledAppCandidate>
    ): Pair<String, String>? {
        val trimmed = rawCandidate.trim().replace(Regex("""[,.?!।:;]+$"""), "").trim()
        if (trimmed.length < 2) return null
        val lowTrimmed = trimmed.lowercase(Locale.US)
        if (lowTrimmed in NON_APP_STOP_STEMS) return null

        val variants = stripLocativeSuffix(trimmed)
        if (variants.any { it.lowercase(Locale.US) in NON_APP_STOP_STEMS } &&
            RealTimeSkydiveEngine.resolveAliasToEnglishApp(trimmed) == null) {
            return null
        }

        // 1) Alias check first (multi-language high precision)
        val aliasCanonical = variants.firstNotNullOfOrNull { RealTimeSkydiveEngine.resolveAliasToEnglishApp(it) }
        if (aliasCanonical != null) {
            if (installedApps.isEmpty()) return aliasCanonical to ""
            val lowerAlias = aliasCanonical.lowercase(Locale.US)
            installedApps.firstOrNull { it.label.trim().equals(aliasCanonical, ignoreCase = true) }
                ?.let { return it.label to it.packageName }
            installedApps
                .filter { it.label.lowercase(Locale.US).startsWith(lowerAlias) }
                .minByOrNull { it.label.length }
                ?.let { return it.label to it.packageName }
            installedApps
                .filter { it.label.lowercase(Locale.US).contains(lowerAlias) }
                .minByOrNull { it.label.length }
                ?.let { return it.label to it.packageName }
            return aliasCanonical to ""
        }

        if (installedApps.isEmpty()) return null

        // 2) Exact or phonetic skeleton match across ALL installed apps on the phone
        for (variant in variants) {
            val vLow = variant.lowercase(Locale.US)
            if (vLow in NON_APP_STOP_STEMS) continue
            installedApps.firstOrNull { it.label.trim().equals(variant, ignoreCase = true) }
                ?.let { return it.label to it.packageName }
        }

        var bestApp: InstalledAppCandidate? = null
        var bestScore = 0f

        for (variant in variants) {
            val vLow = variant.lowercase(Locale.US)
            val vTrans = transliterateIndicToLatin(variant)
            val vSkel = CrossScriptMatcher.toConsonantSkeleton(variant)
            val vTokens = variant.split(Regex("""\s+""")).filter { it.isNotEmpty() }

            for (app in installedApps) {
                val appLabelClean = app.label.trim()
                if (appLabelClean.isEmpty()) continue
                val appLow = appLabelClean.lowercase(Locale.US)
                val appSkel = CrossScriptMatcher.toConsonantSkeleton(appLabelClean)
                val appTokens = appLabelClean.split(Regex("""\s+""")).filter { it.isNotEmpty() }

                val score = when {
                    appLow == vLow -> 1.0f
                    vTrans.length >= 3 && appLow == vTrans -> 0.99f
                    vSkel.length >= 3 && appSkel.isNotEmpty() && vSkel == appSkel -> 0.97f
                    vSkel.length >= 3 && appSkel.isNotEmpty() && phoneticLooseEqual(vSkel, appSkel) -> 0.95f
                    vTokens.size == appTokens.size && vSkel.length >= 3 -> {
                        val allMatch = vTokens.indices.all { idx ->
                            val s1 = CrossScriptMatcher.toConsonantSkeleton(vTokens[idx])
                            val s2 = CrossScriptMatcher.toConsonantSkeleton(appTokens[idx])
                            s1.length >= 2 && phoneticLooseEqual(s1, s2)
                        }
                        if (allMatch) 0.94f else 0f
                    }
                    vLow.all { it in 'a'..'z' || it in '0'..'9' || it == ' ' } && vLow.length >= 4 && appLow.startsWith(vLow) -> 0.91f
                    vTrans.length >= 4 && appLow.startsWith(vTrans) -> 0.90f
                    else -> {
                        val cross = CrossScriptMatcher.scoreCrossScriptMatch(variant, appLabelClean)
                        if (cross >= 0.91f && vSkel.length >= 3) cross else 0f
                    }
                }
                if (score > bestScore || (score == bestScore && bestApp != null && appLabelClean.length < bestApp.label.length)) {
                    bestScore = score
                    bestApp = app
                }
            }
        }

        return bestApp?.let { it.label to it.packageName }
    }

    /**
     * Parses app-open intent from a growing partial transcript using BOTH aliases and [installedApps].
     * Also returns the remaining tail after the app clause so recipient/message parsing proceeds cleanly.
     */
    fun extractEarlyAppLaunch(
        partial: String,
        installedApps: List<InstalledAppCandidate> = emptyList()
    ): Triple<RealTimeSkydiveEngine.SpeculativeLaunch, String, String>? {
        val trimmed = partial.trim()
        if (trimmed.length < 3) return null
        val low = trimmed.lowercase(Locale.US)
        if (HARD_NEGATIONS.any { low.contains(it) }) return null
        if (RealTimeSkydiveEngine.isCoachingQuestion(trimmed)) return null
        if (low.startsWith("what is ") || low.startsWith("why is ") || low.startsWith("how does ") ||
            low.startsWith("explain ") || low.startsWith("tell me about ") ||
            low.startsWith("কীভাবে ") || low.startsWith("কিভাবে ") || low.startsWith("কেন ")
        ) return null
        if (RealTimeSkydiveEngine.parseRelativeCorrection(trimmed) != null) return null

        // 1) English explicit: "open <AnyInstalledApp> (and|then|to|,) <tail>"
        EXPLICIT_APP_CLAUSE_ENGLISH_RX.find(trimmed)?.let { m ->
            val rawCand = m.groupValues[1].trim()
            val tail = m.groupValues[2].trim()
            val words = rawCand.split(Regex("""\s+""")).filter { it.isNotEmpty() }
            for (takeN in minOf(3, words.size) downTo 1) {
                val sub = words.take(takeN).joinToString(" ")
                val matched = matchDynamicInstalledApp(sub, installedApps)
                if (matched != null) {
                    val leftOverWords = words.drop(takeN).joinToString(" ")
                    val combinedTail = listOf(leftOverWords, tail).filter { it.isNotBlank() }.joinToString(" ").trim()
                    return Triple(RealTimeSkydiveEngine.SpeculativeLaunch(sub, matched.first), matched.second, combinedTail)
                }
            }
        }

        // 2) Bengali/Banglish/Hindi explicit verb: "<AnyInstalledApp>(ে) গিয়ে/ওপেন করে/খোলো <tail>"
        EXPLICIT_APP_CLAUSE_BENGALI_RX.find(trimmed)?.let { m ->
            val rawCand = m.groupValues[1].trim()
            val tail = m.groupValues[2].trim()
            val matched = matchDynamicInstalledApp(rawCand, installedApps)
            if (matched != null) {
                return Triple(RealTimeSkydiveEngine.SpeculativeLaunch(rawCand, matched.first), matched.second, tail)
            }
            // Try 1-2 leading words if speaker didn't pause before another clause
            val words = rawCand.split(Regex("""\s+""")).filter { it.isNotEmpty() }
            for (takeN in minOf(3, words.size) downTo 1) {
                val sub = words.take(takeN).joinToString(" ")
                val subMatch = matchDynamicInstalledApp(sub, installedApps)
                if (subMatch != null) {
                    val leftOver = words.drop(takeN).joinToString(" ")
                    val combinedTail = listOf(leftOver, tail).filter { it.isNotBlank() }.joinToString(" ").trim()
                    return Triple(RealTimeSkydiveEngine.SpeculativeLaunch(sub, subMatch.first), subMatch.second, combinedTail)
                }
            }
        }

        // 3) Implicit in-app locative prefix: "<AnyInstalledApp>ে <nextWord...>" or "<AnyApp> e <nextWord...>"
        val cleanHead = trimmed.replaceFirst(LEADING_POLITE_RX, "").trim()
        val tokens = cleanHead.split(Regex("""\s+""")).filter { it.isNotEmpty() }
        if (tokens.size >= 2) {
            // Try Banglish "<app> e/te/pe/me <rest>" (2-3 word candidate before 'e')
            val maxCandWords = minOf(3, tokens.size - 1)
            for (takeN in maxCandWords downTo 1) {
                val nextTok = tokens[takeN].lowercase(Locale.US)
                if (nextTok in setOf("e", "te", "pe", "me", "mein") && takeN + 1 < tokens.size) {
                    val cand = tokens.take(takeN).joinToString(" ")
                    val matched = matchDynamicInstalledApp(cand, installedApps)
                    if (matched != null) {
                        val tail = tokens.drop(takeN + 1).joinToString(" ")
                        return Triple(RealTimeSkydiveEngine.SpeculativeLaunch("$cand $nextTok", matched.first), matched.second, tail)
                    }
                }
            }

            // Try Bengali locative first 1-2 tokens ("মেসেঞ্জারে শ্রাবণকে...", "বিকাশে সেন্ড...", "ফেসবুক মেসেঞ্জারে ...")
            for (takeN in minOf(2, tokens.size - 1) downTo 1) {
                val sub = tokens.take(takeN).joinToString(" ")
                val lastTok = tokens[takeN - 1]
                if (takeN == 2 && (lastTok.endsWith("কে") || lastTok.endsWith("রে")) &&
                    RealTimeSkydiveEngine.resolveAliasToEnglishApp(sub) == null
                ) continue
                val hasLocativeCue = lastTok.endsWith("ে") || lastTok.endsWith("তে") ||
                    lastTok.endsWith("য়ে") || lastTok.endsWith("য়") ||
                    RealTimeSkydiveEngine.resolveAliasToEnglishApp(sub) != null
                if (!hasLocativeCue) continue
                val matched = matchDynamicInstalledApp(sub, installedApps)
                if (matched != null) {
                    val tail = tokens.drop(takeN).joinToString(" ")
                    if (tail.length >= 2) {
                        return Triple(RealTimeSkydiveEngine.SpeculativeLaunch(sub, matched.first), matched.second, tail)
                    }
                }
            }
        }

        return null
    }

    /**
     * Parses a growing partial transcript into incremental Skydive real-time actions:
     * Step 1 (openApp), Step 2 (recipient), Step 3 (dictation/edit), Step 4 (send).
     */
    fun parseStreamingSpeech(
        partial: String,
        installedApps: List<InstalledAppCandidate> = emptyList()
    ): StreamingActionPlan {
        val trimmed = partial.trim()
        if (trimmed.length < 3) return StreamingActionPlan()
        val low = trimmed.lowercase(Locale.US)
        if (HARD_NEGATIONS.any { low.contains(it) }) return StreamingActionPlan()
        if (RealTimeSkydiveEngine.isCoachingQuestion(trimmed)) return StreamingActionPlan()
        if (RealTimeSkydiveEngine.parseRelativeCorrection(trimmed) != null) return StreamingActionPlan()

        val appHit = extractEarlyAppLaunch(trimmed, installedApps)
        val openApp = appHit?.first
        val matchedPkg = appHit?.second?.takeIf { it.isNotBlank() }
        val afterApp = (appHit?.third ?: trimmed).replaceFirst(LEADING_POLITE_RX, "").trim()

        // If no app launch was matched at start, allow smart inline text edit ("দ্বিতীয় লাইনের '...' কেটে '...' করে দাও")
        if (openApp == null) {
            RealTimeSkydiveEngine.parseTextEditIntent(trimmed)?.let { editIntent ->
                if (editIntent !is RealTimeSkydiveEngine.TextEditIntent.RewriteTone) {
                    return StreamingActionPlan(
                        inlineEdit = editIntent,
                        appendNewLine = (editIntent as? RealTimeSkydiveEngine.TextEditIntent.Append)?.newLine == true,
                        suppressGenericRouter = true
                    )
                }
            }
        }

        // Step 2: Check for a completed recipient delimiter (`কে`, `রে`, `ke`, `ko`, `to <Name> saying`).
        // IMPORTANT: Do NOT trigger before the delimiter completes, so multi-word names like
        // "সোরাব মোল্লা" aren't searched prematurely on just "সোরাব"!
        var recipient: String? = null
        var afterRecipient = afterApp

        if (afterApp.isNotEmpty()) {
            val bMatch = RECIPIENT_BENGALI_RX.matchEntire(afterApp)
            val lMatch = if (bMatch == null) RECIPIENT_BANGLISH_RX.matchEntire(afterApp) else null
            val eMatch = if (bMatch == null && lMatch == null) RECIPIENT_ENGLISH_RX.matchEntire(afterApp) else null

            val rawRecip = when {
                bMatch != null -> bMatch.groupValues[1]
                lMatch != null -> lMatch.groupValues[1]
                eMatch != null -> eMatch.groupValues[1].ifBlank { eMatch.groupValues[2] }
                else -> ""
            }.trim(*QUOTE_TRIM_CHARS)
                .replace(Regex("""^(?:আমার|তোমার|my)\s+""", RegexOption.IGNORE_CASE), "")
                .trim()

            val recBad = rawRecip.length < 2 || rawRecip.lowercase(Locale.US) in setOf(
                "একটা", "মেসেজ", "ম্যাসেজ", "message", "a message", "sms", "me", "him", "her", "it"
            )
            if (!recBad) {
                recipient = rawRecip
                afterRecipient = when {
                    bMatch != null -> bMatch.groupValues[2].trim()
                    lMatch != null -> lMatch.groupValues[2].trim()
                    eMatch != null -> eMatch.groupValues[3].trim()
                    else -> ""
                }
            }
        }

        // Step 3 & 4: Extract progressive live dictation + send trigger from tail after recipient,
        // OR explicit inline dictation cues ("লিখো ...", "টাইপ করো ...").
        var dictationText: String? = null
        var sendTriggered = false
        var appendNewLine = false

        val bodyCandidateSource = when {
            recipient != null -> afterRecipient
            else -> {
                val direct = DIRECT_DICTATION_RX.matchEntire(afterApp)
                if (direct != null) {
                    if (afterApp.contains("নতুন লাইনে") || afterApp.contains("new line", ignoreCase = true)) {
                        appendNewLine = true
                    }
                    direct.groupValues[1].trim()
                } else ""
            }
        }

        if (bodyCandidateSource.isNotEmpty()) {
            val cleanedBody = extractLiveDictationAndSend(bodyCandidateSource)
            dictationText = cleanedBody.first
            sendTriggered = cleanedBody.second
            if (bodyCandidateSource.contains("নতুন লাইনে") || bodyCandidateSource.contains("new line", ignoreCase = true)) {
                appendNewLine = true
            }
        }

        val suppressGeneric = recipient != null || (!dictationText.isNullOrBlank()) || sendTriggered
        return StreamingActionPlan(
            openApp = openApp,
            matchedPackageName = matchedPkg,
            recipient = recipient,
            dictationText = dictationText,
            inlineEdit = null,
            appendNewLine = appendNewLine,
            sendTriggered = sendTriggered,
            suppressGenericRouter = suppressGeneric
        )
    }

    private fun extractLiveDictationAndSend(rawTail: String): Pair<String?, Boolean> {
        var working = rawTail.trim()
        if (working.isEmpty()) return null to false

        // Strip leading conversational fillers like "একটা মেসেজ দাও যে ", "বলে ", "saying "
        working = working.replaceFirst(LEADING_DICTATION_CUE_RX, "").trim()

        // If body starts with an explicit quote `'...'` or `"..."` (closed or still open mid-speech!):
        val openQuote = working.firstOrNull()?.takeIf { it in charArrayOf('\'', '"', '“', '‘') }
        if (openQuote != null) {
            val matchingCloseChars = when (openQuote) {
                '‘' -> charArrayOf('’', '\'')
                '“' -> charArrayOf('”', '"')
                else -> charArrayOf(openQuote)
            }
            val innerStart = 1
            val closeIdx = (innerStart until working.length).firstOrNull { working[it] in matchingCloseChars }
            if (closeIdx != null) {
                val quotedMsg = working.substring(innerStart, closeIdx).trim()
                val afterQuote = working.substring(closeIdx + 1).trim()
                val hasSend = afterQuote.isNotEmpty() && (
                    COMPLETE_WRITE_SEND_PHRASE_RX.containsMatchIn(" $afterQuote") ||
                        COMPLETE_SEND_TRAILING_RX.containsMatchIn(" $afterQuote")
                    )
                return quotedMsg.takeIf { it.isNotEmpty() } to hasSend
            } else {
                // Still inside unclosed quotes while the user is actively speaking!
                val inProgress = working.substring(innerStart).trim()
                return inProgress.takeIf { it.isNotEmpty() } to false
            }
        }

        // Unquoted dictation + trailing send verbs
        val matchedWriteSend = COMPLETE_WRITE_SEND_PHRASE_RX.containsMatchIn(working)
        val matchedSend = matchedWriteSend || COMPLETE_SEND_TRAILING_RX.containsMatchIn(working)

        if (matchedWriteSend) {
            working = working.replace(COMPLETE_WRITE_SEND_PHRASE_RX, "").trim()
        } else if (matchedSend) {
            working = working.replace(COMPLETE_SEND_TRAILING_RX, "").trim()
        } else {
            // Strip partial trailing command scaffolding ("... লিখে", "... লিখে মেসেজটা", "... পাঠিয়ে")
            working = working.replace(PARTIAL_TRAILING_BOILERPLATE_RX, "").trim()
        }

        working = working.trim(*QUOTE_TRIM_CHARS).trim()

        // Never treat bare command noise like "মেসেজ" or "মেসেজটা" as message content
        val low = working.lowercase(Locale.US)
        if (low.isEmpty() || low in setOf(
                "মেসেজ", "ম্যাসেজ", "মেসেজটা", "ম্যাসেজটা", "বার্তা", "লিখে", "লেখো", "লিখো",
                "বলে", "দাও", "পাঠাও", "পাঠিয়ে", "পাঠিয়ে", "সেন্ড", "একটা",
                "message", "a message", "msg", "text", "send", "write", "type"
            )
        ) {
            return null to false
        }

        return working to matchedSend
    }

    /**
     * Merges committed `inputTranscription` chunks with the latest `interimInputTranscription`
     * without duplicating words when providers emit either cumulative or incremental interim strings.
     */
    fun mergeTranscriptStreams(committed: String, interim: String): String {
        val c = committed.trim().replace(Regex("""\s+"""), " ")
        val i = interim.trim().replace(Regex("""\s+"""), " ")
        if (i.isEmpty()) return c
        if (c.isEmpty()) return i
        if (i.startsWith(c, ignoreCase = true)) return i
        if (c.endsWith(i, ignoreCase = true)) return c

        val cWords = c.split(' ')
        val iWords = i.split(' ')
        val maxOverlap = minOf(cWords.size, iWords.size)
        for (overlap in maxOverlap downTo 1) {
            val tailMatches = (0 until overlap).all { k ->
                cWords[cWords.size - overlap + k].equals(iWords[k], ignoreCase = true)
            }
            if (tailMatches) {
                return (cWords + iWords.drop(overlap)).joinToString(" ")
            }
        }
        return "$c $i"
    }
}
