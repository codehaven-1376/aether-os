package com.aetheros.app.chat

import android.content.Context
import android.content.Intent
import com.aetheros.common.ActionContract
import com.aetheros.common.ActionPlan
import com.aetheros.common.ActionSource
import com.aetheros.common.GestureType
import com.aetheros.common.Postcondition
import com.aetheros.common.PostconditionType
import com.aetheros.common.ProtectedZones
import com.aetheros.reflex.AetherAccessibilityService
import com.aetheros.reflex.KillSwitch
import com.aetheros.swarm.SwarmClient
import com.aetheros.swarm.SwarmProvider
import com.aetheros.swarm.SwarmRequest
import com.aetheros.vision.SmartEye
import java.util.UUID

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
                    "scroll_up|destructive|question\",\"target\":\"app name " +
                    "or tap text or empty\",\"confidence\":0.0} " +
                    "stop = user wants automation/activity to stop, in any " +
                    "words. destructive = delete, pay, send money/message. " +
                    "question = asking for information, not a phone action.",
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
                else -> return null
            }
            val confidence = json.optDouble("confidence", 0.0).toFloat()
            SemanticResult(
                intent = intent,
                target = json.optString("target").trim().takeIf { it.isNotEmpty() },
                confidence = confidence,
                needsClarification = confidence < 0.55f &&
                    intent != SemanticIntent.QUESTION,
            )
        } catch (e: Exception) {
            null
        }
    }

    /** Redacts an API-key command so the key is never stored or shown. */
    fun redactForStorage(text: String): String {
        val parsed = parseApiKeyCommand(text.trim()) ?: return text
        return "api key ${parsed.first.name.lowercase()} •••"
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
        val now = System.currentTimeMillis()
        val plan = ActionPlan(
            schemaVersion = ActionContract.SCHEMA_VERSION,
            requestId = UUID.randomUUID().toString(),
            tsMs = now,
            expiryMs = now + 10_000,
            packageName = snapshot.packageName,
            screenHashBefore = snapshot.zobristHash,
            expectedPostcondition = Postcondition(PostconditionType.ANY_CHANGE),
            gesture = GestureType.CLICK,
            targetBounds = node.bounds,
            source = ActionSource.VOICE,
            confidence = 0.9,
            verifiedPreBounds = true,
        )
        val done = AetherAccessibilityService.performPlan(plan)
        return if (done) {
            RouterReply("'$label' daba diya.")
        } else {
            RouterReply("Tap nahi ho saka.")
        }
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
        val now = System.currentTimeMillis()
        val plan = ActionPlan(
            schemaVersion = ActionContract.SCHEMA_VERSION,
            requestId = UUID.randomUUID().toString(),
            tsMs = now,
            expiryMs = now + 10_000,
            packageName = frame.packageName,
            screenHashBefore = frame.screenHash,
            expectedPostcondition = Postcondition(PostconditionType.ANY_CHANGE),
            gesture = GestureType.CLICK,
            targetBounds = element.bounds,
            source = ActionSource.VOICE,
            confidence = grounding.score.toDouble().coerceIn(0.0, 1.0),
            verifiedPreBounds = true,
        )
        val done = AetherAccessibilityService.performPlan(plan)
        return if (done) {
            RouterReply("'${element.text}' daba diya.")
        } else {
            RouterReply("Tap nahi ho saka.")
        }
    }

    private fun scroll(down: Boolean): RouterReply {
        val snapshot = AetherAccessibilityService.currentSnapshot()
            ?: return RouterReply("Accessibility band hai, pehle on karen.")
        if (ProtectedZones.isProtectedPackage(snapshot.packageName)) {
            return RouterReply("Ye protected app hai, yahan scroll nahi kar sakta.")
        }
        val rootBounds = snapshot.root?.bounds
            ?: return RouterReply("Screen parh nahi saka.")
        val now = System.currentTimeMillis()
        val plan = ActionPlan(
            schemaVersion = ActionContract.SCHEMA_VERSION,
            requestId = UUID.randomUUID().toString(),
            tsMs = now,
            expiryMs = now + 10_000,
            packageName = snapshot.packageName,
            screenHashBefore = snapshot.zobristHash,
            expectedPostcondition = Postcondition(PostconditionType.ANY_CHANGE),
            gesture = if (down) GestureType.SWIPE_UP else GestureType.SWIPE_DOWN,
            targetBounds = rootBounds,
            source = ActionSource.VOICE,
            confidence = 0.9,
            verifiedPreBounds = true,
        )
        val done = AetherAccessibilityService.performPlan(plan)
        return if (done) {
            RouterReply(if (down) "Neeche scroll kar diya." else "Upar scroll kar diya.")
        } else {
            RouterReply("Scroll nahi ho saka.")
        }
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
        // Credential entry syntax only; commands themselves are semantic.
        val API_KEY_REGEX = Regex(
            "(?i)api\\s*key\\s+(groq|openrouter|gemini|deepseek|qwen)\\s+(\\S+)",
        )
    }
}
