package ai.skydive.agent.automation

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import ai.skydive.agent.accessibility.SkydiveAccessibilityService
import ai.skydive.agent.accessibility.TextWriteMode
import ai.skydive.agent.accessibility.UiNodeSnapshot
import ai.skydive.agent.accessibility.UiTreeSnapshot
import ai.skydive.agent.capabilities.InstantIntentRouter
import ai.skydive.agent.core.AgentMode
import ai.skydive.agent.core.AgentPrefs
import ai.skydive.agent.core.AutomationFeature
import ai.skydive.agent.core.AutomationSettings
import ai.skydive.agent.core.JarvisPolicy
import ai.skydive.agent.security.SafetyFloorAndTaintGuard
import ai.skydive.agent.service.McpState
import ai.skydive.agent.voice.LaunchAudioProtection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Serializes and executes progressive word-by-word actions per spoken utterance:
 *   Stage 1: Launch any installed app as soon as its name + open/locative cue is heard
 *   Stage 2: Find/search & open the recipient chat (supporting cross-script Bengali<->Latin names)
 *   Stage 3: Stream dictated text live into the composer without erasing any pre-existing draft
 *   Stage 4: Tap Send once verified when explicit non-negated send trigger arrives
 */
object StreamingSpeechExecutor {

    data class StreamingExecutionOutcome(
        val handled: Boolean,
        val detail: String = "",
        val sent: Boolean = false
    )

