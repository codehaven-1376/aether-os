package com.aetheros.app.vault

import com.aetheros.app.brain.FieldDescriptor
import com.aetheros.common.PinAlternative
import com.aetheros.common.ProtectedZones

/**
 * LoginBrain (pure logic, tested): decides where what is needed.
 *
 * Owner order: app/AI decides where what code or finger is needed,
 * like sign-in credentials work. This brain classifies the screen
 * by field identity + visible words, then produces a decision:
 * fill username/password from vault, ask the user for a one-time
 * code, pause for captcha (user solves it themselves), pause for
 * fingerprint lock (user unlocks, agent waits and resumes), or
 * refuse. When a fingerprint lock also offers a typed PIN or
 * password alternative, that route is taken so the user is not
 * disturbed for their finger (owner order) — typed field only,
 * filled from the vault by identity. There is no pattern
 * drawing by coordinates, no device lock-screen entry, no captcha-solving
 * and no biometric-bypass path anywhere in this design.
 *
 * Wrong-field protection: password goes only into a PASSWORD-kind
 * field, only in the package the vault entry belongs to, only
 * after an explicit user login command (enforced by caller), and
 * never in a protected (banking/wallet/settings) package.
 */
enum class LoginFieldKind {
    USERNAME, EMAIL, PHONE, PASSWORD, APP_PIN, OTP, CAPTCHA, OTHER,
}

enum class LoginScreenState {
    LOGIN_FORM, OTP_CHALLENGE, CAPTCHA_CHALLENGE,
    BIOMETRIC_LOCK, PATTERN_LOCK, NO_LOGIN, PROTECTED,
}

data class LoginField(
    val descriptor: FieldDescriptor,
    val kind: LoginFieldKind,
)

sealed interface LoginDecision {
    /** Fill these fields from the vault secret, in order. */
    data class Fill(
        val usernameField: LoginField?,
        val passwordField: LoginField?,
        val needsBiometricGate: Boolean,
        val pinField: LoginField? = null,
    ) : LoginDecision

    /**
     * Fingerprint lock with a typed PIN/password alternative:
     * tap [buttonLabel] by identity (when the field is not open
     * yet), then fill [pinField] from the vault. Pattern-only
     * alternatives never produce this decision.
     */
    data class UsePinAlternative(
        val buttonLabel: String?,
        val pinField: LoginField?,
        val needsBiometricGate: Boolean,
    ) : LoginDecision

    /**
     * App-level pattern alternative: tap [buttonLabel] by
     * identity when the grid is not open yet, then connect the
     * vault dot sequence by dot identity actions, one attempt.
     * Only for fingerprint-bound entries with a stored pattern;
     * device lock screen and protected packages never qualify.
     */
    data class UsePatternAlternative(
        val buttonLabel: String?,
    ) : LoginDecision

    /** Ask the user for the one-time code; use once, never store. */
    data object AskOtp : LoginDecision

    /** Captcha present: pause, user solves it, then resume. */
    data object PauseForCaptcha : LoginDecision

    /** Fingerprint lock present: pause, user unlocks, then resume. */
    data object PauseForFingerprint : LoginDecision

    /** No vault entry for this app; offer `vault add <app>`. */
    data object NoVaultEntry : LoginDecision

    /** Refuse with an honest reason (protected / package mismatch). */
    data class Refuse(val reason: String) : LoginDecision

    /** Nothing login-shaped on screen. */
    data object NoLoginScreen : LoginDecision
}

object LoginBrain {

    // Android InputType variations (text class).
    private const val TYPE_MASK_VARIATION = 0x00000ff0
    private const val VARIATION_PASSWORD = 0x00000080
    private const val VARIATION_WEB_PASSWORD = 0x000000e0
    private const val VARIATION_VISIBLE_PASSWORD = 0x00000090
    private const val VARIATION_EMAIL = 0x00000020
    private const val VARIATION_WEB_EMAIL = 0x000000d0
    private const val TYPE_CLASS_PHONE = 0x00000003
    private const val TYPE_CLASS_NUMBER = 0x00000002
    private const val NUMBER_VARIATION_PASSWORD = 0x00000010
    private val pinWord = Regex("(?<![a-z])pin(?![a-z])")
    private const val TYPE_MASK_CLASS = 0x0000000f

