package com.aetheros.reflex

import com.aetheros.common.ActionPlan
import com.aetheros.common.ActionSource
import com.aetheros.common.Bounds
import com.aetheros.common.GestureType
import com.aetheros.common.TargetIdentity
import com.aetheros.common.Postcondition
import com.aetheros.common.PostconditionType

internal object TestFixtures {

    fun node(
        text: String? = null,
        contentDescription: String? = null,
        className: String? = "android.widget.TextView",
        viewId: String? = null,
        bounds: Bounds = Bounds(0, 0, 200, 80),
        clickable: Boolean = false,
        visible: Boolean = true,
        enabled: Boolean = true,
        children: List<UiNodeSnapshot> = emptyList(),
    ): UiNodeSnapshot = UiNodeSnapshot(
        text = text,
        contentDescription = contentDescription,
        className = className,
        viewId = viewId,
        bounds = bounds,
        clickable = clickable,
        visible = visible,
        enabled = enabled,
        children = children,
    )

    fun screenRoot(clockText: String = "12:45 PM", buttonText: String = "Play"): UiNodeSnapshot =
        node(
            className = "android.widget.FrameLayout",
            bounds = Bounds(0, 0, 1080, 2400),
            children = listOf(
                node(text = clockText, bounds = Bounds(0, 0, 300, 80)),
                node(
                    text = buttonText,
                    className = "android.widget.Button",
                    bounds = Bounds(100, 200, 300, 280),
                    clickable = true,
                ),
            ),
        )

    fun snapshot(
        packageName: String = "com.example.app",
        timestampMs: Long = System.currentTimeMillis(),
        root: UiNodeSnapshot? = screenRoot(),
    ): ScreenSnapshot = ScreenSnapshot(
        packageName = packageName,
        timestampMs = timestampMs,
        root = root,
        zobristHash = ZobristHasher.hash(root),
        nodeCount = root?.flatten()?.size ?: 0,
    )

    fun plan(
        packageName: String = "com.example.app",
        gesture: GestureType = GestureType.CLICK,
        confidence: Double = 0.9,
        targetIdentity: TargetIdentity? = TargetIdentity(text = "Play"),
        verifiedIdentity: Boolean = true,
        postcondition: Postcondition = Postcondition(
            type = PostconditionType.HASH_CHANGED,
            expectedText = null,
            expectedPackage = null,
            timeoutMs = 3_000L,
        ),
        screenHashBefore: Long = 0L,
    ): ActionPlan {
        val now = System.currentTimeMillis()
        return ActionPlan(
            schemaVersion = 1,
            requestId = "test-request-1",
            tsMs = now,
            expiryMs = now + 60_000L,
            packageName = packageName,
            screenHashBefore = screenHashBefore,
            expectedPostcondition = postcondition,
            gesture = gesture,
            targetIdentity = targetIdentity,
            source = ActionSource.REFLEX,
            confidence = confidence,
            verifiedIdentity = verifiedIdentity,
            errorCode = null,
            fallbackAction = null,
        )
    }
}