    private class UtteranceSession(
        val key: String,
        val bargeGen: Long
    ) {
        val lock = Any()
        var latestPlan: StreamingSpeechActionPipeline.StreamingActionPlan? = null
        var dirty: Boolean = false
        var workerJob: Job? = null
        var launchedKey: String? = null
        var resolvedPkg: String? = null
        var resolvedAppLabel: String? = null
        var openedRecipient: String? = null
        var composerVerifiedPkg: String? = null
        var draftBasePrefix: String? = null
        var lastTypedCombined: String? = null
        var lastInlineEditKey: String? = null
        var sendCompleted: Boolean = false
        var handledMidSpeechAction: Boolean = false
        var finalDetail: String = ""
        var active: Boolean = true
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessions = ConcurrentHashMap<String, UtteranceSession>()
    private val SEARCH_LABELS = setOf("search", "search chats", "ask meta ai or search", "खोजें", "सर्च")

    fun installedAppCandidates(context: Context): List<InstalledAppCandidate> =
        InstantIntentRouter.warmAppIndex(context, force = false)
            .map { InstalledAppCandidate(label = it.label, packageName = it.packageName) }

    /**
     * Feeds a partial or final live transcript chunk for [utteranceKey].
     * Always lightweight & non-blocking on the caller thread.
     */
    fun onLiveTranscript(
        context: Context,
        utteranceKey: String,
        partialText: String,
        isFinal: Boolean = false
    ): StreamingSpeechActionPipeline.StreamingActionPlan {
        val cleanText = partialText.trim()
        if (cleanText.length < 3 || JarvisPolicy.asleep(context)) {
            return StreamingSpeechActionPipeline.StreamingActionPlan()
        }
        val apps = installedAppCandidates(context)
        val plan = StreamingSpeechActionPipeline.parseStreamingSpeech(cleanText, apps)
        if (plan.openApp == null && plan.recipient == null &&
            plan.dictationText.isNullOrBlank() && plan.inlineEdit == null && !plan.sendTriggered
        ) {
            return plan
        }

        val currentBargeGen = BargeInHub.currentGeneration()
        val session = sessions.compute(utteranceKey) { _, existing ->
            if (existing != null && existing.bargeGen == currentBargeGen && existing.active) existing
            else UtteranceSession(utteranceKey, currentBargeGen)
        }!!

        if (sessions.size > 32) {
            val stale = sessions.keys.filter { it != utteranceKey }
            stale.forEach { k ->
                val s = sessions[k]
                if (s != null && (!s.active || s.workerJob?.isCompleted == true)) {
                    sessions.remove(k)
                }
            }
        }

        synchronized(session.lock) {
            if (!BargeInHub.isCurrent(session.bargeGen) || !session.active) return plan
            session.latestPlan = plan
            session.dirty = true
            if (session.workerJob == null || session.workerJob?.isCompleted == true) {
                session.workerJob = scope.launch {
                    drainSessionLoop(context.applicationContext, session)
                }
            }
        }
        if (isFinal && plan.suppressGenericRouter) {
            // Ensure final update wakes loop even if worker just finished
            synchronized(session.lock) {
                if (session.active && (session.workerJob == null || session.workerJob?.isCompleted == true) && session.dirty) {
                    session.workerJob = scope.launch {
                        drainSessionLoop(context.applicationContext, session)
                    }
                }
            }
        }
        return plan
    }

    fun cancelUtterance(utteranceKey: String) {
        val removed = sessions.remove(utteranceKey) ?: return
        synchronized(removed.lock) {
            removed.active = false
            removed.dirty = false
            removed.workerJob?.cancel()
        }
    }

    fun cancelAll() {
        sessions.values.forEach { s ->
            synchronized(s.lock) {
                s.active = false
                s.dirty = false
                s.workerJob?.cancel()
            }
        }
        sessions.clear()
    }

    fun hasActiveOrHandledSession(utteranceKey: String): Boolean {
        val s = sessions[utteranceKey] ?: return false
        return synchronized(s.lock) {
            BargeInHub.isCurrent(s.bargeGen) &&
                (s.handledMidSpeechAction || s.latestPlan?.suppressGenericRouter == true || s.workerJob?.isActive == true)
        }
    }

    suspend fun awaitUtteranceSettlement(
        utteranceKey: String,
        finalText: String? = null,
        context: Context? = null,
        timeoutMs: Long = 2_400L
    ): StreamingExecutionOutcome {
        val session = sessions[utteranceKey]
        if (session != null && context != null && !finalText.isNullOrBlank()) {
            onLiveTranscript(context, utteranceKey, finalText, isFinal = true)
        }
        val activeSession = sessions[utteranceKey] ?: return StreamingExecutionOutcome(handled = false)
        val job = synchronized(activeSession.lock) { activeSession.workerJob }
        if (job != null && job.isActive) {
            withTimeoutOrNull(timeoutMs) { job.join() }
        }
        return synchronized(activeSession.lock) {
            StreamingExecutionOutcome(
                handled = activeSession.handledMidSpeechAction,
                detail = activeSession.finalDetail,
                sent = activeSession.sendCompleted
            )
        }
    }

    private fun isSessionStillValid(context: Context, session: UtteranceSession): Boolean =
        session.active &&
            BargeInHub.isCurrent(session.bargeGen) &&
            !JarvisPolicy.asleep(context) &&
            !McpState.callMuted.value

    private fun drainSessionLoop(context: Context, session: UtteranceSession) {
        while (isSessionStillValid(context, session)) {
            val plan = synchronized(session.lock) {
                if (!session.dirty) {
                    return
                }
                session.dirty = false
                session.latestPlan
            } ?: return

            runCatching {
                executePlanStep(context, session, plan)
            }
        }
    }

    private fun executePlanStep(
        context: Context,
        session: UtteranceSession,
        plan: StreamingSpeechActionPipeline.StreamingActionPlan
    ) {
        if (!isSessionStillValid(context, session)) return
        if (McpState.mode.value != AgentMode.ACT) return

        // --- STAGE 1: Instant Dynamic App Launch ---
        plan.openApp?.let { openSpec ->
            val claimKey = "${session.key}_${openSpec.canonicalAppQuery.lowercase()}"
            if (session.launchedKey == null &&
                RealTimeSkydiveEngine.tryClaimSpeculativeLaunch("stream_${session.key}", openSpec.canonicalAppQuery)
            ) {
                val resolved = resolveAppPackage(context, plan.matchedPackageName, openSpec.canonicalAppQuery)
                if (resolved != null) {
                    val (pkg, label) = resolved
                    if (!JarvisPolicy.protected(context, pkg, label)) {
                        session.launchedKey = claimKey
                        session.resolvedPkg = pkg
                        session.resolvedAppLabel = label
                        val curFg = SkydiveAccessibilityService.foregroundPackage()
                        if (!curFg.equals(pkg, ignoreCase = true)) {
                            val launchIntent = context.packageManager.getLaunchIntentForPackage(pkg)?.apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                            }
                            if (launchIntent != null) {
                                LaunchAudioProtection.arm()
                                SkydiveAccessibilityService.markExpectedTransition(pkg, 5_000L)
                                runCatching { context.startActivity(launchIntent) }
                                InstantIntentRouter.markLaunched("app", label)
                                McpState.appendLog("Streaming live launch -> $label")
                                McpState.setCaption("Opening $label…")
                            }
                        }
                    }
                }
            }
        }

        if (!isSessionStillValid(context, session)) return
        val svc = SkydiveAccessibilityService.instance ?: return

        // --- STAGE 2: Recipient Scan / Search / Open Chat ---
        val recipient = plan.recipient
        if (!recipient.isNullOrBlank() &&
            AutomationSettings.isEnabled(context, AutomationFeature.SCREEN_CONTROL) &&
            AutomationSettings.isEnabled(context, AutomationFeature.MESSENGER_AUTOMATION)
        ) {
            val targetPkg = session.resolvedPkg ?: SkydiveAccessibilityService.foregroundPackage()
            if (targetPkg.isNotBlank() &&
                !JarvisPolicy.protected(context, targetPkg) &&
                ScreenCommands.isMessagingPackage(targetPkg)
            ) {
                if (!session.openedRecipient.equals(recipient, ignoreCase = true) ||
                    session.composerVerifiedPkg != targetPkg
                ) {
                    val opened = openRecipientChat(context, svc, session, targetPkg, recipient)
                    if (opened) {
                        session.openedRecipient = recipient
                        session.composerVerifiedPkg = targetPkg
                        session.handledMidSpeechAction = true
                        if (session.finalDetail.isBlank()) {
                            session.finalDetail = "Opened chat with $recipient."
                        }
                    }
                }
            }
        }

        if (!isSessionStillValid(context, session)) return

        // --- STAGE 3A: Targeted Inline Edit ("দ্বিতীয় লাইনের '...' কেটে '...' করে দাও") ---
        plan.inlineEdit?.let { editIntent ->
            if (editIntent !is RealTimeSkydiveEngine.TextEditIntent.RewriteTone &&
                AutomationSettings.isEnabled(context, AutomationFeature.SCREEN_CONTROL)
            ) {
                val editKey = editIntent.toString()
                if (session.lastInlineEditKey != editKey) {
                    session.lastInlineEditKey = editKey
                    val outcome = when (editIntent) {
                        is RealTimeSkydiveEngine.TextEditIntent.Append -> {
                            val mode = if (editIntent.newLine) TextWriteMode.APPEND_NEW_LINE else TextWriteMode.APPEND
                            svc.typeText(null, editIntent.text, submit = false, expectedEpoch = null, mode = mode)
                        }
                        is RealTimeSkydiveEngine.TextEditIntent.ReplaceSpan -> {
                            svc.editTextInField(
                                nodeId = null,
                                targetWord = editIntent.target,
                                replacement = editIntent.replacement,
                                lineNumber = editIntent.lineNumber
                            )
                        }
                        is RealTimeSkydiveEngine.TextEditIntent.RewriteTone -> null
                    }
                    if (outcome?.ok == true) {
                        session.handledMidSpeechAction = true
                        session.finalDetail = outcome.detail
                        McpState.setCaption(outcome.detail)
                    }
                }
            }
        }

        // --- STAGE 3B: Progressive Non-Erasing Live Dictation Typing ---
        val dictation = plan.dictationText?.trim().orEmpty()
        if (dictation.isNotEmpty() && AutomationSettings.isEnabled(context, AutomationFeature.SCREEN_CONTROL)) {
            if (!recipient.isNullOrBlank()) {
                // Require verified chat composer matching recipient before typing any private message!
                if (session.openedRecipient.equals(recipient, ignoreCase = true) &&
                    session.composerVerifiedPkg != null
                ) {
                    writeLiveDictationIntoComposer(
                        context = context,
                        svc = svc,
                        session = session,
                        targetPkg = session.composerVerifiedPkg!!,
                        recipient = recipient,
                        dictation = dictation,
                        appendNewLine = plan.appendNewLine
                    )
                }
            } else if (plan.openApp == null) {
                // Inline dictation into whatever chat/text box is currently focused
                writeLiveDictationIntoFocusedField(
                    svc = svc,
                    session = session,
                    dictation = dictation,
                    appendNewLine = plan.appendNewLine
                )
            }
        }

        if (!isSessionStillValid(context, session)) return

        // --- STAGE 4: Instant Verified Send ("পাঠিয়ে দাও" / "পাঠাও" / "সেন্ড করো" / "send") ---
        if (plan.sendTriggered && !session.sendCompleted && !session.lastTypedCombined.isNullOrBlank()) {
            val sendPkg = session.composerVerifiedPkg ?: SkydiveAccessibilityService.foregroundPackage()
            if (sendPkg.isNotBlank() && !JarvisPolicy.protected(context, sendPkg)) {
                if (!AgentPrefs.isHandsFreeQuickSendEnabled(context)) {
                    session.handledMidSpeechAction = true
                    session.finalDetail = "Draft ready for ${recipient ?: "chat"}. Tap Send to send."
                    McpState.setCaption(session.finalDetail)
                    return
                }
                svc.waitForWindowChange(80L)
                val checkTree = svc.captureUiTree(110, fullLabels = true)
                val verifiedNode = if (!recipient.isNullOrBlank()) {
                    ScreenCommands.verifiedComposer(checkTree, sendPkg, recipient)
                } else {
                    checkTree.nodes.firstOrNull { it.editable && !it.password && it.focused }
                }
                val expectedDraft = session.lastTypedCombined.orEmpty()
                if (verifiedNode != null && isSessionStillValid(context, session) &&
                    checkTree.foregroundPackage == sendPkg &&
                    verifiedNode.label.trim().isNotEmpty()
                ) {
                    val sendOutcome = svc.clickSendButtonReliable(
                        expectedDraft = verifiedNode.label,
                        expectedPackage = sendPkg,
                        expectedEpoch = checkTree.epochId
                    )
                    if (sendOutcome.ok) {
                        session.sendCompleted = true
                        session.handledMidSpeechAction = true
                        val who = recipient ?: (session.resolvedAppLabel ?: "chat")
                        session.finalDetail = "Sent \"$expectedDraft\" to $who."
                        McpState.setCaption("Sent to $who.")
                        McpState.recordLocalExchange("", session.finalDetail, "voice")
                    }
                }
            }
        }
    }