    private val otpWords = listOf(
        "otp", "one-time", "one time", "verification code",
        "security code", "2fa", "two-factor", "authenticator",
        "تصدیقی کوڈ",
    )
    private val captchaWords = listOf(
        "captcha", "i'm not a robot", "i am not a robot",
        "verify you are human", "select all images",
        "type the characters", "security check",
    )
    private val biometricWords = listOf(
        "fingerprint", "use biometric", "biometric", "face unlock",
        "touch sensor", "انگلی",
    )
    private val lockWords = listOf(
        "unlock", "locked", "app lock", "verify it's you",
        "verify its you", "confirm it's you",
    )

    fun kindOf(field: FieldDescriptor): LoginFieldKind {
        val words = field.identityWords
        val variation = field.inputType and TYPE_MASK_VARIATION
        // App-level PIN field: typed alternative, treated like a
        // password field. Checked before PASSWORD so a numeric
        // PIN field fills from the vault PIN, not the password.
        if (pinWord.containsMatchIn(words) ||
            words.contains("پن کوڈ") ||
            ((field.inputType and TYPE_MASK_CLASS) ==
                TYPE_CLASS_NUMBER &&
                variation == NUMBER_VARIATION_PASSWORD)
        ) {
            return LoginFieldKind.APP_PIN
        }
        if (field.isPassword ||
            variation == VARIATION_PASSWORD ||
            variation == VARIATION_WEB_PASSWORD ||
            variation == VARIATION_VISIBLE_PASSWORD ||
            words.contains("password") || words.contains("passcode") ||
            words.contains("پاس ورڈ")
        ) {
            return LoginFieldKind.PASSWORD
        }
        if (otpWords.any { words.contains(it) }) return LoginFieldKind.OTP
        if (captchaWords.any { words.contains(it) }) {
            return LoginFieldKind.CAPTCHA
        }
        if (variation == VARIATION_EMAIL || variation == VARIATION_WEB_EMAIL ||
            words.contains("email") || words.contains("e-mail") ||
            words.contains("ای میل")
        ) {
            return LoginFieldKind.EMAIL
        }
        if ((field.inputType and TYPE_MASK_CLASS) == TYPE_CLASS_PHONE ||
            words.contains("phone") || words.contains("mobile") ||
            words.contains("فون") || words.contains("موبائل")
        ) {
            return LoginFieldKind.PHONE
        }
        if (words.contains("username") || words.contains("user name") ||
            words.contains("login id") || words.contains("user id")
        ) {
            return LoginFieldKind.USERNAME
        }
        return LoginFieldKind.OTHER
    }

