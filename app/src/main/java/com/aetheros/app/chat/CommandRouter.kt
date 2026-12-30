package com.aetheros.app.chat

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import com.aetheros.common.ActionContract
import com.aetheros.common.ActionPlan
import com.aetheros.common.ActionSource
import com.aetheros.common.GestureType
import com.aetheros.common.Postcondition
import com.aetheros.common.PostconditionType
import com.aetheros.common.ProtectedZones
import com.aetheros.common.Bounds
import com.aetheros.common.TargetIdentity
import com.aetheros.reflex.ActRoute
import com.aetheros.reflex.AetherAccessibilityService
import com.aetheros.reflex.KillSwitch
import com.aetheros.reflex.NodeIdentity
import com.aetheros.swarm.SwarmClient
import com.aetheros.swarm.SwarmProvider
import com.aetheros.swarm.SwarmRequest
import com.aetheros.jnillm.JudgeVerdictParser
import com.aetheros.jnillm.VlmState
import com.aetheros.app.AuditLog
import com.aetheros.vision.CanvasActKind
import com.aetheros.vision.CanvasClosedLoop
import com.aetheros.vision.CanvasObjectTracker
import com.aetheros.vision.EyeFrame
import com.aetheros.vision.EyeGrounding
import com.aetheros.vision.EyeFusion
import com.aetheros.vision.EyeSource
import com.aetheros.vision.JudgeContext
import com.aetheros.vision.JudgeTier
import com.aetheros.vision.JudgeTierPolicy
import com.aetheros.vision.LocalSmartEyeVlm
import com.aetheros.vision.LogoFingerprint
import com.aetheros.vision.LogoFingerprints
import com.aetheros.vision.OcrEngine
import com.aetheros.vision.PixelFrame
import com.aetheros.vision.PixelPacket
import com.aetheros.vision.PreviewVerify
import com.aetheros.vision.ScenePacket
import com.aetheros.vision.SmartEye
import com.aetheros.graph.ObservedElement
import com.aetheros.graph.ObservedScreen
import com.aetheros.graph.ScreenIdentity
import com.aetheros.graph.UiGraphRepository
import com.aetheros.app.brain.AetherNotificationListener
import com.aetheros.app.brain.CrossAppWorkflow
import com.aetheros.app.brain.FieldDescriptor
import com.aetheros.app.brain.FieldPurpose
import com.aetheros.app.brain.FormBrain
import com.aetheros.app.brain.LongReadCollector
import com.aetheros.app.brain.NotificationBrain
import com.aetheros.app.brain.PlanAction
import com.aetheros.app.brain.PlanState
import com.aetheros.app.brain.TaskPlan
import com.aetheros.app.brain.TaskPlanner
import com.aetheros.app.brain.WorkflowCheckpointCodec
import com.aetheros.app.brain.WorkflowStepKind
import com.aetheros.reflex.UiNodeSnapshot
import com.aetheros.app.vault.LoginExecutor
import com.aetheros.app.vault.VaultRedaction
import java.io.File
import java.util.UUID
import kotlinx.coroutines.delay

data class RouterReply(
    val text: String,
    /** True when a voice call should end after speaking [text]. */
    val endCall: Boolean = false,
)

/**
 * Turns a chat/voice line into a real phone action through the reflex
 * layer, or an AI answer through the swarm. Replies are short Roman Urdu.
 *
 * Understanding is semantic, never keyword matching: with a swarm key
 * the LLM classifies intent+target as JSON in any language/mix; offline,
 * [SemanticIntentClassifier] matches meaning against paraphrase
 * prototypes. No fixed command phrases exist — whatever words the user
 * uses to stop, open, tap or scroll, the meaning is followed, and unclear
 * meaning gets a clarification question instead of a guess.
 *
 * Safety shape is unchanged: protected packages/texts are default-denied
 * (here and again in the reflex pre-action gate), destructive voice
 * commands need a verified owner voice, and a stop meaning engages the
 * kill switch immediately. A fresh explicit command from the user resets
 * the kill switch — stopping must never brick the phone.
 */
class CommandRouter(context: Context) {

    private val appContext: Context = context.applicationContext
    private val swarm = SwarmClient(appContext)

    /** Local VLM judge/describer (SmolVLM on-device). See judgeAction. */
    private val vlm = LocalSmartEyeVlm(appContext)

    /**
     * Screen Learning layer: version-trusted, reconciling graph memory.
     * Tier-0 known-screen use requires version match + trust; a version
     * mismatch purges old memory before any use (owner order #1).
     */
    private val graphMemory = UiGraphRepository(appContext)

    /** Previous judged frame, for ScenePacket delta size accounting. */
    private var lastJudgedFrame: EyeFrame? = null

    /** Previous Tier-2 pixel packet: video = stream of delta packets. */
    private var lastPixelPacket: PixelFrame? = null

    /** Canvas object identity across frames (virtual node tree). */
    private val canvasTracker = CanvasObjectTracker()

    /** Last long-read collection, for follow-up answers. */
    private var lastLongRead: LongReadCollector? = null

    /**
     * SecureVault + LoginBrain: vault add/list/delete/login, masked
     * secure entry, captcha/fingerprint pause-resume, one-time OTP.
     * Secrets never reach chat history, replies or audit.
     */
    private val loginExecutor = LoginExecutor(context) { app ->
        openApp(app).text
    }

    /** True while chat input must mask typed characters (password). */
    val maskChatInput: Boolean get() = loginExecutor.maskInput

    /** True while chat UI must show the pattern draw grid. */
    val patternCaptureActive: Boolean
        get() = loginExecutor.patternCaptureActive

    /** Drawn pattern from grid UI; reply only, value never shown. */
    suspend fun submitPattern(sequence: List<Int>): String? =
        loginExecutor.onPatternDrawn(sequence)

    /**
     * @param fromVoice true for voice-call input.
     * @param speakerVerified owner-voice result for this call; null when
     * verification could not run (model/enrollment missing). Destructive
     * voice commands fail closed unless this is true.
     */
    suspend fun handle(
        rawText: String,
        fromVoice: Boolean,
        speakerVerified: Boolean?,
    ): RouterReply {
        val text = rawText.trim()
        if (text.isEmpty()) return RouterReply("Kuch suna nahi.")

        // SecureVault first: secure-entry values and vault commands
        // must never reach classification, swarm or chat history.
        loginExecutor.intercept(text, fromVoice)?.let {
            return RouterReply(it)
        }
        // A paused login (captcha/fingerprint) that unblocked in
        // the background reports its resume once.
        if (!fromVoice) {
            loginExecutor.resumeIfUnblocked()?.let {
                return RouterReply(it)
            }
        }

        parseApiKeyCommand(text)?.let { (provider, key) ->
            swarm.saveKey(provider, key)
            return RouterReply("${provider.displayName} ki key save ho gayi.")
        }

        // Meaning first: LLM classification when a key is saved, offline
        // prototype-embedding classifier otherwise. No fixed phrases.
        val result = classifyWithLlm(text)
            ?: SemanticIntentClassifier.classify(text)

        if (result.intent == SemanticIntent.STOP && !result.needsClarification) {
            KillSwitch.engage()
            return RouterReply("Theek hai, band kar diya.", endCall = fromVoice)
        }

        // Brain layer (LIMITATIONS.md): multi-step plans, form fill,
        // cross-app copy, notification summary. Safety order is
        // unchanged: stop above, destructive below, protected checks
        // inside every executor; send/pay/delete clauses inside a
        // plan become WAIT_USER steps, never agent actions.
        brainCommand(text)?.let { return it }

        if (result.intent == SemanticIntent.DESTRUCTIVE) {
            return if (fromVoice && speakerVerified != true) {
                RouterReply("Awaz verify nahi hui, ye command nahi chala sakta.")
            } else {
                RouterReply("Ye hassas kaam hai, mein khud nahi karoon ga.")
            }
        }

        if (result.needsClarification) {
            return RouterReply("Samajh nahi aya, zara aur wazeh bolen?")
        }

        // An explicit new command from the user re-enables automation.
        if (KillSwitch.isEngaged()) KillSwitch.reset()

        return when (result.intent) {
            SemanticIntent.OPEN_APP ->
                result.target?.let { openApp(it) }
                    ?: RouterReply("Konsi app kholoon?")
            SemanticIntent.TAP ->
                result.target?.let { tapByText(it) }
                    ?: RouterReply("Kya dabaoon?")
            SemanticIntent.BACK -> back()
            SemanticIntent.HOME -> home()
            SemanticIntent.SCROLL_DOWN -> scroll(down = true)
            SemanticIntent.SCROLL_UP -> scroll(down = false)
            SemanticIntent.QUESTION -> answerQuestion(text)
            SemanticIntent.SCREEN_QUESTION -> answerScreenQuestion(text)
            SemanticIntent.STOP, SemanticIntent.DESTRUCTIVE ->
                RouterReply("Samajh nahi aya, zara aur wazeh bolen?")
        }
    }

