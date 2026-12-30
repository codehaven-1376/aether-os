package com.aetheros.reflex

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.aetheros.common.ActionPlan
import com.aetheros.common.Bounds
import com.aetheros.common.GestureType
import com.aetheros.common.PatternAlternative
import com.aetheros.common.PinAlternative
import com.aetheros.common.ProtectedZones
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * The reflex layer's hands and eyes.
 *
 * Maintains the latest [ScreenSnapshot] of the active window (throttled to one
 * capture per 50ms) and executes [ActionPlan]s only after [PreActionGate] allows
 * them. All automation entry points are on the companion so other modules never
 * hold the service instance directly.
 *
 * Kill switch, layer 3 of 3: pressing Volume Down while automation has run a plan
 * in the last [AUTOMATION_ACTIVE_WINDOW_MS] engages [KillSwitch]. The key event is
 * NOT consumed (onKeyEvent returns false), so the volume still changes normally —
 * the press is a panic signal, not a remapped button. Reset is explicit, from the
 * HUD panic button / notification, never automatic.
 */
class AetherAccessibilityService : AccessibilityService() {

    @Volatile
    private var lastSnapshot: ScreenSnapshot? = null

    @Volatile
    private var lastCaptureMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        captureSnapshot()?.let { lastSnapshot = it }
        ReflexAudit.event("service.connected", "accessibility service connected")
        Log.i(TAG, "connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val now = System.currentTimeMillis()
        if (now - lastCaptureMs < CAPTURE_THROTTLE_MS) return
        captureSnapshot()?.let { lastSnapshot = it }
    }