    private fun resolveAppPackage(
        context: Context,
        preferredPkg: String?,
        canonicalQuery: String
    ): Pair<String, String>? {
        val pm = context.packageManager
        if (!preferredPkg.isNullOrBlank() &&
            runCatching { pm.getLaunchIntentForPackage(preferredPkg) != null }.getOrDefault(false)
        ) {
            return preferredPkg to canonicalQuery
        }
        return InstantIntentRouter.resolveInstalledAppFast(context, canonicalQuery)
    }

    private fun openRecipientChat(
        context: Context,
        svc: SkydiveAccessibilityService,
        session: UtteranceSession,
        pkg: String,
        recipient: String
    ): Boolean {
        if (!SkydiveAccessibilityService.foregroundPackage().equals(pkg, ignoreCase = true)) {
            if (!svc.awaitPackageReadyBlocking(pkg, maxWaitMs = 2_200L)) return false
        }
        fun active() = isSessionStillValid(context, session) &&
            SkydiveAccessibilityService.foregroundPackage().equals(pkg, ignoreCase = true)

        if (!active()) return false
        var tree = svc.captureUiTree(120, fullLabels = true)
        if (tree.foregroundPackage != pkg) return false

        // Already in the right chat!
        if (ScreenCommands.verifiedComposer(tree, pkg, recipient) != null) {
            McpState.setCaption("Chat open: $recipient")
            return true
        }

        // Inside another person's chat -> back out to chat list first
        if (BackNavigation.inChat(tree)) {
            val backed = BackNavigation.perform(context, BackNavigation.Target.CHAT, pkg)
            if (!backed.ok || !active()) return false
            tree = svc.captureUiTree(110, fullLabels = true)
            if (tree.foregroundPackage != pkg || BackNavigation.inChat(tree)) return false
        }

        // Instagram Inbox shortcut
        if (pkg.contains("instagram") && tree.nodes.none { isSearchBox(it, tree) }) {
            val inbox = tree.nodes.filter { n ->
                !n.password && !n.editable && !ScreenCommands.shared(n) && n.clickable &&
                    (n.viewIdResourceName.substringAfterLast('/') in setOf("action_bar_inbox_button", "direct_inbox_tab") ||
                        n.label.trim().lowercase() in setOf("direct", "inbox", "messages", "chats"))
            }.singleOrNull()
            if (inbox != null && active() && svc.tapSnapshot(tree, inbox).ok) {
                svc.waitForWindowChange(380L)
                tree = svc.captureUiTree(120, fullLabels = true)
            }
        }

        // Step 2A: Live Screen Detection — tap directly if visible on chat list!
        val visibleRows = ScreenCommands.recipientRows(tree, recipient, 0.12f)
        var openedChat = false
        if (visibleRows.size == 1) {
            McpState.setCaption("Opening $recipient…")
            openedChat = svc.tapSnapshot(tree, visibleRows.single()).ok
        } else if (visibleRows.isEmpty()) {
            // Step 2B: Live Search Box Fallback (first with native query, then Latin transliteration if Indic)
            val searchQueries = buildList {
                add(recipient)
                val translit = StreamingSpeechActionPipeline.transliterateIndicToLatin(recipient)
                if (translit.length >= 2 && !translit.equals(recipient, ignoreCase = true)) {
                    add(translit)
                }
            }
            for (query in searchQueries) {
                if (!active() || openedChat) break
                var searchTree = svc.captureUiTree(100, fullLabels = true)
                var searchBox = searchTree.nodes.singleOrNull { isSearchBox(it, searchTree) }
                if (searchBox == null) {
                    val searchBtn = searchTree.nodes.singleOrNull {
                        it.clickable && !it.editable && !it.password && !ScreenCommands.shared(it) &&
                            it.topPx < searchTree.screenHeight * 0.35f &&
                            (it.viewIdResourceName.substringAfterLast('/') in setOf("menu_search", "menuitem_search", "search_button") ||
                                it.label.trim().lowercase() in SEARCH_LABELS)
                    }
                    if (searchBtn != null && active()) {
                        svc.tapSnapshot(searchTree, searchBtn)
                        val waitEnd = SystemClock.uptimeMillis() + 1_100L
                        while (searchBox == null && SystemClock.uptimeMillis() < waitEnd && active()) {
                            svc.waitForWindowChange(45L)
                            searchTree = svc.captureUiTree(95)
                            searchBox = searchTree.nodes.singleOrNull { isSearchBox(it, searchTree) }
                        }
                    }
                }
                if (searchBox == null || !active()) break
                McpState.setCaption("Searching $recipient…")
                if (!svc.typeText(searchBox.id, query, false, searchTree.epochId).ok) continue

                val deadline = SystemClock.uptimeMillis() + 1_150L
                var previous: UiNodeSnapshot? = null
                while (SystemClock.uptimeMillis() < deadline && !openedChat && active()) {
                    svc.waitForWindowChange(55L)
                    val results = svc.captureUiTree(120, fullLabels = true)
                    if (!active() || results.foregroundPackage != pkg) break
                    val rows = ScreenCommands.recipientRows(results, recipient, 0.12f)
                    if (rows.size > 1) return false // Ambiguous multiple contacts
                    val row = rows.singleOrNull()
                    if (row != null && previous?.let {
                            it.label == row.label && it.topPx == row.topPx &&
                                it.leftPx == row.leftPx && it.viewIdResourceName == row.viewIdResourceName
                        } == true
                    ) {
                        openedChat = svc.tapSnapshot(results, row).ok
                    }
                    previous = row
                }
            }
        }

        if (!openedChat || !active()) return false

        val composerDeadline = SystemClock.uptimeMillis() + 1_800L
        var composerTree = svc.captureUiTree(110, fullLabels = true)
        while (SystemClock.uptimeMillis() < composerDeadline && active() &&
            composerTree.foregroundPackage == pkg &&
            ScreenCommands.verifiedComposer(composerTree, pkg, recipient) == null
        ) {
            svc.waitForWindowChange(45L)
            composerTree = svc.captureUiTree(110, fullLabels = true)
        }
        return ScreenCommands.verifiedComposer(composerTree, pkg, recipient) != null
    }

