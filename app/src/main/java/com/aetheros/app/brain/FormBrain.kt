package com.aetheros.app.brain

/**
 * Form brain (beat-Skydive limitation #5): typing by identity, not
 * by pixel focus. Fields are described from the accessibility tree
 * (label / hint / viewId / class / input type), their purpose is
 * detected by meaning, and only values the user personally provided
 * are ever filled. Password, OTP, PIN, card and payment fields are
 * PROTECTED purpose: never filled, never read back, no exceptions —
 * credential entry stays in the user's own hands.
 *
 * Pure logic; the live ACTION_SET_TEXT lives in the reflex service,
 * verification compares the field's fresh text after filling.
 */
enum class FieldPurpose {
    NAME, EMAIL, PHONE, SEARCH, MESSAGE, ADDRESS, USERNAME, OTHER,
    PROTECTED,
}

/** One editable field as perceived from the tree. */
data class FieldDescriptor(
    val label: String?,
    val hint: String?,
    val viewId: String?,
    val className: String?,
    /** Android InputType raw value, 0 when unknown. */
    val inputType: Int = 0,
    val isPassword: Boolean = false,
    val editable: Boolean = true,
    val currentText: String? = null,
) {
    /** Stable identity words for matching across snapshots. */
    val identityWords: String
        get() = listOfNotNull(label, hint, viewId)
            .joinToString(" ").lowercase()
}

data class FillInstruction(
    val field: FieldDescriptor,
    val purpose: FieldPurpose,
    val value: String,
)

object FormBrain {

    // Android InputType variation bits (text class).
    private const val TYPE_MASK_VARIATION = 0x00000ff0
    private const val VARIATION_PASSWORD = 0x00000080
    private const val VARIATION_WEB_PASSWORD = 0x000000e0
    private const val VARIATION_VISIBLE_PASSWORD = 0x00000090
    private const val VARIATION_EMAIL = 0x00000020
    private const val VARIATION_WEB_EMAIL = 0x000000d0
    private const val VARIATION_PERSON_NAME = 0x00000060
    private const val VARIATION_POSTAL_ADDRESS = 0x00000070
    private const val TYPE_CLASS_PHONE = 0x00000003
    private const val TYPE_MASK_CLASS = 0x0000000f

    private val protectedWords = listOf(
        "password", "passcode", "pin", "otp", "one-time", "one time",
        "verification code", "security code", "cvv", "cvc", "card number",
        "credit card", "debit card", "expiry", "iban", "account number",
        "پاس ورڈ", "پن", "کوڈ",
    )

    fun purposeOf(field: FieldDescriptor): FieldPurpose {
        if (!field.editable) return FieldPurpose.OTHER
        if (field.isPassword) return FieldPurpose.PROTECTED
        val variation = field.inputType and TYPE_MASK_VARIATION
        if (variation == VARIATION_PASSWORD ||
            variation == VARIATION_WEB_PASSWORD ||
            variation == VARIATION_VISIBLE_PASSWORD
        ) {
            return FieldPurpose.PROTECTED
        }
        val words = field.identityWords
        if (protectedWords.any { words.contains(it) }) {
            return FieldPurpose.PROTECTED
        }
        if (variation == VARIATION_EMAIL || variation == VARIATION_WEB_EMAIL ||
            words.contains("email") || words.contains("e-mail") ||
            words.contains("ای میل")
        ) {
            return FieldPurpose.EMAIL
        }
        if ((field.inputType and TYPE_MASK_CLASS) == TYPE_CLASS_PHONE ||
            words.contains("phone") || words.contains("mobile") ||
            words.contains("whatsapp number") || words.contains("فون") ||
            words.contains("موبائل")
        ) {
            return FieldPurpose.PHONE
        }
        if (words.contains("search") || words.contains("talash") ||
            words.contains("dhundo") || words.contains("تلاش") ||
            words.contains("ڈھونڈ")
        ) {
            return FieldPurpose.SEARCH
        }
        if (words.contains("message") || words.contains("comment") ||
            words.contains("reply") || words.contains("paigham") ||
            words.contains("پیغام") || words.contains("تبصرہ")
        ) {
            return FieldPurpose.MESSAGE
        }
        if (variation == VARIATION_POSTAL_ADDRESS ||
            words.contains("address") || words.contains("pata") ||
            words.contains("پتہ")
        ) {
            return FieldPurpose.ADDRESS
        }
        if (words.contains("username") || words.contains("user name") ||
            words.contains("login id")
        ) {
            return FieldPurpose.USERNAME
        }
        if (variation == VARIATION_PERSON_NAME ||
            words.contains("name") || words.contains("naam") ||
            words.contains("نام")
        ) {
            return FieldPurpose.NAME
        }
        return FieldPurpose.OTHER
    }

    /**
     * Fill plan from user-provided values only. A purpose with no
     * user value is skipped (never invented); PROTECTED and OTHER
     * fields are never auto-filled. One instruction per field.
     */
    fun fillPlan(
        fields: List<FieldDescriptor>,
        userValues: Map<FieldPurpose, String>,
    ): List<FillInstruction> {
        val out = ArrayList<FillInstruction>()
        for (field in fields) {
            val purpose = purposeOf(field)
            if (purpose == FieldPurpose.PROTECTED ||
                purpose == FieldPurpose.OTHER
            ) {
                continue
            }
            val value = userValues[purpose]?.trim()
                ?.takeIf { it.isNotEmpty() } ?: continue
            out += FillInstruction(field, purpose, value)
        }
        return out
    }

    /**
     * Best field for one purpose (exact purpose match, empty fields
     * preferred so we never overwrite the user's existing text
     * without need). Null when no safe field exists.
     */
    fun fieldFor(
        fields: List<FieldDescriptor>,
        purpose: FieldPurpose,
    ): FieldDescriptor? {
        if (purpose == FieldPurpose.PROTECTED) return null
        val matches = fields.filter { purposeOf(it) == purpose }
        return matches.firstOrNull { it.currentText.isNullOrBlank() }
            ?: matches.firstOrNull()
    }

    /**
     * Post-fill verification: fresh field text must contain the
     * value (normalised whitespace/case). Masked or transformed
     * text that does not contain it is a failure, reported honestly.
     */
    fun verify(expected: String, actual: String?): Boolean {
        if (actual.isNullOrBlank()) return false
        fun norm(s: String) = s.lowercase()
            .replace(Regex("\\s+"), " ").trim()
        return norm(actual).contains(norm(expected))
    }

    /** Parse "name: X, email: Y, phone: Z" style user-provided values. */
    fun parseUserValues(text: String): Map<FieldPurpose, String> {
        val out = LinkedHashMap<FieldPurpose, String>()
        val pattern = Regex(
            "(?i)(name|naam|email|phone|mobile|address|pata|username)" +
                "\\s*[:=]\\s*([^,;]+)",
        )
        for (match in pattern.findAll(text)) {
            val purpose = when (match.groupValues[1].lowercase()) {
                "name", "naam" -> FieldPurpose.NAME
                "email" -> FieldPurpose.EMAIL
                "phone", "mobile" -> FieldPurpose.PHONE
                "address", "pata" -> FieldPurpose.ADDRESS
                "username" -> FieldPurpose.USERNAME
                else -> continue
            }
            val value = match.groupValues[2].trim()
            if (value.isNotEmpty()) out[purpose] = value
        }
        return out
    }
}
