package com.aetheros.app.vault

/**
 * SecureVault models + chat command parsing (pure logic, tested).
 *
 * Owner order: user pastes anything, shown to no one, stored locally,
 * app/AI decides where what code or finger is needed. Secrets live
 * only inside [VaultSecret] in memory and as Keystore-encrypted
 * ciphertext on disk. Metadata (label + package) is the only part
 * ever listed back; values are never logged, replied, audited or
 * stored in chat history.
 */

/**
 * The two lock types (owner order: "2 locks hon app/web").
 * WEB: website URL + username/email/number + password.
 * APP: only the app name + drawn pattern OR password OR PIN.
 */
enum class VaultLockKind { WEB, APP }

/** How an APP lock opens; WEB locks always use password. */
enum class VaultUnlockMethod { PATTERN, PASSWORD, PIN }

/** Public metadata for one vault entry. Contains no secret values. */
data class VaultEntryMeta(
    /** Normalised app key, e.g. "gmail", "facebook". */
    val appKey: String,
    /** Human label as the user typed it. */
    val label: String,
    /**
     * Package this entry may be used in, resolved when known.
     * LoginBrain refuses to fill when the foreground package does
     * not match this (wrong-field / wrong-app protection).
     */
    val packageName: String?,
    /**
     * Normalised website domain for web entries, e.g.
     * "example.com" (owner order: website code bhi add kar
     * sakein). Null for app entries. A web entry fills only when
     * the visible domain in the browser matches this domain —
     * the anti-phishing guard. Package binding does not apply:
     * any browser may show the site, the domain is the identity.
     */
    val domain: String? = null,
    /** True when the entry's key needs fingerprint/device auth. */
    val biometricBound: Boolean,
    /**
     * True when a pattern dot sequence is stored (value stays
     * encrypted in the secret; metadata only says one exists).
     * Pattern entries are always fingerprint-bound.
     */
    val hasPattern: Boolean = false,
    /**
     * Lock kind. Null in entries saved before the 2-lock split;
     * [lockKind] then derives it (domain = WEB, else APP), so
     * migration preserves every existing entry as-is.
     */
    val kind: VaultLockKind? = null,
    /** APP unlock choice; null for WEB / legacy entries. */
    val unlockMethod: VaultUnlockMethod? = null,
    val createdAtMs: Long,
    val updatedAtMs: Long,
) {
    /** Effective lock kind, deriving legacy entries. */
    val lockKind: VaultLockKind
        get() = kind ?: if (domain != null) VaultLockKind.WEB
            else VaultLockKind.APP

    /** Kind + name only for `vault list`. Never values. */
    fun listLine(): String =
        (if (lockKind == VaultLockKind.WEB) "web: " else "app: ") +
            label +
            (if (biometricBound) " [fingerprint]" else "") +
            if (hasPattern) " [pattern]" else ""
}

/**
 * Decrypted secret, memory-only. toString is redacted so an
 * accidental log/interpolation can never leak a value. OTP seeds
 * are deliberately not supported: one-time codes are asked from
 * the user, used once, never stored.
 */
class VaultSecret(
    val username: String,
    val password: String,
    val note: String = "",
    /** Optional app-level PIN, typed alternative to fingerprint. */
    val pin: String = "",
    /**
     * Optional app-level pattern as dot sequence, e.g. "1-2-5-8".
     * Identity route only; see PatternBrain. Never logged.
     */
    val pattern: String = "",
) {
    override fun toString(): String = "VaultSecret(•••)"

    /** Wipe best-effort references after use. */
    fun clear() {
        // Strings are immutable; dropping the holder is the honest
        // limit. Callers keep the secret scoped to one login attempt.
    }
}

object VaultRedaction {
    const val MASK = "vault •••"

    /**
     * True when [text] must never reach chat history / UI bubble:
     * any vault command, or any message while a secure-entry flow
     * is collecting values.
     */
    fun mustRedact(text: String, secureEntryActive: Boolean): Boolean =
        secureEntryActive || VaultCommands.parse(text) != null

