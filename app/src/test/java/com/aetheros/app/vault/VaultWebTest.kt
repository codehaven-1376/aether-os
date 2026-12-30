package com.aetheros.app.vault

import com.aetheros.app.brain.FieldDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Website vault entries (owner order: website code bhi add kar
 * sakein): domain normalisation, anti-phishing match/lookalike
 * refusal, and the web decision table.
 */
class VaultWebTest {

    private fun field(
        label: String? = null,
        hint: String? = null,
        isPassword: Boolean = false,
    ) = FieldDescriptor(
        label = label,
        hint = hint,
        viewId = null,
        className = "android.webkit.WebView",
        isPassword = isPassword,
    )

    private fun webMeta(
        domain: String = "example.com",
        biometric: Boolean = false,
    ) = VaultEntryMeta(
        appKey = "web:$domain",
        label = domain,
        packageName = null,
        domain = domain,
        biometricBound = biometric,
        createdAtMs = 1L,
        updatedAtMs = 1L,
    )

    private val loginFields = listOf(
        field(hint = "Email"),
        field(label = "Password", isPassword = true),
    )

    // ---- domain normalisation ----

    @Test
    fun domainNormalise() {
        assertEquals("example.com", VaultDomain.normalize("example.com"))
        assertEquals(
            "example.com",
            VaultDomain.normalize("https://www.Example.com/login?x=1"),
        )
        assertEquals(
            "example.com",
            VaultDomain.normalize("http://example.com:8443/"),
        )
        assertEquals(
            "login.example.com",
            VaultDomain.normalize("login.example.com."),
        )
        assertNull(VaultDomain.normalize("gmail"))
        assertNull(VaultDomain.normalize("my app"))
        assertNull(VaultDomain.normalize("192.168.1.1"))
        assertNull(VaultDomain.normalize("-bad.com"))
        assertNull(VaultDomain.normalize("example.c"))
        assertTrue(VaultDomain.isDomainLike("example.co.uk"))
        assertFalse(VaultDomain.isDomainLike("whatsapp"))
    }

    @Test
    fun entryKeyUnifiesWebsiteSpellings() {
        assertEquals(
            "web:example.com",
            VaultCommands.entryKey("example.com"),
        )
        assertEquals(
            VaultCommands.entryKey("example.com"),
            VaultCommands.entryKey("https://www.example.com/login"),
        )
        // App keys unchanged, no collision with websites.
        assertEquals("gmail", VaultCommands.entryKey("gmail"))
        assertEquals(
            VaultCommand.Add("example.com"),
            VaultCommands.parse("vault add example.com"),
        )
        assertEquals(
            VaultCommand.Login("example.com"),
            VaultCommands.parse("vault login example.com"),
        )
        assertEquals(
            VaultCommand.Delete("example.com"),
            VaultCommands.parse("vault delete example.com"),
        )
        assertEquals(
            "web: example.com",
            webMeta().listLine(),
        )
    }

    // ---- match / lookalike ----

    @Test
    fun domainMatchExactAndSubdomainOnly() {
        assertTrue(VaultDomain.matches("example.com", "example.com"))
        assertTrue(
            VaultDomain.matches("example.com", "login.example.com"),
        )
        assertTrue(
            VaultDomain.matches("example.com", "www.example.com"),
        )
        assertFalse(
            VaultDomain.matches("example.com", "example.com.evil.com"),
        )
        assertFalse(
            VaultDomain.matches("example.com", "evil-example.com"),
        )
        assertFalse(VaultDomain.matches("example.com", "other.com"))
    }

    @Test
    fun lookalikesDetected() {
        assertTrue(
            VaultDomain.isLookalike(
                "example.com", "example.com.evil.com",
            ),
        )
        assertTrue(
            VaultDomain.isLookalike("example.com", "evil-example.com"),
        )
        assertTrue(
            VaultDomain.isLookalike("example.com", "example-login.com"),
        )
        assertTrue(
            VaultDomain.isLookalike("example.com", "examp1e.com"),
        )
        assertTrue(
            VaultDomain.isLookalike("example.com", "exampel.com"),
        )
        assertFalse(
            VaultDomain.isLookalike("example.com", "wikipedia.org"),
        )
        // A real match is never a lookalike.
        assertFalse(
            VaultDomain.isLookalike(
                "example.com", "login.example.com",
            ),
        )
    }

