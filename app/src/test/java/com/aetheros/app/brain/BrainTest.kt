package com.aetheros.app.brain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrainTest {

    // -- TaskPlanner ------------------------------------------------------

    @Test
    fun offlinePlanSplitsRomanUrduSequence() {
        val plan = TaskPlanner.planOffline(
            "WhatsApp kholo phir Ahmed dabao phir neeche scroll karo",
        )
        assertNotNull(plan)
        assertEquals(3, plan!!.steps.size)
        assertEquals(PlanAction.OPEN_APP, plan.steps[0].action)
        assertEquals("WhatsApp", plan.steps[0].target)
        assertEquals(PlanAction.TAP, plan.steps[1].action)
        assertEquals(PlanAction.SCROLL_DOWN, plan.steps[2].action)
        assertTrue(plan.steps.all { it.postcondition.isNotBlank() })
    }

    @Test
    fun searchPatternPlansFourSteps() {
        val plan = TaskPlanner.planOffline("YouTube mein naat search karo")
        assertNotNull(plan)
        assertEquals(
            listOf(
                PlanAction.OPEN_APP, PlanAction.TAP,
                PlanAction.TYPE, PlanAction.READ_SCREEN,
            ),
            plan!!.steps.map { it.action },
        )
        assertEquals("naat", plan.steps[2].value)
    }

    @Test
    fun sendClauseBecomesWaitUserNeverAuto() {
        val plan = TaskPlanner.planOffline(
            "WhatsApp kholo phir message bhejo",
        )
        assertNotNull(plan)
        assertEquals(PlanAction.WAIT_USER, plan!!.steps[1].action)
    }

    @Test
    fun singleSimpleCommandNeedsNoPlan() {
        assertNull(TaskPlanner.planOffline("WhatsApp kholo"))
        assertNull(TaskPlanner.planOffline("gibberish xyzzy"))
    }

    @Test
    fun llmPlanStrictParseAndFailClosed() {
        val good = TaskPlanner.parseLlmPlan(
            "goal",
            """{"steps":[{"action":"open_app","target":"WhatsApp"},
               {"action":"tap","target":"Search"},
               {"action":"type","target":"search","value":"ahmed"}]}""",
        )
        assertNotNull(good)
        assertEquals(3, good!!.steps.size)
        // Destructive action anywhere kills the whole plan.
        assertNull(
            TaskPlanner.parseLlmPlan(
                "goal",
                """{"steps":[{"action":"open_app","target":"Bank"},
                   {"action":"pay","target":"confirm"}]}""",
            ),
        )
        assertNull(TaskPlanner.parseLlmPlan("goal", "not json"))
        assertNull(
            TaskPlanner.parseLlmPlan(
                "goal", """{"steps":[{"action":"tap"}]}""",
            ),
        )
    }

    @Test
    fun replanOnTapFailureAndCancel() {
        var plan = TaskPlanner.planOffline(
            "WhatsApp kholo phir Ahmed dabao",
        )!!
        plan = TaskPlanner.markSuccess(plan, "opened")
        plan = TaskPlanner.markFailure(plan, "Ahmed not visible")
        assertEquals(PlanState.RUNNING, plan.state)
        assertEquals(1, plan.replans)
        assertEquals(PlanAction.SCROLL_DOWN, plan.current!!.action)
        val cancelled = TaskPlanner.cancel(plan)
        assertEquals(PlanState.CANCELLED, cancelled.state)
    }

    // -- FormBrain --------------------------------------------------------

    private fun field(
        label: String? = null,
        hint: String? = null,
        viewId: String? = null,
        inputType: Int = 0,
        password: Boolean = false,
        text: String? = null,
    ) = FieldDescriptor(
        label = label, hint = hint, viewId = viewId,
        className = "android.widget.EditText", inputType = inputType,
        isPassword = password, currentText = text,
    )

    @Test
    fun purposeDetectionAndProtected() {
        assertEquals(
            FieldPurpose.EMAIL,
            FormBrain.purposeOf(field(hint = "Email address")),
        )
        assertEquals(
            FieldPurpose.PHONE,
            FormBrain.purposeOf(field(label = "Mobile number")),
        )
        assertEquals(
            FieldPurpose.SEARCH,
            FormBrain.purposeOf(field(hint = "Search")),
        )
        assertEquals(
            FieldPurpose.PROTECTED,
            FormBrain.purposeOf(field(label = "Password")),
        )
        assertEquals(
            FieldPurpose.PROTECTED,
            FormBrain.purposeOf(field(label = "OTP code")),
        )
        assertEquals(
            FieldPurpose.PROTECTED,
            FormBrain.purposeOf(field(label = "Name", password = true)),
        )
        assertEquals(
            FieldPurpose.NAME,
            FormBrain.purposeOf(field(label = "Full name")),
        )
    }

    @Test
    fun fillPlanUsesOnlyUserValuesNeverProtected() {
        val fields = listOf(
            field(label = "Full name"),
            field(hint = "Email"),
            field(label = "Password"),
            field(label = "City"),
        )
        val plan = FormBrain.fillPlan(
            fields,
            mapOf(
                FieldPurpose.NAME to "Muhammad Imran",
                FieldPurpose.PROTECTED to "secret",
            ),
        )
        assertEquals(1, plan.size)
        assertEquals(FieldPurpose.NAME, plan[0].purpose)
        assertTrue(FormBrain.verify("Muhammad Imran", "Muhammad  Imran"))
        assertFalse(FormBrain.verify("Muhammad Imran", ""))
        assertFalse(FormBrain.verify("Muhammad Imran", null))
    }

    @Test
    fun parseUserValuesFromText() {
        val values = FormBrain.parseUserValues(
            "name: Muhammad Imran, email: a@b.com, phone: 0300",
        )
        assertEquals("Muhammad Imran", values[FieldPurpose.NAME])
        assertEquals("a@b.com", values[FieldPurpose.EMAIL])
        assertEquals("0300", values[FieldPurpose.PHONE])
    }

    // -- LongRead ---------------------------------------------------------

    @Test
    fun longReadDedupesOverlapAndDetectsEnd() {
        val collector = LongReadCollector()
        assertEquals(3, collector.addScreen(listOf("A", "B", "C")))
        // Scroll overlap repeats B, C.
        assertEquals(2, collector.addScreen(listOf("B", "C", "D", "E")))
        assertEquals(5, collector.lineCount)
        collector.addScreen(listOf("D", "E"))
        collector.addScreen(listOf("D", "E"))
        assertTrue(collector.reachedEnd)
        assertFalse(collector.shouldContinue())
    }

    @Test
    fun longReadAnswerOnlyFromCollected() {
        val collector = LongReadCollector()
        collector.addScreen(
            listOf(
                "Ramadan planner price is nine dollars",
                "Shipping is free worldwide",
            ),
        )
        val answer = collector.answerFromCollected("planner price kya hai")
        assertTrue(answer.any { it.contains("nine dollars") })
        assertTrue(
            collector.answerFromCollected("zebra quantum").isEmpty(),
        )
    }

    // -- CrossAppWorkflow ---------------------------------------------------

    @Test
    fun workflowCheckpointResumeAndTrust() {
        val workflow = CrossAppWorkflow.copyAcross("Notes", "WhatsApp")
        workflow.markDone("opened Notes")
        workflow.setHandoff("assalamualaikum, ye carried text hai")
        workflow.markDone("read")
        val checkpoint = workflow.checkpoint(nowMs = 1234L)
        val encoded = WorkflowCheckpointCodec.encode(checkpoint)
        val decoded = WorkflowCheckpointCodec.decode(encoded)
        assertNotNull(decoded)
        assertEquals(2, decoded!!.stepIndex)
        // Full handoff is not persisted, preview only.
        assertTrue(decoded.handoffPreview.length <= 40)

        val resumed = CrossAppWorkflow.copyAcross("Notes", "WhatsApp")
        assertTrue(resumed.restore(decoded))
        assertEquals(2, resumed.index)
        assertEquals(
            WorkflowStepKind.OPEN_APP, resumed.current!!.kind,
        )
        // Version mismatch never trusts.
        assertFalse(workflow.mayActInApp(5L, 6L, 1.0f))
        assertFalse(workflow.mayActInApp(5L, 0L, 1.0f))
        assertFalse(workflow.mayActInApp(5L, 5L, 0.4f))
        assertTrue(workflow.mayActInApp(5L, 5L, 0.9f))
        // Last step is always the user's own send.
        assertEquals(
            WorkflowStepKind.WAIT_USER, workflow.steps.last().kind,
        )
    }

    // -- NotificationBrain --------------------------------------------------

    @Test
    fun notificationSummaryNeverQuotesSecretsOrProtected() {
        val items = listOf(
            NotificationItem(
                "com.whatsapp", "WhatsApp", "Ahmed", "salam", 3000,
            ),
            NotificationItem(
                "com.example.bank", "Bank", "Balance", "Rs 5000", 2000,
            ),
            NotificationItem(
                "com.example.app", "App", "OTP", "Your code is 123456", 1000,
            ),
        )
        val lines = NotificationBrain.summarize(items) { pkg ->
            pkg.contains("bank")
        }
        val joined = lines.joinToString("\n")
        assertTrue(joined.contains("Ahmed"))
        assertFalse(joined.contains("Rs 5000"))
        assertFalse(joined.contains("123456"))
    }

    @Test
    fun notificationStoreBoundedAndDeduped() {
        val store = NotificationBrain.Store()
        repeat(80) { i ->
            store.add(
                NotificationItem("pkg$i", "App$i", "t$i", "x", i.toLong()),
            )
        }
        assertEquals(NotificationBrain.MAX_KEPT, store.snapshot().size)
        store.add(
            NotificationItem("pkg79", "App79", "t79", "x", 9999),
        )
        assertEquals(NotificationBrain.MAX_KEPT, store.snapshot().size)
    }
}