    fun redact(text: String, secureEntryActive: Boolean): String =
        if (mustRedact(text, secureEntryActive)) MASK else text
}

sealed interface VaultCommand {
    /** [kind] null = legacy syntax, inferred from the label. */
    data class Add(
        val app: String,
        val kind: VaultLockKind? = null,
    ) : VaultCommand
    data object List : VaultCommand
    data class Delete(
        val app: String,
        val kind: VaultLockKind? = null,
    ) : VaultCommand
    data class Login(
        val app: String,
        val kind: VaultLockKind? = null,
    ) : VaultCommand
}

object VaultCommands {

    private val addPattern = Regex(
        "(?i)^vault\\s+(add|save|rakho|رکھو)\\s+(.+)$",
    )
    private val deletePattern = Regex(
        "(?i)^vault\\s+(delete|remove|hatao|mitao|حذف)\\s+(.+)$",
    )
    private val loginPattern = Regex(
        "(?i)^vault\\s+(login|sign\\s*in)\\s+(.+)$",
    )
    private val listPattern = Regex(
        "(?i)^vault\\s+(list|dikhao|دکھاؤ)$",
    )

    /**
     * Split an optional kind word: "web example.com" /
     * "website example.com" / "app whatsapp". No kind word =
     * legacy label, kind inferred later. An app literally named
     * "web ..." keeps working via `vault add app web ...`.
     */
    private fun splitKind(
        rest: String,
    ): Pair<VaultLockKind?, String> {
        val trimmed = rest.trim()
        val lower = trimmed.lowercase()
        for ((word, kind) in listOf(
            "website " to VaultLockKind.WEB,
            "web " to VaultLockKind.WEB,
            "app " to VaultLockKind.APP,
        )) {
            if (lower.startsWith(word)) {
                return kind to trimmed.substring(word.length).trim()
            }
        }
        return null to trimmed
    }

    /** Parse an exact vault command; null for ordinary chat. */
    fun parse(raw: String): VaultCommand? {
        val text = raw.trim()
        listPattern.matchEntire(text)?.let { return VaultCommand.List }
        addPattern.matchEntire(text)?.let {
            val (kind, label) = splitKind(it.groupValues[2])
            return VaultCommand.Add(label, kind)
        }
        deletePattern.matchEntire(text)?.let {
            val (kind, label) = splitKind(it.groupValues[2])
            return VaultCommand.Delete(label, kind)
        }
        loginPattern.matchEntire(text)?.let {
            val (kind, label) = splitKind(it.groupValues[2])
            return VaultCommand.Login(label, kind)
        }
        return null
    }

    /** Kind for a label: explicit kind wins, else domain=WEB. */
    fun kindFor(
        label: String,
        explicit: VaultLockKind?,
    ): VaultLockKind = explicit
        ?: if (VaultDomain.isDomainLike(label)) VaultLockKind.WEB
            else VaultLockKind.APP

    /** Normalised lookup key for an app label. */
    fun appKey(label: String): String = label.lowercase()
        .replace(Regex("[^a-z0-9\\u0600-\\u06FF]+"), " ")
        .trim()
        .replace(Regex("\\s+"), "-")

    /**
     * Lookup key for any entry label: website domains get their
     * own namespace so `vault add example.com`,
     * `vault login https://www.example.com/login` and
     * `vault delete example.com` all hit the same entry, and a
     * website can never collide with an app of a similar name.
     */
    fun entryKey(
        label: String,
        kind: VaultLockKind? = null,
    ): String = when (kindFor(label, kind)) {
        VaultLockKind.WEB ->
            VaultDomain.normalize(label)?.let { "web:$it" }
                ?: appKey(label)
        VaultLockKind.APP -> appKey(label)
    }
}

