package com.aetheros.common

/**
 * Default-deny zones. Automation never acts inside banking, wallet,
 * billing or lock-screen surfaces, and never taps nodes whose text marks
 * a credential or payment confirmation. The owner can extend the package
 * list; nothing here can be removed at runtime.
 */
object ProtectedZones {

    private val protectedPackages = setOf(
        "com.android.vending", // Play Store / Play Billing
        "com.google.android.apps.walletnfcrel", // Google Wallet
        "com.google.android.apps.nbu.paisa.user", // Google Pay
        "com.samsung.android.spay",
        "com.samsung.android.spayfw",
        "com.paypal.android.p2pmobile",
        "com.squareup.cash",
        "com.venmo",
        "com.revolut.revolut",
        "com.wise.android",
        "com.coinbase.android",
        "com.binance.dev",
        "com.android.settings", // lock / PIN settings live here
        "com.android.systemui", // device lock screen / keyguard
        "com.google.android.packageinstaller",
        "com.android.packageinstaller",
    )

    private val protectedPackageFragments = listOf(
        "bank", "banking", "wallet", "payment", "paytm", "easypaisa",
        "jazzcash", "sadapay", "nayapay", "meezan", "hbl", "ubl",
    )

    private val protectedTexts = listOf(
        "enter pin", "enter your pin", "pin code", "enter password",
        "confirm payment", "pay now", "complete purchase", "buy now",
        "one-time code", "verification code", "otp", "fingerprint to pay",
        "confirm transfer", "send money",
    )

    fun isProtectedPackage(packageName: String): Boolean {
        val pkg = packageName.lowercase()
        if (pkg in protectedPackages) return true
        return protectedPackageFragments.any { pkg.contains(it) }
    }

    fun isProtectedText(text: String): Boolean {
        val normalized = text.lowercase().trim()
        if (normalized.isEmpty()) return false
        return protectedTexts.any { normalized.contains(it) }
    }
}