    private fun writeLiveDictationIntoComposer(
        context: Context,
        svc: SkydiveAccessibilityService,
        session: UtteranceSession,
        targetPkg: String,
        recipient: String,
        dictation: String,
        appendNewLine: Boolean
    ) {
        val tree = svc.captureUiTree(100, fullLabels = true)
        if (tree.foregroundPackage != targetPkg) return
        val composer = ScreenCommands.verifiedComposer(tree, targetPkg, recipient) ?: return

        // Capture any pre-existing unsent draft ONCE per utterance so we NEVER overwrite/erase it!
        val basePrefix = session.draftBasePrefix ?: (svc.readFocusedEditableText(composer.id) ?: "").also {
            session.draftBasePrefix = it
        }
        val combined = if (basePrefix.isEmpty()) {
            dictation
        } else {
            RealTimeSkydiveEngine.applyTextEdit(
                existing = basePrefix,
                intent = RealTimeSkydiveEngine.TextEditIntent.Append(dictation, newLine = appendNewLine)
            )
        }
        if (combined == session.lastTypedCombined) return
        val gate = SafetyFloorAndTaintGuard.evaluateAction("type_text", typedText = combined)
        if (gate.decision == SafetyFloorAndTaintGuard.GateDecision.HARD_DENY) return

        val res = svc.typeText(
            nodeId = composer.id,
            text = combined,
            submit = false,
            expectedEpoch = tree.epochId,
            mode = TextWriteMode.REPLACE
        )
        if (res.ok) {
            session.lastTypedCombined = combined
            session.handledMidSpeechAction = true
            session.finalDetail = "Draft ready for $recipient: \"$combined\""
            McpState.setCaption("Typing: ${dictation.takeLast(80)}")
        }
    }