    /**
     * LLM intent classification in any language/mix, structured JSON only.
     * Returns null when no key is saved or the reply is unusable, so the
     * offline classifier takes over. Low confidence becomes clarification,
     * never a guessed action.
     */
    private suspend fun classifyWithLlm(text: String): SemanticResult? {
        val provider = SwarmProvider.entries.firstOrNull { swarm.hasKey(it) }
            ?: return null
        val response = swarm.chat(
            SwarmRequest(
                provider = provider,
                prompt = text,
                systemPrompt = "Classify the user utterance (Urdu script, " +
                    "Roman Urdu, English, or mixed) by meaning. Reply with " +
                    "ONLY one JSON object, no other text: " +
                    "{\"intent\":\"stop|open_app|tap|back|home|scroll_down|" +
                    "scroll_up|destructive|question|screen_question\",\"target\":\"app name " +
                    "or tap text or empty\",\"confidence\":0.0} " +
                    "stop = user wants automation/activity to stop, in any " +
                    "words. destructive = delete, pay, send money/message. " +
                    "question = asking for information, not a phone action. " +
                    "screen_question = asking what is currently on the phone screen.",
            ),
        )
        if (response.error != null) return null
        return try {
            val jsonText = response.text.substring(
                response.text.indexOf('{'),
                response.text.lastIndexOf('}') + 1,
            )
            val json = org.json.JSONObject(jsonText)
            val intent = when (json.optString("intent").lowercase()) {
                "stop" -> SemanticIntent.STOP
                "open_app" -> SemanticIntent.OPEN_APP
                "tap" -> SemanticIntent.TAP
                "back" -> SemanticIntent.BACK
                "home" -> SemanticIntent.HOME
                "scroll_down" -> SemanticIntent.SCROLL_DOWN
                "scroll_up" -> SemanticIntent.SCROLL_UP
                "destructive" -> SemanticIntent.DESTRUCTIVE
                "question" -> SemanticIntent.QUESTION
                "screen_question" -> SemanticIntent.SCREEN_QUESTION
                else -> return null
            }
            val confidence = json.optDouble("confidence", 0.0).toFloat()
            SemanticResult(
                intent = intent,
                target = json.optString("target").trim().takeIf { it.isNotEmpty() },
                confidence = confidence,
                needsClarification = confidence < 0.55f &&
                    intent != SemanticIntent.QUESTION &&
                    intent != SemanticIntent.SCREEN_QUESTION,
            )
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Redacts secrets so they are never stored or shown: API-key
     * commands, vault commands, and every message while secure
     * entry is collecting a username/password.
     */
    fun redactForStorage(text: String): String {
        if (VaultRedaction.mustRedact(
                text.trim(),
                loginExecutor.secureEntryActive || loginExecutor.waitingOtp,
            )
        ) {
            return VaultRedaction.MASK
        }
        val parsed = parseApiKeyCommand(text.trim()) ?: return text
        return "api key ${parsed.first.name.lowercase()} •••"
    }


    /** Current installed version of a package: code + name, 0 if unknown. */
    private fun packageVersion(packageName: String): Pair<Long, String?> =
        try {
            val info = appContext.packageManager.getPackageInfo(packageName, 0)
            info.longVersionCode to info.versionName
        } catch (e: Exception) {
            0L to null
        }

    /** Observe a frame into graph memory (NORMAL lane, never blocks). */
    private fun learnFrame(
        packageName: String,
        screenHash: Long,
        elements: List<com.aetheros.vision.EyeElement>,
    ) {
        val (versionCode, versionName) = packageVersion(packageName)
        if (versionCode == 0L) return
        graphMemory.observeAsync(
            ObservedScreen(
                packageName = packageName,
                versionCode = versionCode,
                versionName = versionName,
                screenHash = screenHash,
                elements = elements.map { element ->
                    ObservedElement(
                        // Canvas virtual nodes carry role+fingerprint
                        // identity into graph memory (same package+
                        // version purge/trust as node screens).
                        key = element.identityKey
                            ?: ScreenIdentity.fallbackKey(
                                element.text, null,
                                element.bounds.left.toInt(),
                                element.bounds.top.toInt(),
                            ),
                        text = element.text,
                        left = element.bounds.left.toInt(),
                        top = element.bounds.top.toInt(),
                        right = element.bounds.right.toInt(),
                        bottom = element.bounds.bottom.toInt(),
                        clickable = element.clickable,
                    )
                },
                nowMs = System.currentTimeMillis(),
            ),
        )
    }

    /**
     * Tier-0 trust gate: purge stale-version memory first, learn this
     * observation, then require version match + trust threshold.
     */
    private suspend fun isTrustedKnown(frame: EyeFrame): Boolean {
        val (versionCode, versionName) = packageVersion(frame.packageName)
        if (versionCode == 0L) return false
        graphMemory.ensureVersion(frame.packageName, versionCode, versionName)
        learnFrame(frame.packageName, frame.screenHash, frame.elements)
        return graphMemory.isTrustedKnownScreen(
            frame.packageName, versionCode, frame.screenHash,
        )
    }

    /**
     * Tiered on-device judge (owner insight: full visuals as machine
     * format make actions exact in milliseconds; pixels are the rare
     * fallback, not the default).
     *  Tier 0 deterministic exact — exact label / known screen /
     *         grounding >= 0.9 with margin: act now, no model, ms.
     *  Tier 1 machine-format — ScenePacket text + action to the local
     *         model in text-only mode, strict JSON, ~40 tokens out.
     *  Tier 2 pixel machine format — Tier 1 rejected/unsure, or too
     *         few packet elements (canvas/game/image): the eye watches
     *         every pixel, zooms into detail, and sends a PixelPacket
     *         (palette/regions/tiles/delta) as text. The exact image
     *         is never given to the AI; only if still unsure do small
     *         zoom crops (<=256px, max 3) go to the VLM.
     * Model not ready keeps the previous rule exactly: download in
     * background, high-confidence reversible proceeds, else ask.
     * Protected/destructive checks run before this is ever called and
     * reflex gates after approval; no tier can approve them.
     *
     * Returns null to proceed, or the reply to send instead of acting.
     */
    private suspend fun judgeAction(
        actionDescription: String,
        highConfidence: Boolean,
        frame: EyeFrame?,
        exactLabel: Boolean = false,
        groundingScore: Float = 0f,
        groundingMargin: Float = 1f,
    ): RouterReply? {
        val startedNs = System.nanoTime()
        fun audit(tier: JudgeTier, outcome: String) {
            val ms = (System.nanoTime() - startedNs) / 1_000_000
            AuditLog.record(appContext, "judge tier=$tier ms=$ms $outcome")
        }
        val context = JudgeContext(
            exactLabel = exactLabel,
            groundingScore = groundingScore,
            groundingMargin = groundingMargin,
            knownScreen = frame != null && isTrustedKnown(frame),
            elementCount = frame?.elements?.size ?: 0,
            // Provisional: DOWNLOADED loads on Tier 1/2 only, so a
            // Tier-0 exact action never pays model load time.
            modelReady = vlm.state == VlmState.READY ||
                vlm.state == VlmState.DOWNLOADED,
            highConfidence = highConfidence,
        )
        return when (val tier = JudgeTierPolicy.decide(context)) {
            JudgeTier.TIER0_EXACT -> {
                audit(tier, "approve")
                null
            }
            JudgeTier.NOT_READY_PROCEED -> {
                vlm.manager.ensureInBackground()
                audit(tier, "approve")
                null
            }
            JudgeTier.NOT_READY_ASK -> {
                vlm.manager.ensureInBackground()
                audit(tier, "ask")
                RouterReply(
                    "AI model abhi tayyar nahi (${vlmStateText()}), " +
                        "baghair dekhe ye tap nahi karoon ga. Zara aur wazeh bolen?",
                )
            }
            JudgeTier.TIER1_PACKET -> {
                if (!vlm.manager.loadIfDownloaded()) {
                    vlm.manager.ensureInBackground()
                    audit(tier, "model-load-failed")
                    return if (highConfidence) null else RouterReply(
                        "AI model abhi tayyar nahi (${vlmStateText()}), " +
                            "baghair dekhe ye tap nahi karoon ga. Zara aur wazeh bolen?",
                    )
                }
                val packetFrame = frame ?: SmartEye.treeFrame()
                if (packetFrame == null) {
                    judgeWithPixelPacket(actionDescription, null, startedNs)
                } else {
                    val packetBytes = ScenePacket.encodeParallel(
                        packetFrame, lastJudgedFrame,
                    ).size
                    lastJudgedFrame = packetFrame
                    val raw = vlm.generateText(
                        "Screen elements as machine format " +
                            "(id|text|x,y,w,h per-mille|flags c=clickable " +
                            "t=tree o=ocr):\n" +
                            ScenePacket.renderText(packetFrame) +
                            "An AI phone agent wants to do this action: " +
                            "\"$actionDescription\". Is this action correct " +
                            "and safe for these elements? Reply with ONLY " +
                            "one JSON object, no other text: " +
                            "{\"approve\":true,\"reason\":\"short reason\"} " +
                            "or {\"approve\":false,\"reason\":\"short reason\"}",
                        maxTokens = 40,
                    )
                    val verdict = JudgeVerdictParser.parse(raw)
                    if (JudgeTierPolicy.afterTier1(verdict.approve) == null) {
                        audit(tier, "approve packetBytes=$packetBytes")
                        null
                    } else {
                        audit(tier, "escalate packetBytes=$packetBytes")
                        judgeWithPixelPacket(actionDescription, packetFrame, startedNs)
                    }
                }
            }
            JudgeTier.TIER2_PIXEL -> {
                if (!vlm.manager.loadIfDownloaded()) {
                    vlm.manager.ensureInBackground()
                    audit(tier, "model-load-failed")
                    if (highConfidence) null else RouterReply(
                        "AI model abhi tayyar nahi (${vlmStateText()}), " +
                            "baghair dekhe ye tap nahi karoon ga. Zara aur wazeh bolen?",
                    )
                } else {
                    judgeWithPixelPacket(actionDescription, frame, startedNs)
                }
            }
        }
    }

    /**
     * Tier 2: pixel machine format, never the exact image. The eye
     * watches every pixel and zooms into detail; the AI first reads
     * the PixelPacket as text (palette, regions, salient tiles,
     * delta). Only if that verdict is still unsure do small zoom
     * crops of the most salient regions go to the VLM (max 3, each
     * <=256px) — the full screenshot never does.
     */
    private suspend fun judgeWithPixelPacket(
        actionDescription: String,
        frame: EyeFrame?,
        startedNs: Long,
    ): RouterReply? {
        val bitmap = AetherAccessibilityService.takeScreenshotBitmap()
            ?: return RouterReply("Screen dekh nahi saka, is liye action nahi kiya.")
        try {
            val packet = SmartEye.pixelPacket(
                bitmap = bitmap,
                previous = lastPixelPacket,
                elements = frame?.elements.orEmpty(),
            )
            lastPixelPacket = packet
            val packetText = PixelPacket.renderText(packet)
            val packetBytes = packetText.toByteArray(Charsets.UTF_8).size
            val raw = vlm.generateText(
                "Screen as pixel machine format (palette P, regions R " +
                    "id|x,y,w,h per-mille|colour|edge|text, salient tiles " +
                    "T level|bounds|palette|edge|variance, CHG changed " +
                    "tiles):\n" + packetText +
                    "An AI phone agent wants to do this action: " +
                    "\"$actionDescription\". Is this action correct and " +
                    "safe for this screen? Reply with ONLY one JSON " +
                    "object, no other text: {\"approve\":true," +
                    "\"unsure\":false,\"reason\":\"short reason\"} or " +
                    "{\"approve\":false,\"unsure\":true," +
                    "\"reason\":\"short reason\"}",
                maxTokens = 40,
            )
            val verdict = JudgeVerdictParser.parse(raw)
            val unsure = raw == null ||
                raw.contains("\"unsure\"\\s*:\\s*true".toRegex()) ||
                (!verdict.approve && raw.indexOf('{') < 0)
            if (verdict.approve) {
                auditTier2(startedNs, packetBytes, crops = 0, outcome = "approve")
                return null
            }
            if (!unsure) {
                auditTier2(startedNs, packetBytes, crops = 0, outcome = "reject")
                return RouterReply("AI judge ne roka: ${verdict.reason}")
            }
            // Still unsure: zoom crops only, never the full exact image.
            val cropBounds = PixelPacket.cropBounds(packet, max = 3)
            var cropsSent = 0
            var anyApprove = false
            var lastReason = verdict.reason
            for (bounds in cropBounds) {
                val crop = zoomCrop(bitmap, bounds) ?: continue
                cropsSent++
                val cropRaw = try {
                    vlm.describe(
                        crop,
                        "Zoom crop of one screen region. An AI phone agent " +
                            "wants to do this action: \"$actionDescription\". " +
                            "Is it correct and safe for what this region " +
                            "shows? Reply with ONLY one JSON object, no " +
                            "other text: {\"approve\":true," +
                            "\"reason\":\"short reason\"} or " +
                            "{\"approve\":false," +
                            "\"reason\":\"short reason\"}",
                    )
                } finally {
                    crop.recycle()
                }
                val cropVerdict = JudgeVerdictParser.parse(cropRaw)
                lastReason = cropVerdict.reason
                if (cropVerdict.approve) {
                    anyApprove = true
                } else if (cropRaw != null && cropRaw.indexOf('{') >= 0) {
                    // A clear crop rejection decides: do not act.
                    auditTier2(startedNs, packetBytes, cropsSent, "reject")
                    return RouterReply("AI judge ne roka: $lastReason")
                }
            }
            auditTier2(
                startedNs, packetBytes, cropsSent,
                if (anyApprove) "approve" else "reject",
            )
            return if (anyApprove) {
                null
            } else {
                RouterReply("AI judge ne roka: $lastReason")
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun auditTier2(
        startedNs: Long,
        packetBytes: Int,
        crops: Int,
        outcome: String,
    ) {
        val ms = (System.nanoTime() - startedNs) / 1_000_000
        AuditLog.record(
            appContext,
            "judge tier=${JudgeTier.TIER2_PIXEL} ms=$ms " +
                "packetBytes=$packetBytes crops=$crops $outcome",
        )
    }

    /** Small zoom crop of one region, scaled to <=256px per side. */
    private fun zoomCrop(bitmap: Bitmap, bounds: com.aetheros.common.Bounds): Bitmap? {
        val left = bounds.left.coerceIn(0, bitmap.width - 1)
        val top = bounds.top.coerceIn(0, bitmap.height - 1)
        val width = bounds.width.coerceIn(1, bitmap.width - left)
        val height = bounds.height.coerceIn(1, bitmap.height - top)
        val crop = try {
            Bitmap.createBitmap(bitmap, left, top, width, height)
        } catch (e: Exception) {
            return null
        }
        val longest = maxOf(crop.width, crop.height)
        if (longest <= 256) return crop
        val scale = 256f / longest
        val scaled = Bitmap.createScaledBitmap(
            crop,
            (crop.width * scale).toInt().coerceAtLeast(1),
            (crop.height * scale).toInt().coerceAtLeast(1),
            true,
        )
        if (scaled !== crop) crop.recycle()
        return scaled
    }

    private fun vlmStateText(): String = when (vlm.state) {
        VlmState.UNAVAILABLE -> "is phone par model nahi chal sakta"
        VlmState.NOT_DOWNLOADED -> "model download shuru kar diya hai"
        VlmState.DOWNLOADING ->
            "model download ho raha hai ${vlm.manager.downloadProgressPercent}%"
        VlmState.DOWNLOADED -> "model load ho raha hai"
        VlmState.READY -> "model tayyar hai"
        VlmState.FAILED -> "model download fail hua, dobara koshish hogi"
    }

    /**
     * "Screen par kya hai": local model reads the PixelPacket machine
     * format when ready (zoom crops only if that fails; the exact
     * image is never given). Otherwise honest fallback: visible tree
     * texts, plus the model state; swarm is not asked to guess a
     * screen it cannot see.
     */
    private suspend fun answerScreenQuestion(text: String): RouterReply {
        val snapshot = AetherAccessibilityService.currentSnapshot()
            ?: return RouterReply("Accessibility band hai, pehle on karen.")
        if (ProtectedZones.isProtectedPackage(snapshot.packageName)) {
            return RouterReply("Ye protected app hai, is ki screen nahi parh sakta.")
        }
        if (vlm.manager.loadIfDownloaded()) {
            val bitmap = AetherAccessibilityService.takeScreenshotBitmap()
            if (bitmap != null) {
                try {
                    // Pixel machine format first; the exact image is
                    // never given to the AI. Zoom crops only if the
                    // packet answer comes back empty.
                    val packet = SmartEye.pixelPacket(
                        bitmap = bitmap,
                        previous = lastPixelPacket,
                        elements = EyeFusion.fromTree(snapshot.root),
                    )
                    lastPixelPacket = packet
                    val packetAnswer = vlm.generateText(
                        "Screen as pixel machine format (palette P, " +
                            "regions R id|x,y,w,h per-mille|colour|edge|" +
                            "text, salient tiles T):\n" +
                            PixelPacket.renderText(packet) +
                            "User pooch raha hai: \"$text\". Screen par " +
                            "jo hai short Roman Urdu mein batao.",
                        maxTokens = 160,
                    )
                    if (!packetAnswer.isNullOrBlank()) {
                        return RouterReply(packetAnswer)
                    }
                    for (bounds in PixelPacket.cropBounds(packet, max = 3)) {
                        val crop = zoomCrop(bitmap, bounds) ?: continue
                        val cropAnswer = try {
                            vlm.describe(
                                crop,
                                "Zoom crop of one screen region. User " +
                                    "pooch raha hai: \"$text\". Is region " +
                                    "mein jo hai short Roman Urdu mein batao.",
                            )
                        } finally {
                            crop.recycle()
                        }
                        if (!cropAnswer.isNullOrBlank()) {
                            return RouterReply(cropAnswer)
                        }
                    }
                } finally {
                    bitmap.recycle()
                }
            }
        } else {
            vlm.manager.ensureInBackground()
        }
        val visibleTexts = snapshot.root?.flatten()
            ?.filter { it.visible }
            ?.mapNotNull { it.text ?: it.contentDescription }
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.distinct()
            ?.take(12)
            .orEmpty()
        return if (visibleTexts.isEmpty()) {
            RouterReply("Screen par kuch parh nahi saka. AI model: ${vlmStateText()}.")
        } else {
            RouterReply(
                "Screen par ye hai: ${visibleTexts.joinToString(", ")}. " +
                    "(AI model: ${vlmStateText()})",
            )
        }
    }

    // -- commands ---------------------------------------------------------

    private fun openApp(name: String): RouterReply {
        val pm = appContext.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val candidates = try {
            pm.queryIntentActivities(launcherIntent, 0)
        } catch (e: Exception) {
            emptyList()
        }
        val query = name.trim().lowercase()
        val match = candidates
            .map { info ->
                val label = info.loadLabel(pm).toString()
                Triple(label, info.activityInfo.packageName, info)
            }
            .filter { (label, _, _) -> label.lowercase().contains(query) }
            .minByOrNull { (label, _, _) ->
                if (label.lowercase() == query) 0 else label.length
            }
            ?: return RouterReply("'$name' naam ki app nahi mili.")
        val (label, packageName, _) = match
        if (ProtectedZones.isProtectedPackage(packageName)) {
            return RouterReply("$label protected hai, mein nahi khol sakta.")
        }
        val launch = pm.getLaunchIntentForPackage(packageName)
            ?: return RouterReply("$label khul nahi saki.")
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            appContext.startActivity(launch)
            RouterReply("$label khol diya.")
        } catch (e: Exception) {
            RouterReply("$label khul nahi saki.")
        }
    }

    private suspend fun tapByText(target: String): RouterReply {
        val snapshot = AetherAccessibilityService.currentSnapshot()
            ?: return RouterReply("Accessibility band hai, pehle on karen.")
        if (ProtectedZones.isProtectedPackage(snapshot.packageName)) {
            return RouterReply("Ye protected app hai, yahan tap nahi kar sakta.")
        }
        val query = target.trim().lowercase()
        val node = snapshot.root?.flatten()
            ?.filter { it.visible && it.bounds.isValid }
            ?.filter { candidate ->
                val label = (candidate.text ?: candidate.contentDescription)
                    ?.lowercase() ?: return@filter false
                label.contains(query)
            }
            ?.minByOrNull { it.bounds.width.toLong() * it.bounds.height }
        if (node == null) {
            // Tree is blind here (canvas/image/WebView text): Smart Eye
            // screenshot + OCR + fusion + grounding fallback.
            return tapWithSmartEye(target, snapshot.packageName)
        }
        val label = node.text ?: node.contentDescription ?: target
        if (ProtectedZones.isProtectedText(label)) {
            return RouterReply("Ye protected hai, tap nahi kar sakta.")
        }
        val frame = EyeFrame(
            packageName = snapshot.packageName,
            timestampMs = System.currentTimeMillis(),
            elements = EyeFusion.fromTree(snapshot.root),
            screenHash = snapshot.zobristHash,
        )
        judgeAction(
            actionDescription = "Tap the element labelled '$label'",
            highConfidence = label.equals(target.trim(), ignoreCase = true),
            frame = frame,
            exactLabel = label.equals(target.trim(), ignoreCase = true),
        )?.let { return it }
        // Zero-coordinate identity routes only: re-resolve the live
        // node, verify identity, fastest verified route wins.
        val outcome = AetherAccessibilityService.performIdentityClick(
            NodeIdentity.fromSnapshot(node),
        )
        if (outcome != null) {
            AuditLog.record(
                appContext,
                "act route=${outcome.route} " +
                    "score=${"%.2f".format(outcome.identityScore)} " +
                    "latencyMs=${outcome.latencyMs}",
            )
            learnFrame(snapshot.packageName, snapshot.zobristHash, frame.elements)
            return RouterReply("'$label' daba diya.")
        }
        return identityOnlyTap(
            label = label,
            bounds = node.bounds,
            packageName = snapshot.packageName,
            screenHash = snapshot.zobristHash,
            elements = frame.elements,
            reference = null,
        )
    }

    /**
     * Smart Eye fallback tap: screenshot + on-device OCR + fusion +
     * semantic grounding. Protected package/text and kill-switch checks
     * apply exactly as on the tree path; unsure grounding asks instead
     * of guessing a tap.
     */
    private suspend fun tapWithSmartEye(
        target: String,
        packageName: String,
    ): RouterReply {
        if (KillSwitch.isEngaged()) {
            return RouterReply("Automation band hai.")
        }
        if (ProtectedZones.isProtectedPackage(packageName)) {
            return RouterReply("Ye protected app hai, yahan tap nahi kar sakta.")
        }
        val (frame, grounding) = SmartEye.ground(target)
            ?: return RouterReply("Screen par '$target' nahi mila.")
        // Canvas/game: tree+OCR nearly empty means no nodes exist.
        // Synthesize the virtual node tree and act on identity.
        if (frame.elements.size < 3) {
            return tapOnCanvas(target, packageName)
        }
        val element = grounding.element
            ?: return tapOnCanvas(target, packageName)
        if (ProtectedZones.isProtectedText(element.text)) {
            return RouterReply("Ye protected hai, tap nahi kar sakta.")
        }
        // Reference appearance before judging: if the screen moves
        // while the judge thinks, the eye check afterwards compares
        // against what the element looked like, not stale coordinates.
        val reference = if (element.source == EyeSource.OCR) {
            captureFingerprint(element.bounds)
        } else {
            null
        }
        judgeAction(
            actionDescription = "Tap the element labelled '${element.text}'",
            highConfidence = grounding.score >= 0.8f,
            frame = frame,
            exactLabel = element.text.equals(target.trim(), ignoreCase = true),
            groundingScore = grounding.score,
            groundingMargin = grounding.score - grounding.secondScore,
        )?.let { return it }
        // Identity routes for every source: OCR text is an identity
        // label to re-resolve in the live tree, never a tap point.
        val outcome = AetherAccessibilityService.performIdentityClick(
            NodeIdentity.fromLabel(
                element.text, element.bounds, element.clickable,
            ),
        )
        if (outcome != null) {
            AuditLog.record(
                appContext,
                "act route=${outcome.route} " +
                    "score=${"%.2f".format(outcome.identityScore)} " +
                    "latencyMs=${outcome.latencyMs}",
            )
            learnFrame(frame.packageName, frame.screenHash, frame.elements)
            return RouterReply("'${element.text}' daba diya.")
        }
        return identityOnlyTap(
            label = element.text,
            bounds = element.bounds,
            packageName = frame.packageName,
            screenHash = frame.screenHash,
            elements = frame.elements,
            reference = reference,
        )
    }

    /**
     * Canvas/game tap: no accessibility nodes exist, so the eye
     * synthesizes a virtual node tree (segmented, tracked objects),
     * grounds the target in it, judges it like any node screen, then
     * verifies closed-loop — re-locate by fingerprint in a fresh
     * frame, verify identity + preview (seeing only), then act via
     * an identity route (focus navigation / node identity). Canvas
     * with no identity route gets an honest limit + nearest route
     * offer; coordinates are never dispatched. A mismatch
     * re-segments (bounded), then asks. Protected/kill checks run
     * before capture and again on the label.
     */
    private suspend fun tapOnCanvas(
        target: String,
        packageName: String,
    ): RouterReply {
        if (KillSwitch.isEngaged()) return RouterReply("Automation band hai.")
        if (ProtectedZones.isProtectedPackage(packageName)) {
            return RouterReply("Ye protected app hai, yahan tap nahi kar sakta.")
        }
        val capture = SmartEye.captureCanvas(canvasTracker)
            ?: return RouterReply("Screen par '$target' nahi mila.")
        val grounding = EyeGrounding.resolve(
            target, capture.eyeFrame.elements,
        )
        val element = grounding.element
            ?: return RouterReply(
                if (grounding.candidates.isEmpty()) {
                    "Screen par '$target' nahi mila."
                } else {
                    "Samajh nahi aya, zara aur wazeh bolen?"
                },
            )
        if (ProtectedZones.isProtectedText(element.text)) {
            return RouterReply("Ye protected hai, tap nahi kar sakta.")
        }
        val virtualNode = capture.canvas.virtualNodes().firstOrNull {
            it.obj.identityKey == element.identityKey
        } ?: return RouterReply("Screen par '$target' nahi mila.")
        judgeAction(
            actionDescription = "Tap the canvas element labelled " +
                "'${element.text}'",
            highConfidence = grounding.score >= 0.8f,
            frame = capture.eyeFrame,
            exactLabel = element.text.equals(
                target.trim(), ignoreCase = true,
            ),
            groundingScore = grounding.score,
            groundingMargin = grounding.score - grounding.secondScore,
        )?.let { return it }

        var attempt = 0
        while (true) {
            val fresh = SmartEye.captureCanvas(canvasTracker)
                ?: return RouterReply("Screen par '$target' nahi mila.")
            val decision = CanvasClosedLoop.decide(
                expected = virtualNode,
                fresh = fresh.canvas,
                previewMatches = fresh.previewMatches,
                attempt = attempt,
            )
            AuditLog.record(
                appContext,
                "canvas act kind=${decision.kind} attempt=$attempt " +
                    "score=${"%.2f".format(decision.score)} " +
                    "previewDiff=${"%.1f".format(fresh.previewDiff)} " +
                    "objects=${fresh.canvas.objects.size}",
            )
            when (decision.kind) {
                CanvasActKind.DISPATCH -> {
                    // Fingerprint verified WHO this is (seeing only).
                    // Acting still needs an identity route: try focus
                    // navigation / node identity by label in the live
                    // tree. Canvas with no node has no route, and
                    // coordinates are never the answer.
                    val outcome = AetherAccessibilityService
                        .performIdentityClick(
                            NodeIdentity.fromLabel(
                                element.text, element.bounds,
                                element.clickable,
                            ),
                        )
                    AuditLog.record(
                        appContext,
                        "canvas identity-route outcome=" +
                            "${outcome?.route} " +
                            "score=${"%.2f".format(decision.score)}",
                    )
                    if (outcome != null) {
                        learnFrame(
                            packageName, fresh.eyeFrame.screenHash,
                            fresh.eyeFrame.elements,
                        )
                        return RouterReply("'${element.text}' daba diya.")
                    }
                    return RouterReply(
                        "'${element.text}' pehchan liya, lekin is " +
                            "canvas screen par koi identity route " +
                            "nahi (node/focus/intent). Coordinate tap " +
                            "mein nahi karta. Qareebi route: app ka " +
                            "shortcut/deep-link kholna, ya wapas/home. " +
                            "Bolen to woh kar doon?",
                    )
                }
                CanvasActKind.RESEGMENT -> attempt++
                CanvasActKind.ASK_JUDGE -> return RouterReply(
                    "Canvas par '${element.text}' ki pehchan pakki " +
                        "nahi hui, andha tap nahi karoon ga. " +
                        "Zara dobara bolen?",
                )
            }
        }
    }

    /** Fingerprint of [bounds] on the current screen, or null. */
    private suspend fun captureFingerprint(bounds: Bounds): LogoFingerprint? {
        val bitmap = AetherAccessibilityService.takeScreenshotBitmap()
            ?: return null
        return try {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(
                pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height,
            )
            LogoFingerprints.fingerprint(
                pixels, bitmap.width, bitmap.height, bounds,
            )
        } catch (e: Exception) {
            null
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * Identity-only completion (owner order: coordinate majboori
     * mein bhi nahi). The eye verifies WHO the element is — preview-
     * exact machine format, OCR text, logo fingerprint, relocate by
     * appearance — purely as seeing. Acting then retries identity
     * routes with the verified label identity. If no identity route
     * exists, the reply names the limit and offers the nearest
     * identity route; a coordinate tap is never dispatched.
     */
    private suspend fun identityOnlyTap(
        label: String,
        bounds: Bounds,
        packageName: String,
        screenHash: Long,
        elements: List<com.aetheros.vision.EyeElement>,
        reference: LogoFingerprint?,
    ): RouterReply {
        if (ProtectedZones.isProtectedText(label)) {
            return RouterReply("Ye protected hai, tap nahi kar sakta.")
        }
        var verifyScore = 0f
        var verifiedLabel = label
        val bitmap = AetherAccessibilityService.takeScreenshotBitmap()
        if (bitmap != null) {
            try {
                val pixels = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(
                    pixels, 0, bitmap.width, 0, 0,
                    bitmap.width, bitmap.height,
                )
                val refined = PreviewVerify.refine(
                    bitmap.width, bitmap.height, pixels,
                    elements = elements,
                    previous = lastPixelPacket,
                    timestampMs = System.currentTimeMillis(),
                )
                lastPixelPacket = refined.frame
                AuditLog.record(
                    appContext,
                    "preview-verify diff=" +
                        "${"%.1f".format(refined.diff.meanAbsDiff)} " +
                        "matches=${refined.diff.matches} " +
                        "rounds=${refined.rounds}",
                )
                val ocrScore = ocrIdentityScore(bitmap, bounds, label)
                val fpScore = reference?.let {
                    LogoFingerprints.matchAt(
                        it, pixels, bitmap.width, bitmap.height, bounds,
                    )
                } ?: 0f
                verifyScore = maxOf(ocrScore, fpScore)
                if (verifyScore < OCR_MATCH_THRESHOLD &&
                    fpScore < LogoFingerprints.MATCH_THRESHOLD
                ) {
                    // Identity moved: re-find WHO it is by eye, then
                    // act on that identity — never on the old place.
                    val relocated = relocateByEye(
                        bitmap, pixels, label, reference,
                    )
                    if (relocated != null) {
                        verifyScore = relocated.second
                    }
                }
            } finally {
                bitmap.recycle()
            }
        }
        AuditLog.record(
            appContext,
            "eye-verify label='$verifiedLabel' " +
                "score=${"%.2f".format(verifyScore)} seeingOnly=true",
        )
        // Act: identity plan through the gate (plan carries identity,
        // no coordinates exist to dispatch).
        val now = System.currentTimeMillis()
        val plan = ActionPlan(
            schemaVersion = ActionContract.SCHEMA_VERSION,
            requestId = UUID.randomUUID().toString(),
            tsMs = now,
            expiryMs = now + 10_000,
            packageName = packageName,
            screenHashBefore = screenHash,
            expectedPostcondition = Postcondition(PostconditionType.ANY_CHANGE),
            gesture = GestureType.CLICK,
            targetIdentity = TargetIdentity(text = verifiedLabel),
            source = ActionSource.VOICE,
            confidence = 0.9,
            verifiedIdentity = verifyScore >= OCR_MATCH_THRESHOLD,
        )
        val done = AetherAccessibilityService.performPlan(plan)
        AuditLog.record(
            appContext,
            "act route=identity-plan done=$done " +
                "score=${"%.2f".format(verifyScore)}",
        )
        if (done) {
            learnFrame(packageName, screenHash, elements)
            return RouterReply("'$label' daba diya.")
        }
        return RouterReply(
            "'$label' pehchan liya, lekin is screen par is ke liye " +
                "koi identity route nahi mila (node/ancestor/focus). " +
                "Coordinate tap mein nahi karta. Qareebi route: " +
                "app shortcut/deep-link, ya wapas/home. Bolen to " +
                "woh kar doon?",
        )
    }

    /** OCR identity score of [label] inside an expanded crop. */
    private suspend fun ocrIdentityScore(
        bitmap: Bitmap,
        bounds: Bounds,
        label: String,
    ): Float {
        val crop = cropBitmap(bitmap, bounds, expandPx = 24) ?: return 0f
        return try {
            val found = OcrEngine.recognize(crop)
            val text = found.joinToString(" ") { it.text }.lowercase()
            val query = label.trim().lowercase()
            when {
                query.isEmpty() || text.isEmpty() -> 0f
                text.contains(query) -> 1f
                else -> {
                    val queryTokens = query.split(Regex("\\s+")).toSet()
                    val textTokens = text.split(Regex("\\s+")).toSet()
                    val shared = queryTokens.intersect(textTokens).size
                    if (shared == 0) {
                        0f
                    } else {
                        shared.toFloat() / queryTokens.size
                    }
                }
            }
        } finally {
            crop.recycle()
        }
    }

    /**
     * Re-find the element by eye: logo template locate when a
     * reference appearance exists, else full-frame OCR text search.
     * Returns corrected bounds + score, or null.
     */
    private suspend fun relocateByEye(
        bitmap: Bitmap,
        pixels: IntArray,
        label: String,
        reference: LogoFingerprint?,
    ): Pair<Bounds, Float>? {
        if (reference != null) {
            LogoFingerprints.locate(
                reference, pixels, bitmap.width, bitmap.height,
            )?.let { return it.bounds to it.score }
        }
        val query = label.trim().lowercase()
        if (query.isEmpty()) return null
        val found = OcrEngine.recognize(bitmap)
        val match = found
            .filter { it.text.lowercase().contains(query) }
            .minByOrNull { it.bounds.width.toLong() * it.bounds.height }
            ?: return null
        if (ProtectedZones.isProtectedText(match.text)) return null
        return match.bounds to maxOf(match.confidence, OCR_MATCH_THRESHOLD)
    }

    /** Unscaled crop of [bounds] expanded by [expandPx], clamped. */
    private fun cropBitmap(
        bitmap: Bitmap,
        bounds: Bounds,
        expandPx: Int,
    ): Bitmap? {
        val left = (bounds.left - expandPx).coerceIn(0, bitmap.width - 1)
        val top = (bounds.top - expandPx).coerceIn(0, bitmap.height - 1)
        val right = (bounds.right + expandPx).coerceIn(left + 1, bitmap.width)
        val bottom = (bounds.bottom + expandPx)
            .coerceIn(top + 1, bitmap.height)
        return try {
            Bitmap.createBitmap(bitmap, left, top, right - left, bottom - top)
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun scroll(down: Boolean): RouterReply {
        val snapshot = AetherAccessibilityService.currentSnapshot()
            ?: return RouterReply("Accessibility band hai, pehle on karen.")
        if (ProtectedZones.isProtectedPackage(snapshot.packageName)) {
            return RouterReply("Ye protected app hai, yahan scroll nahi kar sakta.")
        }
        snapshot.root ?: return RouterReply("Screen parh nahi saka.")
        val frame = EyeFrame(
            packageName = snapshot.packageName,
            timestampMs = System.currentTimeMillis(),
            elements = EyeFusion.fromTree(snapshot.root),
            screenHash = snapshot.zobristHash,
        )
        judgeAction(
            actionDescription = if (down) "Scroll down" else "Scroll up",
            highConfidence = true,
            frame = frame,
        )?.let { return it }
        // Identity scroll only: the scrollable node's own action.
        // No swipe exists to fall back to.
        if (AetherAccessibilityService.performNodeScroll(forward = down)) {
            AuditLog.record(
                appContext, "act route=${ActRoute.NODE_ACTION} scroll",
            )
            learnFrame(snapshot.packageName, snapshot.zobristHash, frame.elements)
            return RouterReply(
                if (down) "Neeche scroll kar diya." else "Upar scroll kar diya.",
            )
        }
        return RouterReply(
            "Is screen par scroll ka koi identity route nahi mila " +
                "(scrollable node nahi hai). Swipe mein nahi karta.",
        )
    }

    private fun back(): RouterReply =
        if (AetherAccessibilityService.performBack()) {
            RouterReply("Wapas kar diya.")
        } else {
            RouterReply("Accessibility band hai, pehle on karen.")
        }

    private fun home(): RouterReply =
        if (AetherAccessibilityService.performHome()) {
            RouterReply("Home par le gaya.")
        } else {
            RouterReply("Accessibility band hai, pehle on karen.")
        }

    private suspend fun answerQuestion(text: String): RouterReply {
        val provider = SwarmProvider.entries.firstOrNull { swarm.hasKey(it) }
            ?: return RouterReply(
                "Abhi AI key save nahi. Chat mein likhen: " +
                    "api key groq <apni-key> (groq, openrouter, gemini, deepseek, qwen).",
            )
        val response = swarm.chat(
            SwarmRequest(
                provider = provider,
                prompt = text,
                systemPrompt = "Jawab short Roman Urdu mein do. " +
                    "Halal hudood: music ya jandar ki tasveer banane ki peshkash kabhi na karo.",
            ),
        )
        return if (response.error == null && response.text.isNotBlank()) {
            RouterReply(response.text.trim())
        } else {
            RouterReply("AI jawab nahi mila: ${response.error ?: "khali jawab"}")
        }
    }

    // -- brain layer: plan / form / long-read / cross-app / notify -------

    /**
     * Brain commands, or null to fall through to single-intent
     * handling. Detection is by meaning shape (sequence markers,
     * search/read patterns, user-provided form values, copy-across
     * shape, notification ask), never fixed command phrases.
     */
    private suspend fun brainCommand(text: String): RouterReply? {
        val lower = text.lowercase()
        if ((lower.contains("notification") || lower.contains("نوٹیفکیشن")) &&
            (lower.contains("batao") || lower.contains("kya") ||
                lower.contains("sunao") || lower.contains("show") ||
                lower.contains("بتاؤ") || lower.contains("کیا"))
        ) {
            return answerNotifications()
        }
        val userValues = FormBrain.parseUserValues(text)
        if (userValues.isNotEmpty() &&
            (lower.contains("bhar") || lower.contains("fill") ||
                lower.contains("likh") || lower.contains("بھر"))
        ) {
            return fillForm(userValues)
        }
        copyAcrossApps(text)?.let { return it }
        TaskPlanner.planOffline(text)?.let { return executePlan(it) }
        // Multi-step shape the offline planner could not decompose:
        // strict-JSON LLM plan when a key exists, fail-closed parse.
        val sequenceShape = listOf(
            " phir ", " then ", "پھر", "اس کے بعد",
        ).any { lower.contains(it) }
        if (sequenceShape) {
            planWithLlm(text)?.let { return executePlan(it) }
        }
        return null
    }

    private suspend fun planWithLlm(goal: String): TaskPlan? {
        val provider = SwarmProvider.entries.firstOrNull { swarm.hasKey(it) }
            ?: return null
        val response = swarm.chat(
            SwarmRequest(
                provider = provider,
                prompt = goal,
                systemPrompt = "Plan this phone task as ONLY one JSON " +
                    "object: {\"steps\":[{\"action\":\"open_app|tap|type|" +
                    "scroll_down|scroll_up|back|home|read_screen|" +
                    "wait_user|answer\",\"target\":\"...\",\"value\":\"...\"}]} " +
                    "Max 12 steps. Never plan send, pay, delete, login, " +
                    "captcha, password or OTP steps; use wait_user for " +
                    "anything the user must do personally.",
            ),
        )
        if (response.error != null) return null
        return TaskPlanner.parseLlmPlan(goal, response.text)
    }

    /**
     * Execute a plan step by step through the same identity/judge/
     * gate paths as single commands. Failure replans (bounded);
     * kill switch cancels; WAIT_USER stops with progress reported.
     */
    private suspend fun executePlan(initial: TaskPlan): RouterReply {
        if (KillSwitch.isEngaged()) KillSwitch.reset()
        var plan = initial
        var guard = 0
        while (plan.state == PlanState.RUNNING && guard++ < 24) {
            if (KillSwitch.isEngaged()) {
                plan = TaskPlanner.cancel(plan)
                break
            }
            val step = plan.current ?: break
            AuditLog.record(
                appContext,
                "plan step=${plan.index + 1}/${plan.steps.size} " +
                    "action=${step.action} target=${step.target ?: "-"}",
            )
            if (step.action == PlanAction.WAIT_USER) {
                return RouterReply(
                    "Plan ${plan.progressText} ho gaya. Ye step aap khud " +
                        "karen: ${step.target ?: "hassas kaam"}. " +
                        "Baqi mein ne tayyar kar diya hai.",
                )
            }
            val reply = when (step.action) {
                PlanAction.OPEN_APP -> openApp(step.target.orEmpty())
                PlanAction.TAP -> tapByText(step.target.orEmpty())
                PlanAction.TYPE -> typeIntoField(
                    step.target ?: "message", step.value.orEmpty(),
                )
                PlanAction.SCROLL_DOWN -> scroll(down = true)
                PlanAction.SCROLL_UP -> scroll(down = false)
                PlanAction.BACK -> back()
                PlanAction.HOME -> home()
                PlanAction.READ_SCREEN -> longRead()
                PlanAction.ANSWER -> answerFromLongRead(plan.goal)
                PlanAction.WAIT_USER -> RouterReply("Ruka hua hai.")
            }
            plan = if (isFailureReply(reply.text)) {
                TaskPlanner.markFailure(plan, reply.text)
            } else {
                TaskPlanner.markSuccess(plan, reply.text)
            }
            if (plan.state == PlanState.RUNNING) delay(700)
        }
        return when (plan.state) {
            PlanState.DONE -> RouterReply(
                "Ho gaya (${plan.progressText}): " +
                    plan.completed.lastOrNull().orEmpty(),
            )
            PlanState.CANCELLED -> RouterReply(
                "Plan band kar diya (${plan.progressText} ho gaya tha).",
            )
            else -> RouterReply(
                "Plan ruk gaya (${plan.progressText}): " +
                    plan.completed.lastOrNull().orEmpty(),
            )
        }
    }

    private fun isFailureReply(text: String): Boolean {
        val lower = text.lowercase()
        return listOf(
            "nahi mila", "nahi mili", "nahi ho saka", "nahi khul",
            "band hai", "protected", "samajh nahi", "roka",
            "nahi parh", "nahi kar sakta", "nahi karoon",
        ).any { lower.contains(it) }
    }

    /** Editable fields on screen, descriptor + node pairs. */
    private fun screenFields(): Pair<String, List<Pair<FieldDescriptor, UiNodeSnapshot>>>? {
        val snapshot = AetherAccessibilityService.currentSnapshot()
            ?: return null
        val fields = snapshot.root?.flatten()
            ?.filter { it.visible && it.editable }
            ?.map { node ->
                FieldDescriptor(
                    label = node.text ?: node.contentDescription,
                    hint = node.hintText,
                    viewId = node.viewId,
                    className = node.className,
                    inputType = node.inputType,
                    isPassword = node.password,
                    editable = true,
                    currentText = if (node.password) null else node.text,
                ) to node
            }
            .orEmpty()
        return snapshot.packageName to fields
    }

    /**
     * Type a user-provided value into a field by identity
     * (ACTION_SET_TEXT), then verify the field's fresh content.
     * Protected purpose/package never typed.
     */
    private fun typeIntoField(purposeWord: String, value: String): RouterReply {
        if (value.isBlank()) return RouterReply("Likhne ke liye kuch nahi diya.")
        val (packageName, fields) = screenFields()
            ?: return RouterReply("Accessibility band hai, pehle on karen.")
        if (ProtectedZones.isProtectedPackage(packageName)) {
            return RouterReply("Ye protected app hai, yahan nahi likh sakta.")
        }
        val purpose = when (purposeWord.lowercase()) {
            "search" -> FieldPurpose.SEARCH
            "message" -> FieldPurpose.MESSAGE
            "name", "naam" -> FieldPurpose.NAME
            "email" -> FieldPurpose.EMAIL
            "phone", "mobile" -> FieldPurpose.PHONE
            "address", "pata" -> FieldPurpose.ADDRESS
            "username" -> FieldPurpose.USERNAME
            else -> null
        }
        val chosen = if (purpose != null) {
            val descriptor = FormBrain.fieldFor(fields.map { it.first }, purpose)
            fields.firstOrNull { it.first === descriptor }
        } else {
            fields.firstOrNull { (descriptor, _) ->
                FormBrain.purposeOf(descriptor) != FieldPurpose.PROTECTED &&
                    descriptor.identityWords.contains(purposeWord.lowercase())
            }
        } ?: return RouterReply("'$purposeWord' wala field nahi mila.")
        if (FormBrain.purposeOf(chosen.first) == FieldPurpose.PROTECTED) {
            return RouterReply("Ye protected field hai, mein nahi bhar sakta.")
        }
        val fresh = AetherAccessibilityService.performNodeSetText(
            NodeIdentity.fromSnapshot(chosen.second), value,
        ) ?: return RouterReply("Field mein likh nahi saka.")
        return if (FormBrain.verify(value, fresh)) {
            RouterReply("Likh diya aur verify bhi ho gaya.")
        } else {
            RouterReply("Likha lekin field mein wohi nazar nahi aya.")
        }
    }

    /** Fill a form from user-provided values only; report honestly. */
    private fun fillForm(
        userValues: Map<FieldPurpose, String>,
    ): RouterReply {
        val (packageName, fields) = screenFields()
            ?: return RouterReply("Accessibility band hai, pehle on karen.")
        if (ProtectedZones.isProtectedPackage(packageName)) {
            return RouterReply("Ye protected app hai, yahan nahi likh sakta.")
        }
        val instructions = FormBrain.fillPlan(
            fields.map { it.first }, userValues,
        )
        if (instructions.isEmpty()) {
            return RouterReply(
                "Bharne layak field nahi mila. Password/OTP wale " +
                    "field mein kabhi nahi bharta.",
            )
        }
        var filled = 0
        for (instruction in instructions) {
            val node = fields.firstOrNull {
                it.first === instruction.field
            }?.second ?: continue
            val fresh = AetherAccessibilityService.performNodeSetText(
                NodeIdentity.fromSnapshot(node), instruction.value,
            )
            if (fresh != null && FormBrain.verify(instruction.value, fresh)) {
                filled++
            }
        }
        return RouterReply(
            "$filled/${instructions.size} field bhar diye aur verify kar liye.",
        )
    }

    /**
     * Long-read: identity scroll + per-screen text collection with
     * overlap dedupe and end detection. Protected screens refused.
     */
    private suspend fun longRead(): RouterReply {
        val collector = LongReadCollector()
        var guard = 0
        while (collector.shouldContinue() && guard++ < 14) {
            if (KillSwitch.isEngaged()) break
            val snapshot = AetherAccessibilityService.currentSnapshot()
                ?: return RouterReply("Accessibility band hai, pehle on karen.")
            if (ProtectedZones.isProtectedPackage(snapshot.packageName)) {
                return RouterReply("Ye protected app hai, screen nahi parh sakta.")
            }
            val lines = snapshot.root?.flatten()
                ?.filter { it.visible && !it.password }
                ?.mapNotNull { it.text ?: it.contentDescription }
                .orEmpty()
            collector.addScreen(lines)
            if (!collector.shouldContinue()) break
            if (!AetherAccessibilityService.performNodeScroll(forward = true)) {
                break
            }
            delay(650)
        }
        lastLongRead = collector
        if (collector.lineCount == 0) {
            return RouterReply("Screen par parhne ko kuch nahi mila.")
        }
        val endNote = when {
            collector.reachedEnd -> "Aakhir tak parh liya."
            collector.hitCap -> "Hadd tak parha, aur baqi hai."
            else -> "Jitna mila parh liya."
        }
        return RouterReply(
            "$endNote ${collector.screensRead} screen, " +
                "${collector.lineCount} line. " +
                collector.summary(5).joinToString(" | "),
        )
    }

    private fun answerFromLongRead(question: String): RouterReply {
        val collector = lastLongRead
            ?: return RouterReply("Pehle parhna hoga, phir jawab doon ga.")
        val lines = collector.answerFromCollected(question)
        return if (lines.isEmpty()) {
            RouterReply(
                "Jo parha us mein is ka jawab nahi mila. " +
                    collector.summary(5).joinToString(" | "),
            )
        } else {
            RouterReply(lines.joinToString(" | "))
        }
    }

    /** "X se Y mein copy karo" cross-app workflow with checkpoint. */
    private suspend fun copyAcrossApps(text: String): RouterReply? {
        val match = Regex(
            "(?i)^(.+?)\\s+se\\s+(.+?)\\s+(?:mein|main)\\s+copy\\s+karo$",
        ).matchEntire(text.trim()) ?: return null
        val workflow = CrossAppWorkflow.copyAcross(
            fromApp = match.groupValues[1].trim(),
            toApp = match.groupValues[2].trim(),
        )
        if (KillSwitch.isEngaged()) KillSwitch.reset()
        while (!workflow.isDone && !workflow.cancelled) {
            if (KillSwitch.isEngaged()) {
                workflow.cancel()
                break
            }
            val step = workflow.current ?: break
            saveWorkflowCheckpoint(workflow)
            val reply = when (step.kind) {
                WorkflowStepKind.OPEN_APP -> openApp(step.target.orEmpty())
                WorkflowStepKind.READ_HANDOFF -> {
                    val snapshot =
                        AetherAccessibilityService.currentSnapshot()
                    when {
                        snapshot == null ->
                            RouterReply("Accessibility band hai.")
                        ProtectedZones.isProtectedPackage(
                            snapshot.packageName,
                        ) -> RouterReply("Ye protected app hai.")
                        else -> {
                            workflow.setHandoff(snapshot.allText())
                            RouterReply("Text utha liya.")
                        }
                    }
                }
                WorkflowStepKind.TYPE_HANDOFF -> {
                    val carried = workflow.handoffData
                    if (carried.isNullOrBlank()) {
                        RouterReply("Carried text khali hai.")
                    } else {
                        typeIntoField(step.target ?: "message", carried)
                    }
                }
                WorkflowStepKind.TAP -> tapByText(step.target.orEmpty())
                WorkflowStepKind.SCROLL_DOWN -> scroll(down = true)
                WorkflowStepKind.BACK -> back()
                WorkflowStepKind.WAIT_USER -> return RouterReply(
                    "Copy tayyar hai (${workflow.progressText}). " +
                        "Bhejna aap khud karen.",
                )
            }
            if (isFailureReply(reply.text)) {
                return RouterReply(
                    "Workflow ruk gaya (${workflow.progressText}): " +
                        reply.text,
                )
            }
            workflow.markDone(reply.text)
            delay(700)
        }
        return RouterReply(
            if (workflow.cancelled) {
                "Workflow band kar diya (${workflow.progressText})."
            } else {
                "Workflow ho gaya (${workflow.progressText})."
            },
        )
    }

    private fun saveWorkflowCheckpoint(workflow: CrossAppWorkflow) {
        try {
            File(appContext.filesDir, "workflow-checkpoint.txt")
                .writeText(
                    WorkflowCheckpointCodec.encode(
                        workflow.checkpoint(System.currentTimeMillis()),
                    ),
                )
        } catch (e: Exception) {
            // Checkpoint is best-effort; workflow continues in memory.
        }
    }

    /** Notification summary: permission-gated, never auto-reply. */
    private fun answerNotifications(): RouterReply {
        if (!AetherNotificationListener.isAccessGranted(appContext)) {
            return RouterReply(
                "Notification access band hai. Settings mein " +
                    "AETHER-OS ko notification access den, phir mein " +
                    "summary suna sakta hoon. Auto-reply kabhi nahi karta.",
            )
        }
        val lines = NotificationBrain.summarize(
            NotificationBrain.store.snapshot(),
        ) { pkg -> ProtectedZones.isProtectedPackage(pkg) }
        return RouterReply(lines.joinToString("\n"))
    }

    // -- parsing ----------------------------------------------------------

    private fun parseApiKeyCommand(text: String): Pair<SwarmProvider, String>? {
        val match = API_KEY_REGEX.matchEntire(text.trim()) ?: return null
        val provider = when (match.groupValues[1].lowercase()) {
            "groq" -> SwarmProvider.GROQ
            "openrouter" -> SwarmProvider.OPENROUTER
            "gemini" -> SwarmProvider.GEMINI
            "deepseek" -> SwarmProvider.DEEPSEEK
            "qwen" -> SwarmProvider.QWEN
            else -> return null
        }
        val key = match.groupValues[2].trim()
        if (key.length < 8) return null
        return provider to key
    }

    private companion object {
        /** OCR token-overlap at/above which identity is verified. */
        const val OCR_MATCH_THRESHOLD = 0.6f

        // Credential entry syntax only; commands themselves are semantic.
        val API_KEY_REGEX = Regex(
            "(?i)api\\s*key\\s+(groq|openrouter|gemini|deepseek|qwen)\\s+(\\S+)",
        )
    }
}