    override fun onInterrupt() {
        Log.w(TAG, "interrupted")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN &&
            event.action == KeyEvent.ACTION_DOWN &&
            event.repeatCount == 0 &&
            System.currentTimeMillis() - lastAutomationMs < AUTOMATION_ACTIVE_WINDOW_MS
        ) {
            KillSwitch.engage()
            ReflexAudit.event("kill_switch.volume_down", "engaged via volume-down during automation")
            Log.w(TAG, "kill switch engaged via volume-down")
        }
        // Never consume: volume keys keep their normal function.
        return false
    }

    /**
     * Captures a fresh snapshot of the active window, or null if there is none.
     *
     * Node conversion is capped at [MAX_DEPTH] levels and [MAX_NODES] nodes so a
     * pathological tree can never stall the reflex path. NodeInfo objects are
     * deliberately not recycled: recycle() is deprecated/no-op on API 33+, and on
     * older versions not recycling is safe (the pool just misses a reuse), whereas
     * recycling a node still referenced by the conversion would be a
     * use-after-recycle bug. The root from rootInActiveWindow is never recycled.
     */
    internal fun captureSnapshot(): ScreenSnapshot? {
        val root = rootInActiveWindow ?: return null
        lastCaptureMs = System.currentTimeMillis()
        val counter = intArrayOf(0)
        val tree = convertNode(root, depth = 0, counter = counter)
        val snapshot = ScreenSnapshot(
            packageName = root.packageName?.toString() ?: "",
            timestampMs = System.currentTimeMillis(),
            root = tree,
            zobristHash = ZobristHasher.hash(tree),
            nodeCount = counter[0],
        )
        lastSnapshot = snapshot
        return snapshot
    }

    private fun convertNode(
        node: AccessibilityNodeInfo,
        depth: Int,
        counter: IntArray,
    ): UiNodeSnapshot? {
        if (depth > MAX_DEPTH || counter[0] >= MAX_NODES) return null
        counter[0]++

        val rect = Rect()
        node.getBoundsInScreen(rect)

        val children = ArrayList<UiNodeSnapshot>()
        for (i in 0 until node.childCount) {
            if (counter[0] >= MAX_NODES) break
            val child = node.getChild(i) ?: continue
            convertNode(child, depth + 1, counter)?.let { children.add(it) }
        }

        return UiNodeSnapshot(
            text = node.text?.toString(),
            contentDescription = node.contentDescription?.toString(),
            className = node.className?.toString(),
            viewId = node.viewIdResourceName,
            bounds = Bounds(rect.left, rect.top, rect.right, rect.bottom),
            clickable = node.isClickable,
            visible = node.isVisibleToUser,
            enabled = node.isEnabled,
            children = children,
            editable = node.isEditable,
            password = node.isPassword,
            hintText = node.hintText?.toString(),
            inputType = node.inputType,
        )
    }

    /**
     * L2 of the Smart Eye: one screenshot of the current display via
     * AccessibilityService.takeScreenshot (API 30+; null below that, on
     * failure, or on protected content the system refuses to capture).
     * Returns a software ARGB_8888 bitmap safe for OCR; the hardware
     * buffer is always closed. Honest null, never a fabricated frame.
     */
    internal suspend fun takeScreenshotBitmap(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        if (KillSwitch.isEngaged()) return null
        val executor = Executors.newSingleThreadExecutor()
        try {
            return suspendCancellableCoroutine { continuation ->
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    executor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(result: ScreenshotResult) {
                            val bitmap = try {
                                val hardware = Bitmap.wrapHardwareBuffer(
                                    result.hardwareBuffer,
                                    result.colorSpace,
                                )
                                hardware?.copy(Bitmap.Config.ARGB_8888, false)
                            } catch (e: Exception) {
                                null
                            } finally {
                                try { result.hardwareBuffer.close() } catch (e: Exception) { }
                            }
                            if (continuation.isActive) continuation.resume(bitmap)
                        }

                        override fun onFailure(errorCode: Int) {
                            Log.w(TAG, "screenshot failed code=$errorCode")
                            if (continuation.isActive) continuation.resume(null)
                        }
                    },
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "screenshot error: ${e.message}")
            return null
        } finally {
            executor.shutdown()
        }
    }

    // -- identity acting (no coordinates) --------------------------------
    //
    // Owner order: coordinates cannot be trusted, not even as a
    // fallback ("majboori mein bhi nahi"). Acting is identity routes
    // only (IdentityRoutes): node action, ancestor action, focus +
    // click, focus navigation, set-text, intent, global. There is
    // no dispatchGesture anywhere in this service.

    /** One live node plus its snapshot view and ancestor chain. */
    private class LiveNode(
        val node: AccessibilityNodeInfo,
        val snapshot: UiNodeSnapshot,
        val ancestors: List<AccessibilityNodeInfo>,
    )

    private fun collectLive(
        node: AccessibilityNodeInfo,
        depth: Int,
        counter: IntArray,
        ancestors: List<AccessibilityNodeInfo>,
        out: MutableList<LiveNode>,
    ) {
        if (depth > MAX_DEPTH || counter[0] >= MAX_NODES) return
        counter[0]++
        val rect = Rect()
        node.getBoundsInScreen(rect)
        out.add(
            LiveNode(
                node = node,
                snapshot = UiNodeSnapshot(
                    text = node.text?.toString(),
                    contentDescription = node.contentDescription?.toString(),
                    className = node.className?.toString(),
                    viewId = node.viewIdResourceName,
                    bounds = Bounds(rect.left, rect.top, rect.right, rect.bottom),
                    clickable = node.isClickable,
                    visible = node.isVisibleToUser,
                    enabled = node.isEnabled,
                    editable = node.isEditable,
                    password = node.isPassword,
                    hintText = node.hintText?.toString(),
                    inputType = node.inputType,
                ),
                ancestors = ancestors,
            ),
        )
        val childAncestors = ancestors + node
        for (i in 0 until node.childCount) {
            if (counter[0] >= MAX_NODES) break
            val child = node.getChild(i) ?: continue
            collectLive(child, depth + 1, counter, childAncestors, out)
        }
    }

    private fun liveNodes(): Pair<String, List<LiveNode>>? {
        val root = rootInActiveWindow ?: return null
        val packageName = root.packageName?.toString() ?: ""
        val out = ArrayList<LiveNode>()
        collectLive(root, 0, intArrayOf(0), emptyList(), out)
        return packageName to out
    }

    /**
     * Identity routes for click/long-click, fastest verified first:
     * node action -> ancestor action -> focus+click -> focus
     * navigation. The live node is re-resolved fresh at act time and
     * must verify by identity score; a wrong identity runs no route.
     * No coordinate route exists. Returns the winning route + score
     * + latency, or null when no identity route can act.
     */
    internal fun performIdentityAction(
        identity: NodeIdentity,
        action: Int,
    ): RouteOutcome? {
        val startedNs = System.nanoTime()
        if (KillSwitch.isEngaged()) {
            ReflexAudit.event("identity.blocked", "kill switch engaged")
            return null
        }
        val (packageName, live) = liveNodes() ?: return null
        if (ProtectedZones.isProtectedPackage(packageName)) {
            ReflexAudit.event(
                "identity.blocked", "protected package on screen",
            )
            return null
        }
        val label = identity.label
        if (!label.isNullOrBlank() && ProtectedZones.isProtectedText(label)) {
            ReflexAudit.event("identity.blocked", "protected target text")
            return null
        }
        val match = NodeIdentityMatcher.bestMatch(
            identity, live.map { it.snapshot },
        ) ?: run {
            ReflexAudit.event(
                "identity.not_found",
                "no fresh node verifies identity; no route runs",
            )
            return null
        }
        val target = live.first { it.snapshot === match.first }
        fun supports(node: AccessibilityNodeInfo): Boolean =
            node.isVisibleToUser && node.isEnabled &&
                (node.actionList.any { it.id == action } ||
                    (action == AccessibilityNodeInfo.ACTION_CLICK &&
                        node.isClickable) ||
                    (action == AccessibilityNodeInfo.ACTION_LONG_CLICK &&
                        node.isLongClickable))
        val ancestors = target.ancestors.asReversed()
        val caps = RouteCapabilities(
            selfSupportsAction = supports(target.node),
            ancestorSupportsAction = ancestors.any { supports(it) },
            focusable = target.node.isFocusable ||
                ancestors.any { it.isFocusable },
            globalAvailable = true,
        )
        val kind = if (action == AccessibilityNodeInfo.ACTION_LONG_CLICK) {
            IdentityActionKind.LONG_CLICK
        } else {
            IdentityActionKind.CLICK
        }
        val cached = routeCache.lookup(
            packageName, packageVersionCode(packageName),
            identity.toTargetIdentity(), screenTrusted = true,
        )
        val routes = IdentityRoutePlanner.plan(
            kind, caps, match.second, cached,
        )
        for (route in routes) {
            val done = when (route) {
                ActRoute.NODE_ACTION -> supports(target.node) &&
                    target.node.performAction(action)
                ActRoute.ANCESTOR_ACTION -> ancestors
                    .firstOrNull { supports(it) }
                    ?.performAction(action) == true
                ActRoute.FOCUS_CLICK -> focusThenClick(
                    listOf(target.node) + ancestors, action,
                )
                ActRoute.FOCUS_NAV -> focusNavigateThenClick(
                    target, live, action,
                )
                else -> false
            }
            if (done) {
                val latencyMs =
                    (System.nanoTime() - startedNs) / 1_000_000
                lastAutomationMs = System.currentTimeMillis()
                routeCache.record(
                    packageName, packageVersionCode(packageName),
                    identity.toTargetIdentity(), route, latencyMs,
                )
                ReflexAudit.event(
                    "identity.acted",
                    "route=$route action=$action " +
                        "score=${"%.2f".format(match.second)} " +
                        "latencyMs=$latencyMs",
                )
                return RouteOutcome(route, match.second, latencyMs)
            }
            ReflexAudit.event(
                "identity.route_failed", "route=$route action=$action",
            )
        }
        ReflexAudit.event(
            "identity.no_route",
            "identity verified but no route accepts action=$action",
        )
        return null
    }

    /** Focus the first focusable in [chain], then run [action]. */
    private fun focusThenClick(
        chain: List<AccessibilityNodeInfo>,
        action: Int,
    ): Boolean {
        for (node in chain) {
            if (!node.isVisibleToUser || !node.isEnabled) continue
            val focused = node.performAction(
                AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS,
            ) || (node.isFocusable && node.performAction(
                AccessibilityNodeInfo.ACTION_FOCUS,
            ))
            if (focused && node.performAction(action)) return true
        }
        return false
    }

    /**
     * Accessibility-focus navigation: walk focus forward through
     * focusable nodes until focus lands on the identified target (or
     * its ancestor), then click. Bounded; identity re-checked at
     * every landing, so focus can never click a stranger.
     */
    private fun focusNavigateThenClick(
        target: LiveNode,
        live: List<LiveNode>,
        action: Int,
    ): Boolean {
        val chain = listOf(target.node) + target.ancestors
        // Direct accessibility focus on the identified chain first.
        if (focusThenClick(chain, action)) return true
        val focusables = live.filter {
            it.node.isFocusable && it.node.isVisibleToUser &&
                it.node.isEnabled
        }
        var steps = 0
        for (candidate in focusables) {
            if (steps++ >= MAX_FOCUS_STEPS) break
            val landed = candidate.node.performAction(
                AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS,
            )
            if (!landed) continue
            val isTarget = candidate.node === target.node ||
                target.ancestors.any { it === candidate.node }
            if (isTarget && candidate.node.performAction(action)) {
                return true
            }
        }
        return false
    }

    private fun packageVersionCode(packageName: String): Long = try {
        val info = packageManager.getPackageInfo(packageName, 0)
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION") info.versionCode.toLong()
        }
    } catch (e: Exception) {
        -1L
    }

    /**
     * Scroll by identity: visible scrollable nodes' own
     * ACTION_SCROLL_FORWARD/BACKWARD, largest first, then focus
     * navigation to a scrollable. No swipe, no coordinates. False
     * means no identity route exists on this screen.
     */
    internal fun performNodeScroll(forward: Boolean): Boolean {
        if (KillSwitch.isEngaged()) return false
        val (packageName, live) = liveNodes() ?: return false
        if (ProtectedZones.isProtectedPackage(packageName)) return false
        val action = if (forward) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }
        val startedNs = System.nanoTime()
        val scrollables = live
            .filter {
                it.snapshot.visible && it.node.isScrollable &&
                    it.node.isEnabled
            }
            .sortedByDescending {
                it.snapshot.bounds.width.toLong() *
                    it.snapshot.bounds.height.toLong()
            }
        for (candidate in scrollables) {
            if (candidate.node.performAction(action)) {
                lastAutomationMs = System.currentTimeMillis()
                ReflexAudit.event(
                    "identity.acted",
                    "route=${ActRoute.NODE_ACTION} " +
                        "scrollForward=$forward latencyMs=" +
                        "${(System.nanoTime() - startedNs) / 1_000_000}",
                )
                return true
            }
        }
        // Focus navigation route: focus a scrollable, then scroll it.
        for (candidate in scrollables) {
            val focused = candidate.node.performAction(
                AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS,
            )
            if (focused && candidate.node.performAction(action)) {
                lastAutomationMs = System.currentTimeMillis()
                ReflexAudit.event(
                    "identity.acted",
                    "route=${ActRoute.FOCUS_NAV} " +
                        "scrollForward=$forward latencyMs=" +
                        "${(System.nanoTime() - startedNs) / 1_000_000}",
                )
                return true
            }
        }
        return false
    }

    /**
     * Type by identity (FormBrain): re-resolve the field live and run
     * its own ACTION_SET_TEXT. Password fields are refused here even
     * if a caller asks — credential entry is the user's hands only.
     * Protected package/text and kill switch re-checked. Returns the
     * field's fresh text after setting (for verification), or null.
     */
    internal fun performNodeSetText(
        identity: NodeIdentity,
        value: String,
    ): String? {
        if (KillSwitch.isEngaged()) return null
        val (packageName, live) = liveNodes() ?: return null
        if (ProtectedZones.isProtectedPackage(packageName)) return null
        val label = identity.label
        if (!label.isNullOrBlank() && ProtectedZones.isProtectedText(label)) {
            return null
        }
        val match = NodeIdentityMatcher.bestMatch(
            identity, live.map { it.snapshot },
        ) ?: return null
        val target = live.first { it.snapshot === match.first }
        val node = target.node
        if (!node.isEditable || node.isPassword || !node.isEnabled) {
            ReflexAudit.event(
                "identity.blocked",
                "set-text refused: not editable or password field",
            )
            return null
        }
        val args = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                value,
            )
        }
        if (!node.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT, args,
            )
        ) {
            return null
        }
        lastAutomationMs = System.currentTimeMillis()
        ReflexAudit.event(
            "identity.acted",
            "route=${ActRoute.SET_TEXT} setText " +
                "score=${"%.2f".format(match.second)}",
        )
        // Fresh read-back for caller verification (never a password:
        // refused above).
        val fresh = liveNodes()?.second
            ?.firstOrNull { it.snapshot.viewId == match.first.viewId &&
                it.snapshot.bounds == match.first.bounds }
        return fresh?.node?.text?.toString() ?: node.text?.toString()
    }

    /**
     * Vault login fill (SecureVault, owner-authorized): the ONLY
     * path that may set text into a password field, and only when
     * every guard holds — kill switch off, foreground package is
     * exactly [expectedPackage] (the package the vault entry
     * belongs to), package not protected, identity re-resolved
     * live, field editable/enabled, and the field's password-ness
     * matches [expectPassword] (password value only into a real
     * password field; username only into a non-password field).
     * Returns success only; the value is never read back, logged
     * or audited.
     */
    internal fun performVaultSetText(
        identity: NodeIdentity,
        expectedPackage: String,
        expectPassword: Boolean,
        value: String,
    ): Boolean {
        if (KillSwitch.isEngaged()) return false
        val (packageName, live) = liveNodes() ?: return false
        if (packageName != expectedPackage) return false
        if (ProtectedZones.isProtectedPackage(packageName)) return false
        val match = NodeIdentityMatcher.bestMatch(
            identity, live.map { it.snapshot },
        ) ?: return false
        val node = live.first { it.snapshot === match.first }.node
        if (!node.isEditable || !node.isEnabled) return false
        if (node.isPassword != expectPassword) {
            ReflexAudit.event(
                "identity.blocked",
                "vault set-text refused: field kind mismatch",
            )
            return false
        }
        val args = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                value,
            )
        }
        val done = node.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT, args,
        )
        if (done) {
            lastAutomationMs = System.currentTimeMillis()
            ReflexAudit.event(
                "identity.acted",
                "route=${ActRoute.SET_TEXT} vaultFill " +
                    "password=$expectPassword " +
                    "score=${"%.2f".format(match.second)}",
            )
        }
        return done
    }

    /**
     * SecureVault PIN/password alternative: tap the app's own
     * "use PIN/password instead" button by identity so the user
     * is not disturbed for their finger. Narrow by construction:
     * exact package, never a protected package (device lock
     * screen included), label must be a typed PIN/password
     * alternative (pattern-only labels refused), fresh identity
     * match, node's own ACTION_CLICK. No coordinates, no
     * pattern drawing, no lock bypass.
     */
    internal fun performVaultAlternativeClick(
        identity: NodeIdentity,
        expectedPackage: String,
    ): Boolean {
        if (KillSwitch.isEngaged()) return false
        if (!PinAlternative.isAlternativeLabel(identity.label)) {
            ReflexAudit.event(
                "identity.blocked",
                "vault alternative refused: not a typed PIN label",
            )
            return false
        }
        val (packageName, live) = liveNodes() ?: return false
        if (packageName != expectedPackage) return false
        if (ProtectedZones.isProtectedPackage(packageName)) return false
        val match = NodeIdentityMatcher.bestMatch(
            identity, live.map { it.snapshot },
        ) ?: return false
        val target = live.first { it.snapshot === match.first }
        if (!PinAlternative.isAlternativeLabel(
                target.snapshot.text
                    ?: target.snapshot.contentDescription,
            )
        ) {
            return false
        }
        val chain = listOf(target.node) +
            target.ancestors.asReversed()
        val clickable = chain.firstOrNull {
            it.isVisibleToUser && it.isEnabled && it.isClickable
        } ?: return false
        val done = clickable.performAction(
            AccessibilityNodeInfo.ACTION_CLICK,
        )
        if (done) {
            lastAutomationMs = System.currentTimeMillis()
            ReflexAudit.event(
                "identity.acted",
                "vault pin-alternative opened score=" +
                    "%.2f".format(match.second),
            )
        }
        return done
    }

    /**
     * SecureVault pattern alternative: tap the app's own
     * "use pattern instead" button by identity to OPEN its
     * pattern grid. Same narrow guards as the PIN alternative:
     * exact package, never protected, never device lock screen,
     * label must be a pattern-alternative label, fresh identity
     * match, node's own ACTION_CLICK. Opening the grid draws
     * nothing; dots are connected by identity actions only.
     */
    internal fun performVaultPatternAlternativeClick(
        identity: NodeIdentity,
        expectedPackage: String,
    ): Boolean {
        if (KillSwitch.isEngaged()) return false
        if (!PatternAlternative.isAlternativeLabel(identity.label)) {
            return false
        }
        if (expectedPackage == "com.android.systemui" ||
            expectedPackage.contains("keyguard")
        ) {
            return false
        }
        val (packageName, live) = liveNodes() ?: return false
        if (packageName != expectedPackage) return false
        if (ProtectedZones.isProtectedPackage(packageName)) return false
        val match = NodeIdentityMatcher.bestMatch(
            identity, live.map { it.snapshot },
        ) ?: return false
        val target = live.first { it.snapshot === match.first }
        if (!PatternAlternative.isAlternativeLabel(
                target.snapshot.text
                    ?: target.snapshot.contentDescription,
            )
        ) {
            return false
        }
        val chain = listOf(target.node) +
            target.ancestors.asReversed()
        val clickable = chain.firstOrNull {
            it.isVisibleToUser && it.isEnabled && it.isClickable
        } ?: return false
        val done = clickable.performAction(
            AccessibilityNodeInfo.ACTION_CLICK,
        )
        if (done) {
            lastAutomationMs = System.currentTimeMillis()
            ReflexAudit.event(
                "identity.acted",
                "vault pattern-alternative opened score=" +
                    "%.2f".format(match.second),
            )
        }
        return done
    }

    /**
     * SecureVault pattern route, identity way: connect ONE
     * pattern dot by its own accessibility focus/action. The
     * caller (LoginExecutor) sends the stored dot sequence one
     * identity at a time, exactly once per command. Narrow by
     * construction: exact package, never protected, never the
     * device lock screen (systemui/keyguard), fresh identity
     * re-resolution, dot node itself must be clickable — no
     * ancestor climbing (an ancestor click is not a dot), no
     * coordinates, no gesture drawing, no dispatchGesture.
     * False = this dot cannot be connected by identity; caller
     * stops the whole attempt (half patterns count as wrong).
     */
    internal fun performVaultPatternDot(
        identity: NodeIdentity,
        expectedPackage: String,
    ): Boolean {
        if (KillSwitch.isEngaged()) return false
        if (expectedPackage == "com.android.systemui" ||
            expectedPackage.contains("keyguard")
        ) {
            ReflexAudit.event(
                "identity.blocked",
                "vault pattern refused: device lock screen",
            )
            return false
        }
        val (packageName, live) = liveNodes() ?: return false
        if (packageName != expectedPackage) return false
        if (ProtectedZones.isProtectedPackage(packageName)) return false
        val match = NodeIdentityMatcher.bestMatch(
            identity, live.map { it.snapshot },
        ) ?: return false
        val target = live.first { it.snapshot === match.first }
        val node = target.node
        if (!node.isVisibleToUser || !node.isEnabled ||
            !node.isClickable
        ) {
            return false
        }
        // Focus first (pattern views that track focus order see
        // the connection), then the dot's own click action.
        node.performAction(
            AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS,
        )
        val done = node.performAction(
            AccessibilityNodeInfo.ACTION_CLICK,
        )
        if (done) {
            lastAutomationMs = System.currentTimeMillis()
            ReflexAudit.event(
                "identity.acted",
                "vault pattern dot connected score=" +
                    "%.2f".format(match.second),
            )
        }
        return done
    }

    private fun executePlan(plan: ActionPlan): Boolean {
        // Kill switch first, before any snapshot or route work: while
        // engaged, no plan executes, whatever its source or
        // confidence. PreActionGate re-checks independently.
        if (KillSwitch.isEngaged()) {
            ReflexAudit.event(
                "plan.blocked",
                "request=${plan.requestId} gesture=${plan.gesture} " +
                    "package=${plan.packageName} reason=kill switch engaged",
            )
            Log.w(TAG, "plan ${plan.requestId} blocked: kill switch engaged")
            return false
        }
        val snapshot = captureSnapshot() ?: lastSnapshot
        val decision = PreActionGate().evaluate(plan, snapshot, KillSwitch.isEngaged())
        if (!decision.allowed) {
            ReflexAudit.event(
                "plan.blocked",
                "request=${plan.requestId} gesture=${plan.gesture} " +
                    "package=${plan.packageName} reasons=${decision.reasons.joinToString("; ")}",
            )
            Log.w(TAG, "plan ${plan.requestId} blocked: ${decision.reasons.joinToString()}")
            return false
        }
        lastAutomationMs = System.currentTimeMillis()
        // Identity routes only. A plan has no coordinates to dispatch
        // even if a caller wanted to: click/long-click re-resolve the
        // identified node live, scroll runs the scrollable node's own
        // action, back/home/recents are global actions.
        val dispatched = when (plan.gesture) {
            GestureType.CLICK -> plan.targetIdentity?.let {
                performIdentityAction(
                    NodeIdentity.fromTargetIdentity(it),
                    AccessibilityNodeInfo.ACTION_CLICK,
                ) != null
            } ?: false
            GestureType.LONG_CLICK -> plan.targetIdentity?.let {
                performIdentityAction(
                    NodeIdentity.fromTargetIdentity(it),
                    AccessibilityNodeInfo.ACTION_LONG_CLICK,
                ) != null
            } ?: false
            GestureType.SCROLL_FORWARD -> performNodeScroll(forward = true)
            GestureType.SCROLL_BACKWARD -> performNodeScroll(forward = false)
            GestureType.BACK -> performGlobalAction(GLOBAL_ACTION_BACK)
            GestureType.HOME -> performGlobalAction(GLOBAL_ACTION_HOME)
            GestureType.RECENTS -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        }
        ReflexAudit.event(
            if (dispatched) "plan.dispatched" else "plan.dispatch_failed",
            "request=${plan.requestId} gesture=${plan.gesture} package=${plan.packageName}",
        )
        return dispatched
    }

    companion object {
        private const val TAG = "AetherReflex"
        private const val CAPTURE_THROTTLE_MS = 50L
        private const val MAX_DEPTH = 25
        private const val MAX_NODES = 800
        private const val AUTOMATION_ACTIVE_WINDOW_MS = 30_000L
        private const val MAX_FOCUS_STEPS = 64

        /** Winning-route cache per package version + identity. */
        internal val routeCache = IdentityRouteCache()

        @Volatile
        var instance: AetherAccessibilityService? = null
            private set

        @Volatile
        private var lastAutomationMs: Long = 0L

        /** Fresh snapshot if the service is running, else the last captured one / null. */
        fun currentSnapshot(): ScreenSnapshot? {
            val service = instance ?: return null
            return service.captureSnapshot() ?: service.lastSnapshot
        }

        /** Smart Eye L2 screenshot, or null when unavailable/protected. */
        suspend fun takeScreenshotBitmap(): Bitmap? =
            instance?.takeScreenshotBitmap()

        /**
         * Gate-checks and executes [plan]. Returns false if the service is not
         * running, the gate blocks the plan, or dispatch is refused. A true result
         * means dispatch was accepted; verify the effect with [PostActionVerifier].
         */
        fun performPlan(plan: ActionPlan): Boolean {
            val service = instance
            if (service == null) {
                ReflexAudit.event(
                    "plan.blocked",
                    "request=${plan.requestId} gesture=${plan.gesture} " +
                        "package=${plan.packageName} reason=service not running",
                )
                return false
            }
            return service.executePlan(plan)
        }

        /**
         * Captures the current screen as the "after" snapshot and verifies
         * [plan]'s postcondition against [before]. The caller owns settle timing
         * (wait up to the postcondition timeout, then call this; retry is a fresh
         * plan through the gate, never a blind re-tap). Result is audit-logged by
         * [PostActionVerifier].
         */
        fun verifyPlan(plan: ActionPlan, before: ScreenSnapshot): VerificationResult {
            val after = currentSnapshot()
                ?: return VerificationResult(false, "no after snapshot: service not running")
                    .also {
                        ReflexAudit.event(
                            "verify.failure",
                            "request=${plan.requestId} detail=${it.detail}",
                        )
                    }
            return PostActionVerifier().verify(plan, before, after)
        }

        /**
         * Identity click routes: re-resolve [identity] live, verify,
         * run the fastest identity route. No coordinates, no
         * fallback tap. Null = no identity route can act.
         */
        fun performIdentityClick(identity: NodeIdentity): RouteOutcome? =
            instance?.performIdentityAction(
                identity, AccessibilityNodeInfo.ACTION_CLICK,
            )

        /** Identity long-click routes; see [performIdentityClick]. */
        fun performIdentityLongClick(
            identity: NodeIdentity,
        ): RouteOutcome? = instance?.performIdentityAction(
            identity, AccessibilityNodeInfo.ACTION_LONG_CLICK,
        )

        /**
         * Identity scroll on a scrollable node's own action.
         * [forward] = content moves up (scroll down). False = no
         * identity scroll route on this screen; never a swipe.
         */
        fun performNodeScroll(forward: Boolean): Boolean =
            instance?.performNodeScroll(forward) ?: false

        /**
         * Identity typing: ACTION_SET_TEXT on the re-resolved field.
         * Password fields refused in the service. Returns fresh field
         * text for verification, or null.
         */
        fun performNodeSetText(identity: NodeIdentity, value: String): String? =
            instance?.performNodeSetText(identity, value)

        /** SecureVault login fill; see instance method for guards. */
        fun performVaultSetText(
            identity: NodeIdentity,
            expectedPackage: String,
            expectPassword: Boolean,
            value: String,
        ): Boolean = instance?.performVaultSetText(
            identity, expectedPackage, expectPassword, value,
        ) ?: false

        /** SecureVault PIN alternative tap; see instance guards. */
        fun performVaultAlternativeClick(
            identity: NodeIdentity,
            expectedPackage: String,
        ): Boolean = instance?.performVaultAlternativeClick(
            identity, expectedPackage,
        ) ?: false

        /** SecureVault pattern alternative tap; see guards. */
        fun performVaultPatternAlternativeClick(
            identity: NodeIdentity,
            expectedPackage: String,
        ): Boolean = instance?.performVaultPatternAlternativeClick(
            identity, expectedPackage,
        ) ?: false

        /** SecureVault pattern dot by identity; see guards. */
        fun performVaultPatternDot(
            identity: NodeIdentity,
            expectedPackage: String,
        ): Boolean = instance?.performVaultPatternDot(
            identity, expectedPackage,
        ) ?: false

        /**
         * Global Back. Deliberately allowed even while the kill switch is engaged:
         * Back/Home are exit actions, the safe direction. Targeted gestures and
         * plans remain blocked.
         */
        fun performBack(): Boolean {
            val done = instance?.performGlobalAction(GLOBAL_ACTION_BACK) ?: false
            ReflexAudit.event("global.back", "dispatched=$done")
            return done
        }

        /** Global Home; see [performBack] for the kill-switch rationale. */
        fun performHome(): Boolean {
            val done = instance?.performGlobalAction(GLOBAL_ACTION_HOME) ?: false
            ReflexAudit.event("global.home", "dispatched=$done")
            return done
        }

        /** Global Recents; identity-free system navigation. */
        fun performRecents(): Boolean {
            val done =
                instance?.performGlobalAction(GLOBAL_ACTION_RECENTS) ?: false
            ReflexAudit.event("global.recents", "dispatched=$done")
            return done
        }
    }
}