    private fun writeLiveDictationIntoFocusedField(
        svc: SkydiveAccessibilityService,
        session: UtteranceSession,
        dictation: String,
        appendNewLine: Boolean
    ) {
        val tree = svc.captureUiTree(95, fullLabels = false)
        val pkg = tree.foregroundPackage
        if (pkg.isBlank() || JarvisPolicy.protected(svc, pkg)) return
        val targetField = tree.nodes.firstOrNull {
            it.editable && !it.password && it.focused &&
                !it.viewIdResourceName.contains("search", true)
        } ?: tree.nodes.singleOrNull {
            it.editable && !it.password && it.topPx > tree.screenHeight * 0.35f &&
                !it.viewIdResourceName.contains("search", true)
        } ?: return

        val basePrefix = session.draftBasePrefix ?: (svc.readFocusedEditableText(targetField.id) ?: "").also {
            session.draftBasePrefix = it
        }
        val combined = if (basePrefix.isEmpty()) {
            dictation
        } else {
            RealTimeSkydiveEngine.applyTextEdit(
                existing = basePrefix,
                intent = RealTimeSkydiveEngine.TextEditIntent.Append(dictation, newLine = appendNewLine)
            )
        }
        if (combined == session.lastTypedCombined) return
        val gate = SafetyFloorAndTaintGuard.evaluateAction("type_text", typedText = combined)
        if (gate.decision == SafetyFloorAndTaintGuard.GateDecision.HARD_DENY) return

        val res = svc.typeText(
            nodeId = targetField.id,
            text = combined,
            submit = false,
            expectedEpoch = tree.epochId,
            mode = TextWriteMode.REPLACE
        )
        if (res.ok) {
            session.composerVerifiedPkg = pkg
            session.lastTypedCombined = combined
            session.handledMidSpeechAction = true
            session.finalDetail = "Typed \"$combined\"."
            McpState.setCaption("Typing: ${dictation.takeLast(80)}")
        }
    }

    private fun isSearchBox(node: UiNodeSnapshot, tree: UiTreeSnapshot): Boolean =
        node.editable && !node.password && node.topPx < tree.screenHeight * 0.35f &&
            (node.viewIdResourceName.substringAfterLast('/').contains("search", true) ||
                node.hint.trim().lowercase() in SEARCH_LABELS ||
                node.label.trim().lowercase() in SEARCH_LABELS)
}