    @Test
    fun extractVisibleDomainsInOrder() {
        val found = VaultDomain.extractVisible(
            listOf(
                "https://login.example.com/signin",
                "Welcome, see other.org for help",
                "no domain here",
            ),
        )
        assertEquals(listOf("login.example.com", "other.org"), found)
    }

    // ---- web decision table ----

    @Test
    fun webFillOnMatchingDomain() {
        val decision = LoginBrain.decideWeb(
            "com.android.chrome",
            loginFields,
            listOf("login.example.com", "Sign in"),
            webMeta(),
        )
        assertTrue(decision is LoginDecision.Fill)
        decision as LoginDecision.Fill
        assertEquals(LoginFieldKind.EMAIL, decision.usernameField?.kind)
        assertEquals(
            LoginFieldKind.PASSWORD, decision.passwordField?.kind,
        )
        assertFalse(decision.needsBiometricGate)
    }

    @Test
    fun webFillBiometricGateFlag() {
        val decision = LoginBrain.decideWeb(
            "com.android.chrome",
            loginFields,
            listOf("example.com", "Sign in"),
            webMeta(biometric = true),
        ) as LoginDecision.Fill
        assertTrue(decision.needsBiometricGate)
    }

    @Test
    fun webDomainMismatchRefuses() {
        val decision = LoginBrain.decideWeb(
            "com.android.chrome",
            loginFields,
            listOf("wikipedia.org", "Sign in"),
            webMeta(),
        )
        assertTrue(decision is LoginDecision.Refuse)
    }

    @Test
    fun webLookalikeRefusesWithWarning() {
        val decision = LoginBrain.decideWeb(
            "com.android.chrome",
            loginFields,
            listOf("example.com.evil.com", "Sign in"),
            webMeta(),
        )
        assertTrue(decision is LoginDecision.Refuse)
        assertTrue(
            (decision as LoginDecision.Refuse).reason
                .contains("Hoshiyar"),
        )
    }

    @Test
    fun webNoVisibleDomainRefusesBlind() {
        val decision = LoginBrain.decideWeb(
            "com.android.chrome",
            loginFields,
            listOf("Sign in"),
            webMeta(),
        )
        assertTrue(decision is LoginDecision.Refuse)
    }

    @Test
    fun webRealDomainInPageLinksDoesNotSavePhishing() {
        // Address bar (first domain) is evil; real domain only
        // appears later in page content. Must refuse.
        val decision = LoginBrain.decideWeb(
            "com.android.chrome",
            loginFields,
            listOf(
                "example-login.com",
                "Sign in",
                "Official site: example.com",
            ),
            webMeta(),
        )
        assertTrue(decision is LoginDecision.Refuse)
    }

    @Test
    fun webCaptchaOtpAndPinAlternative() {
        assertEquals(
            LoginDecision.PauseForCaptcha,
            LoginBrain.decideWeb(
                "com.android.chrome",
                listOf(field(hint = "Type the characters")),
                listOf("example.com", "I'm not a robot"),
                webMeta(),
            ),
        )
        assertEquals(
            LoginDecision.AskOtp,
            LoginBrain.decideWeb(
                "com.android.chrome",
                listOf(field(hint = "Verification code")),
                listOf("example.com", "Enter code"),
                webMeta(),
            ),
        )
        val pin = LoginBrain.decideWeb(
            "com.android.chrome",
            emptyList(),
            listOf(
                "example.com",
                "App locked",
                "Use fingerprint to unlock",
                "Use PIN instead",
            ),
            webMeta(),
        )
        assertTrue(pin is LoginDecision.UsePinAlternative)
    }

    @Test
    fun webNoEntryAndAppEntryRefused() {
        assertEquals(
            LoginDecision.NoVaultEntry,
            LoginBrain.decideWeb(
                "com.android.chrome",
                loginFields,
                listOf("example.com", "Sign in"),
                null,
            ),
        )
        // App entry (no domain) never fills on the web path.
        val appMeta = webMeta().copy(domain = null)
        assertEquals(
            LoginDecision.NoVaultEntry,
            LoginBrain.decideWeb(
                "com.android.chrome",
                loginFields,
                listOf("example.com", "Sign in"),
                appMeta,
            ),
        )
    }
}