    /**
     * Classify the whole screen from fields + visible texts.
     * Challenge states win over form state: a captcha or fingerprint
     * prompt on screen means pause, even if fields are also present.
     */
    fun screenState(
        packageName: String,
        fields: List<FieldDescriptor>,
        visibleTexts: List<String>,
        hasPatternGrid: Boolean = false,
    ): LoginScreenState {
        if (ProtectedZones.isProtectedPackage(packageName)) {
            return LoginScreenState.PROTECTED
        }
        val kinds = fields.map { kindOf(it) }
        val haystack = visibleTexts.joinToString(" ").lowercase()
        val fieldWords = fields.joinToString(" ") { it.identityWords }
        val all = "$haystack $fieldWords"

        if (LoginFieldKind.CAPTCHA in kinds ||
            captchaWords.any { haystack.contains(it) }
        ) {
            return LoginScreenState.CAPTCHA_CHALLENGE
        }
        // Typed PIN field already open (alternative chosen or
        // app PIN lock): fillable form, not a fingerprint pause.
        // Device lock screen never reaches here: systemui is a
        // protected package.
        if (LoginFieldKind.APP_PIN in kinds) {
            return LoginScreenState.LOGIN_FORM
        }
        val biometricPresent = biometricWords.any { all.contains(it) }
        val lockPresent = lockWords.any { all.contains(it) }
        // Fingerprint lock = biometric prompt, or lock words with
        // no fillable login form behind them. A mere "use
        // fingerprint" option beside a full form is not a lock.
        if (biometricPresent &&
            (lockPresent || LoginFieldKind.PASSWORD !in kinds)
        ) {
            return LoginScreenState.BIOMETRIC_LOCK
        }
        // A detected 3x3 dot grid is an app pattern lock even
        // when no fingerprint words are on screen.
        if (hasPatternGrid &&
            LoginFieldKind.PASSWORD !in kinds
        ) {
            return LoginScreenState.PATTERN_LOCK
        }
        if (LoginFieldKind.OTP in kinds &&
            LoginFieldKind.PASSWORD !in kinds
        ) {
            return LoginScreenState.OTP_CHALLENGE
        }
        val hasIdentityField = kinds.any {
            it == LoginFieldKind.USERNAME ||
                it == LoginFieldKind.EMAIL ||
                it == LoginFieldKind.PHONE
        }
        val loginWords = haystack.contains("login") ||
            haystack.contains("sign in") || haystack.contains("لاگ ان")
        if (LoginFieldKind.PASSWORD in kinds ||
            (hasIdentityField && loginWords)
        ) {
            return LoginScreenState.LOGIN_FORM
        }
        return LoginScreenState.NO_LOGIN
    }

    /**
     * Decision table. [entry] is the vault entry the user asked to
     * log in with (null = none saved). Package-match guard: an
     * entry bound to a package fills only in that exact package.
     */
    fun decide(
        packageName: String,
        fields: List<FieldDescriptor>,
        visibleTexts: List<String>,
        entry: VaultEntryMeta?,
        patternDots: List<PatternDot> = emptyList(),
    ): LoginDecision {
        // 2-lock separation: app decision table never fills a
        // WEB entry; websites go through decideWeb domain guard.
        if (entry != null &&
            entry.lockKind == VaultLockKind.WEB
        ) {
            return LoginDecision.Refuse(
                "Ye website lock hai, app mein nahi bharoon ga.",
            )
        }
        val state = screenState(
            packageName, fields, visibleTexts,
            hasPatternGrid = patternDots.isNotEmpty(),
        )
        return when (state) {
            LoginScreenState.PROTECTED -> LoginDecision.Refuse(
                "Ye protected app hai, yahan login mein nahi bhar sakta.",
            )
            LoginScreenState.BIOMETRIC_LOCK,
            LoginScreenState.PATTERN_LOCK,
            -> {
                // Typed PIN/password alternative offered? Go that
                // way, user is not disturbed for their finger.
                // Only with a vault entry bound to this exact
                // package; otherwise pause for the finger as
                // before. Pattern-only options never qualify.
                val altLabel = PinAlternative.findLabel(visibleTexts)
                val pinField = fields
                    .map { LoginField(it, kindOf(it)) }
                    .firstOrNull { it.kind == LoginFieldKind.APP_PIN }
                val bound = entry?.packageName
                val boundOk = entry != null &&
                    (bound == null || bound == packageName)
                if (boundOk && altLabel != null) {
                    LoginDecision.UsePinAlternative(
                        buttonLabel = altLabel,
                        pinField = pinField,
                        needsBiometricGate = entry.biometricBound,
                    )
                } else if (boundOk && entry.hasPattern &&
                    entry.biometricBound &&
                    (patternDots.isNotEmpty() ||
                        PatternBrain.findPatternLabel(
                            visibleTexts,
                        ) != null)
                ) {
                    // Pattern route: finger once authorises the
                    // vault, agent connects dots by identity.
                    LoginDecision.UsePatternAlternative(
                        buttonLabel = PatternBrain
                            .findPatternLabel(visibleTexts),
                    )
                } else {
                    LoginDecision.PauseForFingerprint
                }
            }
            LoginScreenState.CAPTCHA_CHALLENGE ->
                LoginDecision.PauseForCaptcha
            LoginScreenState.OTP_CHALLENGE -> LoginDecision.AskOtp
            LoginScreenState.NO_LOGIN -> LoginDecision.NoLoginScreen
            LoginScreenState.LOGIN_FORM -> {
                if (entry == null) return LoginDecision.NoVaultEntry
                val bound = entry.packageName
                if (bound != null && bound != packageName) {
                    return LoginDecision.Refuse(
                        "Ye vault entry ${entry.label} ke liye hai, " +
                            "is app ke liye nahi. Galat jagah nahi bharoon ga.",
                    )
                }
                val loginFields = fields.map { LoginField(it, kindOf(it)) }
                val usernameField = loginFields.firstOrNull {
                    it.kind == LoginFieldKind.USERNAME ||
                        it.kind == LoginFieldKind.EMAIL ||
                        it.kind == LoginFieldKind.PHONE
                }
                val passwordField = loginFields.firstOrNull {
                    it.kind == LoginFieldKind.PASSWORD
                }
                val pinField = loginFields.firstOrNull {
                    it.kind == LoginFieldKind.APP_PIN
                }
                if (usernameField == null && passwordField == null &&
                    pinField == null
                ) {
                    LoginDecision.NoLoginScreen
                } else {
                    LoginDecision.Fill(
                        usernameField = usernameField,
                        passwordField = passwordField,
                        needsBiometricGate = entry.biometricBound,
                        pinField = pinField,
                    )
                }
            }
        }
    }