/**
 * Website domain identity for vault web entries (pure, tested).
 *
 * Anti-phishing rule: a web entry fills only when a domain
 * visible on screen (browser address bar / WebView title text)
 * is the entry domain or a subdomain of it. Lookalikes —
 * `example.com.evil.com`, `evil-example.com`, `examp1e.com`,
 * `example-login.com` — never match, and are named as lookalikes
 * so the user gets a warning, not a silent refusal. No visible
 * domain at all means no fill: never blind.
 */
object VaultDomain {

    private val labelPattern = Regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?$")
    private val domainInText = Regex(
        "(?i)\\b(?:https?://)?" +
            "((?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\\.)+" +
            "[a-z]{2,24})(?::[0-9]{1,5})?(?:/[^\\s]*)?",
    )

    /**
     * Normalise user input to a bare domain, or null when it is
     * not domain-shaped (plain app names return null).
     * `https://www.Example.com:8443/login?x=1` -> `example.com`.
     * A leading `www.` is presentation, not identity, and is
     * stripped; other subdomains are kept.
     */
    fun normalize(raw: String): String? {
        var text = raw.trim().lowercase()
        if (text.isEmpty() || text.contains(' ')) return null
        text = text.removePrefix("https://").removePrefix("http://")
        text = text.substringBefore('/').substringBefore('?')
            .substringBefore('#')
        text = text.substringBefore(':').trimEnd('.')
        text = text.removePrefix("www.")
        val labels = text.split('.')
        if (labels.size < 2) return null
        if (labels.any { !labelPattern.matches(it) }) return null
        val tld = labels.last()
        if (tld.length < 2 || tld.any { !it.isLetter() }) return null
        // All-numeric labels are an IP address, not a website
        // identity the user can verify by eye; refuse.
        if (labels.all { label -> label.all { it.isDigit() } }) {
            return null
        }
        return text
    }

    /** True when [raw] is a website/domain label, not an app name. */
    fun isDomainLike(raw: String): Boolean = normalize(raw) != null

    /**
     * Exact identity match: visible domain is the entry domain
     * or a subdomain of it (`login.example.com` matches entry
     * `example.com`; `example.com.evil.com` does not).
     */
    fun matches(entryDomain: String, visibleDomain: String): Boolean {
        val entry = normalize(entryDomain) ?: return false
        val visible = normalize(visibleDomain) ?: return false
        return visible == entry || visible.endsWith(".$entry")
    }

    /**
     * Lookalike = not a match, but close enough to fool an eye:
     * entry domain embedded in a longer domain, entry name as a
     * label of another domain, hyphen/affix variants, or a
     * one/two-letter edit of the registrable name.
     */
    fun isLookalike(entryDomain: String, visibleDomain: String): Boolean {
        val entry = normalize(entryDomain) ?: return false
        val visible = normalize(visibleDomain) ?: return false
        if (matches(entry, visible)) return false
        if (visible.contains(entry)) return true
        val entryName = registrableName(entry)
        val visibleName = registrableName(visible)
        if (visibleName.contains(entryName) ||
            entryName.contains(visibleName)
        ) {
            return true
        }
        val entryFlat = entryName.replace("-", "")
        val visibleFlat = visibleName.replace("-", "")
        if (entryFlat == visibleFlat) return true
        return editDistance(entryFlat, visibleFlat) <= 2 &&
            entryFlat.length >= 4
    }

    /** Domains visible in screen texts (address bar, titles). */
    fun extractVisible(visibleTexts: List<String>): List<String> =
        visibleTexts.flatMap { text ->
            domainInText.findAll(text).mapNotNull { match ->
                normalize(match.groupValues[1])
            }
        }.distinct()

    /** Second-level name: `login.example.com` -> `example`. */
    private fun registrableName(domain: String): String {
        val labels = domain.split('.')
        return if (labels.size >= 2) labels[labels.size - 2]
        else labels.first()
    }

    private fun editDistance(a: String, b: String): Int {
        if (a == b) return 0
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(
                    prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost,
                )
            }
            prev = cur
        }
        return prev[b.length]
    }
}