    /**
     * Website decision table (owner order: website code bhi add
     * kar sakein). Same brain as apps, different identity: the
     * domain, not the package. Fill only when the FIRST domain
     * visible on screen — the browser address bar / WebView
     * title, which precedes page content in the tree — is the
     * entry domain or its subdomain. A matching domain buried in
     * page links does not count (phishing pages link to the real
     * site). No visible domain = no fill, never blind. Lookalike
     * first domain = refusal with a warning naming it.
     * Captcha/OTP/fingerprint/PIN-alternative then follow the
     * exact app decision table via [decide].
     */
    fun decideWeb(
        browserPackage: String,
        fields: List<FieldDescriptor>,
        visibleTexts: List<String>,
        entry: VaultEntryMeta?,
    ): LoginDecision {
        // 2-lock separation: web table never fills an APP entry.
        if (entry != null &&
            entry.lockKind != VaultLockKind.WEB
        ) {
            return LoginDecision.Refuse(
                "Ye app lock hai, website par nahi bharoon ga.",
            )
        }
        val domain = entry?.domain
            ?: return LoginDecision.NoVaultEntry
        if (ProtectedZones.isProtectedPackage(browserPackage)) {
            return LoginDecision.Refuse(
                "Ye protected app hai, yahan login mein nahi bhar sakta.",
            )
        }
        val visible = VaultDomain.extractVisible(visibleTexts)
        val first = visible.firstOrNull()
            ?: return LoginDecision.Refuse(
                "Screen par website ka domain nazar nahi aya, " +
                    "tasdeeq ke baghair $domain ka login nahi " +
                    "bharoon ga. Address bar nazar aye to dobara " +
                    "kahen.",
            )
        if (!VaultDomain.matches(domain, first)) {
            return if (VaultDomain.isLookalike(domain, first)) {
                LoginDecision.Refuse(
                    "Hoshiyar: ye $first hai, $domain nahi. " +
                        "Milta julta nakli domain lagta hai, " +
                        "login nahi bharoon ga.",
                )
            } else {
                LoginDecision.Refuse(
                    "Ye $first hai, $domain nahi. Galat website " +
                        "par login nahi bharoon ga.",
                )
            }
        }
        return decide(browserPackage, fields, visibleTexts, entry)
    }

    /**
     * One-time code shape check for a user-supplied OTP: 4-8 digits
     * (spaces/dashes tolerated). The code is used once by the
     * caller and never stored anywhere.
     */
    fun normaliseOtp(raw: String): String? {
        val digits = raw.filter { it.isDigit() }
        return digits.takeIf { it.length in 4..8 && raw.length <= 12 }
    }
}
